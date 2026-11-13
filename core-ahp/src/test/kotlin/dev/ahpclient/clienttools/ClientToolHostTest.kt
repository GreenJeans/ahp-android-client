package dev.ahpclient.clienttools

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.ChatState
import com.microsoft.agenthostprotocol.generated.StateAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The phone as a tool provider (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, sections 2 and 5; Phase 0 evidence in docs/verification/active-client.md). */
class ClientToolHostTest {
    private val me = "11111111-1111-1111-1111-111111111111"
    private val other = "22222222-2222-2222-2222-222222222222"

    private fun wire(action: StateAction): JsonObject = Ahp.json.encodeToJsonElement(StateAction.serializer(), action).jsonObject

    private fun echoTool(confirmsItself: Boolean = true, seen: MutableList<JsonObject> = mutableListOf(), result: ClientToolResult = ClientToolResult.Success("echo:x")) =
        ClientTool("phone_echo", "Phone echo", "Returns the text.", stringArguments("text"), confirmsItself) { input ->
            seen += input
            result
        }

    private fun host(vararg tools: ClientTool) = ClientToolHost(me, "Hostline", tools.toList())

    /** A chat whose active turn holds the given tool-call states (JSON objects for a response part's `toolCall`). */
    private fun chat(vararg calls: String): ChatState = chatAt("ahp-chat:/c", *calls)

    private fun chatAt(resource: String, vararg calls: String): ChatState = Ahp.json.decodeFromString(
        ChatState.serializer(),
        """{"resource":"$resource","title":"","status":8,"modifiedAt":"2026-11-08T17:00:00.000Z","turns":[],
          "activeTurn":{"id":"turn-1","startedAt":"2026-11-08T17:00:00.000Z","message":{"text":"hi","origin":{"kind":"user"}},
          "responseParts":[${calls.joinToString(",") { """{"kind":"toolCall","toolCall":$it}""" }}]}}""",
    )

    private fun pending(id: String, name: String = "phone_echo", client: String? = me, kind: String = "client") =
        """{"status":"pending-confirmation","toolCallId":"$id","toolName":"$name","displayName":"x","invocationMessage":"x"${contributor(client, kind)}}"""

    private fun running(id: String, name: String = "phone_echo", client: String? = me, kind: String = "client", input: String? = """"{\"text\":\"phase0-ping\"}"""") =
        """{"status":"running","toolCallId":"$id","toolName":"$name","displayName":"x","invocationMessage":"x","confirmed":"user-action"${contributor(client, kind)}${input?.let { ""","toolInput":$it""" } ?: ""}}"""

    private fun contributor(client: String?, kind: String) =
        if (client == null) "" else if (kind == "client") ""","contributor":{"kind":"client","clientId":"$client"}""" else ""","contributor":{"kind":"mcp","customizationId":"$client"}"""

    // --- publishing ---------------------------------------------------------------------------------------------

    @Test
    fun `the active client offers the tools under this client's id, and withdrawing names it`() {
        val h = host(echoTool())
        val client = h.activeClient()
        assertEquals(me, client.clientId)
        assertEquals("Hostline", client.displayName)
        assertEquals(listOf("phone_echo"), client.tools.map { it.name })
        val set = wire(h.publishAction())
        assertEquals("session/activeClientSet", set.getValue("type").jsonPrimitive.content)
        assertEquals(me, set.getValue("activeClient").jsonObject.getValue("clientId").jsonPrimitive.content)
        val schema = set.getValue("activeClient").jsonObject.getValue("tools").jsonArray.single().jsonObject.getValue("inputSchema").jsonObject
        assertEquals("object", schema.getValue("type").jsonPrimitive.content)
        assertEquals(JsonArray(listOf(JsonPrimitive("text"))), schema.getValue("required"))
        val removed = wire(h.withdrawAction())
        assertEquals("session/activeClientRemoved", removed.getValue("type").jsonPrimitive.content)
        assertEquals(me, removed.getValue("clientId").jsonPrimitive.content)
    }

    @Test
    fun `plugins are published with the tools, under their address and nonce, and a client with none publishes no customizations`() {
        val plain = ClientToolHost(me, "Hostline", listOf(echoTool()))
        assertNull(plain.activeClient().customizations)
        assertNull(wire(plain.publishAction()).getValue("activeClient").jsonObject["customizations"])

        val plugin = MobileContextPlugin.plugin
        val withPlugin = ClientToolHost(me, "Hostline", listOf(echoTool()), listOf(plugin))
        val entry = withPlugin.activeClient().customizations!!.single()
        assertEquals(plugin.uri, entry.uri)
        assertEquals(plugin.nonce, entry.nonce)
        val sent = wire(withPlugin.publishAction()).getValue("activeClient").jsonObject.getValue("customizations").jsonArray.single().jsonObject
        assertEquals(plugin.uri, sent.getValue("uri").jsonPrimitive.content)
        assertEquals(plugin.nonce, sent.getValue("nonce").jsonPrimitive.content)
        assertNull(wire(withPlugin.withdrawAction())["customizations"], "withdrawing names the client, which takes its plugins with it")
    }

    @Test
    fun `tool names must be unique and well formed`() {
        assertFailsWith<IllegalArgumentException> { host(echoTool(), echoTool()) }
        for (bad in listOf("", "has space", "a".repeat(65), "dot.name")) {
            assertFailsWith<IllegalArgumentException>(bad) { host(ClientTool(bad, "t", "d", stringArguments("a"), true) { ClientToolResult.Success("") }) }
        }
    }

    // --- whose call it is ---------------------------------------------------------------------------------------

    @Test
    fun `a call tagged to this client and named like one of its tools is its own, in either phase`() {
        val calls = host(echoTool()).callsNeedingMe(chat(pending("a"), running("b")))
        assertEquals(listOf("a" to OwnCall.Phase.CONFIRMATION, "b" to OwnCall.Phase.RUNNING), calls.map { it.toolCallId to it.phase })
        assertTrue(calls.all { it.turnId == "turn-1" && it.toolName == "phone_echo" })
    }

    @Test
    fun `calls that are not this client's are never answered or confirmed`() = runTest {
        val sent = mutableListOf<StateAction>()
        val h = host(echoTool())
        val notMine = chat(
            pending("a", client = other),
            running("b", client = other),
            pending("c", client = other, kind = "mcp"),
            pending("d", client = null),
            pending("e", name = "phone_unknown"),
            running("f", name = "run_in_terminal"),
        )
        assertEquals(emptyList(), h.callsNeedingMe(notMine))
        h.react(notMine) { sent += it }
        assertEquals(emptyList(), sent, "not even a confirmation for a tool of the same name from another client, or for this client's id on a tool it does not publish")
    }

    @Test
    fun `a finished or idle chat has nothing waiting`() = runTest {
        val idle = Ahp.json.decodeFromString(ChatState.serializer(), """{"resource":"ahp-chat:/c","title":"","status":1,"modifiedAt":"2026-11-08T17:00:00.000Z","turns":[]}""")
        assertEquals(emptyList(), host(echoTool()).callsNeedingMe(idle))
    }

    // --- confirming ---------------------------------------------------------------------------------------------

    @Test
    fun `its own confirmation is answered once, and only for a tool that confirms itself`() = runTest {
        val sent = mutableListOf<StateAction>()
        val h = host(echoTool(confirmsItself = true))
        val state = chat(pending("a"))
        h.react(state) { sent += it }
        h.react(state) { sent += it }
        assertEquals(1, sent.size, "the same state arriving twice sends one confirmation")
        val a = wire(sent.single())
        assertEquals("chat/toolCallConfirmed", a.getValue("type").jsonPrimitive.content)
        assertEquals("turn-1", a.getValue("turnId").jsonPrimitive.content)
        assertEquals("a", a.getValue("toolCallId").jsonPrimitive.content)
        assertEquals("true", a.getValue("approved").jsonPrimitive.content)

        val quiet = mutableListOf<StateAction>()
        host(echoTool(confirmsItself = false)).react(state) { quiet += it }
        assertEquals(emptyList(), quiet, "a tool that asks for itself is left for the person")
    }

    // --- running ------------------------------------------------------------------------------------------------

    @Test
    fun `a running call is run with its arguments and answered once with the result`() = runTest {
        val sent = mutableListOf<StateAction>()
        val seen = mutableListOf<JsonObject>()
        val h = host(echoTool(seen = seen, result = ClientToolResult.Success("echo:phase0-ping", pastTense = "Echoed the text")))
        val state = chat(running("b"))
        h.react(state) { sent += it }
        h.react(state) { sent += it }
        assertEquals(1, sent.size)
        assertEquals("phase0-ping", seen.single().getValue("text").jsonPrimitive.content)
        val a = wire(sent.single())
        assertEquals("chat/toolCallComplete", a.getValue("type").jsonPrimitive.content)
        assertEquals("turn-1", a.getValue("turnId").jsonPrimitive.content)
        assertEquals("b", a.getValue("toolCallId").jsonPrimitive.content)
        val result = a.getValue("result").jsonObject
        assertEquals("true", result.getValue("success").jsonPrimitive.content)
        assertEquals("Echoed the text", result.getValue("pastTenseMessage").jsonPrimitive.content)
        assertEquals("echo:phase0-ping", result.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content)
        assertNull(result["error"])
    }

    private suspend fun completionOf(tool: ClientTool, state: ChatState): JsonObject {
        val sent = mutableListOf<StateAction>()
        host(tool).react(state) { sent += it }
        return wire(sent.single()).getValue("result").jsonObject
    }

    @Test
    fun `a failure, a throw, bad arguments and a referenced input all answer the call as failed`() = runTest {
        val failed = completionOf(echoTool(result = ClientToolResult.Failure("no camera")), chat(running("b")))
        assertEquals("false", failed.getValue("success").jsonPrimitive.content)
        assertEquals("no camera", failed.getValue("error").jsonObject.getValue("message").jsonPrimitive.content)
        assertEquals("phone_echo failed", failed.getValue("pastTenseMessage").jsonPrimitive.content)

        val threw = completionOf(ClientTool("phone_echo", "t", "d", stringArguments("text"), true) { error("boom") }, chat(running("b")))
        assertEquals("false", threw.getValue("success").jsonPrimitive.content)
        assertTrue(threw.getValue("error").jsonObject.getValue("message").jsonPrimitive.content.contains("boom"))

        for (input in listOf(""""not json"""", """"[1,2]"""", """"{"""")) {
            val bad = completionOf(echoTool(), chat(running("b", input = input)))
            assertEquals("false", bad.getValue("success").jsonPrimitive.content, input)
        }
        val seen = mutableListOf<JsonObject>()
        val blank = completionOf(echoTool(seen = seen), chat(running("b", input = "\"\"")))
        assertEquals("true", blank.getValue("success").jsonPrimitive.content, "an empty input is no arguments")
        assertEquals(JsonObject(emptyMap()), seen.single())
        val noInput = completionOf(echoTool(seen = seen), chat(running("b", input = null)))
        assertEquals("true", noInput.getValue("success").jsonPrimitive.content)

        val referenced = completionOf(echoTool(), chat(running("b", input = """{"uri":"ahp-content:/x","size":10}""")))
        assertEquals("false", referenced.getValue("success").jsonPrimitive.content)
    }

    @Test
    fun `cancelling the coroutine is not turned into a failed result`() = runTest {
        val h = host(ClientTool("phone_echo", "t", "d", stringArguments("text"), true) { throw CancellationException("stop") })
        val sent = mutableListOf<StateAction>()
        assertFailsWith<CancellationException> { h.react(chat(running("b"))) { sent += it } }
        assertEquals(emptyList(), sent)
    }

    @Test
    fun `a call from a turn the client has not seen before is handled by its own id, so two chats never share state`() = runTest {
        val sent = mutableListOf<StateAction>()
        val h = host(echoTool())
        h.react(chat(pending("a"))) { sent += it }
        h.react(chat(pending("a"), pending("b"))) { sent += it }
        assertEquals(listOf("a", "b"), sent.map { wire(it).getValue("toolCallId").jsonPrimitive.content })
    }

    private fun idsOf(sent: List<StateAction>) = sent.map { wire(it).getValue("toolCallId").jsonPrimitive.content }

    @Test
    fun `the same call id in two chats is two calls`() = runTest {
        val sent = mutableListOf<StateAction>()
        val h = host(echoTool())
        h.react(chatAt("ahp-chat:/one", pending("a"))) { sent += it }
        h.react(chatAt("ahp-chat:/two", pending("a"))) { sent += it }
        h.react(chatAt("ahp-chat:/two", pending("a"))) { sent += it }
        assertEquals(2, sent.size)
    }

    @Test
    fun `a result whose send fails is sent again on the next state, and the tool does not run again`() = runTest {
        val seen = mutableListOf<JsonObject>()
        val h = host(echoTool(seen = seen))
        val state = chat(running("b"))
        var down = true
        val sent = mutableListOf<StateAction>()
        val send: suspend (StateAction) -> Unit = {
            if (down) throw IllegalStateException("connection lost")
            sent += it
        }
        h.react(state, send)
        assertEquals(emptyList(), sent)
        assertEquals(1, seen.size)
        down = false
        h.react(state, send)
        assertEquals(listOf("b"), idsOf(sent))
        assertEquals(1, seen.size, "the stored result went out; the tool did not run a second time")
        h.react(state, send)
        assertEquals(1, sent.size, "and once sent it is not sent again")
    }

    @Test
    fun `a confirmation whose send fails is sent again on the next state`() = runTest {
        val h = host(echoTool())
        val state = chat(pending("a"))
        var down = true
        val sent = mutableListOf<StateAction>()
        val send: suspend (StateAction) -> Unit = {
            if (down) throw IllegalStateException("connection lost")
            sent += it
        }
        h.react(state, send)
        down = false
        h.react(state, send)
        h.react(state, send)
        assertEquals(listOf("a"), idsOf(sent))
    }

    @Test
    fun `a tool cancelled part way has no result yet and runs again on the next state`() = runTest {
        var runs = 0
        val h = host(ClientTool("phone_echo", "t", "d", stringArguments("text"), true) { if (++runs == 1) throw CancellationException("stop") else ClientToolResult.Success("ok") })
        val state = chat(running("b"))
        val sent = mutableListOf<StateAction>()
        assertFailsWith<CancellationException> { h.react(state) { sent += it } }
        h.react(state) { sent += it }
        assertEquals(2, runs)
        assertEquals(listOf("b"), idsOf(sent))
    }

    @Test
    fun `a tool that waits for the person holds up its own chat and no other`() = runTest {
        val release = CompletableDeferred<Unit>()
        val slow = ClientTool("phone_slow", "t", "d", stringArguments("text"), true) {
            release.await()
            ClientToolResult.Success("decided")
        }
        val h = host(slow, echoTool())
        val sent = mutableListOf<Pair<String, String>>()
        launch { h.react(chatAt("ahp-chat:/a", running("s", name = "phone_slow"))) { sent += "a" to idsOf(listOf(it)).single() } }
        launch { h.react(chatAt("ahp-chat:/b", running("e"))) { sent += "b" to idsOf(listOf(it)).single() } }
        runCurrent()
        assertEquals(listOf("b" to "e"), sent, "the other chat was answered while the first waits")
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf("b" to "e", "a" to "s"), sent)
    }

    @Test
    fun `a call two collectors see at the same time runs once and is answered once`() = runTest {
        val release = CompletableDeferred<Unit>()
        var runs = 0
        val slow = ClientTool("phone_echo", "t", "d", stringArguments("text"), true) {
            runs++
            release.await()
            ClientToolResult.Success("x")
        }
        val h = host(slow)
        val state = chat(running("b"))
        val sent = mutableListOf<StateAction>()
        launch { h.react(state) { sent += it } }
        launch { h.react(state) { sent += it } }
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertEquals(1, runs)
        assertEquals(1, sent.size)
    }
}
