package dev.ahpclient.state

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.ListSessionsResult
import com.microsoft.agenthostprotocol.generated.SessionInputRequest
import com.microsoft.agenthostprotocol.generated.SessionStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.builtins.ListSerializer

class NotificationClassTest {
    private val listed = Ahp.json.decodeFromString(ListSessionsResult.serializer(), fixture("live/list-sessions.json")).items.first()

    private fun settled(status: SessionStatus) = NotificationClass.entries.filter { it.isSettled(listed.copy(status = status)) }.toSet()

    @Test
    fun `there are three classes, each its own channel, and the two old channels keep their ids`() {
        assertEquals(listOf("Needs you", "Verdict", "Finished"), NotificationClass.entries.map { it.label })
        assertEquals(listOf("input_needed", "verdict", "finished"), NotificationClass.entries.map { it.channelId })
    }

    @Test
    fun `an ask is over when the session no longer waits, a finish when it works again, and both results when read or put away`() {
        assertEquals(setOf(NotificationClass.FINISHED), settled(SessionStatus.INPUT_NEEDED))
        assertEquals(setOf(NotificationClass.NEEDS_YOU, NotificationClass.FINISHED), settled(SessionStatus.IN_PROGRESS))
        assertEquals(setOf(NotificationClass.NEEDS_YOU), settled(SessionStatus.IDLE))
        assertEquals(setOf(NotificationClass.NEEDS_YOU), settled(SessionStatus.ERROR))
        assertEquals(NotificationClass.entries.toSet(), settled(SessionStatus.IDLE or SessionStatus.IS_READ))
        assertEquals(NotificationClass.entries.toSet(), settled(SessionStatus.IDLE or SessionStatus.IS_ARCHIVED))
        assertFalse(NotificationClass.NEEDS_YOU in settled(SessionStatus.INPUT_NEEDED or SessionStatus.IS_READ), "reading an ask does not answer it")
    }
}

class NotificationTextTest {
    @Test
    fun `the title names the shape and the place, and leaves out what is not known`() {
        val ask = InputNeeded("r", "Fix the build", "Run command: Run the tests", shape = "approval", place = "dev-box")

        assertEquals("Needs you: approval on dev-box", NotificationText.needsYou(ask))
        assertEquals("Needs you: approval", NotificationText.needsYou(ask.copy(place = null)))
        assertEquals("Needs you on dev-box", NotificationText.needsYou(ask.copy(shape = null)))
        assertEquals("Needs you", NotificationText.needsYou(ask.copy(shape = null, place = null)))
    }

    @Test
    fun `a locked phone shows the class and the place only`() {
        assertEquals(listOf("Needs you on dev-box", "Verdict on dev-box", "Finished on dev-box"), NotificationClass.entries.map { NotificationText.lockScreen(it, "dev-box") })
        assertEquals(listOf("Needs you", "Verdict", "Finished"), NotificationClass.entries.map { NotificationText.lockScreen(it, null) })
    }

    @Test
    fun `a place is one short line`() {
        assertEquals("dev box", NotificationText.place("  dev\n\u0007 box "))
        assertNull(NotificationText.place(" \n "))
        assertNull(NotificationText.place(null))
        val long = NotificationText.place("h".repeat(200))!!
        assertEquals(NotificationText.MAX_PLACE, long.length)
        assertTrue(long.endsWith("…"))
    }

    @Test
    fun `the finished line counts its sessions`() {
        assertEquals("1 session finished", NotificationText.finishedGroup(1))
        assertEquals("4 sessions finished", NotificationText.finishedGroup(4))
    }

    @Test
    fun `the shape is the kind of the one ask, or how many there are`() {
        val question = """{"kind":"chatInput","id":"r1","chat":"c","request":{"id":"q","message":"Which season?"}}"""
        val approval = """{"kind":"toolConfirmation","id":"r2","chat":"c","turnId":"t","toolCall":{"status":"pending-confirmation","toolCallId":"a","toolName":"p","displayName":"Run","invocationMessage":"x"}}"""
        fun shape(vararg asks: String) = WaitingText.shape(Ahp.json.decodeFromString(ListSerializer(SessionInputRequest.serializer()), asks.joinToString(",", "[", "]")))

        assertNull(shape())
        assertEquals("question", shape(question))
        assertEquals("approval", shape(approval))
        assertEquals("2 approvals", shape(approval, approval))
        assertEquals("2 requests", shape(approval, question))
    }
}

class OneBuzzTest {
    @Test
    fun `the same ask by the other way within a minute is one buzz, and a later one is another`() {
        assertTrue(OneBuzz.sameAsk(shownAt = 10_000, now = 13_000))
        assertFalse(OneBuzz.sameAsk(shownAt = 10_000, now = 70_000))
        assertFalse(OneBuzz.sameAsk(shownAt = null, now = 13_000))
        assertFalse(OneBuzz.sameAsk(shownAt = 13_000, now = 10_000), "a clock set back is not a reason to stay silent")
    }
}