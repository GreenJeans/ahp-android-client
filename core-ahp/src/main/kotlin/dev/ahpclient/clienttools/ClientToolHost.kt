package dev.ahpclient.clienttools

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.ChatState
import com.microsoft.agenthostprotocol.generated.ResponsePartToolCall
import com.microsoft.agenthostprotocol.generated.SessionActiveClient
import com.microsoft.agenthostprotocol.generated.StateAction
import com.microsoft.agenthostprotocol.generated.StateActionUnknown
import com.microsoft.agenthostprotocol.generated.ToolCallContributor
import com.microsoft.agenthostprotocol.generated.ToolCallContributorClient
import com.microsoft.agenthostprotocol.generated.ToolCallStatePendingConfirmation
import com.microsoft.agenthostprotocol.generated.ToolCallStateRunning
import com.microsoft.agenthostprotocol.generated.ToolInput
import dev.ahpclient.platform.Synchronized
import dev.ahpclient.state.ChatActions
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * Offering tools to an agent session (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, sections 2, 5 and M12-M14).
 *
 * A client publishes tools with `session/activeClientSet`; the host then tags the agent's calls to them with this client's id and waits for
 * this client's `chat/toolCallComplete`. Phase 0 (docs/verification/active-client.md) measured that on VS Code's agent host: the host asks
 * for a confirmation first, accepts it from the tool's own client, and fails a call 30 seconds after its client drops.
 */

/** What a tool run produced. The text is untrusted data to the agent that reads it. */
sealed interface ClientToolResult {
    data class Success(val text: String, val pastTense: String? = null) : ClientToolResult

    data class Failure(val message: String) : ClientToolResult
}

/**
 * One tool this client offers.
 *
 * [confirmsItself] is for a tool the person already agreed to by turning the feature on: the host's confirmation for it is answered here,
 * with no second prompt. It is never a way to approve any other tool. A tool that reads a sensor or acts for the person must ask inside
 * [run] and leave this false only if it does not need the host's confirmation to be answered by this client.
 */
class ClientTool(
    val name: String,
    val title: String,
    val description: String,
    val inputSchema: JsonObject,
    val confirmsItself: Boolean,
    val run: suspend (input: JsonObject) -> ClientToolResult,
)

/** A call to one of this client's tools that needs something from it now. */
data class OwnCall(val turnId: String, val toolCallId: String, val toolName: String, val phase: Phase, val input: ToolInput?) {
    enum class Phase {
        /** The host waits for a confirmation. */
        CONFIRMATION,

        /** Confirmed: the host waits for this client's result. */
        RUNNING,
    }
}

/**
 * Publishes a set of tools and answers the agent's calls to them. Feed it every state of a chat of the session with [react]; it sends
 * back at most one confirmation and one result per call, however often the same state arrives. It may be called from several coroutines
 * at once (one collector per chat): a tool that waits for the person delays only the chat it was called in, and a call both collectors
 * see runs once. A send that fails (the connection dropped) is tried again on the chat's next state, and a tool is never run twice for it.
 *
 * A call is this client's only when the host tags it with this client's id AND names a tool this host publishes. Another client's tool
 * of the same name, an MCP tool, a server tool and a call with no tag are never answered and never confirmed.
 */
class ClientToolHost(
    val clientId: String,
    private val displayName: String,
    tools: List<ClientTool>,
    /** Plugins published with the tools (`customizations` of the active client). The caller serves them: see [ClientPlugins]. */
    private val plugins: List<VirtualPlugin> = emptyList(),
) {
    private val byName: Map<String, ClientTool> = tools.associateBy { it.name }
    private val calls = HashMap<String, Progress>()

    /** Where one call is: nothing is held across a tool run except its own flag, so a slow tool blocks nothing else. */
    private class Progress {
        var confirming = false
        var confirmed = false
        var running = false
        var done = false

        /** The result, once computed and until it has been sent, so a failed send is repeated without running the tool again. */
        var result: StateAction? = null
    }

    init {
        require(byName.size == tools.size) { "tool names must be unique" }
        require(tools.all { NAME.matches(it.name) }) { "a tool name must be 1-64 letters, digits, underscores or dashes" }
    }

    @Synchronized
    private fun claim(key: String, phase: OwnCall.Phase): Boolean {
        val p = calls.getOrPut(key) { Progress() }
        return when (phase) {
            OwnCall.Phase.CONFIRMATION -> if (p.confirming || p.confirmed) false else { p.confirming = true; true }
            OwnCall.Phase.RUNNING -> if (p.running || p.done) false else { p.running = true; true }
        }
    }

    @Synchronized
    private fun release(key: String, phase: OwnCall.Phase, sent: Boolean) {
        val p = calls[key] ?: return
        when (phase) {
            OwnCall.Phase.CONFIRMATION -> { p.confirming = false; p.confirmed = sent }
            OwnCall.Phase.RUNNING -> { p.running = false; p.done = sent; if (sent) p.result = null }
        }
    }

    @Synchronized
    private fun computed(key: String): StateAction? = calls[key]?.result

    @Synchronized
    private fun keep(key: String, action: StateAction) {
        calls.getValue(key).result = action
    }

    /** The active-client entry that offers the tools. */
    fun activeClient(): SessionActiveClient =
        Ahp.json.decodeFromJsonElement(SessionActiveClient.serializer(), activeClientJson())

    /** `session/activeClientSet`: offers the tools to a session. Sent again after a reconnect, because the host drops a client that disconnects. */
    fun publishAction(): StateAction = action("session/activeClientSet") { put("activeClient", activeClientJson()) }

    /** `session/activeClientRemoved`: stops offering them. */
    fun withdrawAction(): StateAction = action("session/activeClientRemoved") { put("clientId", clientId) }

    /** The calls in [chat]'s active turn that belong to this client and are waiting on it. */
    fun callsNeedingMe(chat: ChatState): List<OwnCall> {
        val turn = chat.activeTurn ?: return emptyList()
        return turn.responseParts.mapNotNull { part ->
            val call = (part as? ResponsePartToolCall)?.value?.toolCall ?: return@mapNotNull null
            when (call) {
                is ToolCallStatePendingConfirmation -> own(turn.id, OwnCall.Phase.CONFIRMATION, call.value.toolCallId, call.value.toolName, call.value.contributor, null)
                is ToolCallStateRunning -> own(turn.id, OwnCall.Phase.RUNNING, call.value.toolCallId, call.value.toolName, call.value.contributor, call.value.toolInput)
                else -> null
            }
        }
    }

    /** Confirms and runs what [chat] holds for this client, sending each action through [send]. */
    suspend fun react(chat: ChatState, send: suspend (StateAction) -> Unit) {
        for (call in callsNeedingMe(chat)) {
            val tool = byName.getValue(call.toolName)
            if (call.phase == OwnCall.Phase.CONFIRMATION && !tool.confirmsItself) continue
            val key = "${chat.resource}\u0000${call.toolCallId}"
            if (!claim(key, call.phase)) continue
            var sent = false
            try {
                val action = when (call.phase) {
                    OwnCall.Phase.CONFIRMATION -> ChatActions.approveTool(call.turnId, call.toolCallId)
                    OwnCall.Phase.RUNNING -> computed(key) ?: completeAction(call, run(tool, call.input)).also { keep(key, it) }
                }
                send(action)
                sent = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The send failed: the call is left as it was, so the chat's next state tries it again.
            } finally {
                release(key, call.phase, sent)
            }
        }
    }

    private suspend fun run(tool: ClientTool, input: ToolInput?): ClientToolResult {
        val arguments = when (input) {
            null -> JsonObject(emptyMap())
            is ToolInput.Inline -> parseArguments(input.value) ?: return ClientToolResult.Failure("the tool input is not a JSON object")
            is ToolInput.ContentReference -> return ClientToolResult.Failure("the tool input is held in a resource, which this client does not read")
        }
        return try {
            tool.run(arguments)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ClientToolResult.Failure("${tool.name} failed: ${e.message ?: e::class.simpleName}")
        }
    }

    private fun parseArguments(text: String): JsonObject? {
        if (text.isBlank()) return JsonObject(emptyMap())
        return try {
            Ahp.json.parseToJsonElement(text) as? JsonObject
        } catch (_: Exception) {
            null
        }
    }

    private fun own(turnId: String, phase: OwnCall.Phase, toolCallId: String, toolName: String, contributor: ToolCallContributor?, input: ToolInput?): OwnCall? {
        val tagged = (contributor as? ToolCallContributorClient)?.value?.clientId == clientId
        return if (tagged && toolName in byName) OwnCall(turnId, toolCallId, toolName, phase, input) else null
    }

    private fun completeAction(call: OwnCall, result: ClientToolResult): StateAction = action("chat/toolCallComplete") {
        put("turnId", call.turnId)
        put("toolCallId", call.toolCallId)
        put(
            "result",
            buildJsonObject {
                when (result) {
                    is ClientToolResult.Success -> {
                        put("success", true)
                        put("pastTenseMessage", result.pastTense ?: "Ran ${call.toolName}")
                        put("content", textContent(result.text))
                    }
                    is ClientToolResult.Failure -> {
                        put("success", false)
                        put("pastTenseMessage", "${call.toolName} failed")
                        put("content", textContent(result.message))
                        put("error", buildJsonObject { put("message", result.message) })
                    }
                }
            },
        )
    }

    private fun textContent(text: String): JsonArray = JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", text) }))

    private fun activeClientJson(): JsonObject = buildJsonObject {
        put("clientId", clientId)
        put("displayName", displayName)
        put(
            "tools",
            JsonArray(
                byName.values.map { t ->
                    buildJsonObject {
                        put("name", t.name)
                        put("title", t.title)
                        put("description", t.description)
                        put("inputSchema", t.inputSchema)
                    }
                },
            ),
        )
        if (plugins.isNotEmpty()) put("customizations", JsonArray(plugins.map { it.customizationJson() }))
    }

    private fun action(type: String, fields: JsonObjectBuilder.() -> Unit): StateAction {
        val decoded = Ahp.json.decodeFromJsonElement(StateAction.serializer(), buildJsonObject { put("type", type); fields() })
        check(decoded !is StateActionUnknown) { "$type decoded as an unknown action" }
        return decoded
    }

    private companion object {
        val NAME = Regex("^[A-Za-z0-9_-]{1,64}$")
    }
}

/** A JSON-schema object with one string property per name, all required. A helper for tools whose arguments are plain text. */
fun stringArguments(vararg names: String): JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", buildJsonObject { for (n in names) put(n, buildJsonObject { put("type", "string") }) })
    put("required", JsonArray(names.map { JsonPrimitive(it) }))
}
