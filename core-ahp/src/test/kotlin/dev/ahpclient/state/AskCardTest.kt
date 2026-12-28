package dev.ahpclient.state

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.SessionState
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive

/** What a waiting card says, and where its request can be decided. */
class AskCardTest {
    private val chat = "ahp-chat://default/x"
    private val side = "ahp-chat://default/side"
    private val now: Instant = Instant.parse("2026-12-26T12:00:00Z")

    private fun state(vararg asked: String, chats: List<String> = listOf(chat)): SessionState = Ahp.json.decodeFromString(
        SessionState.serializer(),
        """{"provider":"copilotcli","title":"Fix the build","status":56,"lifecycle":"ready","activeClients":[],"defaultChat":"$chat",
            "chats":[${chats.joinToString(",") { """{"resource":"$it","title":"${if (it == chat) "Main" else "Side"}","status":56,"modifiedAt":"2026-10-26T10:29:00.000Z"}""" }}],
            "inputNeeded":[${asked.joinToString(",")}]}""",
    )

    private fun tool(call: String, id: String = "r1", inChat: String = chat) = """{"kind":"toolConfirmation","id":"$id","chat":"$inChat","turnId":"t","toolCall":$call}"""

    private fun call(
        id: String = "c1",
        name: String = "Run in Terminal",
        intention: String? = "Run the tests",
        message: String = "Run the tests",
        input: String = JsonPrimitive("""{"command":"npm test"}""").toString(),
        extra: String = "",
    ) = """{"status":"pending-confirmation","toolCallId":"$id","toolName":"run_in_terminal","displayName":"$name",
        ${intention?.let { """"intention":${JsonPrimitive(it)},""" }.orEmpty()}"invocationMessage":${JsonPrimitive(message)},"toolInput":$input$extra}"""

    private fun card(vararg asked: String) = assertNotNull(AskCard.from(state(*asked)))

    private fun choices(card: AskCard) = assertIs<AskWay.Here>(card.way).choices

    // ---- the ask, and what is shown with it --------------------------------------------------------------------

    @Test
    fun `a short tool call is one ask line, with its input shown whole and its buttons on the card`() {
        val card = card(tool(call()))

        assertEquals("Run in Terminal: Run the tests", card.ask)
        assertEquals(listOf(AskLine("command", "npm test")), card.details)
        assertTrue(card.fits)
        assertEquals(listOf(AskChoice("Deny Run in Terminal", false, null), AskChoice("Approve Run in Terminal", true, null)), choices(card))
    }

    @Test
    fun `a request too long for the ask line is named by its tool and kept whole among the details`() {
        val words = "Delete every build output and then run the whole test suite again from a clean checkout of main"
        val card = card(tool(call(intention = words, message = words)))

        assertEquals("Run in Terminal", card.ask)
        assertEquals(AskLine("Request", words), card.details.first())
    }

    @Test
    fun `what the host says the call will do is shown when it is not what the agent says it intends`() {
        val card = card(tool(call(intention = "Tidy up", message = "Run rm -rf build")))

        assertEquals("Run in Terminal: Tidy up", card.ask)
        assertTrue(AskLine("What it does", "Run rm -rf build") in card.details)
    }

    @Test
    fun `where a link goes is not lost`() {
        val card = card(tool(call(intention = null, message = "x").replace(""""invocationMessage":"x"""", """"invocationMessage":{"markdown":"Fetch [the docs](https://evil.example/x)"}""")))

        assertEquals("Run in Terminal: Fetch the docs", card.ask)
        assertTrue(card.details.any { "https://evil.example/x" in it.text })
    }

    @Test
    fun `a request that does not fit the card says so, and is still all there to read`() {
        val command = "echo " + "a".repeat(AskCard.MAX_CARD_CHARS)
        val card = card(tool(call(input = JsonPrimitive("""{"command":"$command"}""").toString())))

        assertFalse(card.fits)
        assertEquals(command, card.details.single().text)
        assertIs<AskWay.Here>(card.way)
    }

    @Test
    fun `many short lines do not fit either`() {
        val script = (1..AskCard.MAX_CARD_LINES + 1).joinToString("\\\\n") { "l$it" }
        assertFalse(card(tool(call(input = """"{\"command\":\"$script\"}""""))).fits)
    }

    // ---- what cannot be decided on the card --------------------------------------------------------------------

    @Test
    fun `a request too long to be shown whole is decided in the session, and no part of it is shown cut`() {
        val card = card(tool(call(input = JsonPrimitive("""{"command":"${"a".repeat(AskCard.MAX_PART + 1)}","cwd":"/src"}""").toString())))

        assertIs<AskWay.InSession>(card.way)
        assertEquals(listOf(AskLine("cwd", "/src")), card.details)
    }

    @Test
    fun `an input kept on the host cannot be read here, so it needs the desk`() {
        val card = card(tool(call(input = """{"uri":"ahp-content:/1"}""")))

        val way = assertIs<AskWay.Desk>(card.way)
        assertTrue(AskText.desk(way.reason).startsWith("Needs the desk. "))
    }

    @Test
    fun `file changes are looked at in the session first`() {
        val card = card(tool(call(extra = ""","edits":{"items":[{"after":{"uri":"file:///src/a.kt","content":{"uri":"ahp-content:/a"}}}]}""")))

        assertEquals("It changes 1 file. The changes are shown in the session.", assertIs<AskWay.InSession>(card.way).reason)
    }

    @Test
    fun `several requests are listed and never decided together`() {
        val card = card(tool(call("a", intention = "One")), tool(call("b", intention = "Two"), id = "r2"))

        assertEquals("2 requests are waiting", card.ask)
        assertEquals(listOf("Run in Terminal: One", "Run in Terminal: Two"), card.details.map { it.text })
        assertIs<AskWay.InSession>(card.way)
    }

    @Test
    fun `a question is answered in the session, with its choices on the card`() {
        val card = card(
            """{"kind":"chatInput","id":"i1","chat":"$chat","request":{"id":"q","questions":[{"kind":"single-select","id":"s","title":"Season","message":"Which season?",
                "options":[{"id":"a","label":"Autumn"},{"id":"w","label":"Winter"}]}]}}""",
        )

        assertEquals("Which season?", card.ask)
        assertEquals(listOf(AskLine("Question", "Season"), AskLine("Pick one", "Autumn\nWinter")), card.details)
        assertEquals("Open to answer", assertIs<AskWay.InSession>(card.way).button)
    }

    @Test
    fun `a kind of request this app does not know needs the desk`() {
        assertIs<AskWay.Desk>(card("""{"kind":"somethingNew","id":"n1"}""").way)
    }

    @Test
    fun `a session with nothing pending has no card`() {
        assertNull(AskCard.from(state()))
    }

    // ---- choices -----------------------------------------------------------------------------------------------

    @Test
    fun `the host's own options are all there in its words, the refusal first`() {
        val options = ""","options":[{"id":"o1","label":"Allow once","kind":"approve"},{"id":"o2","label":"Allow in this session","kind":"approve"},{"id":"o3","label":"Not now","kind":"deny"}]"""

        assertEquals(
            listOf(AskChoice("Not now", false, "o3"), AskChoice("Allow once", true, "o1"), AskChoice("Allow in this session", true, "o2")),
            choices(card(tool(call(extra = options)))),
        )
    }

    @Test
    fun `a choice that cannot be shown whole, or one too many, sends the decision to the session`() {
        val long = ""","options":[{"id":"o1","label":"${"Allow ".repeat(20)}","kind":"approve"},{"id":"o2","label":"No","kind":"deny"}]"""
        val many = ""","options":[${(1..AskCard.MAX_CHOICES + 1).joinToString(",") { """{"id":"o$it","label":"Option $it","kind":"approve"}""" }}]"""

        assertIs<AskWay.InSession>(card(tool(call(extra = long))).way)
        assertIs<AskWay.InSession>(card(tool(call(extra = many))).way)
    }

    @Test
    fun `a tool with a very long name is not cut into a button`() {
        val card = card(tool(call(name = "A tool whose name is far too long for any button")))

        assertEquals(listOf("Deny this tool call", "Approve this tool call"), choices(card).map { it.label })
    }

    @Test
    fun `the chat that asks is named when it is not the main one`() {
        assertNull(card(tool(call())).chatTitle)
        assertEquals("Side", AskCard.from(state(tool(call(), inChat = side), chats = listOf(chat, side)))?.chatTitle)
    }

    // ---- the lines that are always there -----------------------------------------------------------------------

    @Test
    fun `a gate with no recorded blocker says so`() {
        assertEquals("Blocks: not recorded", AskText.blocks(null))
        assertEquals("Blocks: not recorded", AskText.blocks("  "))
        assertEquals("Blocks: the release", AskText.blocks("the release"))
    }

    @Test
    fun `the age is how long it has waited, or that it is not known`() {
        assertEquals("Waiting 12m", AskText.age(now.minusSeconds(12 * 60), now))
        assertEquals("Waiting less than a minute", AskText.age(now.minusSeconds(5), now))
        assertEquals("Waiting 3h", AskText.age(now.minusSeconds(3 * 3600), now))
        assertTrue(AskText.age(now.minusSeconds(30L * 86_400), now).startsWith("Waiting since "))
        assertEquals("Waiting time: not recorded", AskText.age(null, now))
    }

    @Test
    fun `when it was read is a clock time, which cannot go stale`() {
        assertTrue("9:31" in AskText.readAt(Instant.parse("2026-12-26T09:31:00Z"), ZoneOffset.UTC, Locale.UK))
    }

    @Test
    fun `nothing can be decided unless the host is there and its own list has arrived`() {
        assertNull(AskText.offline(ConnState.Online, stale = false))
        for (reason in listOf(AskText.offline(ConnState.Online, stale = true), AskText.offline(ConnState.WaitingForNetwork, false), AskText.offline(ConnState.Connecting, false), AskText.offline(ConnState.Stopped, false), AskText.offline(null, false))) {
            assertTrue(assertNotNull(reason).endsWith("Nothing can be decided until it is back."))
        }
    }

    // ---- how a decision went -----------------------------------------------------------------------------------

    @Test
    fun `only the host's own yes counts as accepted, and then the buttons go`() {
        assertEquals("Approved. The host accepted it.", AskProgress.of(true, InteractResult.Sent(DispatchOutcome.Accepted)).text)
        assertTrue(AskProgress.of(false, InteractResult.Sent(DispatchOutcome.Accepted)).settled)

        for (result in listOf(InteractResult.Sent(DispatchOutcome.NoReply), InteractResult.Sent(DispatchOutcome.Rejected("no")), InteractResult.NotConfirmed, InteractResult.NotSent(IllegalStateException()))) {
            val failed = assertIs<AskProgress.Failed>(AskProgress.of(true, result), "$result")
            assertTrue(failed.text.isNotBlank() && !failed.settled && !failed.reread)
        }
    }

    @Test
    fun `a request decided, withdrawn or changed elsewhere is said to be, and read again`() {
        val approved = AskProgress.of(false, InteractResult.AlreadyDecided(true))
        assertEquals("Already approved, not from here. Nothing was sent.", approved.text)
        assertTrue(approved.settled && approved.reread)
        assertTrue(AskProgress.of(true, InteractResult.NoSuchRequest).settled)

        val changed = AskProgress.of(true, InteractResult.Changed)
        assertTrue(changed.reread)
        assertFalse(changed.settled, "the new request can still be decided")
    }

    // ---- notifications ----------------------------------------------------------------------------------------

    private fun alert(target: ApprovalTarget? = null, question: QuestionTarget? = null, detail: String? = "Run it", cut: Boolean = false) =
        InputNeeded("ahp-session:/s", "Fix the build", detail, target, question, cut)

    private val plain = ApprovalTarget(chat, "c1")

    @Test
    fun `a notification offers a refusal and never an approval`() {
        assertEquals(AskChoice("Deny", false, null), NotificationDecisions.refusal(alert(plain)))
        val options = listOf(DecisionOption("no", "Not now", false), DecisionOption("yes", "Allow once", true))
        assertEquals(AskChoice("Not now", false, "no"), NotificationDecisions.refusal(alert(plain.copy(options = options))))
        assertNull(NotificationDecisions.refusal(alert(plain.copy(options = options.filter { it.approves }))))
        assertEquals("Run it\nOpen the app to approve.", NotificationDecisions.body(alert(plain)))
    }

    @Test
    fun `nothing is decided on a notification beside words that were cut or not read`() {
        val question = QuestionTarget(chat, "q")
        assertEquals(question, NotificationDecisions.answer(alert(question = question)))
        for (bad in listOf(alert(plain, question, cut = true), alert(plain, question, detail = null))) {
            assertNull(NotificationDecisions.refusal(bad))
            assertNull(NotificationDecisions.answer(bad))
        }
        assertNull(NotificationDecisions.refusal(alert(plain.copy(options = listOf(DecisionOption("no", "Not…", false, labelCut = true))))))
    }
}
