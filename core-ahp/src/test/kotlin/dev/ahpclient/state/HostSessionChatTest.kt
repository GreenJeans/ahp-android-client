package dev.ahpclient.state

import dev.ahpclient.ahp.result
import com.microsoft.agenthostprotocol.generated.Implementation
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** How many latest turns the app asks the host for when it subscribes to a chat. */
private const val CHAT_TURNS_ASKED = 10L

/** How many chats let go of keep their last state for the next visit. */
private const val CHATS_KEPT = 6

/** Chats through [HostSession]: opening, subscribing, routing, closing and surviving a reconnect, like sessions do. */
@OptIn(ExperimentalCoroutinesApi::class)
class HostSessionChatTest {
    private val info = Implementation(name = "ahp-android-client-test", version = "0.0.1")

    private class Rig(val connector: ScriptedConnector, val host: HostSession) {
        val socket get() = connector.sockets.last()

        /** The `view.turns` of the `subscribe` for [channel] on the latest connection; null when none was asked for. */
        fun askedTurns(channel: String): Long? = socket.sent
            .filter { it["method"]?.jsonPrimitive?.content == "subscribe" && it["params"]!!.jsonObject["channel"]?.jsonPrimitive?.content == channel }
            .map { it["params"]!!.jsonObject["view"]?.jsonObject?.get("turns")?.jsonPrimitive?.longOrNull }
            .lastOrNull()
    }

    private fun TestScope.rig(vararg scripts: HostScript): Rig {
        val connector = ScriptedConnector(*scripts)
        return Rig(connector, HostSession(connector, backgroundScope, info, Backoff(), "client-1"))
    }

    private suspend fun HostSession.awaitState(match: (ConnState) -> Boolean) = withTimeout(300_000) { connection.first(match) }

    private suspend fun Rig.start(): Rig = also {
        host.start()
        host.awaitState { it == ConnState.Online }
    }

    private fun TestScope.settle() {
        advanceTimeBy(100)
        runCurrent()
    }

    private suspend fun Rig.dropAndReconnect() {
        socket.serverCloses(1011)
        host.awaitState { it is ConnState.Reconnecting }
        host.awaitState { it == ConnState.Online }
    }

    @Test
    fun `an open chat is seeded from its snapshot and follows later actions`() = runTest {
        val rig = rig(HostScript()).start()

        val store = rig.host.openChat(CHAT_A)
        runCurrent()
        assertEquals("Chat", store.state.value!!.title)
        assertEquals(listOf("initialize", "listSessions", "subscribe"), rig.socket.sentMethods)

        rig.socket.serverSends(actionFrame(CHAT_A, TURN_STARTED, SNAPSHOT_SEQ + 1))
        rig.socket.serverSends(actionFrame(CHAT_A, MARKDOWN_PART, SNAPSHOT_SEQ + 2))
        rig.socket.serverSends(actionFrame(CHAT_A, deltaJson("hi"), SNAPSHOT_SEQ + 3))
        runCurrent()
        settle()
        assertEquals("hi", store.state.value!!.markdownText())

        rig.socket.serverSends(actionFrame(CHAT_A, deltaJson("stale"), SNAPSHOT_SEQ))
        runCurrent()
        settle()
        assertEquals("hi", store.state.value!!.markdownText(), "an action at or below the last applied sequence is a duplicate")
    }

    @Test
    fun `chat and session actions each reach only their own store`() = runTest {
        val rig = rig(HostScript()).start()
        val session = rig.host.openSession(SESSION_C)
        val chat = rig.host.openChat(CHAT_A)
        runCurrent()

        rig.socket.serverSends(actionFrame(SESSION_C, titleChanged("Renamed"), SNAPSHOT_SEQ + 1))
        rig.socket.serverSends(actionFrame(CHAT_A, TURN_STARTED, SNAPSHOT_SEQ + 2))
        runCurrent()
        settle()

        assertEquals("Renamed", session.state.value!!.title)
        assertEquals("Chat", chat.state.value!!.title)
        assertEquals("t1", chat.state.value!!.activeTurn!!.id)
    }

    @Test
    fun `a chat opened before connecting is not named in initialize, and is subscribed once online for its latest turns only`() = runTest {
        val rig = rig(HostScript())
        val store = rig.host.openChat(CHAT_A)

        rig.start()
        runCurrent()

        val initialize = rig.socket.sent.first { it["method"]?.jsonPrimitive?.content == "initialize" }
        assertEquals(listOf("ahp-root://"), initialize["params"]!!.jsonObject["initialSubscriptions"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("Chat", store.state.value!!.title)
        assertEquals(listOf("initialize", "listSessions", "subscribe"), rig.socket.sentMethods)
        assertEquals(CHAT_TURNS_ASKED, rig.askedTurns(CHAT_A))
    }

    @Test
    fun `an open chat is asked for only its latest turns, not its whole history`() = runTest {
        val rig = rig(HostScript()).start()

        rig.host.openChat(CHAT_A)
        runCurrent()

        assertEquals(CHAT_TURNS_ASKED, rig.askedTurns(CHAT_A))
    }

    // ---- the chat cache (U1) ------------------------------------------------------------------------------------

    /** A host whose chat subscribes go unanswered while [Silence.on], as a slow host's would. */
    private class Silence {
        var on = false
        lateinit var script: HostScript

        /** The chat subscribes left unanswered, to answer late with [answer]. */
        val held = mutableListOf<Pair<Long?, String>>()

        fun answer(): List<String> = held.mapNotNull { (id, channel) -> script.subscribeReply(id, channel) }.also { held.clear() }
    }

    private fun silentWhen(silence: Silence, missing: Set<String> = emptySet()): HostScript =
        HostScript(missingSessions = missing, onChatSubscribe = { id, params ->
            val channel = params["channel"]!!.jsonPrimitive.content
            if (silence.on) null.also { silence.held += id to channel } else silence.script.subscribeReply(id, channel)
        }).also { silence.script = it }

    @Test
    fun `a chat opened again shows what it last showed, as a copy, until the host's snapshot replaces it`() = runTest {
        val silence = Silence()
        val rig = rig(silentWhen(silence)).start()
        val first = rig.host.openChat(CHAT_A)
        runCurrent()
        rig.socket.serverSends(actionFrame(CHAT_A, TURN_STARTED, SNAPSHOT_SEQ + 1))
        rig.socket.serverSends(actionFrame(CHAT_A, MARKDOWN_PART, SNAPSHOT_SEQ + 2))
        rig.socket.serverSends(actionFrame(CHAT_A, deltaJson("seen before"), SNAPSHOT_SEQ + 3))
        runCurrent()
        settle()
        assertFalse(first.cached.value)
        rig.host.closeChat(CHAT_A)

        silence.on = true
        val again = rig.host.openChat(CHAT_A)
        runCurrent()
        assertTrue(again.cached.value, "shown as a copy while the host has not answered")
        assertEquals("seen before", again.state.value!!.markdownText())

        // An action that arrives meanwhile is not folded into the copy; it waits for the snapshot like any early action.
        rig.socket.serverSends(actionFrame(CHAT_A, deltaJson(" and more"), SNAPSHOT_SEQ + 4))
        runCurrent()
        settle()
        assertEquals("seen before", again.state.value!!.markdownText())

        // The slow host answers at last.
        silence.answer().forEach(rig.socket::serverSends)
        runCurrent()
        settle()
        assertFalse(again.cached.value, "the snapshot replaced the copy")
        assertNull(again.state.value!!.activeTurn, "what is shown is the host's snapshot, not the copy")
    }

    @Test
    fun `a chat opened again comes back with the place it was left scrolled to, and one left at the newest row has none`() = runTest {
        val silence = Silence()
        val rig = rig(silentWhen(silence)).start()
        val first = rig.host.openChat(CHAT_A)
        val second = rig.host.openChat(CHAT_B)
        runCurrent()
        first.place = ChatPlace("turn-1/part-2", 140)
        second.place = null
        rig.host.closeChat(CHAT_A)
        rig.host.closeChat(CHAT_B)

        silence.on = true
        val againA = rig.host.openChat(CHAT_A)
        val againB = rig.host.openChat(CHAT_B)
        runCurrent()
        assertTrue(againA.cached.value)
        assertEquals(ChatPlace("turn-1/part-2", 140), againA.place)
        assertNull(againB.place, "left at the newest row, it opens there again")
    }

    @Test
    fun `only the latest chats are kept, and the oldest is dropped`() = runTest {
        val silence = Silence()
        val rig = rig(silentWhen(silence)).start()
        val uris = (0..CHATS_KEPT).map { "ahp-chat:/00000000-0000-4000-8000-0000000000${10 + it}" }
        uris.forEach { uri ->
            rig.host.openChat(uri)
            runCurrent()
            rig.host.closeChat(uri)
        }

        silence.on = true
        val oldest = rig.host.openChat(uris.first())
        val newest = rig.host.openChat(uris.last())
        runCurrent()

        assertNull(oldest.state.value, "the oldest of ${uris.size} chats was not kept")
        assertFalse(oldest.cached.value)
        assertTrue(newest.cached.value)
    }

    @Test
    fun `nothing is kept once the session stops, nor for a chat the host says is gone`() = runTest {
        val silence = Silence()
        val rig = rig(silentWhen(silence, missing = setOf(CHAT_B))).start()
        rig.host.openChat(CHAT_A)
        rig.host.openChat(CHAT_B)
        runCurrent()
        assertIs<ChatGoneException>(rig.host.openChat(CHAT_B).error.value)
        rig.host.closeChat(CHAT_B)
        rig.host.closeChat(CHAT_B)
        rig.host.closeChat(CHAT_A)

        silence.on = true
        val gone = rig.host.openChat(CHAT_B)
        runCurrent()
        assertFalse(gone.cached.value, "a chat the host removed is not shown from the cache")
        rig.host.closeChat(CHAT_B)

        rig.host.stop()
        val afterStop = rig.host.openChat(CHAT_A)
        assertNull(afterStop.state.value)
        assertFalse(afterStop.cached.value)
    }

    @Test
    fun `a chat the host does not know is marked gone`() = runTest {
        val rig = rig(HostScript(missingSessions = setOf(CHAT_A))).start()

        val store = rig.host.openChat(CHAT_A)
        runCurrent()

        assertEquals(CHAT_A, assertIs<ChatGoneException>(store.error.value).uri)
        assertNull(store.state.value)
    }

    @Test
    fun `closing a chat drops the subscription only when the last opener leaves`() = runTest {
        val rig = rig(HostScript()).start()
        val first = rig.host.openChat(CHAT_A)
        assertSame(first, rig.host.openChat(CHAT_A))
        runCurrent()

        rig.host.closeChat(CHAT_A)
        runCurrent()
        assertFalse("unsubscribe" in rig.socket.sentMethods)

        rig.host.closeChat(CHAT_A)
        runCurrent()
        val unsubscribe = rig.socket.sent.first { it["method"]?.jsonPrimitive?.content == "unsubscribe" }
        assertEquals(CHAT_A, unsubscribe["params"]!!.jsonObject["channel"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a reconnect does not name the chat, which is subscribed afresh for its latest turns`() = runTest {
        val rig = rig(HostScript(chatTurns = listOf(turnJson("old"))), HostScript(chatTurns = listOf(turnJson("fresh")))).start()
        val store = rig.host.openChat(CHAT_A)
        runCurrent()
        assertEquals(listOf("old"), store.state.value!!.turns.map { it.id })

        rig.dropAndReconnect()
        runCurrent()

        val params = rig.socket.sent.first()["params"]!!.jsonObject
        assertEquals(listOf("ahp-root://"), params["subscriptions"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("fresh"), store.state.value!!.turns.map { it.id })
        assertEquals(listOf("reconnect", "listSessions", "subscribe"), rig.socket.sentMethods)
        assertEquals(CHAT_TURNS_ASKED, rig.askedTurns(CHAT_A))
    }

    @Test
    fun `what a chat showed stays on screen while its new snapshot is on its way, and the connection is online meanwhile`() = runTest {
        val rig = rig(HostScript(chatTurns = listOf(turnJson("old"))), HostScript(onChatSubscribe = { _, _ -> null })).start()
        val store = rig.host.openChat(CHAT_A)
        runCurrent()

        rig.dropAndReconnect()
        runCurrent()

        assertEquals(ConnState.Online, rig.host.connection.value, "a chat that is slow to arrive does not keep the connection from being online")
        assertEquals(listOf("old"), store.state.value!!.turns.map { it.id })
        assertNull(store.error.value)
    }

    @Test
    fun `a chat the host no longer has after a reconnect is marked gone`() = runTest {
        val rig = rig(HostScript(), HostScript(missingSessions = setOf(CHAT_A))).start()
        val store = rig.host.openChat(CHAT_A)
        runCurrent()

        rig.dropAndReconnect()
        runCurrent()

        assertIs<ChatGoneException>(store.error.value)
        assertEquals(listOf("reconnect", "listSessions", "subscribe"), rig.socket.sentMethods)
    }

    // ---- windowed delivery (P9) ---------------------------------------------------------------------------------

    // The windowed tests negotiate 1.1.0 deliberately: windowed delivery is offered only there (see ProtocolVersionGateTest).
    private val windowAccepted = """{"flowControl":{"clientReceive":{"windowBytes":4096,"maximumFrameBytes":1024},"hostReceive":{"windowBytes":1048576,"maximumFrameBytes":16777216}}}"""

    private fun channelFrame(uri: String, data: String, final: Boolean) = kotlinx.serialization.json.buildJsonObject {
        put("jsonrpc", kotlinx.serialization.json.JsonPrimitive("2.0"))
        put("method", kotlinx.serialization.json.JsonPrimitive("channel/frame"))
        put("params", kotlinx.serialization.json.buildJsonObject {
            put("channel", kotlinx.serialization.json.JsonPrimitive(uri))
            put("data", kotlinx.serialization.json.JsonPrimitive(data))
            if (final) put("final", kotlinx.serialization.json.JsonPrimitive(true))
        })
    }.toString()

    private fun channelSnapshot(uri: String, turns: List<String>) =
        """{"jsonrpc":"2.0","method":"channel/snapshot","params":{"channel":"$uri","snapshot":${chatSnapshotJson(uri, SNAPSHOT_SEQ, turns)}}}"""

    @Test
    fun `a chat whose host takes windowed delivery loads from its snapshot sent in pieces and follows later actions`() = runTest {
        val rig = rig(HostScript(onChatSubscribe = { id, _ -> result(id, windowAccepted) }, protocolVersion = "1.1.0")).start()
        val store = rig.host.openChat(CHAT_A)
        runCurrent()
        assertNull(store.state.value, "the reply holds no snapshot: it follows")
        assertEquals(ConnState.Online, rig.host.connection.value)

        val pieces = channelSnapshot(CHAT_A, (1..12).map { turnJson("t$it") }).chunked(400)
        pieces.forEachIndexed { i, piece -> rig.socket.serverSends(channelFrame(CHAT_A, piece, final = i == pieces.lastIndex)) }
        runCurrent()
        settle()
        assertEquals(12, store.state.value!!.turns.size)
        assertNull(store.error.value)
        assertTrue(rig.socket.sentMethods.contains("channel/credit"), "the host was told what was taken in")

        rig.socket.serverSends(actionFrame(CHAT_A, TURN_STARTED, SNAPSHOT_SEQ + 1))
        runCurrent()
        settle()
        assertEquals("t1", store.state.value!!.activeTurn?.id)
    }

    @Test
    fun `a windowed chat the host breaks the rules on shows as not loaded, and retry asks again`() = runTest {
        val rig = rig(HostScript(onChatSubscribe = { id, _ -> result(id, windowAccepted) }, protocolVersion = "1.1.0")).start()
        val store = rig.host.openChat(CHAT_A)
        runCurrent()

        rig.socket.serverSends(channelFrame(CHAT_A, "{\"jsonrpc\":", final = false))
        rig.socket.serverSends(channelSnapshot(CHAT_A, emptyList())) // a whole message in the middle of a fragmented one
        runCurrent()
        settle()

        assertIs<ChatNotLoadedException>(store.error.value)
        assertEquals(ConnState.Online, rig.host.connection.value, "only the chat was given up")
        assertEquals(1, rig.socket.sentMethods.count { it == "unsubscribe" })

        store.retry()
        runCurrent()
        assertEquals(2, rig.socket.sentMethods.count { it == "subscribe" })
        rig.socket.serverSends(channelSnapshot(CHAT_A, listOf(turnJson("again"))))
        runCurrent()
        settle()
        assertEquals("again", store.state.value!!.turns.single().id)
    }

    @Test
    fun `a chat is subscribed with the windowed offer, and a host that declines it loads the chat as before`() = runTest {
        val rig = rig(HostScript(protocolVersion = "1.1.0")).start()
        val store = rig.host.openChat(CHAT_A)
        runCurrent()

        assertEquals("Chat", store.state.value!!.title)
        val subscribe = rig.socket.sent.last { it["method"]?.jsonPrimitive?.content == "subscribe" }
        assertTrue(subscribe["params"]!!.jsonObject.containsKey("flowControl"))
        assertFalse(rig.socket.sentMethods.contains("channel/credit"))
    }

    @Test
    fun `a chat that is slow to arrive does not keep the connection from being online`() = runTest {
        val rig = rig(HostScript(onChatSubscribe = { _, _ -> null })).start()

        val store = rig.host.openChat(CHAT_A)
        runCurrent()

        assertEquals(ConnState.Online, rig.host.connection.value)
        assertNull(store.state.value)
        assertNull(store.error.value)
    }

    @Test
    fun `a chat the host never sends is given up on, the connection is kept, and nothing asks again until retry`() = runTest {
        var calls = 0
        val rig = rig(
            HostScript(onChatSubscribe = { id, _ -> if (++calls == 1) null else result(id, """{"snapshot":${chatSnapshotJson(CHAT_A, SNAPSHOT_SEQ)}}""") }),
        ).start()
        val store = rig.host.openChat(CHAT_A)
        runCurrent()

        advanceTimeBy(6_000)
        runCurrent()

        val failure = assertIs<ChatNotLoadedException>(store.error.value)
        assertFalse(failure.interrupted)
        val unsubscribed = rig.socket.sent.filter { it["method"]?.jsonPrimitive?.content == "unsubscribe" }
        assertEquals(listOf(CHAT_A), unsubscribed.map { it["params"]!!.jsonObject["channel"]!!.jsonPrimitive.content }, "the host is told to stop building it")
        assertEquals(ConnState.Online, rig.host.connection.value)
        assertEquals(1, rig.connector.connects.size, "the connection was not torn down to ask again")
        assertEquals(1, rig.socket.sentMethods.count { it == "subscribe" })

        store.retry()
        runCurrent()

        assertNull(store.error.value)
        assertEquals("Chat", store.state.value!!.title)
        assertEquals(2, rig.socket.sentMethods.count { it == "subscribe" })
    }

    @Test
    fun `a connection lost three times in a row while a chat loads stops the loop, and the chat is left for retry`() = runTest {
        val hang = { HostScript(onChatSubscribe = { _, _ -> null }) }
        val rig = rig(hang(), hang(), hang(), HostScript()).start()
        val store = rig.host.openChat(CHAT_A)
        runCurrent()

        repeat(2) {
            rig.dropAndReconnect()
            runCurrent()
            assertNull(store.error.value, "after ${it + 1} lost connection(s) it is still tried again")
        }
        rig.dropAndReconnect()
        runCurrent()

        assertTrue(assertIs<ChatNotLoadedException>(store.error.value).interrupted)
        assertEquals(4, rig.connector.connects.size)
        assertFalse("subscribe" in rig.socket.sentMethods, "the connection that follows does not ask for it: ${rig.socket.sentMethods}")
    }

    @Test
    fun `a chat that did arrive resets the count, so a flaky link never gives it up`() = runTest {
        val hang = { HostScript(onChatSubscribe = { _, _ -> null }) }
        val rig = rig(hang(), hang(), HostScript(), hang(), hang(), HostScript()).start()
        val store = rig.host.openChat(CHAT_A)
        runCurrent()

        repeat(5) {
            rig.dropAndReconnect()
            runCurrent()
        }

        assertNull(store.error.value)
        assertEquals("Chat", store.state.value!!.title)
    }

    @Test
    fun `retry does nothing for a chat the host says is gone`() = runTest {
        val rig = rig(HostScript(missingSessions = setOf(CHAT_A))).start()
        val store = rig.host.openChat(CHAT_A)
        runCurrent()

        store.retry()
        runCurrent()

        assertIs<ChatGoneException>(store.error.value)
        assertEquals(1, rig.socket.sentMethods.count { it == "subscribe" })
    }

    @Test
    fun `loadOlder asks the host for the page, and the turns that follow are merged in`() = runTest {
        val rig = rig(HostScript(chatCursor = "c1")).start()
        val store = rig.host.openChat(CHAT_A)
        runCurrent()
        assertEquals("c1", store.state.value!!.turnsNextCursor)

        store.loadOlder()
        runCurrent()
        val fetch = rig.socket.sent.first { it["method"]?.jsonPrimitive?.content == "fetchTurns" }["params"]!!.jsonObject
        assertEquals(CHAT_A, fetch["channel"]!!.jsonPrimitive.content)
        assertEquals("c1", fetch["cursor"]!!.jsonPrimitive.content)

        rig.socket.serverSends(actionFrame(CHAT_A, turnsLoadedJson(listOf(turnJson("old")), null), SNAPSHOT_SEQ + 1))
        runCurrent()
        settle()

        assertEquals(listOf("old"), store.state.value!!.turns.map { it.id })
        assertNull(store.state.value!!.turnsNextCursor)
        assertFalse(store.loadingOlder.value)
    }

    @Test
    fun `opening, paging and closing a chat sends only read-tier methods`() = runTest {
        val rig = rig(HostScript(chatCursor = "c1")).start()
        val store = rig.host.openChat(CHAT_A)
        runCurrent()
        store.loadOlder()
        runCurrent()
        rig.socket.serverSends(actionFrame(CHAT_A, turnsLoadedJson(listOf(turnJson("old")), null), SNAPSHOT_SEQ + 1))
        runCurrent()
        settle()
        rig.host.closeChat(CHAT_A)
        runCurrent()

        val readTier = setOf("initialize", "reconnect", "ping", "subscribe", "unsubscribe", "listSessions", "fetchTurns")
        assertEquals(setOf("initialize", "listSessions", "subscribe", "fetchTurns", "unsubscribe"), rig.socket.sentMethods.toSet())
        assertTrue(rig.socket.sentMethods.all { it in readTier }, "sent: ${rig.socket.sentMethods}")
    }

    @Test
    fun `loadOlder while the connection is down reports it and keeps what is loaded`() = runTest {
        val rig = rig(HostScript(chatCursor = "c1"), HostScript(chatCursor = "c1")).start()
        val store = rig.host.openChat(CHAT_A)
        runCurrent()

        rig.socket.serverCloses(1011)
        rig.host.awaitState { it is ConnState.Reconnecting }
        store.loadOlder()
        runCurrent()

        assertIs<IOException>(store.olderError.value)
        assertFalse(store.loadingOlder.value)
        assertEquals("c1", store.state.value!!.turnsNextCursor)
        assertTrue("fetchTurns" !in rig.socket.sentMethods)
    }

    @Test
    fun `a workingDirectoryFailed chat error or session creationFailed records the session's folder as missing`() = runTest {
        val rig = rig(HostScript(sessionChats = "[${chatSummaryJson(CHAT_A)}]")).start()
        val session = rig.host.openSession(SESSION_C)
        val chat = rig.host.openChat(CHAT_A)
        runCurrent()
        assertTrue(rig.host.refusals.missingFolders.value.isEmpty())

        rig.socket.serverSends(actionFrame(CHAT_A, TURN_STARTED, SNAPSHOT_SEQ + 1))
        rig.socket.serverSends(
            actionFrame(
                CHAT_A,
                """{"type":"chat/error","turnId":"t1","duration":12,"part":{"kind":"error","error":{"errorType":"workingDirectoryFailed","message":"This session couldn't be loaded because its working directory no longer exists: /workspace/repo-c."}}}""",
                SNAPSHOT_SEQ + 2,
            ),
        )
        runCurrent()
        settle()

        // SESSION_C owns CHAT_A and its working directory in live/list-sessions.json is recorded as missing.
        val expectedFolder = rig.host.root.sessions.value.first { it.resource == SESSION_C }.workingDirectories!!.first()
        assertEquals(setOf(RecentFolders.key(expectedFolder)), rig.host.refusals.missingFolders.value)

        // And a session/creationFailed with workingDirectoryFailed records its folder too.
        val sessionB = rig.host.openSession(SESSION_B)
        runCurrent()
        rig.socket.serverSends(
            actionFrame(
                SESSION_B,
                """{"type":"session/creationFailed","error":{"errorType":"workingDirectoryFailed","message":"Working directory no longer exists"}}""",
                SNAPSHOT_SEQ + 3,
            ),
        )
        runCurrent()
        val expectedFolderB = rig.host.root.sessions.value.first { it.resource == SESSION_B }.workingDirectories!!.first()
        assertTrue(RecentFolders.key(expectedFolderB) in rig.host.refusals.missingFolders.value)
        assertEquals("failed", sessionB.state.value!!.lifecycle.rawValue)
        assertEquals("Session C", session.state.value!!.title)
    }
}
