package dev.ahpclient.state

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.ListSessionsResult
import com.microsoft.agenthostprotocol.generated.SessionStatus
import com.microsoft.agenthostprotocol.generated.SessionSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val base = Ahp.json.decodeFromString(ListSessionsResult.serializer(), fixture("live/list-sessions.json")).items
    .first { it.title == "Session B" }

private fun session(n: Int, status: SessionStatus) = base.copy(resource = "ahp-session:/s$n", title = "Session $n", status = status)
private fun idle(n: Int) = session(n, SessionStatus.IDLE)
private fun working(n: Int) = session(n, SessionStatus.IN_PROGRESS)
private fun failed(n: Int) = session(n, SessionStatus.ERROR)
private fun waiting(n: Int) = session(n, SessionStatus.INPUT_NEEDED)

class NeedsYouTest {
    private val host = "Studio Mac"

    @Test
    fun `zero gates is a quiet line that names the host and cannot be tapped`() {
        val line = NeedsYou.line(host, ConnState.Online, seeded = true, listOf(idle(1), working(2)))!!

        assertEquals(0, line.waiting)
        assertEquals("No session gates on Studio Mac", line.text)
        assertFalse(line.tappable)
    }

    @Test
    fun `an empty seeded list has no gates either`() {
        assertEquals("No session gates on Studio Mac", NeedsYou.line(host, ConnState.Online, seeded = true, emptyList())!!.text)
    }

    @Test
    fun `one waiting is singular and names the host`() {
        val line = NeedsYou.line(host, ConnState.Online, seeded = true, listOf(idle(1), waiting(2)))!!

        assertEquals(1, line.waiting)
        assertEquals("1 session gate on Studio Mac", line.text)
        assertTrue(line.tappable)
    }

    @Test
    fun `several waiting are plural`() {
        val line = NeedsYou.line(host, ConnState.Online, seeded = true, listOf(waiting(1), waiting(2), waiting(3), idle(4)))!!

        assertEquals(3, line.waiting)
        assertEquals("3 session gates on Studio Mac", line.text)
        assertTrue(line.tappable)
    }

    @Test
    fun `only needs-input counts among mixed states`() {
        val sessions = listOf(
            idle(1),
            working(2),
            failed(3),
            waiting(4),
            // Waiting wins over everything else it is combined with.
            session(5, SessionStatus.INPUT_NEEDED or SessionStatus.ERROR or SessionStatus.IS_READ),
            session(6, SessionStatus.IN_PROGRESS or SessionStatus.IS_READ),
            session(7, SessionStatus.IDLE or SessionStatus.IS_ARCHIVED),
        )

        assertEquals(2, NeedsYou.count(sessions))
        assertEquals(setOf("ahp-session:/s4", "ahp-session:/s5"), NeedsYou.waiting(sessions))
    }

    @Test
    fun `an archived session that waits still counts, as the notifier would alert for it`() {
        assertEquals(1, NeedsYou.count(listOf(session(1, SessionStatus.INPUT_NEEDED or SessionStatus.IS_ARCHIVED))))
    }

    @Test
    fun `a session counts once however its row repeats`() {
        assertEquals(1, NeedsYou.count(listOf(waiting(1), waiting(1).copy(activity = "second request"))))
    }

    @Test
    fun `not online, there is no line at all`() {
        val sessions = listOf(waiting(1), idle(2))
        val offline = listOf(
            null,
            ConnState.Stopped,
            ConnState.Connecting,
            ConnState.Reconnecting(attempt = 1, cause = null),
            ConnState.WaitingForNetwork,
            ConnState.Failed(IllegalStateException("gone")),
        )
        offline.forEach { connection ->
            assertNull(NeedsYou.line(host, connection, seeded = true, sessions), "$connection")
            assertNull(NeedsYou.line(host, connection, seeded = true, emptyList()), "$connection with no sessions")
        }
    }

    @Test
    fun `before the list has seeded, there is no line, not a zero`() {
        assertNull(NeedsYou.line(host, ConnState.Online, seeded = false, emptyList()))
        assertNull(NeedsYou.line(host, ConnState.Online, seeded = false, listOf(waiting(1))))
    }

    @Test
    fun `with no host there is no line`() {
        assertNull(NeedsYou.line(null, ConnState.Online, seeded = true, listOf(waiting(1))))
    }

    @Test
    fun `no label that counts or heads the gates claims more than session gates`() {
        val labels = listOf(0, 1, 2, 12).flatMap { listOf(NeedsYouCopy.gates(it), NeedsYouCopy.line(it, "h"), NeedsYouCopy.inboxButton(it)) } +
            listOf(NeedsYouCopy.GATES, NeedsYouCopy.FILTER_CHIP, NeedsYouCopy.CLEAR_FILTER, NeedsYouCopy.FILTER_EMPTY, NeedsYouCopy.GATES_UNKNOWN)

        labels.forEach { label ->
            assertFalse(Regex("need|caught up|waiting on you", RegexOption.IGNORE_CASE).containsMatchIn(label), label)
            assertTrue(label == "Inbox" || label.contains("session gate", ignoreCase = true), label)
        }
        assertEquals(listOf("Inbox", "Inbox, 1 session gate", "Inbox, 2 session gates"), (0..2).map(NeedsYouCopy::inboxButton))
    }

    @Test
    fun `the root store is seeded only by the host's own list, not by a saved one`() {
        val root = RootStore()
        assertFalse(root.seeded.value)

        root.seedStale(listOf(waiting(1)))
        assertFalse(root.seeded.value)

        root.replaceCatalog(listOf(idle(1)))
        assertTrue(root.seeded.value)
        assertTrue(root.hasLiveCatalog)
        // A late saved list is ignored once seeded, and seeded stays.
        assertFalse(root.seedStale(listOf(waiting(2))))
        assertTrue(root.seeded.value)
    }
}

/**
 * F-4: the header count equals the INPUT_NEEDED notifications in the shade (posted and not yet resolved) for the same list, once the
 * notifier's debounce has passed. The notifier is started from a baseline with nobody waiting, as after a seeded connection.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NeedsYouAgreementTest {
    private val shade = LinkedHashSet<String>()

    private fun TestScope.start(list: MutableStateFlow<List<SessionSummary>>) {
        val notifier = InputNeededNotifier(list, { shade += it.resource }, { shade -= it }, debounceMs = 3_000)
        backgroundScope.launch { notifier.run() }
        runCurrent()
    }

    private fun TestScope.settle() {
        runCurrent()
        advanceTimeBy(3_500)
        runCurrent()
    }

    @Test
    fun `the header count and the shade agree as sessions start and stop waiting`() = runTest {
        val list = MutableStateFlow(listOf(idle(1), working(2), failed(3), idle(4)))
        start(list)
        val steps = listOf(
            listOf(waiting(1), working(2), failed(3), idle(4)),
            listOf(waiting(1), waiting(2), failed(3), session(4, SessionStatus.INPUT_NEEDED or SessionStatus.IS_ARCHIVED)),
            listOf(idle(1), waiting(2), waiting(3), waiting(4)),
            listOf(idle(1), working(2), waiting(3), idle(4)),
            listOf(idle(1), working(2), idle(3), idle(4)),
            listOf(waiting(1), waiting(2), waiting(3), waiting(4), waiting(5)),
        )
        steps.forEach { step ->
            list.value = step
            settle()
            val header = NeedsYou.line("Host", ConnState.Online, seeded = true, step)!!.waiting
            assertEquals(shade.size, header, "for $step")
            assertEquals(NeedsYou.waiting(step), shade)
        }
    }

    @Test
    fun `at 0, 1 and N the notifier posts exactly the header count`() = runTest {
        listOf(0, 1, 5).forEach { n ->
            shade.clear()
            val list = MutableStateFlow((1..6).map(::idle))
            start(list)
            val step = (1..6).map { if (it <= n) waiting(it) else idle(it) }
            list.value = step
            settle()
            assertEquals(n, NeedsYou.count(step))
            assertEquals(NeedsYou.count(step), shade.size)
        }
    }
}
