package dev.ahpclient.state

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.Implementation
import com.microsoft.agenthostprotocol.generated.StateAction
import dev.ahpclient.ahp.AhpConnection
import dev.ahpclient.ahp.CapabilityDeniedException
import dev.ahpclient.ahp.CapabilityPolicy
import dev.ahpclient.ahp.ChatSubscription
import dev.ahpclient.ahp.FakeSocket
import dev.ahpclient.ahp.ProtocolVersionDeniedException
import dev.ahpclient.ahp.ProtocolVersions
import dev.ahpclient.ahp.result
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The 1.1.0 features this app sends are sent only on a connection that negotiated 1.1.0 (upstream versioning.md: both peers MUST use the
 * selected version for the rest of the connection): `chat/configChanged`, and windowed delivery (`flowControl` on `subscribe`, then
 * `channel/credit`). `root/configChanged` is 0.1.0 in the registry and is not gated. What a lenient host sends is still read.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProtocolVersionGateTest {
    private val info = Implementation(name = "ahp-android-client-test", version = "0.0.1")
    private val chat = "ahp-chat:/00000000-0000-4000-8000-0000000000g1"

    private fun action(json: String): StateAction = Ahp.json.decodeFromString(StateAction.serializer(), json)
    private val setMode get() = action("""{"type":"chat/configChanged","config":{"mode":"plan"}}""")
    private val masterSwitch get() = action("""{"type":"root/configChanged","config":{"automationsEnabled":false}}""")

    /** A connection whose host chooses [chosen] in `initialize`, and answers a chat `subscribe` with a snapshot (declining any window). */
    private suspend fun TestScope.negotiated(chosen: String, policy: CapabilityPolicy = CapabilityPolicy.INTERACT): Pair<AhpConnection, FakeSocket> {
        val socket = FakeSocket { method, id, _ ->
            when (method) {
                "initialize" -> result(id, """{"protocolVersion":"$chosen","serverSeq":1,"snapshots":[]}""")
                "subscribe" -> result(id, """{"snapshot":${chatSnapshotJson(chat, 3)}}""")
                else -> null
            }
        }
        val connection = AhpConnection(socket, backgroundScope, policy, clientId = "client-1")
        connection.initialize(info)
        return connection to socket
    }

    private fun FakeSocket.dispatched(): List<JsonObject> = sent.filter { it["method"]?.jsonPrimitive?.content == "dispatchAction" }

    // ---- the offer ----------------------------------------------------------------------------------------------------

    @Test
    fun `initialize offers 1_1_0 first, then the vendored library's own list`() = runTest {
        val (_, socket) = negotiated("1.1.0")
        val offered = socket.sent.first()["params"]!!.jsonObject["protocolVersions"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("1.1.0", "1.0.0", "0.9.0"), offered)
        assertEquals(offered, ProtocolVersions.OFFERED)
    }

    // ---- chat/configChanged -------------------------------------------------------------------------------------------

    @Test
    fun `at 1_0_0 chat configChanged is refused before anything is sent`() = runTest {
        val (connection, socket) = negotiated("1.0.0")

        val refused = assertFailsWith<ProtocolVersionDeniedException> { connection.dispatchAction(chat, setMode, clientSeq = 1) }

        assertIs<CapabilityDeniedException>(refused, "a version refusal is a refusal like any other to the callers")
        assertEquals("chat/configChanged", refused.actionType)
        assertEquals("1.0.0", refused.negotiated)
        assertTrue(socket.dispatched().isEmpty(), "nothing left the device")
        assertFalse(connection.canWriteChatConfig)
    }

    @Test
    fun `at 1_1_0 chat configChanged is sent`() = runTest {
        val (connection, socket) = negotiated("1.1.0")

        connection.dispatchAction(chat, setMode, clientSeq = 1)

        assertEquals("chat/configChanged", socket.dispatched().single()["params"]!!.jsonObject["action"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertTrue(connection.canWriteChatConfig)
    }

    @Test
    fun `before any negotiation chat configChanged is refused, failing closed`() = runTest {
        val socket = FakeSocket()
        val connection = AhpConnection(socket, backgroundScope, CapabilityPolicy.INTERACT, clientId = "client-1")

        assertFailsWith<ProtocolVersionDeniedException> { connection.dispatchAction(chat, setMode, clientSeq = 1) }
        assertTrue(socket.sent.isEmpty())
    }

    @Test
    fun `root configChanged is 0_1_0 in the registry and is not gated at 1_0_0`() = runTest {
        val (connection, socket) = negotiated("1.0.0", policy = CapabilityPolicy.MANAGE)

        connection.dispatchAction("ahp-root://", masterSwitch, clientSeq = 1)

        assertEquals("root/configChanged", socket.dispatched().single()["params"]!!.jsonObject["action"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `other chat actions are not gated at 1_0_0`() = runTest {
        val (connection, socket) = negotiated("1.0.0")

        connection.dispatchAction(chat, action("""{"type":"chat/turnCancelled","turnId":"turn-1","duration":5}"""), clientSeq = 1)

        assertEquals(1, socket.dispatched().size)
    }

    // ---- windowed delivery --------------------------------------------------------------------------------------------

    @Test
    fun `at 1_0_0 a chat subscribe offers no window`() = runTest {
        val (connection, socket) = negotiated("1.0.0")

        val subscription = assertIs<ChatSubscription.Ordinary>(connection.subscribeChat(chat))

        assertEquals(chat, subscription.snapshot!!.resource)
        val subscribe = socket.sent.last { it["method"]?.jsonPrimitive?.content == "subscribe" }
        assertFalse(subscribe["params"]!!.jsonObject.containsKey("flowControl"), "sent: $subscribe")
        assertFalse(connection.isWindowed(chat))
    }

    @Test
    fun `at 1_1_0 a chat subscribe offers the window`() = runTest {
        val (connection, socket) = negotiated("1.1.0")

        connection.subscribeChat(chat)

        val subscribe = socket.sent.last { it["method"]?.jsonPrimitive?.content == "subscribe" }
        assertTrue(subscribe["params"]!!.jsonObject.containsKey("flowControl"))
    }

    // ---- through a whole session: the UI's flag, and a reconnect keeping the version ----------------------------------

    private val sessionConfig = """{"schema":{"type":"object","properties":{${properties("autoApprove" to AUTO_APPROVE_PROPERTY, "mode" to MODE_PROPERTY)}}},
        "values":{"autoApprove":"default","mode":"interactive"}}"""
    private val chats = """[{"resource":"$CHAT_A","title":"Main","status":1,"modifiedAt":"2026-10-22T10:00:00.000Z"}]"""

    private fun script(version: String?) =
        HostScript(sessionChats = chats, sessionConfig = sessionConfig, chatConfig = """{"values":{"mode":"plan"}}""", onDispatch = { echoOf(it, SNAPSHOT_SEQ + 1) }, protocolVersion = version)

    private suspend fun TestScope.online(vararg scripts: HostScript): Pair<ScriptedConnector, HostSession> {
        val connector = ScriptedConnector(*scripts, policy = CapabilityPolicy.INTERACT)
        val host = HostSession(connector, backgroundScope, info, Backoff(), "client-1")
        host.start()
        withTimeout(300_000) { host.connection.first { it == ConnState.Online } }
        return connector to host
    }

    private fun TestScope.settle() {
        advanceTimeBy(100)
        runCurrent()
    }

    @Test
    fun `a session at 1_0_0 shows the chat's settings read-only, offers no window and sends no config change`() = runTest {
        val (connector, host) = online(script(null)) // the live fixture's 1.0.0
        val session = host.openSession(SESSION_C)
        val store = host.openChat(CHAT_A)
        runCurrent()
        settle()

        assertFalse(host.canWriteChatConfig.value)
        val view = ChatConfig.view(session.state.value, CHAT_A, session.chatMutableKeys.value, store.ownConfig.value, host.canWriteChatConfig.value)
        assertEquals("plan", view.mode!!.current, "the chat's own value is still shown")
        assertFalse(view.mode!!.writable || view.approvals!!.writable, "but nothing is offered for change")
        assertFailsWith<ProtocolVersionDeniedException> { host.dispatch(CHAT_A, ChatConfigActions.set("mode", "autopilot")) }
        val socket = connector.sockets.last()
        assertTrue(socket.sent.none { it["method"]?.jsonPrimitive?.content == "dispatchAction" })
        val subscribe = socket.sent.last { it["method"]?.jsonPrimitive?.content == "subscribe" && it["params"]!!.jsonObject["channel"]!!.jsonPrimitive.content == CHAT_A }
        assertFalse(subscribe["params"]!!.jsonObject.containsKey("flowControl"))
    }

    @Test
    fun `a session at 1_1_0 offers the settings for change and sends the change`() = runTest {
        val (connector, host) = online(script("1.1.0"))
        val session = host.openSession(SESSION_C)
        val store = host.openChat(CHAT_A)
        runCurrent()
        settle()

        assertTrue(host.canWriteChatConfig.value)
        val view = ChatConfig.view(session.state.value, CHAT_A, session.chatMutableKeys.value, store.ownConfig.value, host.canWriteChatConfig.value)
        assertTrue(view.mode!!.writable && view.approvals!!.writable)
        assertEquals(DispatchOutcome.Accepted, host.dispatch(CHAT_A, ChatConfigActions.set("mode", "autopilot")))
        val subscribe = connector.sockets.last().sent.last { it["method"]?.jsonPrimitive?.content == "subscribe" && it["params"]!!.jsonObject["channel"]!!.jsonPrimitive.content == CHAT_A }
        assertTrue(subscribe["params"]!!.jsonObject.containsKey("flowControl"))
    }

    @Test
    fun `a reconnect resumes at the version initialize negotiated`() = runTest {
        // The reconnect reply names no version; the second connection must not fall back to "unknown" (gated off) nor lose the gate.
        for ((version, writable) in listOf("1.1.0" to true, null to false)) {
            val (connector, host) = online(script(version), script(version))
            host.openChat(CHAT_A)
            runCurrent()
            settle()

            connector.sockets.last().serverCloses(1011)
            runCurrent()
            advanceTimeBy(60_000)
            runCurrent()

            assertEquals(2, connector.sockets.size)
            assertTrue(connector.sockets.last().sentMethods.contains("reconnect"), "resumed, not initialized: ${connector.sockets.last().sentMethods}")
            assertEquals(writable, host.canWriteChatConfig.value, "after reconnect at ${version ?: "1.0.0"}")
            host.stop()
        }
    }

    // ---- the comparison itself ----------------------------------------------------------------------------------------

    @Test
    fun `versions compare numerically and anything unreadable fails closed`() {
        assertTrue(ProtocolVersions.atLeast("1.1.0", "1.1.0"))
        assertTrue(ProtocolVersions.atLeast("1.2.0", "1.1.0"))
        assertTrue(ProtocolVersions.atLeast("1.10.0", "1.9.0"))
        assertTrue(ProtocolVersions.atLeast("2.0.0", "1.1.0"))
        assertFalse(ProtocolVersions.atLeast("1.0.9", "1.1.0"))
        assertFalse(ProtocolVersions.atLeast("0.9.0", "1.1.0"))
        listOf(null, "", "1.1", "1.1.0.0", "v1.1.0", "1.1.x", "1.-1.0", " 1.1.0").forEach {
            assertFalse(ProtocolVersions.atLeast(it, "1.1.0"), "'$it'")
        }
        assertTrue(ProtocolVersions.allowsAction("1.0.0", "chat/turnStarted"))
        assertTrue(ProtocolVersions.allowsAction(null, "root/configChanged"))
        assertFalse(ProtocolVersions.allowsAction("1.0.0", "chat/configChanged"))
    }
}
