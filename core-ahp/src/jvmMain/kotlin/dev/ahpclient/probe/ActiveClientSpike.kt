package dev.ahpclient.probe

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.chatReducer
import com.microsoft.agenthostprotocol.generated.ChatState
import com.microsoft.agenthostprotocol.generated.Implementation
import com.microsoft.agenthostprotocol.generated.SessionActiveClient
import com.microsoft.agenthostprotocol.generated.SessionState
import com.microsoft.agenthostprotocol.generated.SnapshotState
import com.microsoft.agenthostprotocol.generated.StateAction
import com.microsoft.agenthostprotocol.generated.StateActionUnknown
import com.microsoft.agenthostprotocol.generated.SubscribeView
import com.microsoft.agenthostprotocol.sessionReducer
import dev.ahpclient.ahp.AhpConnection
import dev.ahpclient.ahp.ServerNotification
import dev.ahpclient.platform.randomUuid
import dev.ahpclient.state.ChatActions
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal enum class SpikeVariant {
    /** Answer the call: the happy path. */
    ECHO,

    /** Take the call and never answer it: drop the socket, wait, and look at the session from a second connection. */
    HANG,
}

/** `echo`, `hang`, or `both` (echo, then hang, under one sign-in). */
internal fun parseSpikeVariants(word: String): List<SpikeVariant> = when (word.lowercase()) {
    "echo" -> listOf(SpikeVariant.ECHO)
    "hang" -> listOf(SpikeVariant.HANG)
    "both" -> listOf(SpikeVariant.ECHO, SpikeVariant.HANG)
    else -> throw IllegalArgumentException("--spike-variant needs echo, hang or both")
}

internal enum class SpikeClaim {
    /** Publish the tool with `session/activeClientSet` after the session exists: what a phone attaching to a running session does. */
    SET,

    /** Publish the tool inside `createSession { activeClient }`: the protocol's way to claim the role when the client makes the session. */
    CREATE,
}

internal const val SPIKE_TOOL = "phone_echo"
internal const val SPIKE_ECHO_TEXT = "phase0-ping"
private const val SESSION_SCHEME = "ahp-session:/"

// The host holds a new session in `creating` until the first message (Hostline spec.md, 2026-10-24, item 4), so this only looks.
private const val READY_TIMEOUT_MS = 5_000L
private const val ECHO_TIMEOUT_MS = 15_000L
private const val TURN_TIMEOUT_MS = 150_000L
private const val FINAL_TEXT_WIDTH = 300
private val NOISY_ACTIONS = setOf("chat/delta", "chat/reasoningDelta", "chat/toolCallDelta", "chat/usage")
private val TURN_END_ACTIONS = setOf("chat/turnComplete", "chat/turnCancelled", "chat/error")

private const val PROMPT =
    "This is an automated protocol test. Call the tool $SPIKE_TOOL exactly once with the argument text set to \"$SPIKE_ECHO_TEXT\". " +
        "Do not call any other tool. When it returns, reply with exactly the text it returned and nothing else."

/**
 * Phase 0 of the Hostline x Nexus spec (nexus `docs/proposals/2026-11-08-hostline-nexus-integration-spec.md`, section 6.1).
 *
 * Does the host route a tool call to a client that is not VS Code? Starts a session of its own in [scratchDir], publishes one tool
 * ([SPIKE_TOOL]) with `session/activeClientSet`, starts one turn that asks the agent to call it, and answers the call (ECHO) or
 * lets it hang (HANG). It touches no existing session. Everything it creates it removes again, and if it cannot it says which
 * session is left behind.
 *
 * It approves exactly one thing: a confirmation request for its own tool, found by tool name and by the call's contributor being
 * this client. The policy tier cannot check that, so this class does. Any other tool call is logged and left unanswered.
 */
internal class ActiveClientSpike(
    private val connect: suspend () -> AhpConnection,
    private val scratchDir: Path,
    private val variant: SpikeVariant,
    private val claim: SpikeClaim,
    private val modelId: String?,
    private val holdSeconds: Int,
    private val sentMethods: () -> List<String>,
    private val out: (String) -> Unit,
) {
    private lateinit var ahp: AhpConnection
    private lateinit var ownClientId: String
    private val clientSeq = AtomicLong(1)

    private var sessionUri: String? = null
    private var chatUri: String? = null
    private var session: SessionState? = null
    private var chat: ChatState? = null
    private var turnId: String? = null
    private var activeClientSent = false
    private var activeEcho: String? = null
    private var turnEnded = false
    private var answered = false
    private var hung = false
    private var confirmedOwn = false
    private val callStatus = LinkedHashMap<String, String>()
    private val ownCalls = mutableSetOf<String>()

    /** Whether the host sent this client's tool a call, whatever became of it. */
    val receivedOwnCall: Boolean get() = ownCalls.isNotEmpty()
    private val actionCounts = TreeMap<String, Int>()
    private val flagged = mutableSetOf<String>()

    private fun log(tag: String, message: String) = out("[${tag.padEnd(5)}] $message")

    suspend fun run(): Int {
        ahp = connect()
        ownClientId = ahp.clientId
        return try {
            execute()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log("FAIL", "${e.javaClass.simpleName}: ${e.message}")
            1
        } finally {
            withContext(NonCancellable) { cleanup() }
        }
    }

    private suspend fun execute(): Int {
        val init = ahp.initialize(Implementation(name = "hostline-phase0-spike", version = "0.0.0"))
        log("PASS", "initialize OK: protocol ${init.protocolVersion}, server ${init.serverInfo?.name ?: "?"} ${init.serverInfo?.version.orEmpty()}".trim())
        val root = init.snapshots.firstNotNullOfOrNull { (it.state as? SnapshotState.Root)?.value }
        val providers = root?.agents?.map { it.provider }.orEmpty()
        log("info", "agents offered: ${providers.joinToString().ifEmpty { "none" }}")
        val provider = providers.firstOrNull { it == "copilot" } ?: providers.firstOrNull() ?: return fail("the host offers no agent")
        val offered = root?.agents?.firstOrNull { it.provider == provider }?.models.orEmpty()
        if (modelId != null) {
            val model = offered.firstOrNull { it.id == modelId } ?: return fail("the host does not offer model '$modelId' for $provider; it offers ${offered.take(8).joinToString { it.id }}")
            log("info", "model $modelId, context ${model.maxContextWindow ?: "not advertised"}")
        } else {
            log("WARN", "no model named: the host picks its own, and a default with a small context fails with 'No response was returned' (see --spike-model)")
        }

        Files.createDirectories(scratchDir)
        val uri = SESSION_SCHEME + randomUuid()
        sessionUri = uri
        ahp.createSession(
            uri,
            provider,
            listOf(hostFileUri(scratchDir.toAbsolutePath())),
            activeClient = if (claim == SpikeClaim.CREATE) activeClientOf(ownClientId) else null,
        )
        activeClientSent = claim == SpikeClaim.CREATE
        log("PASS", "createSession accepted: $uri (provider $provider, claim ${claim.name.lowercase()}, folder $scratchDir)")

        session = (ahp.subscribe(uri).snapshot?.state as? SnapshotState.Session)?.value ?: return fail("the session snapshot holds no session state")
        val ready = pump(READY_TIMEOUT_MS) { session?.lifecycle?.rawValue == "ready" }
        log("FIND", "lifecycle after ${READY_TIMEOUT_MS / 1000}s with no message sent: ${session?.lifecycle?.rawValue}${if (ready) "" else " (expected: the host waits for the first message)"}")
        log("info", "activeClients before any claim by message: ${describeClients(session!!.activeClients)}")

        if (claim == SpikeClaim.SET) {
            dispatch(uri, activeClientSetAction(ownClientId))
            activeClientSent = true
            if (!pump(ECHO_TIMEOUT_MS) { activeEcho != null }) return fail("no echo of session/activeClientSet within ${ECHO_TIMEOUT_MS / 1000}s")
            if (activeEcho != "accepted") return fail("session/activeClientSet was $activeEcho")
        }
        val listed = session!!.activeClients.any { it.clientId == ownClientId }
        log(if (listed) "PASS" else "FAIL", "this client is ${if (listed) "" else "NOT "}an active client; activeClients now: ${describeClients(session!!.activeClients)}")
        if (!listed) return 1

        val chatChannel = session!!.defaultChat ?: session!!.chats.firstOrNull()?.resource ?: return fail("the session lists no chat")
        chatUri = chatChannel
        chat = (ahp.subscribe(chatChannel, SubscribeView(turns = 5)).snapshot?.state as? SnapshotState.Chat)?.value ?: return fail("the chat snapshot holds no chat state")

        val tid = randomUuid()
        turnId = tid
        dispatch(chatChannel, startTurnAction(tid, PROMPT, Instant.now().toString(), modelId))
        log("info", "turn $tid started; waiting for the agent to call $SPIKE_TOOL (up to ${TURN_TIMEOUT_MS / 1000}s)")
        pump(TURN_TIMEOUT_MS) { turnEnded || hung }

        return if (hung) observeAfterDrop() else report()
    }

    private fun report(): Int {
        log("info", "chat actions seen: ${actionCounts.entries.joinToString { "${it.key}=${it.value}" }.ifEmpty { "none" }}")
        val own = ownCalls.firstOrNull()
        val finalText = lastMarkdown()
        log("info", "agent's last reply: ${finalText?.take(FINAL_TEXT_WIDTH) ?: "(none)"}")
        val roundTrip = own != null && callStatus[own] == "completed"
        val used = finalText?.contains("echo:$SPIKE_ECHO_TEXT") == true
        log(if (roundTrip) "PASS" else "FAIL", "client tool round trip: own call ${own ?: "never seen"} ended ${own?.let(callStatus::get) ?: "-"}")
        if (!roundTrip && actionCounts.containsKey("chat/error")) {
            log("HINT", "the turn errored before any tool call. Check the host log (agenthost.log) for compaction_static_context_blocked: the model's context cannot hold the session's tool list; use --spike-model with a larger one")
        }
        log(if (used) "PASS" else "WARN", "agent reply ${if (used) "contains" else "does not contain"} the echoed text")
        return if (roundTrip) 0 else 1
    }

    /** HANG: the call was taken and not answered. Drop the socket, wait, and see what the host did with the call and the active client. */
    private suspend fun observeAfterDrop(): Int {
        val uri = sessionUri!!
        val chatChannel = chatUri!!
        log("info", "HANG: own call received and left unanswered; closing the socket and waiting ${holdSeconds}s")
        ahp.close()
        delay(holdSeconds * 1000L)

        ahp = connect()
        log("info", "second connection ${ahp.clientId.take(8)} (this one is not the active client)")
        ahp.initialize(Implementation(name = "hostline-phase0-spike-observer", version = "0.0.0"))
        session = (ahp.subscribe(uri).snapshot?.state as? SnapshotState.Session)?.value ?: return fail("second connection: no session snapshot")
        val stillListed = session!!.activeClients.any { it.clientId == ownClientId }
        log("FIND", "after the drop the host ${if (stillListed) "STILL LISTS" else "no longer lists"} the dropped client; activeClients: ${describeClients(session!!.activeClients)}")
        chat = (ahp.subscribe(chatChannel, SubscribeView(turns = 5)).snapshot?.state as? SnapshotState.Chat)?.value
        inspectToolCalls()
        log("FIND", "turn after the drop: activeTurn=${chat?.activeTurn != null}; own call status ${ownCalls.firstOrNull()?.let(callStatus::get) ?: "unknown"}")
        pump(holdSeconds * 1000L) { turnEnded }
        log("FIND", "after another ${holdSeconds}s: turnEnded=$turnEnded; own call status ${ownCalls.firstOrNull()?.let(callStatus::get) ?: "unknown"}; actions: ${actionCounts.entries.joinToString { "${it.key}=${it.value}" }.ifEmpty { "none" }}")
        return 0
    }

    private fun fail(message: String): Int {
        log("FAIL", message)
        return 1
    }

    private suspend fun pump(timeoutMs: Long, done: () -> Boolean): Boolean {
        if (done()) return true
        withTimeoutOrNull(timeoutMs) { ahp.notifications.first { note -> handle(note); done() } }
        return done()
    }

    private fun dispatch(channel: String, action: StateAction) = ahp.dispatchAction(channel, action, clientSeq.getAndIncrement())

    private fun handle(note: ServerNotification) {
        when (note) {
            is ServerNotification.Action -> handleAction(note)
            is ServerNotification.Undecodable -> log("warn", "undecodable ${note.method ?: "frame"}: ${note.cause.javaClass.simpleName}")
            is ServerNotification.ChannelBroken -> log("warn", "channel ${note.channel} broken: ${note.cause.message}")
            else -> Unit
        }
    }

    private fun handleAction(note: ServerNotification.Action) {
        val env = note.envelope
        val type = ChatTrace.typeOf(env.action)
        if (env.rejectionReason != null) {
            log("REJ", "$type on ${env.channel.takeLast(8)}: ${env.rejectionReason} (origin ${env.origin?.clientId?.take(8) ?: "host"})")
            if (type == "session/activeClientSet" && env.origin?.clientId == ownClientId) activeEcho = "rejected: ${env.rejectionReason}"
            return
        }
        when (env.channel) {
            sessionUri -> {
                session = session?.let { runCatching { sessionReducer(it, env.action) }.getOrDefault(it) }
                if (type == "session/activeClientSet" && env.origin?.clientId == ownClientId) activeEcho = "accepted"
                if (type != "session/summaryChanged") log("sess", type)
            }
            chatUri -> {
                actionCounts.merge(type, 1, Int::plus)
                chat = chat?.let { runCatching { chatReducer(it, env.action) }.getOrDefault(it) }
                if (type !in NOISY_ACTIONS) log("chat", type)
                inspectToolCalls()
                if (type in TURN_END_ACTIONS) turnEnded = true
            }
        }
    }

    /** Reads every tool call in the chat from its JSON, so the check does not depend on how the library types a call's state. */
    private fun inspectToolCalls() {
        val c = chat ?: return
        val tid = turnId ?: return
        walk(Ahp.json.encodeToJsonElement(ChatState.serializer(), c)) { call ->
            val id = call.str("toolCallId") ?: return@walk
            val name = call.str("toolName") ?: "?"
            val status = call.str("status") ?: "?"
            val contributor = call["contributor"] as? JsonObject
            val contributorClient = contributor?.takeIf { it.str("kind") == "client" }?.str("clientId")
            val own = name == SPIKE_TOOL && contributorClient == ownClientId
            if (callStatus[id] != status) {
                callStatus[id] = status
                val who = when {
                    contributorClient != null -> "client ${contributorClient.take(8)}${if (contributorClient == ownClientId) " (this spike)" else ""}"
                    contributor != null -> contributor.str("kind") ?: "?"
                    else -> "host"
                }
                log("tool", "$name [${id.takeLast(8)}] status=$status contributor=$who")
            }
            if (own) ownCalls += id
            if (name == SPIKE_TOOL && !own && flagged.add("foreign:$id")) log("FIND", "$SPIKE_TOOL was called but not as a call for this client's tool (contributor ${contributor ?: "none"})")
            when {
                own && status == "pending-confirmation" && !confirmedOwn -> {
                    confirmedOwn = true
                    log("FIND", "the host asks for confirmation before a client tool runs; approving this spike's own tool call only")
                    dispatch(chatUri!!, ChatActions.approveTool(tid, id))
                }
                own && status == "running" && variant == SpikeVariant.ECHO && !answered -> {
                    answered = true
                    dispatch(chatUri!!, toolCallCompleteAction(tid, id, "echo:$SPIKE_ECHO_TEXT"))
                    log("info", "answered ${id.takeLast(8)} with chat/toolCallComplete")
                }
                own && status == "running" && variant == SpikeVariant.HANG -> hung = true
                !own && status == "pending-confirmation" && flagged.add("other:$id") ->
                    log("FIND", "the agent asked to run another tool ($name); NOT approved. The turn will stall and be cancelled")
            }
        }
    }

    private fun lastMarkdown(): String? {
        val c = chat ?: return null
        var last: String? = null
        walkAll(Ahp.json.encodeToJsonElement(ChatState.serializer(), c)) { obj ->
            if (obj.str("kind") == "markdown") obj.str("content")?.let { last = it }
        }
        return last
    }

    private suspend fun cleanup() {
        val uri = sessionUri
        if (uri == null) {
            runCatching { ahp.close() }
            return
        }
        var removed = false
        val chatChannel = chatUri
        val tid = turnId
        if (tid != null && chatChannel != null && !turnEnded) step("cancel the turn") { dispatch(chatChannel, ChatActions.cancelTurn(tid)) }
        if (activeClientSent) step("remove the active client") { dispatch(uri, activeClientRemovedAction(ownClientId)) }
        step("dispose the session") {
            ahp.disposeSession(uri)
            removed = true
        }
        if (!removed) log("LEFT", "session $uri is still on the host; remove it from the host's session list")
        runCatching { ahp.close() }
        log("info", "methods that left the device: ${sentMethods()}")
    }

    private suspend fun step(what: String, block: suspend () -> Unit) {
        try {
            block()
            log("clean", "$what: done")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log("warn", "could not $what: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun describeClients(clients: List<SessionActiveClient>): String =
        if (clients.isEmpty()) "none" else clients.joinToString { "${it.displayName ?: "?"} (${it.clientId.take(8)}) tools=[${it.tools.joinToString { t -> t.name }}]" }

    companion object {
        /** True when [dir] or a parent holds a `.git` entry: the host then offers worktree isolation and makes a branch there. */
        fun insideGitRepository(dir: Path): Boolean = generateSequence(dir.toAbsolutePath().normalize()) { it.parent }.any { Files.exists(it.resolve(".git")) }
    }
}

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun walk(e: JsonElement, visit: (JsonObject) -> Unit) = walkAll(e) { if ("toolCallId" in it && "toolName" in it) visit(it) }

private fun walkAll(e: JsonElement, visit: (JsonObject) -> Unit) {
    when (e) {
        is JsonObject -> {
            visit(e)
            e.values.forEach { walkAll(it, visit) }
        }
        is JsonArray -> e.forEach { walkAll(it, visit) }
        else -> Unit
    }
}

private fun action(type: String, fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): StateAction {
    val decoded = Ahp.json.decodeFromJsonElement(StateAction.serializer(), buildJsonObject { put("type", type); fields() })
    check(decoded !is StateActionUnknown) { "$type decoded as an unknown action" }
    return decoded
}

private fun activeClientJson(clientId: String): JsonObject = buildJsonObject {
    put("clientId", clientId)
    put("displayName", "Hostline Phase 0 spike")
    put(
        "tools",
        buildJsonArray {
            add(
                buildJsonObject {
                    put("name", SPIKE_TOOL)
                    put("title", "Phone echo")
                    put("description", "Phase 0 spike. Returns the text it was given, prefixed with \"echo:\".")
                    put(
                        "inputSchema",
                        buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject { put("text", buildJsonObject { put("type", "string") }) })
                            put("required", buildJsonArray { add(JsonPrimitive("text")) })
                        },
                    )
                },
            )
        },
    )
}

internal fun activeClientOf(clientId: String): SessionActiveClient = Ahp.json.decodeFromJsonElement(SessionActiveClient.serializer(), activeClientJson(clientId))

internal fun activeClientSetAction(clientId: String): StateAction = action("session/activeClientSet") { put("activeClient", activeClientJson(clientId)) }

internal fun activeClientRemovedAction(clientId: String): StateAction = action("session/activeClientRemoved") { put("clientId", clientId) }

internal fun startTurnAction(turnId: String, text: String, startedAt: String, modelId: String? = null): StateAction = action("chat/turnStarted") {
    put("turnId", turnId)
    put("startedAt", startedAt)
    put(
        "message",
        buildJsonObject {
            put("text", text)
            put("origin", buildJsonObject { put("kind", "user") })
            if (modelId != null) put("model", buildJsonObject { put("id", modelId) })
        },
    )
}

internal fun toolCallCompleteAction(turnId: String, toolCallId: String, text: String): StateAction = action("chat/toolCallComplete") {
    put("turnId", turnId)
    put("toolCallId", toolCallId)
    put(
        "result",
        buildJsonObject {
            put("success", true)
            put("pastTenseMessage", "Echoed the text")
            put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", text) }) })
        },
    )
}

/** A folder as VS Code writes it in a session's working directory: `file:///c%3A/Users/me/x` on Windows, `file:///home/me/x` elsewhere. */
internal fun hostFileUri(path: Path): String {
    val text = path.toString().replace('\\', '/')
    val drive = Regex("^([A-Za-z]):(/.*)?$").matchEntire(text)
    val normalized = if (drive != null) "/${drive.groupValues[1].lowercase()}:${drive.groupValues[2]}" else text
    val encoded = StringBuilder()
    for (byte in normalized.toByteArray(StandardCharsets.UTF_8)) {
        val c = byte.toInt().toChar()
        if (c.isLetterOrDigit() && byte >= 0 || c in "-._~/") encoded.append(c) else encoded.append('%').append("%02X".format(byte.toInt() and 0xFF))
    }
    return "file://$encoded"
}
