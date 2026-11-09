package dev.ahpclient.clienttools

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** Which sessions are wanted, and which channels the policy reads (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, AC2). */
class ProvidingSessionsTest {
    @Test
    fun `nothing is wanted and nothing is allowed at first`() {
        val p = ProvidingSessions()
        assertEquals(emptySet(), p.wanted.value)
        assertEquals(emptySet(), p.channels())
    }

    @Test
    fun `wanting and unwanting change only the choice, never the channels`() {
        val p = ProvidingSessions()
        p.want("s1")
        p.want("s2")
        p.unwant("s1")
        assertEquals(setOf("s2"), p.wanted.value)
        assertEquals(emptySet(), p.channels(), "a choice does not allow anything until the code that serves it says so")
        p.unwantAll()
        assertEquals(emptySet(), p.wanted.value)
    }

    @Test
    fun `permitted channels are the union over sessions, and a later permit by the same owner replaces`() {
        val p = ProvidingSessions()
        val a = Any()
        val b = Any()
        p.permit("s1", a, setOf("s1"))
        p.permit("s2", b, setOf("s2", "c2"))
        assertEquals(setOf("s1", "s2", "c2"), p.channels())
        p.permit("s1", a, setOf("s1", "c1"))
        assertEquals(setOf("s1", "c1", "s2", "c2"), p.channels())
        p.release("s2", b)
        assertEquals(setOf("s1", "c1"), p.channels())
    }

    @Test
    fun `a finished owner cannot take a newer owner's channels away`() {
        val p = ProvidingSessions()
        val old = Any()
        val new = Any()
        p.permit("s1", old, setOf("s1"))
        p.permit("s1", new, setOf("s1", "c1"))

        p.release("s1", old)
        assertEquals(setOf("s1", "c1"), p.channels())

        p.release("s1", new)
        assertEquals(emptySet(), p.channels())
    }

    @Test
    fun `awaitIdle returns when the last session has been released, and not before`() = runTest {
        val p = ProvidingSessions()
        val owner = Any()
        p.permit("s1", owner, setOf("s1"))
        val idle = async { p.awaitIdle() }
        runCurrent()
        assertEquals(false, idle.isCompleted)

        p.release("s1", owner)
        runCurrent()
        assertEquals(true, idle.isCompleted)
    }

    @Test
    fun `awaitIdle returns at once when nothing is being served`() = runTest {
        ProvidingSessions().awaitIdle()
    }
}
