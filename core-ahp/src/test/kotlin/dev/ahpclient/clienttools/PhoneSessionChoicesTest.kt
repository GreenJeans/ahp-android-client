package dev.ahpclient.clienttools

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.SessionStatus
import com.microsoft.agenthostprotocol.generated.SessionSummary
import kotlin.test.Test
import kotlin.test.assertEquals

class PhoneSessionChoicesTest {
    private fun session(n: Int, title: String = "S$n", status: SessionStatus = SessionStatus.IDLE, modified: String = "2026-10-26T10:%02d:00.000Z".format(n % 60), project: String? = null): SessionSummary {
        val projectJson = if (project == null) "" else ""","project":{"uri":"file:///p$n","displayName":"$project"}"""
        return Ahp.json.decodeFromString(
            SessionSummary.serializer(),
            """{"resource":"ahp-session:/s$n","provider":"copilotcli","title":"$title","status":1,"createdAt":"2026-10-20T10:00:00.000Z","modifiedAt":"$modified"$projectJson}""",
        ).copy(status = status)
    }

    private fun uris(choices: List<PhoneSessionChoice>) = choices.map { it.uri }

    @Test
    fun `the most recently changed come first, and the ones waiting on the person before them`() {
        val choices = PhoneSessionChoices.from(
            listOf(session(1), session(3), session(2, status = SessionStatus.INPUT_NEEDED)),
            picked = emptySet(),
        )

        assertEquals(listOf("ahp-session:/s2", "ahp-session:/s3", "ahp-session:/s1"), uris(choices))
    }

    @Test
    fun `an archived session is left out`() {
        val choices = PhoneSessionChoices.from(listOf(session(1), session(2, status = SessionStatus.IDLE or SessionStatus.IS_ARCHIVED)), emptySet())

        assertEquals(listOf("ahp-session:/s1"), uris(choices))
    }

    @Test
    fun `a session the person picked is listed even when archived or past the limit, so the choice can be taken back`() {
        val sessions = (1..10).map { session(it) } + session(11, status = SessionStatus.IDLE or SessionStatus.IS_ARCHIVED)

        val choices = PhoneSessionChoices.from(sessions, picked = setOf("ahp-session:/s11", "ahp-session:/s1"), limit = 3)

        // The three newest (10, 9, 8) and the two picked ones, in list order.
        assertEquals(setOf("ahp-session:/s10", "ahp-session:/s9", "ahp-session:/s8", "ahp-session:/s11", "ahp-session:/s1"), uris(choices).toSet())
        assertEquals(5, choices.size)
    }

    @Test
    fun `no more than the limit are listed when nothing is picked`() {
        val choices = PhoneSessionChoices.from((1..40).map { session(it) }, emptySet())

        assertEquals(PhoneSessionChoices.DEFAULT_LIMIT, choices.size)
    }

    @Test
    fun `a picked session that this host no longer lists is not invented`() {
        val choices = PhoneSessionChoices.from(listOf(session(1)), picked = setOf("ahp-session:/gone"))

        assertEquals(listOf("ahp-session:/s1"), uris(choices))
    }

    @Test
    fun `a blank title is called untitled, and the project tells two of the same name apart`() {
        val choices = PhoneSessionChoices.from(listOf(session(1, title = "  ", project = "repo-a"), session(2, title = "Fix", project = " ")), emptySet())

        val byUri = choices.associateBy { it.uri }
        assertEquals(PhoneSessionChoice("ahp-session:/s1", PhoneSessionChoices.UNTITLED, "repo-a"), byUri["ahp-session:/s1"])
        assertEquals(PhoneSessionChoice("ahp-session:/s2", "Fix", null), byUri["ahp-session:/s2"])
    }

    @Test
    fun `no sessions is an empty list`() {
        assertEquals(emptyList(), PhoneSessionChoices.from(emptyList(), setOf("ahp-session:/s1")))
    }
}
