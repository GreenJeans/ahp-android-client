package dev.ahpclient.ui

import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ahpclient.state.ActivityState
import dev.ahpclient.state.AskCard
import dev.ahpclient.state.AskChoice
import dev.ahpclient.state.AskLine
import dev.ahpclient.state.AskWay
import dev.ahpclient.state.SeenCall
import dev.ahpclient.state.ChangeStats
import dev.ahpclient.state.DispatchOutcome
import dev.ahpclient.state.Inbox
import dev.ahpclient.state.InboxItem
import dev.ahpclient.state.InteractResult
import dev.ahpclient.state.ManageResult
import dev.ahpclient.state.RequestRead
import dev.ahpclient.state.SessionRow
import dev.ahpclient.ui.theme.AhpTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The inbox: what waits on you and what finished unread, with the buttons to decide a single tool call and to mark sessions read. */
@RunWith(AndroidJUnit4::class)
class InboxUiTest {
    @get:Rule
    val rule = createComposeRule()

    private fun row(n: Int, state: ActivityState, subtitle: String? = "repo-$n", changes: ChangeStats? = null) = SessionRow(
        resource = "ahp-session:/s$n", title = "Session $n", subtitle = subtitle, state = state, isRead = false, isArchived = false,
        whenText = "${n}h", chatCount = 1, changes = changes,
    )

    private fun waiting(n: Int) = InboxItem(row(n, ActivityState.NEEDS_INPUT), "stamp$n")

    private fun finished(n: Int, state: ActivityState = ActivityState.IDLE) = InboxItem(row(n, state), "stamp$n")

    private val seen = SeenCall("run_in_terminal", null, emptyList(), null, null)

    private fun here(call: String = "call-1", chat: String = "ahp-chat:/c1", choices: List<AskChoice> = listOf(AskChoice("Deny it", false, null), AskChoice("Approve it", true, null))) =
        AskWay.Here(chat, call, choices, seen)

    private fun ask(text: String, way: AskWay = here(), details: List<AskLine> = emptyList()) = RequestRead(text, ask = AskCard(text, null, details, way))

    private val inSession = AskWay.InSession("Questions are answered in the session.", "Open to answer")
    private val done = InteractResult.Sent(DispatchOutcome.Accepted)

    private class Decisions {
        val decided = mutableListOf<List<Any?>>()
        val reread = mutableListOf<String>()
        val opened = mutableListOf<String>()
        val read = mutableListOf<Pair<String, Boolean>>()
        var result: InteractResult = InteractResult.Sent(DispatchOutcome.Accepted)
        var readResults = mutableListOf<ManageResult>()
        var gate: CompletableDeferred<Unit>? = null
        var backs = 0
    }

    private fun manage(d: Decisions) = ManageActionsUi(
        agents = emptyList(), folders = emptyList(),
        setRead = { uri, read -> d.read += uri to read; if (d.readResults.isNotEmpty()) d.readResults.removeAt(0) else ManageResult.Done() },
        setArchived = { _, _ -> ManageResult.Done() }, newChat = { ManageResult.Done() }, newSession = { _, _, _ -> ManageResult.Done() },
        disposeSession = { ManageResult.Done() }, disposeChat = { _, _ -> ManageResult.Done() },
    )

    private fun show(
        inbox: Inbox,
        details: Map<String, RequestRead?> = emptyMap(),
        d: Decisions = Decisions(),
        canDecide: Boolean = true,
        withManage: Boolean = true,
        offline: Map<String, String> = emptyMap(),
        gatesKnown: Boolean = true,
    ) = rule.setContent {
        AhpTheme {
            InboxScreen(
                inbox = inbox, details = details, onBack = { d.backs++ }, onOpen = { d.opened += it }, canDecide = canDecide,
                onDecide = { it, onSending -> onSending(); d.gate?.await(); d.decided += listOf(it.chat, it.toolCallId, it.approve, it.optionId); d.result },
                manage = if (withManage) manage(d) else null, offline = offline, onReread = { d.reread += it.row.resource },
                gatesKnown = gatesKnown,
            )
        }
    }

    // ---- empty and structure -----------------------------------------------------------------------------------

    @Test
    fun anEmptyInboxSaysThereAreNoSessionGates() {
        show(Inbox(emptyList(), emptyList()))

        rule.onNodeWithTag("inbox_empty").assertIsDisplayed()
        rule.onNodeWithText("No session gates").assertIsDisplayed()
        rule.onAllNodesWithTag("inbox_list").assertCountEquals(0)
    }

    @Test
    fun anEmptyInboxClaimsNoZeroBeforeEveryHostHasSentItsList() {
        show(Inbox(emptyList(), emptyList()), gatesKnown = false)

        rule.onNodeWithText("Session gates not known yet").assertIsDisplayed()
        rule.onNodeWithText("No session gates").assertDoesNotExist()
    }

    @Test
    fun theHeadingCountsTheGateCards() {
        show(Inbox(listOf(waiting(1), waiting(2)), listOf(finished(3))))

        rule.onNodeWithTag("inbox_waiting_header").assertTextEquals("2 session gates")
        rule.onAllNodesWithTag("inbox_waiting").assertCountEquals(2)
    }

    @Test
    fun theTitleAndBackButtonAreThere() {
        val d = Decisions()
        show(Inbox(emptyList(), emptyList()), d = d)

        rule.onNodeWithTag("inbox_title").assertTextEquals("Inbox")
        rule.onNodeWithTag("back").performClick()

        assertEquals(1, d.backs)
    }

    @Test
    fun theTwoGroupsHaveHeadersOnlyWhenTheyHaveSessions() {
        show(Inbox(listOf(waiting(1)), emptyList()))
        rule.onNodeWithTag("inbox_waiting_header").assertIsDisplayed()
        rule.onAllNodesWithTag("inbox_finished_header").assertCountEquals(0)
    }

    // ---- waiting ----------------------------------------------------------------------------------------------

    @Test
    fun aCardHasItsPartsInOneOrderAndSaysThatNoBlockerIsRecorded() {
        show(Inbox(listOf(waiting(1)), emptyList()), mapOf("ahp-session:/s1" to ask("Run the tests", details = listOf(AskLine("command", "npm test")))))

        rule.onNodeWithTag("inbox_header").assertContentDescriptionEquals("Run the tests. From Session 1 · repo-1. Waiting time: not recorded. Blocks: not recorded")
        rule.onNodeWithTag("inbox_blocks", useUnmergedTree = true).assertTextEquals("Blocks: not recorded")
        val tops = listOf("inbox_ask", "inbox_source", "inbox_age", "inbox_blocks", "inbox_detail", "inbox_approve")
            .map { rule.onNodeWithTag(it, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top }
        assertEquals(tops.sorted(), tops)
    }

    @Test
    fun aWaitingSessionWhoseWordsHaveNotArrivedYetIsStillThereAndOpensOnATap() {
        val d = Decisions()
        show(Inbox(listOf(waiting(1)), emptyList()), details = emptyMap(), d = d)

        rule.onNodeWithTag("inbox_blocks", useUnmergedTree = true).assertTextEquals("Blocks: not recorded")
        rule.onAllNodesWithTag("inbox_approve").assertCountEquals(0)
        rule.onAllNodesWithTag("inbox_open").assertCountEquals(0)
        rule.onNodeWithTag("inbox_header").performClick()

        assertEquals(listOf("ahp-session:/s1"), d.opened)
    }

    @Test
    fun aRequestThatDoesNotFitHasReadToDecideInPlaceOfTheButtonsUntilItIsRead() {
        val long = "x".repeat(AskCard.MAX_CARD_CHARS + 1)
        show(Inbox(listOf(waiting(1)), emptyList()), mapOf("ahp-session:/s1" to ask("Run it", details = listOf(AskLine("command", long)))))

        rule.onAllNodesWithTag("inbox_approve").assertCountEquals(0)
        rule.onAllNodesWithTag("inbox_deny").assertCountEquals(0)
        rule.onAllNodesWithTag("inbox_detail").assertCountEquals(0)
        rule.onNodeWithTag("inbox_read").assertTextEquals("Read to decide").assertHeightIsAtLeast(48.dp).performClick()

        rule.onNodeWithTag("inbox_detail").assertTextContains(long)
        rule.onNodeWithTag("inbox_approve").assertExists()
        rule.onAllNodesWithTag("inbox_read").assertCountEquals(0)
    }

    @Test
    fun aSingleToolCallHasButtonsThatSayWhatTheyDoAndDecideThatCall() {
        val d = Decisions().apply { result = InteractResult.NotConfirmed }
        show(Inbox(listOf(waiting(1)), emptyList()), mapOf("ahp-session:/s1" to ask("Run it")), d)

        rule.onNodeWithTag("inbox_deny").assertTextEquals("Deny it").assertHeightIsAtLeast(48.dp).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("inbox_approve").assertTextEquals("Approve it").assertHeightIsAtLeast(48.dp).performClick()
        rule.waitForIdle()

        assertEquals(listOf(listOf("ahp-chat:/c1", "call-1", false, null), listOf("ahp-chat:/c1", "call-1", true, null)), d.decided)
    }

    @Test
    fun anAcceptedDecisionIsSaidTheButtonsGoAndTheCardStays() {
        val d = Decisions()
        show(Inbox(listOf(waiting(1)), emptyList()), mapOf("ahp-session:/s1" to ask("Run it")), d)

        rule.onNodeWithTag("inbox_approve").performClick()
        rule.waitForIdle()

        rule.onNodeWithTag("inbox_said").assertTextEquals("Approved. The host accepted it.")
        rule.onAllNodesWithTag("inbox_approve").assertCountEquals(0)
        rule.onAllNodesWithTag("inbox_deny").assertCountEquals(0)
        rule.onNodeWithTag("inbox_waiting").assertExists()
    }

    @Test
    fun aFailedDecisionSaysWhyAndCanBeMadeAgain() {
        val d = Decisions().apply { result = InteractResult.NotConfirmed }
        show(Inbox(listOf(waiting(1)), emptyList()), mapOf("ahp-session:/s1" to ask("Run it")), d)

        rule.onNodeWithTag("inbox_approve").performClick()
        rule.waitForIdle()

        rule.onNodeWithTag("inbox_said").assertTextContains("device check was not completed", substring = true)
        rule.onNodeWithTag("inbox_approve").assertIsEnabled()
        assertTrue(d.reread.isEmpty())
    }

    @Test
    fun aRequestDecidedElsewhereSaysSoLosesItsButtonsAndIsReadAgain() {
        val d = Decisions().apply { result = InteractResult.AlreadyDecided(true) }
        show(Inbox(listOf(waiting(1)), emptyList()), mapOf("ahp-session:/s1" to ask("Run it")), d)

        rule.onNodeWithTag("inbox_deny").performClick()
        rule.waitForIdle()

        rule.onNodeWithTag("inbox_said").assertTextEquals("Already approved, not from here. Nothing was sent.")
        rule.onAllNodesWithTag("inbox_deny").assertCountEquals(0)
        assertEquals(listOf("ahp-session:/s1"), d.reread)
    }

    @Test
    fun theButtonsAreOffAndSendingIsSaidWhileADecisionIsBeingMade() {
        val d = Decisions().apply { gate = CompletableDeferred(); result = InteractResult.NotConfirmed }
        show(Inbox(listOf(waiting(1)), emptyList()), mapOf("ahp-session:/s1" to ask("Run it")), d)

        rule.onNodeWithTag("inbox_approve").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("inbox_said").assertTextEquals("Sending…")
        rule.onNodeWithTag("inbox_approve").assertIsNotEnabled()
        rule.onNodeWithTag("inbox_deny").assertIsNotEnabled()

        d.gate!!.complete(Unit)
        rule.waitForIdle()
        rule.onNodeWithTag("inbox_approve").assertIsEnabled()
        assertEquals(1, d.decided.size)
    }

    @Test
    fun offlineTheButtonsAreOffAndTheReasonIsShown() {
        val away = InboxItem(row(1, ActivityState.NEEDS_INPUT).copy(hostId = "h1"), "stamp1")
        show(Inbox(listOf(away), emptyList()), mapOf("ahp-session:/s1" to ask("Run it")), offline = mapOf("h1" to "No network."))

        rule.onNodeWithTag("inbox_note").assertTextEquals("No network.")
        rule.onNodeWithTag("inbox_approve").assertIsNotEnabled()
        rule.onNodeWithTag("inbox_deny").assertIsNotEnabled()
    }

    @Test
    fun aCallWithTheHostsOwnOptionsHasThoseAsTheButtonsEachDecidingWithItsOption() {
        val d = Decisions().apply { result = InteractResult.NotConfirmed }
        val way = here(choices = listOf(AskChoice("Not now", false, "o-no"), AskChoice("Allow once", true, "o-once"), AskChoice("Allow in this session", true, "o-session")))
        show(Inbox(listOf(waiting(1)), emptyList()), mapOf("ahp-session:/s1" to ask("Run it", way)), d)

        rule.onAllNodesWithTag("inbox_option").assertCountEquals(3)
        rule.onAllNodesWithTag("inbox_deny").assertCountEquals(0)
        rule.onAllNodesWithTag("inbox_option")[0].assertTextEquals("Not now").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithTag("inbox_option")[2].assertTextEquals("Allow in this session").performClick()
        rule.waitForIdle()

        assertEquals(
            listOf(listOf("ahp-chat:/c1", "call-1", false, "o-no"), listOf("ahp-chat:/c1", "call-1", true, "o-session")),
            d.decided,
        )
    }

    @Test
    fun whenTheAppMayNotActForYouThereAreNoDecisionButtonsAndThereIsOpen() {
        val d = Decisions()
        show(Inbox(listOf(waiting(1)), emptyList()), mapOf("ahp-session:/s1" to ask("Run it")), d, canDecide = false)

        rule.onAllNodesWithTag("inbox_approve").assertCountEquals(0)
        rule.onAllNodesWithTag("inbox_deny").assertCountEquals(0)
        rule.onNodeWithTag("inbox_open").assertHeightIsAtLeast(48.dp).performClick()

        assertEquals(listOf("ahp-session:/s1"), d.opened)
        assertTrue(d.decided.isEmpty())
    }

    @Test
    fun aQuestionHasOpenNotApprove() {
        val d = Decisions()
        show(Inbox(listOf(waiting(1)), emptyList()), mapOf("ahp-session:/s1" to ask("Which season do you prefer?", inSession)), d)

        rule.onAllNodesWithTag("inbox_approve").assertCountEquals(0)
        rule.onNodeWithTag("inbox_open").assertTextEquals("Open to answer").performClick()

        assertEquals(listOf("ahp-session:/s1"), d.opened)
    }

    @Test
    fun aRequestThisAppCannotDecideNeedsTheDeskAndSaysWhy() {
        show(Inbox(listOf(waiting(1)), emptyList()), mapOf("ahp-session:/s1" to ask("Sign in to a tool", AskWay.Desk("This app cannot sign in to a tool."))))

        rule.onNodeWithTag("inbox_note").assertTextEquals("Needs the desk. This app cannot sign in to a tool. It stays waiting until it is answered there.")
        rule.onAllNodesWithTag("inbox_approve").assertCountEquals(0)
    }

    @Test
    fun aSessionWithNothingToShowStillHasOpen() {
        show(Inbox(listOf(waiting(1)), emptyList()), mapOf("ahp-session:/s1" to null))

        rule.onNodeWithTag("inbox_open").assertIsDisplayed()
    }

    @Test
    fun eachWaitingSessionDecidesItsOwnCall() {
        val d = Decisions()
        show(
            Inbox(listOf(waiting(1), waiting(2)), emptyList()),
            mapOf("ahp-session:/s1" to ask("one"), "ahp-session:/s2" to ask("two", here("call-2", "ahp-chat:/c2"))),
            d,
        )

        rule.onAllNodesWithTag("inbox_approve")[1].performScrollTo().performClick()
        rule.waitForIdle()

        assertEquals(listOf(listOf("ahp-chat:/c2", "call-2", true, null)), d.decided)
        rule.onAllNodesWithTag("inbox_said").assertCountEquals(1)
    }

    // ---- finished ---------------------------------------------------------------------------------------------

    @Test
    fun aFinishedSessionSaysItFinishedAndAFailedOneSaysItFailed() {
        show(Inbox(emptyList(), listOf(finished(1), finished(2, ActivityState.ERROR))))

        val headers = rule.onAllNodesWithTag("inbox_header")
        headers[0].assertContentDescriptionEquals("Session 1. Finished · repo-1. 1h")
        headers[1].assertContentDescriptionEquals("Session 2. Failed · repo-2. 2h")
    }

    @Test
    fun theChangesAreShownOnAFinishedSession() {
        val withChanges = InboxItem(row(1, ActivityState.IDLE, changes = ChangeStats(1072, 8, 0)), "s")
        show(Inbox(emptyList(), listOf(withChanges)))

        rule.onNodeWithTag("inbox_header").assertContentDescriptionEquals("Session 1. Finished · repo-1 · (+1072, −8). 1h")
    }

    @Test
    fun aFinishedSessionOpensOnATap() {
        val d = Decisions()
        show(Inbox(emptyList(), listOf(finished(3))), d = d)

        rule.onNodeWithTag("inbox_header").performClick()

        assertEquals(listOf("ahp-session:/s3"), d.opened)
    }

    @Test
    fun markReadIsOfferedOnlyWhenTheAppMayLookAfterSessionsAndMarksThatSession() {
        val d = Decisions()
        show(Inbox(emptyList(), listOf(finished(1), finished(2))), d = d)

        rule.onAllNodesWithTag("inbox_mark_read").assertCountEquals(2)
        rule.onAllNodesWithTag("inbox_mark_read")[1].assertHeightIsAtLeast(48.dp).performClick()
        rule.waitForIdle()

        assertEquals(listOf("ahp-session:/s2" to true), d.read)
    }

    @Test
    fun withoutThatPermissionThereIsNoWayToMarkRead() {
        show(Inbox(emptyList(), listOf(finished(1), finished(2))), withManage = false)

        rule.onAllNodesWithTag("inbox_mark_read").assertCountEquals(0)
        rule.onAllNodesWithTag("inbox_mark_all").assertCountEquals(0)
    }

    @Test
    fun aRefusedMarkReadSaysWhy() {
        val d = Decisions().apply { readResults = mutableListOf(ManageResult.NotConfirmed) }
        show(Inbox(emptyList(), listOf(finished(1))), d = d)

        rule.onNodeWithTag("inbox_mark_read").performClick()
        rule.waitForIdle()

        rule.onNodeWithTag("inbox_problem").assertIsDisplayed()
    }

    @Test
    fun markAllReadIsOfferedForSeveralAndMarksEachInOrder() {
        val d = Decisions()
        show(Inbox(emptyList(), listOf(finished(1), finished(2), finished(3))), d = d)

        rule.onNodeWithTag("inbox_mark_all").assertHeightIsAtLeast(48.dp).performClick()
        rule.waitForIdle()

        assertEquals(listOf("ahp-session:/s1" to true, "ahp-session:/s2" to true, "ahp-session:/s3" to true), d.read)
    }

    @Test
    fun markAllReadStopsAtTheFirstRefusalAndSaysSo() {
        val d = Decisions().apply { readResults = mutableListOf(ManageResult.Done(), ManageResult.NotConfirmed) }
        show(Inbox(emptyList(), listOf(finished(1), finished(2), finished(3))), d = d)

        rule.onNodeWithTag("inbox_mark_all").performClick()
        rule.waitForIdle()

        assertEquals(listOf("ahp-session:/s1" to true, "ahp-session:/s2" to true), d.read)
        rule.onNodeWithTag("inbox_notice").assertIsDisplayed()
    }

    @Test
    fun aSingleFinishedSessionHasNoMarkAll() {
        show(Inbox(emptyList(), listOf(finished(1))))

        rule.onAllNodesWithTag("inbox_mark_all").assertCountEquals(0)
        rule.onNodeWithTag("inbox_mark_read").assertIsDisplayed()
    }

    @Test
    fun bothGroupsAreShownTogether() {
        show(Inbox(listOf(waiting(1)), listOf(finished(2))), mapOf("ahp-session:/s1" to ask("Run it")))

        rule.onNodeWithTag("inbox_waiting_header").assertIsDisplayed()
        rule.onNodeWithTag("inbox_waiting").assertIsDisplayed()
        rule.onNodeWithTag("inbox_finished_header").assertIsDisplayed()
        rule.onNodeWithTag("inbox_finished").assertIsDisplayed()
    }
}
