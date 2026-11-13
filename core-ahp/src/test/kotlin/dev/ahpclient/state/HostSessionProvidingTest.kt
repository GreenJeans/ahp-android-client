package dev.ahpclient.state

import com.microsoft.agenthostprotocol.generated.AhpErrorCodes
import com.microsoft.agenthostprotocol.generated.Implementation
import dev.ahpclient.ahp.CapabilityDeniedException
import dev.ahpclient.ahp.CapabilityPolicy
import dev.ahpclient.ahp.FakeSocket
import dev.ahpclient.clienttools.ClientTool
import dev.ahpclient.clienttools.ClientToolResult
import dev.ahpclient.clienttools.MobileContextPlugin
import dev.ahpclient.clienttools.ProvidedTools
import dev.ahpclient.clienttools.ProvidingSessions
import dev.ahpclient.clienttools.VirtualPlugin
import dev.ahpclient.clienttools.stringArguments
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
 * The phone's tools offered to a session through a real [HostSession] (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 5.2 and
 * AC2): a scripted host echoes what is dispatched, and the connection's policy is the channel-aware one the app builds, so what the policy would
 * refuse is refused here too.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HostSessionProvidingTest {
    private val info = Implementation(name = "ahp-android-client-test", version = "0.0.1")
    private val me = "client-1"

    private class Rig(val connector: ScriptedConnector, val host: HostSession, val providing: ProvidingSessions, val ran: MutableList<JsonObject>) {
        val socket get() = connector.sockets.last()

        /** Every action sent on any connection, as the channel and the action's type. */
        fun dispatched(): List<Pair<String, String>> = connector.sockets.flatMap { it.sent }
            .filter { it["method"]?.jsonPrimitive?.content == "dispatchAction" }
            .map { frame ->
                val params = frame["params"]!!.jsonObject
                params["channel"]!!.jsonPrimitive.content to params["action"]!!.jsonObject["type"]!!.jsonPrimitive.content
            }

        fun subscribed(): List<String> = connector.sockets.flatMap { it.sent }
            .filter { it["method"]?.jsonPrimitive?.content == "subscribe" }
            .map { it["params"]!!.jsonObject["channel"]!!.jsonPrimitive.content }
    }

    private fun echoTool(ran: MutableList<JsonObject>) =
        ClientTool("phone_echo", "Phone echo", "Returns the text.", stringArguments("text"), confirmsItself = true) { input ->
            ran += input
            ClientToolResult.Success("echo:" + input["text"]!!.jsonPrimitive.content)
        }

    private fun TestScope.rig(
        vararg scripts: HostScript,
        withProvidePolicy: Boolean = true,
        toolSets: MutableList<String> = mutableListOf(),
        plugins: List<VirtualPlugin> = emptyList(),
    ): Rig {
        val providing = ProvidingSessions()
        val ran = mutableListOf<JsonObject>()
        val policy = if (withProvidePolicy) CapabilityPolicy.INTERACT.withProviding(providing::channels) else CapabilityPolicy.INTERACT
        val connector = ScriptedConnector(*scripts, policy = policy)
        val provided = ProvidedTools(providing, "Hostline", plugins = plugins) { session ->
            toolSets += session
            listOf(echoTool(ran))
        }
        val host = HostSession(connector, backgroundScope, info, Backoff(jitter = 0.0), me, provided = provided)
        return Rig(connector, host, providing, ran)
    }

    private var echoSeq = SNAPSHOT_SEQ + 1

    private fun script(activeTurn: String? = null, sessionChats: String = "[${chatSummaryJson(CHAT_A)}]") =
        HostScript(sessionChats = sessionChats, chatActiveTurn = activeTurn, onDispatch = { echoOf(it, echoSeq++, clientId = me) })

    private suspend fun HostSession.awaitState(match: (ConnState) -> Boolean) = withTimeout(300_000) { connection.first(match) }

    private suspend fun Rig.start(): Rig = also {
        host.start()
        host.awaitState { it == ConnState.Online }
    }

    private fun TestScope.settle() = repeat(4) {
        advanceTimeBy(250)
        runCurrent()
    }

    private fun contributor(client: String) = """"contributor":{"kind":"client","clientId":"$client"}"""

    private fun turnWith(call: String) =
        """{"id":"turn-1","startedAt":"2026-11-08T17:00:00.000Z","message":{"text":"hi","origin":{"kind":"user"}},"responseParts":[{"kind":"toolCall","toolCall":$call}]}"""

    private fun pending(id: String, client: String = me, text: String = "ping") =
        """{"status":"pending-confirmation","toolCallId":"$id","toolName":"phone_echo","displayName":"x","invocationMessage":"x",${contributor(client)},"toolInput":${kotlinx.serialization.json.JsonPrimitive("""{"text":"$text"}""")}}"""

    private fun running(id: String, client: String = me, text: String = "ping") =
        """{"status":"running","toolCallId":"$id","toolName":"phone_echo","displayName":"x","invocationMessage":"x","confirmed":"user-action",${contributor(client)},"toolInput":${kotlinx.serialization.json.JsonPrimitive("""{"text":"$text"}""")}}"""

    // --- offering ----------------------------------------------------------------------------------------------

    @Test
    fun `turning a session on offers the tools on that session, under this client's id, once its snapshot is current`() = runTest {
        val rig = rig(script()).start()

        rig.providing.want(SESSION_A)
        settle()

        assertEquals(listOf(SESSION_A to "session/activeClientSet"), rig.dispatched())
        val frame = rig.socket.sent.single { it["method"]?.jsonPrimitive?.content == "dispatchAction" }
        val client = frame["params"]!!.jsonObject["action"]!!.jsonObject["activeClient"]!!.jsonObject
        assertEquals(me, client["clientId"]!!.jsonPrimitive.content)
        assertEquals("Hostline", client["displayName"]!!.jsonPrimitive.content)
        assertTrue(SESSION_A in rig.providing.channels() && CHAT_A in rig.providing.channels(), "the policy allows the session and its chat, and nothing else")
        assertEquals(setOf(SESSION_A, CHAT_A), rig.providing.channels())
    }

    @Test
    fun `nothing is sent for a session nobody turned on`() = runTest {
        val rig = rig(script()).start()
        rig.host.openSession(SESSION_A)
        settle()

        assertEquals(emptyList(), rig.dispatched())
        assertEquals(emptySet(), rig.providing.channels())
    }

    @Test
    fun `a session this host does not list is not subscribed to or offered anything`() = runTest {
        val rig = rig(script()).start()

        rig.providing.want("ahp-session:/00000000-0000-4000-8000-0000000000ff")
        settle()

        assertEquals(emptyList(), rig.dispatched())
        assertTrue(rig.subscribed().none { it.endsWith("ff") })
        assertEquals(emptySet(), rig.providing.channels())
    }

    @Test
    fun `each session gets a tool set of its own`() = runTest {
        val sets = mutableListOf<String>()
        val rig = rig(script(), toolSets = sets).start()

        rig.providing.want(SESSION_A)
        rig.providing.want(SESSION_B)
        settle()

        assertEquals(setOf(SESSION_A, SESSION_B), sets.toSet())
        assertEquals(2, sets.size)
        assertEquals(setOf(SESSION_A to "session/activeClientSet", SESSION_B to "session/activeClientSet"), rig.dispatched().toSet())
    }

    // --- answering ---------------------------------------------------------------------------------------------

    @Test
    fun `a running call to the phone's tool is run and answered on its chat, once`() = runTest {
        val rig = rig(script(activeTurn = turnWith(running("c1")))).start()

        rig.providing.want(SESSION_A)
        settle()

        assertEquals(setOf(SESSION_A to "session/activeClientSet", CHAT_A to "chat/toolCallComplete"), rig.dispatched().toSet())
        assertEquals(1, rig.dispatched().count { it.second == "chat/toolCallComplete" })
        assertEquals(1, rig.ran.size)
        assertEquals("ping", rig.ran.single()["text"]!!.jsonPrimitive.content)
        val complete = rig.socket.sent.map { it["params"]?.jsonObject?.get("action")?.jsonObject }.single { it?.get("type")?.jsonPrimitive?.content == "chat/toolCallComplete" }!!
        assertEquals("c1", complete["toolCallId"]!!.jsonPrimitive.content)
        assertEquals("true", complete["result"]!!.jsonObject["success"]!!.jsonPrimitive.content)
    }

    @Test
    fun `its own call waiting for confirmation is confirmed, then run with the input the host holds and answered, in that order`() = runTest {
        val rig = rig(script(activeTurn = turnWith(pending("c1", text = "from-host")))).start()

        rig.providing.want(SESSION_A)
        settle()

        assertEquals(listOf("chat/toolCallConfirmed", "chat/toolCallComplete"), rig.dispatched().filter { it.first == CHAT_A }.map { it.second })
        assertEquals("from-host", rig.ran.single()["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a call waiting for confirmation that is another client's is not confirmed`() = runTest {
        val rig = rig(script(activeTurn = turnWith(pending("c1", client = "someone-else")))).start()

        rig.providing.want(SESSION_A)
        settle()

        assertEquals(listOf(SESSION_A to "session/activeClientSet"), rig.dispatched())
        assertEquals(emptyList(), rig.ran)
    }

    @Test
    fun `a call another client's tool of the same name is left alone`() = runTest {
        val rig = rig(script(activeTurn = turnWith(running("c1", client = "someone-else")))).start()

        rig.providing.want(SESSION_A)
        settle()

        assertEquals(listOf(SESSION_A to "session/activeClientSet"), rig.dispatched())
        assertEquals(emptyList(), rig.ran)
    }

    // --- turning off, and the policy ---------------------------------------------------------------------------

    @Test
    fun `turning a session off withdraws the tools, and only then do the channels stop being allowed`() = runTest {
        val rig = rig(script()).start()
        rig.providing.want(SESSION_A)
        settle()

        rig.providing.unwant(SESSION_A)
        settle()

        assertEquals(listOf(SESSION_A to "session/activeClientSet", SESSION_A to "session/activeClientRemoved"), rig.dispatched())
        withTimeout(1_000) { rig.providing.awaitIdle() }
        assertEquals(emptySet(), rig.providing.channels())
        // From here the connection's policy refuses a provide action on that session, whoever sends it.
        val again = dev.ahpclient.clienttools.ClientToolHost(me, "Hostline", emptyList()).publishAction()
        assertFailsWith<CapabilityDeniedException> { rig.host.dispatch(SESSION_A, again) }
    }

    @Test
    fun `a session turned off and on again withdraws first and publishes after, never the other way round`() = runTest {
        val rig = rig(script()).start()
        rig.providing.want(SESSION_A)
        settle()

        rig.providing.unwant(SESSION_A)
        runCurrent()
        rig.providing.want(SESSION_A)
        settle()

        assertEquals(
            listOf(SESSION_A to "session/activeClientSet", SESSION_A to "session/activeClientRemoved", SESSION_A to "session/activeClientSet"),
            rig.dispatched(),
        )
        assertEquals(setOf(SESSION_A, CHAT_A), rig.providing.channels(), "the old owner finishing did not take the new one's channels")
    }

    @Test
    fun `without the provide policy nothing leaves the phone, however long it tries`() = runTest {
        val rig = rig(script(activeTurn = turnWith(running("c1"))), withProvidePolicy = false).start()

        rig.providing.want(SESSION_A)
        settle()
        advanceTimeBy(30_000)
        runCurrent()

        assertEquals(emptyList(), rig.dispatched())
        assertEquals(1, rig.ran.size, "the tool ran once; its answer was refused by the policy, so it never left, and it is not run again")
        assertTrue(rig.socket.sent.none { it["method"]?.jsonPrimitive?.content == "dispatchAction" })
    }

    @Test
    fun `stopping the host ends the offers and gives the channels back`() = runTest {
        val rig = rig(script()).start()
        rig.providing.want(SESSION_A)
        settle()

        rig.host.stop()
        settle()

        withTimeout(5_000) { rig.providing.awaitIdle() }
        assertEquals(emptySet(), rig.providing.channels())
    }

    // --- reconnecting -------------------------------------------------------------------------------------------

    @Test
    fun `after a drop the tools are offered again on the new connection`() = runTest {
        val rig = rig(script(), script()).start()
        rig.providing.want(SESSION_A)
        settle()
        assertEquals(1, rig.dispatched().count { it.second == "session/activeClientSet" })

        rig.socket.serverCloses(1011)
        rig.host.awaitState { it is ConnState.Reconnecting }
        rig.host.awaitState { it == ConnState.Online }
        settle()

        assertEquals(2, rig.dispatched().count { it.second == "session/activeClientSet" })
        assertEquals(
            listOf(SESSION_A to "session/activeClientSet"),
            rig.connector.sockets.last().sent.filter { it["method"]?.jsonPrimitive?.content == "dispatchAction" }
                .map { it["params"]!!.jsonObject.let { p -> p["channel"]!!.jsonPrimitive.content to p["action"]!!.jsonObject["type"]!!.jsonPrimitive.content } },
        )
    }

    // --- the presence plugin (AC9) ---------------------------------------------------------------------------------

    private val plugin = MobileContextPlugin.plugin
    private val skillUri = "${MobileContextPlugin.URI}/skills/mobile-context/SKILL.md"

    /** The host asking the client to read [uri], and what the client answered, as the reply frame. */
    private fun TestScope.hostReads(rig: Rig, uri: String, id: Long = nextRequestId++, socket: FakeSocket = rig.socket): JsonObject {
        socket.serverSends("""{"jsonrpc":"2.0","id":$id,"method":"resourceRead","params":{"channel":"ahp-root:","uri":"$uri"}}""")
        runCurrent()
        return socket.sent.single { it["method"] == null && it["id"]?.jsonPrimitive?.content == id.toString() }
    }

    private var nextRequestId = 9_000L

    private fun JsonObject.code(): Long = getValue("error").jsonObject.getValue("code").jsonPrimitive.content.toLong()

    @Test
    fun `the plugin goes out with the tools, and the host can read it from the phone while it is offered`() = runTest {
        val rig = rig(script(), plugins = listOf(plugin)).start()

        rig.providing.want(SESSION_A)
        settle()

        val sent = rig.socket.sent.single { it["method"]?.jsonPrimitive?.content == "dispatchAction" }["params"]!!.jsonObject["action"]!!.jsonObject["activeClient"]!!.jsonObject
        val published = sent["customizations"]!!.jsonArray.single().jsonObject
        assertEquals(MobileContextPlugin.URI, published["uri"]!!.jsonPrimitive.content)
        assertEquals(plugin.nonce, published["nonce"]!!.jsonPrimitive.content)
        val reply = hostReads(rig, skillUri)
        assertEquals(plugin.files.getValue("skills/mobile-context/SKILL.md"), reply["result"]!!.jsonObject["data"]!!.jsonPrimitive.content)
    }

    @Test
    fun `before anything is offered, and for a session nobody turned on, the host's read is method not found`() = runTest {
        val rig = rig(script(), plugins = listOf(plugin)).start()

        assertEquals(-32601L, hostReads(rig, skillUri).code())

        rig.host.openSession(SESSION_A)
        settle()
        assertEquals(-32601L, hostReads(rig, skillUri).code())
    }

    @Test
    fun `when the offer is withdrawn the plugin is no longer served`() = runTest {
        val rig = rig(script(), plugins = listOf(plugin)).start()
        rig.providing.want(SESSION_A)
        settle()
        assertTrue("result" in hostReads(rig, skillUri))

        rig.providing.unwant(SESSION_A)
        settle()

        assertEquals(listOf(SESSION_A to "session/activeClientSet", SESSION_A to "session/activeClientRemoved"), rig.dispatched())
        assertEquals(-32601L, hostReads(rig, skillUri).code())
    }

    @Test
    fun `two sessions offer one plugin, and it is served until the last of them is withdrawn`() = runTest {
        val rig = rig(script(), plugins = listOf(plugin)).start()
        rig.providing.want(SESSION_A)
        rig.providing.want(SESSION_B)
        settle()

        rig.providing.unwant(SESSION_A)
        settle()
        assertTrue("result" in hostReads(rig, skillUri), "SESSION_B still offers it")

        rig.providing.unwant(SESSION_B)
        settle()
        assertEquals(-32601L, hostReads(rig, skillUri).code())
    }

    @Test
    fun `while it is offered only the plugin can be read, never a file of the phone`() = runTest {
        val rig = rig(script(), plugins = listOf(plugin)).start()
        rig.providing.want(SESSION_A)
        settle()

        for (uri in listOf("file:///data/data/com.greenjeans.ahpclient/shared_prefs/ahp.xml", "virtual://hostline/elsewhere", "${MobileContextPlugin.URI}/../x")) {
            assertEquals(AhpErrorCodes.NOT_FOUND.toLong(), hostReads(rig, uri).code(), uri)
        }
    }

    @Test
    fun `after a drop the plugin is served on the new connection, which is the one the host asks`() = runTest {
        val rig = rig(script(), script(), plugins = listOf(plugin)).start()
        rig.providing.want(SESSION_A)
        settle()

        rig.socket.serverCloses(1011)
        rig.host.awaitState { it is ConnState.Reconnecting }
        rig.host.awaitState { it == ConnState.Online }
        settle()

        val second = rig.connector.sockets.last()
        assertEquals(plugin.files.getValue("skills/mobile-context/SKILL.md"), hostReads(rig, skillUri, socket = second)["result"]!!.jsonObject["data"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a host with no plugins to offer answers every read as before`() = runTest {
        val rig = rig(script()).start()
        rig.providing.want(SESSION_A)
        settle()

        assertEquals(-32601L, hostReads(rig, skillUri).code())
    }
}
