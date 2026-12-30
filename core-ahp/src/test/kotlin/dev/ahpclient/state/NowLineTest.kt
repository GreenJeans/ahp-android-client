package dev.ahpclient.state

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.ActionEnvelope
import com.microsoft.agenthostprotocol.generated.ChatState
import com.microsoft.agenthostprotocol.generated.SnapshotState
import com.microsoft.agenthostprotocol.generated.SubscribeResult
import dev.ahpclient.probe.ChatTrace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.builtins.ListSerializer

/** The now-line stands where the host's finished turns end and its running turn begins, and nowhere when nothing runs. */
class NowLineTest {
    private fun chat(turns: List<String> = listOf(turnJson("t1", parts = STEP)), active: String? = null, cursor: String? = null): ChatState =
        Ahp.json.decodeFromString(ChatState.serializer(), chatStateJson(CHAT_A, turns, cursor, active))

    private fun active(id: String = "t2", parts: String = "", startedAt: String = "2026-10-22T10:05:00.000Z", hidden: Boolean = false) =
        """{"id":"$id","message":{"text":"go on","origin":{"kind":"user"}${if (hidden) ""","_meta":$HIDDEN_META""" else ""}},"responseParts":[$parts],"startedAt":"$startedAt"}"""

    private fun rows(chat: ChatState) = TranscriptRowModel.from(Transcript.from(chat))

    private fun keys(chat: ChatState) = rows(chat).map { it.key }

    private fun ChatState.after(vararg actions: String): ChatState {
        val trace = ChatTrace(this)
        actions.forEachIndexed { i, json -> trace.apply(chatEnvelope(CHAT_A, json, i + 1L).action) }
        return trace.state
    }

    @Test
    fun `the line stands between the last finished turn and the running one`() {
        assertEquals(listOf("t1/user", "t1/c1", "t1/end", "now:t2", "t2/user", "t2/c1"), keys(chat(active = active(parts = STEP))))
    }

    @Test
    fun `nothing running means no line`() {
        assertTrue(rows(chat()).none { it is TranscriptRowModel.Now })
        assertNull(Transcript.from(chat()).nowIndex)
    }

    @Test
    fun `a chat that is only its running turn has nothing to divide, unless older turns are still on the host`() {
        assertTrue(rows(chat(turns = emptyList(), active = active())).none { it is TranscriptRowModel.Now })
        assertEquals("now:t2", keys(chat(turns = emptyList(), active = active(), cursor = "c")).first())
    }

    @Test
    fun `a running turn with no rows yet still has its line, after everything finished`() {
        assertEquals("now:t2", keys(chat(active = active(hidden = true))).last())
    }

    @Test
    fun `the place comes from the host's turns, not from any time`() {
        val expected = keys(chat(active = active()))

        for (time in listOf("1999-01-01T00:00:00.000Z", "2999-01-01T00:00:00.000Z", "not a time")) {
            assertEquals(expected, keys(chat(active = active(startedAt = time))), time)
        }
    }

    @Test
    fun `the line goes when the turn completes and comes back before the next one`() {
        val working = chat(active = active(parts = STEP))
        val done = working.after("""{"type":"chat/turnComplete","turnId":"t2","duration":1000}""")
        val next = done.after("""{"type":"chat/turnStarted","turnId":"t3","startedAt":"2026-10-22T10:06:00.000Z","message":{"text":"more","origin":{"kind":"user"}}}""")

        assertTrue(rows(done).none { it is TranscriptRowModel.Now })
        assertEquals(listOf("t2/end", "now:t3", "t3/user"), keys(next).takeLast(3))
    }

    @Test
    fun `older turns arriving do not move the line from the running turn`() {
        val chat = chat(active = active(), cursor = "c").after(turnsLoadedJson(listOf(turnJson("t0")), null))

        assertEquals(listOf("t1/end", "now:t2", "t2/user"), keys(chat).takeLast(3))
    }

    @Test
    fun `in a real chat the line sits before the running turn and stays there as the host streams`() {
        val snapshot = Ahp.json.decodeFromString(SubscribeResult.serializer(), fixture("live/chat-subscribe-result.json")).snapshot!!
        val trace = ChatTrace((snapshot.state as SnapshotState.Chat).value)
        val turnId = trace.state.activeTurn!!.id

        fun check() {
            val all = rows(trace.state)
            val at = all.indexOfFirst { it is TranscriptRowModel.Now }
            assertEquals("now:$turnId", all[at].key)
            assertEquals("${trace.state.turns.last().id}/end", all[at - 1].key)
            assertEquals("$turnId/user", all[at + 1].key)
            assertEquals(all.size, all.map { it.key }.toSet().size)
        }
        check()
        Ahp.json.decodeFromString(ListSerializer(ActionEnvelope.serializer()), fixture("live/chat-actions.json")).forEach {
            trace.apply(it.action)
            check()
        }
    }

    @Test
    fun `the jumps still find the person's message and the reply to it across the line`() {
        val newestFirst = rows(chat(active = active(parts = STEP))).asReversed()
        val marks = TranscriptLandmarks.of(newestFirst)

        assertEquals("t2/user", newestFirst[marks.lastUser!!].key)
        assertEquals("t2/c1", newestFirst[marks.replyStart!!].key)
    }

    @Test
    fun `only the host's live state is called now`() {
        assertEquals("Now", TranscriptRowModel.nowLabel(current = true))
        assertEquals("Running when last seen", TranscriptRowModel.nowLabel(current = false))
    }

    private companion object {
        const val STEP = """{"kind":"toolCall","toolCall":{"status":"completed","toolCallId":"c1","toolName":"run","displayName":"Run","invocationMessage":"Run it","toolInput":"{}","confirmed":"not-needed","success":true,"pastTenseMessage":"Ran it"}}"""
        const val HIDDEN_META = """{"hiddenFromTranscript":true}"""
    }
}
