package dev.ahpclient.app

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.Implementation
import com.microsoft.agenthostprotocol.generated.ListSessionsResult
import com.microsoft.agenthostprotocol.generated.SessionStatus
import com.microsoft.agenthostprotocol.generated.SessionSummary
import dev.ahpclient.state.Backoff
import dev.ahpclient.state.ConnState
import dev.ahpclient.state.HostScript
import dev.ahpclient.state.HostSession
import dev.ahpclient.state.NotificationClass
import dev.ahpclient.state.ScriptedConnector
import dev.ahpclient.state.fixture
import dev.ahpclient.tunnel.TunnelInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private const val NOW = 1_000_000L

private class FakeShown : ShownNotices {
    val posted = mutableMapOf<Pair<NotificationClass, String>, Long>()
    val cleared = mutableListOf<Pair<NotificationClass, String>>()

    override fun showing(cls: NotificationClass) = posted.filterKeys { it.first == cls }.mapKeys { it.key.second }

    override fun clear(cls: NotificationClass, resource: String) {
        cleared += cls to resource
        posted -= cls to resource
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ResolvedNoticesTest {
    private val template = Ahp.json.decodeFromString(ListSessionsResult.serializer(), fixture("live/list-sessions.json")).items.first()
    private val shown = FakeShown()
    private val connection = MutableStateFlow<ConnState>(ConnState.Connecting)
    private val sessions = MutableStateFlow<List<SessionSummary>>(emptyList())

    private fun session(n: Int, status: SessionStatus) = template.copy(resource = "s:/$n", status = status)

    private fun TestScope.online(vararg list: SessionSummary) {
        sessions.value = list.toList()
        connection.value = ConnState.Online
        backgroundScope.launch { ResolvedNotices(shown, marginMs = 10_000, now = { NOW }).watch(connection, sessions) }
        runCurrent()
    }

    private fun TestScope.change(vararg list: SessionSummary) {
        sessions.value = list.toList()
        runCurrent()
    }

    private fun showing(cls: NotificationClass, n: Int, at: Long = NOW - 60_000) {
        shown.posted[cls to "s:/$n"] = at
    }

    @Test
    fun `coming online clears an ask that was pushed while away and answered elsewhere, and keeps one still waiting`() = runTest {
        showing(NotificationClass.NEEDS_YOU, 1)
        showing(NotificationClass.NEEDS_YOU, 2)

        online(session(1, SessionStatus.IN_PROGRESS), session(2, SessionStatus.INPUT_NEEDED))

        assertEquals(listOf(NotificationClass.NEEDS_YOU to "s:/1"), shown.cleared)
    }

    @Test
    fun `an ask pushed just before coming online is kept, since the list may be older than it`() = runTest {
        showing(NotificationClass.NEEDS_YOU, 1, at = NOW - 9_000)

        online(session(1, SessionStatus.IDLE))

        assertEquals(emptyList(), shown.cleared)
    }

    @Test
    fun `a push that is faster than the list is kept until the session is seen to wait and then not`() = runTest {
        online(session(1, SessionStatus.IDLE), session(2, SessionStatus.IDLE))
        showing(NotificationClass.NEEDS_YOU, 1, at = NOW)

        change(session(1, SessionStatus.IDLE), session(2, SessionStatus.IN_PROGRESS))
        assertEquals(emptyList(), shown.cleared.filter { it.second == "s:/1" }, "news of another session says nothing of this one")

        change(session(1, SessionStatus.INPUT_NEEDED), session(2, SessionStatus.IN_PROGRESS))
        assertEquals(emptyList(), shown.cleared.filter { it.first == NotificationClass.NEEDS_YOU })

        change(session(1, SessionStatus.IN_PROGRESS), session(2, SessionStatus.IN_PROGRESS))
        assertEquals(listOf(NotificationClass.NEEDS_YOU to "s:/1"), shown.cleared.filter { it.first == NotificationClass.NEEDS_YOU })
    }

    @Test
    fun `a session in no list is left alone, since it may be another hosts`() = runTest {
        showing(NotificationClass.NEEDS_YOU, 9)

        online(session(1, SessionStatus.IDLE))

        assertEquals(emptyList(), shown.cleared)
    }

    @Test
    fun `a session that leaves the list takes its notifications with it`() = runTest {
        online(session(1, SessionStatus.INPUT_NEEDED), session(2, SessionStatus.IDLE))

        change(session(2, SessionStatus.IDLE))

        assertEquals(NotificationClass.entries.map { it to "s:/1" }.toSet(), shown.cleared.toSet())
    }

    @Test
    fun `reading a result elsewhere clears it, and working again clears a finish but not a verdict`() = runTest {
        online(session(1, SessionStatus.IDLE), session(2, SessionStatus.IDLE))

        change(session(1, SessionStatus.IDLE or SessionStatus.IS_READ), session(2, SessionStatus.IN_PROGRESS))

        assertEquals(
            setOf(NotificationClass.FINISHED to "s:/1", NotificationClass.VERDICT to "s:/1", NotificationClass.FINISHED to "s:/2"),
            shown.cleared.toSet(),
        )
    }

    @Test
    fun `nothing is cleared while the host is not online, and the list it comes back with counts as fresh`() = runTest {
        online(session(1, SessionStatus.IDLE))
        connection.value = ConnState.Connecting
        runCurrent()
        showing(NotificationClass.NEEDS_YOU, 1)

        change(session(1, SessionStatus.IN_PROGRESS))
        assertEquals(emptyList(), shown.cleared)

        connection.value = ConnState.Online
        runCurrent()
        assertEquals(listOf(NotificationClass.NEEDS_YOU to "s:/1"), shown.cleared)
    }

    @Test
    fun `every connected host is watched`() = runTest {
        val hosts = MutableStateFlow<List<ConnectedHost>>(emptyList())
        backgroundScope.launch { ResolvedNotices(shown, now = { NOW }).run(hosts) }
        val session = HostSession(ScriptedConnector(HostScript()), backgroundScope, Implementation(name = "test", version = "0"), Backoff(), clientId = "c")
        session.start()
        session.connection.first { it == ConnState.Online }
        hosts.value = listOf(ConnectedHost(HostRef.Tunnel(TunnelInfo("t", "usw2", "dev-box", 6, 1, emptyList())), session))
        runCurrent()

        val list = session.root.sessions.value
        val target = list.first { it.title == "Session D" }.resource
        fun setTo(status: SessionStatus) = session.root.replaceCatalog(list.map { if (it.resource == target) it.copy(status = status) else it })
        setTo(SessionStatus.INPUT_NEEDED)
        runCurrent()
        setTo(SessionStatus.IDLE)
        runCurrent()

        assertEquals(listOf(NotificationClass.NEEDS_YOU to target), shown.cleared.filter { it.first == NotificationClass.NEEDS_YOU })
    }
}