package dev.ahpclient.ui

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ahpclient.clienttools.DecisionInbox
import dev.ahpclient.phone.DecisionDraft
import dev.ahpclient.phone.GateAction
import dev.ahpclient.phone.GateRow
import dev.ahpclient.phone.PhoneDecision
import dev.ahpclient.phone.PhoneDecisionRequest
import dev.ahpclient.phone.RowDecision
import dev.ahpclient.ui.theme.AhpTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The decision card (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 5.1 step 3): what an agent wrote is shown as plain text, every
 * row is decided (an edit with a note) before Submit is offered, and dismissing answers nothing.
 */
@RunWith(AndroidJUnit4::class)
class DecisionCardTest {
    @get:Rule
    val rule = createComposeRule()

    private val rows = listOf(
        GateRow("1", "Guard null user", detail = "Adds a null check in UserService", source = "bot"),
        GateRow("2", "Rename helper"),
        GateRow("3", "Drop the flag", detail = "line one\nline two"),
    )

    private fun request(rows: List<GateRow> = this.rows, title: String = "Cycle 1 of 3") =
        PhoneDecisionRequest("g-0123456789abcdef", title, rows, PhoneDecision.rowsHash(rows), "ab".repeat(32))

    private val submitted = mutableListOf<List<RowDecision>>()
    private var dismissed = 0

    private fun show(request: PhoneDecisionRequest = request()) {
        rule.setContent { AhpTheme { DecisionCard(request, onSubmit = { submitted += it }, onDismiss = { dismissed++ }) } }
    }

    private fun choose(row: String, action: GateAction) {
        rule.onNodeWithTag("decision_${row}_${action.wire}").performScrollTo().performClick()
    }

    private fun decideAll(action: GateAction = GateAction.APPLY) = rows.forEach { choose(it.id, action) }

    // The keyboard slides in and out by itself and the card moves with it (imePadding); a tap that lands while it moves is lost.
    private fun type(tag: String, text: String) {
        rule.onNodeWithTag(tag).performScrollTo().performTextInput(text)
        waitForTheCardsWindowToHaveFocus()
        Espresso.closeSoftKeyboard()
        rule.waitForIdle()
    }

    /**
     * The card is a dialog of its own. Espresso gives its window 10 seconds to take focus before it gives up, and on a slow emulator in the middle of a
     * long run that is not always enough (the window focus moves between the launcher and the test activity on every test). Waits for it here instead.
     */
    @OptIn(InternalComposeUiApi::class)
    private fun waitForTheCardsWindowToHaveFocus() {
        val view = (rule.onNodeWithTag("decision_card").fetchSemanticsNode().root as ViewRootForTest).view
        rule.waitUntil(timeoutMillis = 30_000) { view.hasWindowFocus() }
    }

    private fun textOf(tag: String): String =
        rule.onNodeWithTag(tag, useUnmergedTree = false).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString("\n") { it.text }

    // --- what is shown ----------------------------------------------------------------------------------------------

    @Test
    fun theGateIsShownWithItsTitleItsCountAndEveryRow() {
        show()

        rule.onNodeWithTag("decision_title").assertTextEquals("Cycle 1 of 3")
        rule.onNodeWithTag("decision_count").assertTextContains("3 items", substring = true)
        rule.onNodeWithTag("decision_text_1").assertTextContains("Guard null user", substring = true)
        rule.onNodeWithTag("decision_text_1").assertTextContains("Adds a null check in UserService", substring = true)
        rule.onNodeWithTag("decision_text_1").assertTextContains("Source: bot", substring = true)
        rule.onNodeWithTag("decision_text_1").assertTextContains("Item 1 of 3", substring = true)
        rule.onNodeWithTag("decision_text_2").performScrollTo().assertTextContains("Rename helper", substring = true)
        rule.onNodeWithTag("decision_text_3").performScrollTo().assertTextContains("line one", substring = true)
        rule.onNodeWithTag("decision_text_3").assertTextContains("line two", substring = true)
    }

    @Test
    fun oneRowIsCountedAsOneItem() {
        show(request(rows.take(1)))

        rule.onNodeWithTag("decision_count").assertTextContains("1 item", substring = true)
    }

    @Test
    fun whatAnAgentWroteIsPlainTextAndNothingInItDoesAnything() {
        val hostile = GateRow(
            "1",
            "<b>Apply</b> **now** [click](https://evil.example) \u202Eevil\u202C\u0007",
            detail = "line\u200F one\r\nline two <script>alert(1)</script>",
            source = "bot\u2066x\u2069",
        )
        show(request(listOf(hostile)))

        val text = textOf("decision_text_1")

        assertTrue(text, text.contains("<b>Apply</b> **now** [click](https://evil.example) evil"))
        assertTrue(text, text.contains("<script>alert(1)</script>"))
        assertTrue(text, text.contains("Source: botx"))
        val hidden = listOf('\u202E', '\u202C', '\u0007', '\u200F', '\u2066', '\u2069', '\r')
        assertTrue("characters that reorder or hide text are taken out: $text", hidden.none { it in text })
        // The click on a markdown link is not a link: the only things that act are the choices and the two buttons.
        rule.onNodeWithTag("decision_title").assertExists()
    }

    @Test
    fun theTitleIsShownAsGivenButAnEmptyOneIsNotInventedHere() {
        show(request(title = "Nexus approval"))

        rule.onNodeWithTag("decision_title").assertTextEquals("Nexus approval")
    }

    // --- deciding ---------------------------------------------------------------------------------------------------

    @Test
    fun nothingIsDecidedAndSubmitIsNotOffered() {
        show()

        rule.onNodeWithTag("decision_submit").assertIsNotEnabled()
        rule.onNodeWithTag("decision_status").assertTextContains("Choose what to do with each item", substring = true)
        rows.forEach { r -> GateAction.entries.forEach { rule.onNodeWithTag("decision_${r.id}_${it.wire}").assertIsNotSelected() } }
    }

    @Test
    fun submitIsOfferedOnlyOnceEveryRowIsDecided() {
        show()

        choose("1", GateAction.APPLY)
        choose("2", GateAction.SKIP)
        rule.onNodeWithTag("decision_status").assertTextContains("2 of 3 decided", substring = true)
        rule.onNodeWithTag("decision_submit").assertIsNotEnabled()

        choose("3", GateAction.APPLY)

        rule.onNodeWithTag("decision_status").assertTextContains("Every item is decided", substring = true)
        rule.onNodeWithTag("decision_status").assertTextContains("fingerprint, face or screen lock", substring = true)
        rule.onNodeWithTag("decision_submit").assertIsEnabled()
    }

    @Test
    fun theLastChoiceForARowIsTheOneShownAndSent() {
        show()

        choose("1", GateAction.APPLY)
        choose("1", GateAction.SKIP)
        rule.onNodeWithTag("decision_1_skip").assertIsSelected()
        rule.onNodeWithTag("decision_1_apply").assertIsNotSelected()
        choose("2", GateAction.APPLY)
        choose("3", GateAction.APPLY)
        rule.onNodeWithTag("decision_submit").performClick()

        assertEquals(
            listOf(listOf(RowDecision("1", GateAction.SKIP), RowDecision("2", GateAction.APPLY), RowDecision("3", GateAction.APPLY))),
            submitted,
        )
    }

    @Test
    fun anEditAsksForANoteAndSubmitWaitsForIt() {
        show()
        rule.onNodeWithTag("decision_1_note").assertDoesNotExist()

        choose("1", GateAction.EDIT)
        choose("2", GateAction.APPLY)
        choose("3", GateAction.APPLY)

        rule.onNodeWithTag("decision_1_note").assertExists()
        rule.onNodeWithTag("decision_submit").assertIsNotEnabled()
        rule.onNodeWithTag("decision_status").assertTextContains("2 of 3 decided", substring = true)

        type("decision_1_note", "   ")
        rule.onNodeWithTag("decision_submit").assertIsNotEnabled()

        type("decision_1_note", "use optional chaining")
        rule.onNodeWithTag("decision_submit").assertIsEnabled().performClick()

        assertEquals(RowDecision("1", GateAction.EDIT, "   use optional chaining"), submitted.single().first())
    }

    @Test
    fun onlyAnEditSendsANoteAndItGoesWithItsRow() {
        show()

        choose("1", GateAction.EDIT)
        type("decision_1_note", "typed, then changed my mind")
        choose("1", GateAction.APPLY)
        choose("2", GateAction.EDIT)
        type("decision_2_note", "rename it to tidy")
        choose("3", GateAction.SKIP)
        rule.onNodeWithTag("decision_submit").performClick()

        assertEquals(
            listOf(RowDecision("1", GateAction.APPLY, null), RowDecision("2", GateAction.EDIT, "rename it to tidy"), RowDecision("3", GateAction.SKIP, null)),
            submitted.single(),
        )
    }

    @Test
    fun aNoteIsHeldToTheLongestTheStoreAccepts() {
        show()
        choose("1", GateAction.EDIT)

        rule.onNodeWithTag("decision_1_note").performScrollTo().performTextInput("a".repeat(DecisionDraft.MAX_NOTE + 100))

        val shown = rule.onNodeWithTag("decision_1_note").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)!!.text
        assertEquals(DecisionDraft.MAX_NOTE, shown.length)
        rule.onNodeWithText("2000 of 2000", substring = true).assertExists()
    }

    @Test
    fun everyChoiceNamesItsItemSoTheThreeOfEachRowCanBeToldApart() {
        show()

        rule.onNodeWithContentDescription("Apply item 1").assertExists()
        rule.onNodeWithContentDescription("Skip item 2").assertExists()
        rule.onNodeWithContentDescription("Edit item 3").assertExists()
    }

    // --- leaving ----------------------------------------------------------------------------------------------------

    @Test
    fun dismissingLeavesTheGateUndecided() {
        show()
        decideAll()

        rule.onNodeWithTag("decision_dismiss").performClick()

        assertEquals(1, dismissed)
        assertEquals(emptyList<List<RowDecision>>(), submitted)
    }

    @Test
    fun backDismissesToo() {
        show()

        waitForTheCardsWindowToHaveFocus()
        Espresso.pressBack()
        rule.waitForIdle()

        assertEquals(1, dismissed)
        assertEquals(emptyList<List<RowDecision>>(), submitted)
    }

    @Test
    fun whatWasChosenSurvivesARecreationOfTheScreen() {
        val tester = StateRestorationTester(rule)
        tester.setContent { AhpTheme { DecisionCard(request(), onSubmit = { submitted += it }, onDismiss = { dismissed++ }) } }
        choose("1", GateAction.EDIT)
        type("decision_1_note", "keep this")
        choose("2", GateAction.SKIP)

        tester.emulateSavedInstanceStateRestore()

        rule.onNodeWithTag("decision_1_edit").assertIsSelected()
        rule.onNodeWithTag("decision_1_note").assertTextContains("keep this", substring = true)
        rule.onNodeWithTag("decision_2_skip").assertIsSelected()
        rule.onNodeWithTag("decision_3_apply").assertIsNotSelected()
    }

    @Test
    fun aGateOfFiftyRowsCanBeDecidedAndSubmitted() {
        val many = (1..PhoneDecision.MAX_ROWS).map { GateRow("r$it", "Row $it") }
        show(request(many))

        many.forEach { rule.onNodeWithTag("decision_${it.id}_apply").performScrollTo().performClick() }
        rule.onNodeWithTag("decision_submit").performClick()

        assertEquals(PhoneDecision.MAX_ROWS, submitted.single().size)
        assertEquals(many.map { it.id }, submitted.single().map { it.rowId })
    }

    // --- the host: the card follows the inbox -----------------------------------------------------------------------

    @Test
    fun theCardAppearsWhileAGateWaitsAndGoesWhenItIsDecided() {
        val inbox = DecisionInbox()
        rule.setContent { AhpTheme { DecisionCardHost(inbox) } }
        rule.onNodeWithTag("decision_card").assertDoesNotExist()

        val answer = CoroutineScope(Dispatchers.Default).async { inbox.ask(request()) }
        rule.waitUntil(5_000) { rule.onAllNodesWithTagCount("decision_card") == 1 }
        decideAll(GateAction.SKIP)
        rule.onNodeWithTag("decision_submit").performClick()

        val choices = runBlocking { withTimeout(5_000) { answer.await() } }
        assertEquals(rows.map { RowDecision(it.id, GateAction.SKIP) }, choices)
        rule.waitUntil(5_000) { rule.onAllNodesWithTagCount("decision_card") == 0 }
    }

    @Test
    fun dismissingTheCardAnswersNothing() {
        val inbox = DecisionInbox()
        rule.setContent { AhpTheme { DecisionCardHost(inbox) } }
        val answer = CoroutineScope(Dispatchers.Default).async { inbox.ask(request()) }
        rule.waitUntil(5_000) { rule.onAllNodesWithTagCount("decision_card") == 1 }

        rule.onNodeWithTag("decision_dismiss").performClick()

        assertNull(runBlocking { withTimeout(5_000) { answer.await() } })
        rule.waitUntil(5_000) { rule.onAllNodesWithTagCount("decision_card") == 0 }
    }

    @Test
    fun aGateThatRunsOutTakesItsCardAwayWithIt() {
        val inbox = DecisionInbox()
        rule.setContent { AhpTheme { DecisionCardHost(inbox) } }
        val answer = CoroutineScope(Dispatchers.Default).async { inbox.ask(request()) }
        rule.waitUntil(5_000) { rule.onAllNodesWithTagCount("decision_card") == 1 }

        answer.cancel()

        rule.waitUntil(5_000) { rule.onAllNodesWithTagCount("decision_card") == 0 }
        assertFalse(inbox.submit("g-0123456789abcdef", emptyList()))
    }

    @Test
    fun aNewGateStartsWithNothingChosenWhateverTheLastOneHad() {
        val inbox = DecisionInbox()
        rule.setContent { AhpTheme { DecisionCardHost(inbox) } }
        val first = CoroutineScope(Dispatchers.Default).async { inbox.ask(request()) }
        rule.waitUntil(5_000) { rule.onAllNodesWithTagCount("decision_card") == 1 }
        choose("1", GateAction.APPLY)
        rule.onNodeWithTag("decision_dismiss").performClick()
        runBlocking { withTimeout(5_000) { first.await() } }
        rule.waitUntil(5_000) { rule.onAllNodesWithTagCount("decision_card") == 0 }

        val second = CoroutineScope(Dispatchers.Default).async { inbox.ask(request()) }
        rule.waitUntil(5_000) { rule.onAllNodesWithTagCount("decision_card") == 1 }

        rule.onNodeWithTag("decision_1_apply").assertIsNotSelected()
        rule.onNodeWithTag("decision_submit").assertIsNotEnabled()
        rule.onNodeWithTag("decision_dismiss").performClick()
        runBlocking { withTimeout(5_000) { second.await() } }
    }

    // --- the largest text -------------------------------------------------------------------------------------------

    @Test
    fun atTheLargestTextEveryChoiceAndBothButtonsCanBeReached() {
        rule.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density, fontScale = 2f),
            ) { AhpTheme { DecisionCard(request(), onSubmit = { submitted += it }, onDismiss = { dismissed++ }) } }
        }

        rows.forEach { r ->
            GateAction.entries.forEach { rule.onNodeWithTag("decision_${r.id}_${it.wire}").performScrollTo().assertIsDisplayed() }
        }
        decideAll()
        rule.onNodeWithTag("decision_submit").assertIsDisplayed().assertIsEnabled().performClick()

        assertEquals(1, submitted.size)
        rule.onNodeWithTag("decision_dismiss").assertIsDisplayed()
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagCount(tag: String): Int =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes(atLeastOneRootRequired = false).size
}
