package dev.ahpclient.clienttools

import dev.ahpclient.phone.GateAction
import dev.ahpclient.phone.GateRow
import dev.ahpclient.phone.PhoneDecision
import dev.ahpclient.phone.PhoneDecisionRequest
import dev.ahpclient.phone.RowDecision
import dev.ahpclient.platform.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class PhonePresenceTest {
    private class Store(var saved: PresenceReading? = null, var failLoad: Boolean = false, var failSave: Boolean = false) : PresenceStore {
        override suspend fun load(): PresenceReading? = if (failLoad) throw IOException("disk") else saved

        override suspend fun save(reading: PresenceReading) {
            if (failSave) throw IOException("disk full")
            saved = reading
        }
    }

    @Test
    fun `at the desk until the person says otherwise, which sends nothing to the phone`() = runTest {
        val p = PhonePresence(Store(), nowMillis = { 1_000 })
        p.load()
        assertEquals(PresenceReading(Presence.AT_DESK, 1_000), p.current())
    }

    @Test
    fun `a statement takes effect at once, is dated, saved, and read back after a restart`() = runTest {
        var now = 1_000L
        val store = Store()
        val p = PhonePresence(store, nowMillis = { now })
        now = 5_000
        assertTrue(p.set(Presence.AWAY))
        assertEquals(PresenceReading(Presence.AWAY, 5_000), p.reading.value)

        val restarted = PhonePresence(store, nowMillis = { 9_000 })
        restarted.load()
        assertEquals(PresenceReading(Presence.AWAY, 5_000), restarted.current())
    }

    @Test
    fun `saying the same again keeps the time and writes nothing`() = runTest {
        var now = 1_000L
        val store = Store()
        val p = PhonePresence(store, nowMillis = { now })
        p.set(Presence.DO_NOT_DISTURB)
        store.saved = null
        now = 8_000
        assertTrue(p.set(Presence.DO_NOT_DISTURB))
        assertEquals(1_000, p.current().sinceEpochMillis)
        assertNull(store.saved)
    }

    @Test
    fun `a save that fails still takes effect, and says so`() = runTest {
        val p = PhonePresence(Store(failSave = true), nowMillis = { 1 })
        assertFalse(p.set(Presence.AWAY))
        assertEquals(Presence.AWAY, p.current().state)
    }

    @Test
    fun `a saved value that cannot be read is the desk, and one dated in the future is dated now`() = runTest {
        val unreadable = PhonePresence(Store(failLoad = true), nowMillis = { 1_000 })
        unreadable.load()
        assertEquals(Presence.AT_DESK, unreadable.current().state)

        val future = PhonePresence(Store(saved = PresenceReading(Presence.AWAY, 99_000)), nowMillis = { 2_000 })
        future.load()
        assertEquals(PresenceReading(Presence.AWAY, 2_000), future.current())
    }
}

class DecisionInboxTest {
    private val rows = listOf(GateRow("1", "Guard null user"), GateRow("2", "Rename helper"))
    private fun request(id: String = "g-1") = PhoneDecisionRequest(id, "Cycle 1", rows, PhoneDecision.rowsHash(rows), "ab".repeat(32))
    private val choices = listOf(RowDecision("1", GateAction.APPLY), RowDecision("2", GateAction.SKIP))

    @Test
    fun `a gate waits on screen, the person's choices come back, and the screen is cleared`() = runTest {
        val seen = mutableListOf<String>()
        val inbox = DecisionInbox(onWaiting = { seen += "wait:${it.gateId}" }, onDone = { seen += "done:${it.gateId}" })
        val answer = async { inbox.ask(request()) }
        runCurrent()
        assertEquals("g-1", inbox.pending.value?.gateId)

        assertTrue(inbox.submit("g-1", choices))
        assertEquals(choices, answer.await())
        assertNull(inbox.pending.value)
        assertEquals(listOf("wait:g-1", "done:g-1"), seen)
    }

    @Test
    fun `dismissing answers null, and a second answer to the same gate is refused`() = runTest {
        val inbox = DecisionInbox()
        val answer = async { inbox.ask(request()) }
        runCurrent()

        assertTrue(inbox.dismiss("g-1"))
        assertNull(answer.await())
        assertFalse(inbox.submit("g-1", choices))
        assertFalse(inbox.dismiss("g-1"))
    }

    @Test
    fun `an answer for a gate that is not the one waiting is refused and changes nothing`() = runTest {
        val inbox = DecisionInbox()
        assertFalse(inbox.submit("g-1", choices), "nothing is waiting")
        val answer = async { inbox.ask(request("g-2")) }
        runCurrent()

        assertFalse(inbox.submit("g-1", choices))
        assertFalse(inbox.dismiss("g-1"))
        assertEquals("g-2", inbox.pending.value?.gateId)
        inbox.dismiss("g-2")
        answer.await()
    }

    @Test
    fun `a second gate waits behind the first, one on screen at a time`() = runTest {
        val inbox = DecisionInbox()
        val first = async { inbox.ask(request("g-1")) }
        val second = async { inbox.ask(request("g-2")) }
        runCurrent()
        assertEquals("g-1", inbox.pending.value?.gateId)

        inbox.submit("g-1", choices)
        first.await()
        runCurrent()
        assertEquals("g-2", inbox.pending.value?.gateId)
        inbox.dismiss("g-2")
        second.await()
        assertNull(inbox.pending.value)
    }

    @Test
    fun `a gate that is cancelled leaves the screen and tells whoever was told it was waiting`() = runTest {
        val done = mutableListOf<String>()
        val inbox = DecisionInbox(onDone = { done += it.gateId })
        val answer = async { inbox.ask(request()) }
        runCurrent()

        answer.cancel()
        runCurrent()

        assertNull(inbox.pending.value)
        assertEquals(listOf("g-1"), done)
        assertFalse(inbox.submit("g-1", choices), "a late tap on a gate that expired answers nothing")
    }
}

class SessionLinksTest {
    @Test
    fun `only a session link becomes a session address`() {
        assertEquals("ahp-session:/abc-123", SessionLinks.toSessionUri("agent-host-session://ahp-session/abc-123"))
        for (bad in listOf("", "https://x", "agent-host-session://other/abc", "agent-host-session://ahp-session/", "agent-host-session://ahp-session/a b", "agent-host-session://ahp-session/../x/y", "ahp-session:/abc")) {
            assertNull(SessionLinks.toSessionUri(bad), bad)
        }
    }
}
