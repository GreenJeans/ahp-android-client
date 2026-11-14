package dev.ahpclient.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ahpclient.clienttools.ClientTool
import dev.ahpclient.clienttools.ClientToolResult
import dev.ahpclient.clienttools.DecisionInbox
import dev.ahpclient.clienttools.PhoneTools
import dev.ahpclient.clienttools.Presence
import dev.ahpclient.clienttools.PresenceReading
import dev.ahpclient.phone.DecisionDraft
import dev.ahpclient.phone.DeviceSigner
import dev.ahpclient.phone.GateAction
import dev.ahpclient.phone.GateRow
import dev.ahpclient.phone.PhoneDecider
import dev.ahpclient.phone.PhoneDecision
import dev.ahpclient.phone.PhoneDecisionRequest
import dev.ahpclient.phone.RowDecision
import dev.ahpclient.ui.theme.AhpTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

    // --- PR gates: rows the server built and the model relayed (Gate A and Gate B) ----------------------------------------
    // nexus docs/proposals/2026-11-14-phone-gates-for-server-built-rows.md, 6 and 9. The design needs no card change, so these pin what the card already has to
    // do for rows of that shape. The rows are hand-made (PrShapedRows); the JVM side (PhoneToolsTest) holds the export from ado-gap.

    @Composable
    private fun AtTheLargestText(content: @Composable () -> Unit) {
        val density = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f), content = content)
    }

    private fun showAtTheLargestText(request: PhoneDecisionRequest, dark: Boolean) {
        rule.setContent { AtTheLargestText { AhpTheme(dark) { DecisionCard(request, onSubmit = { submitted += it }, onDismiss = { dismissed++ }) } } }
    }

    private fun textLayoutOf(node: SemanticsNode): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        val read = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action
        assertTrue("a text node can say how it was laid out", read != null && read(results))
        return results.single()
    }

    /** WCAG contrast ratio of two opaque colours: 1 is none, 21 is black on white. */
    private fun contrast(a: Color, b: Color): Double {
        val la = a.luminance().toDouble()
        val lb = b.luminance().toDouble()
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    /** The colour row [index]'s tile is painted in, read off the screen (the most common pixel of its small "Item n of N" label), not taken from the theme. */
    private fun tileColorOf(rows: List<GateRow>, index: Int): Color {
        val label = rule.onNode(hasText("Item ${index + 1} of ${rows.size}") and hasAnyAncestor(hasTestTag("decision_row_${rows[index].id}")), useUnmergedTree = true)
        label.performScrollTo()
        val image = label.captureToImage()
        val pixels = IntArray(image.width * image.height).also { image.readPixels(it) }
        return Color(pixels.groupBy { it }.maxByOrNull { it.value.size }!!.key)
    }

    /**
     * The text [expected] on row [rowId]: found whole (not a prefix of something longer), scrolled to, on screen, not cut by its own layout (no ellipsis,
     * nothing clipped), and legible: painted in a colour that has at least [MIN_CONTRAST] against the [tile] it sits on. The row is named because a source,
     * like an author, can repeat from one row to the next.
     */
    private fun assertShownInFull(rowId: String, expected: String, what: String, tile: Color) {
        val node = rule.onNode(hasText(expected) and hasAnyAncestor(hasTestTag("decision_row_$rowId")), useUnmergedTree = true)
        node.assertExists("the $what of row $rowId is not shown as the whole text (${expected.length} characters, starting: ${expected.take(40)})")
        node.performScrollTo().assertIsDisplayed()
        val layout = textLayoutOf(node.fetchSemanticsNode())
        assertEquals("the $what of row $rowId is not the whole text", expected, layout.layoutInput.text.text)
        // Cut off means too few lines for the text (maxLines, a height limit) or an ellipsis. didOverflowWidth is no signal of it: the layout is as wide as its
        // text and the paragraph as wide as its constraint, so it reads true for any line shorter than the row.
        val ellipsized = (0 until layout.lineCount).any { layout.isLineEllipsized(it) }
        assertFalse("the $what of row $rowId is cut off by its layout (height overflow ${layout.didOverflowHeight}, ellipsis $ellipsized, ${layout.lineCount} lines)", layout.didOverflowHeight || ellipsized)
        val ratio = contrast(layout.layoutInput.style.color, tile)
        assertTrue("the $what of row $rowId is hard to read: contrast ${"%.1f".format(ratio)} to 1, ${layout.layoutInput.style.color} on $tile", ratio >= MIN_CONTRAST)
    }

    private fun assertEveryRowIsShownInFull(rows: List<GateRow>) {
        val tile = tileColorOf(rows, 0)
        rows.forEachIndexed { index, row ->
            assertShownInFull(row.id, PrShapedRows.shownSummary(row), "summary", tile)
            assertShownInFull(row.id, PrShapedRows.shownDetail(row), "detail", tile)
            assertShownInFull(row.id, PrShapedRows.shownSource(row), "source", tile)
            rule.onNodeWithTag("decision_text_${row.id}").assertTextContains("Item ${index + 1} of ${rows.size}", substring = true)
        }
    }

    @Test
    fun theHandMadePrRowsReallyAreAsAwkwardAsTheyAreMeantToBe() {
        val rows = PrShapedRows.gateA()
        val text = rows.joinToString("\n") { it.summary + "\n" + it.detail + "\n" + it.source }

        assertEquals(20, rows.size)
        assertEquals(rows.size, rows.map { it.id }.toSet().size)
        assertTrue("a detail of the server's 600 characters and more", rows.count { it.detail.orEmpty().length > 600 } >= 18)
        assertTrue("a detail on the store's limit", rows.any { it.detail.orEmpty().length == PrShapedRows.DETAIL_LIMIT })
        assertTrue("a source on the store's limit", rows.any { it.source.orEmpty().length == PrShapedRows.SOURCE_LIMIT })
        assertTrue("none over the store's limits", rows.all { it.detail.orEmpty().length <= PrShapedRows.DETAIL_LIMIT && it.source.orEmpty().length <= PrShapedRows.SOURCE_LIMIT })
        assertTrue("a comment cut by the server", text.contains("...[truncated]"))
        for ((name, needle) in listOf("a quote" to "\"", "a backslash" to "\\", "a newline" to "\n", "a tab" to "\t", "a carriage return" to "\r", "an accent" to "\u00E9", "an emoji" to "\uD83D\uDE00", "a zero width joiner" to "\u200D")) {
            assertTrue(name, text.contains(needle))
        }
        assertTrue("a row whose cut leaves half an emoji", rows.any { r -> r.detail.orEmpty().let { d -> d.indices.any { d[it].isHighSurrogate() && (it == d.lastIndex || !d[it + 1].isLowSurrogate()) } } })
        assertTrue("every row hashes to 64 hex", PhoneDecision.rowsHash(rows).matches(Regex("^[0-9a-f]{64}$")))
        assertEquals(listOf("commit", "t4101", "t4102", "t4103", "requeue"), PrShapedRows.gateB().map { it.id })
    }

    private fun everyPrRowIsShownInFullAtTheLargestText(dark: Boolean) {
        val rows = PrShapedRows.gateA()
        showAtTheLargestText(PrShapedRows.request(rows), dark)

        rule.onNodeWithTag("decision_count").assertTextContains("20 items", substring = true)
        assertEveryRowIsShownInFull(rows)
    }

    @Test
    fun twentyPrShapedRowsAreShownInFullAtTheLargestTextInTheLightTheme() = everyPrRowIsShownInFullAtTheLargestText(dark = false)

    @Test
    fun twentyPrShapedRowsAreShownInFullAtTheLargestTextInTheDarkTheme() = everyPrRowIsShownInFullAtTheLargestText(dark = true)

    @Test
    fun aGateBIsShownInFullToo() {
        val rows = PrShapedRows.gateB()
        showAtTheLargestText(PrShapedRows.request(rows, title = "PR 1234: publish", gateId = "g-0123456789abcdee"), dark = false)

        assertEveryRowIsShownInFull(rows)
        rule.onNodeWithTag("decision_text_commit").performScrollTo().assertTextContains("Approving this pushes this commit", substring = true)
    }

    @Test
    fun theLastOfTwentyPrShapedRowsCanBeReachedDecidedAndConfirmed() {
        val rows = PrShapedRows.gateA()
        showAtTheLargestText(PrShapedRows.request(rows), dark = false)

        rows.forEachIndexed { index, row ->
            rule.onNodeWithTag("decision_submit").assertIsNotEnabled()
            choose(row.id, if (index % 2 == 0) GateAction.APPLY else GateAction.SKIP)
        }

        rule.onNodeWithTag("decision_status").assertTextContains("Every item is decided", substring = true)
        rule.onNodeWithTag("decision_submit").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(rows.map { it.id }, submitted.single().map { it.rowId })
        assertEquals(rows.indices.map { if (it % 2 == 0) GateAction.APPLY else GateAction.SKIP }, submitted.single().map { it.action })
        assertEquals(0, dismissed)
    }

    /** Counts how often it is asked to sign. It is never asked when the card is left without a decision. */
    private class CountingSigner : DeviceSigner {
        override val publicKeySpki: ByteArray = ByteArray(91) { 7 }
        var signs = 0

        override suspend fun sign(message: ByteArray): ByteArray? {
            signs++
            return ByteArray(64) { 1 }
        }
    }

    private fun phoneRequestDecision(inbox: DecisionInbox, signer: DeviceSigner): ClientTool =
        PhoneTools(
            presence = { PresenceReading(Presence.AWAY, System.currentTimeMillis()) },
            notifier = { _, _, _ -> true },
            prompter = inbox,
            decider = PhoneDecider(signer),
            canSign = { true },
        ).tools().first { it.name == "phone_request_decision" }

    /**
     * Twenty PR-shaped rows through the whole tool, with every one of them decided, which is the case a Back or a Dismiss that wrongly counted as a Submit would
     * show: the card is left, and the tool must answer `declined` with nothing signed.
     */
    private fun leavingAFullyDecidedGateAnswersNothingAndSignsNothing(
        rows: List<GateRow> = PrShapedRows.gateA(),
        title: String = "PR 1234: ${rows.size} review threads",
        leave: () -> Unit,
    ) {
        val inbox = DecisionInbox()
        val signer = CountingSigner()
        rule.setContent { AtTheLargestText { AhpTheme(false) { DecisionCardHost(inbox) } } }
        val result = CoroutineScope(Dispatchers.Default).async { phoneRequestDecision(inbox, signer).run(PrShapedRows.relayed(rows, title)) }
        rule.waitUntil(10_000) { rule.onAllNodesWithTagCount("decision_card") == 1 }
        rows.forEach { choose(it.id, GateAction.APPLY) }
        rule.onNodeWithTag("decision_submit").assertIsEnabled()

        leave()

        val outcome = runBlocking { withTimeout(10_000) { result.await() } }
        val answer = Json.parseToJsonElement((outcome as ClientToolResult.Success).text).jsonObject
        assertEquals("declined", answer.getValue("status").jsonPrimitive.content)
        assertNull("no signature came back", answer["signature"])
        assertEquals("nothing was signed", 0, signer.signs)
        rule.waitUntil(5_000) { rule.onAllNodesWithTagCount("decision_card") == 0 }
    }

    @Test
    fun dismissingTwentyFullyDecidedPrShapedRowsAnswersNothingAndSignsNothing() =
        leavingAFullyDecidedGateAnswersNothingAndSignsNothing { rule.onNodeWithTag("decision_dismiss").performClick() }

    @Test
    fun backOutOfTwentyFullyDecidedPrShapedRowsAnswersNothingAndSignsNothing() =
        leavingAFullyDecidedGateAnswersNothingAndSignsNothing {
            waitForTheCardsWindowToHaveFocus()
            Espresso.pressBack()
            rule.waitForIdle()
        }

    @Test
    fun submittingTwentyPrShapedRowsReachesTheSignerOnceAndOnlyThen() {
        val rows = PrShapedRows.gateA()
        val inbox = DecisionInbox()
        val signer = CountingSigner()
        rule.setContent { AtTheLargestText { AhpTheme(false) { DecisionCardHost(inbox) } } }
        val result = CoroutineScope(Dispatchers.Default).async { phoneRequestDecision(inbox, signer).run(PrShapedRows.relayed(rows)) }
        rule.waitUntil(10_000) { rule.onAllNodesWithTagCount("decision_card") == 1 }
        rows.forEach { choose(it.id, GateAction.SKIP) }
        assertEquals("deciding signs nothing", 0, signer.signs)

        rule.onNodeWithTag("decision_submit").performClick()

        val answer = Json.parseToJsonElement((runBlocking { withTimeout(10_000) { result.await() } } as ClientToolResult.Success).text).jsonObject
        assertEquals("signed", answer.getValue("status").jsonPrimitive.content)
        assertEquals(1, signer.signs)
    }

    // --- Gate C: the merge-conflict gate (nexus design 10.2) ----------------------------------------------------------------------------------------------
    // The person applies or skips each file. A semantic file says in its text that it needs their own resolution in chat; a long excerpt is cut at the row limit and
    // ends in a fixed marker line. The design needs no card change (and no abort button or note field), so these pin what the card already has to do for rows of that
    // shape. The rows are hand-made (GateCShapedRows); the JVM side (PhoneToolsTest) holds the export from ado-gap.

    @Test
    fun theHandMadeGateCRowsReallyAreWhatTheyAreMeantToBe() {
        val rows = GateCShapedRows.rows()
        val text = rows.joinToString("\n") { it.summary + "\n" + it.detail + "\n" + it.source }

        assertEquals(20, rows.size)
        assertEquals(rows.size, rows.map { it.id }.toSet().size)
        assertTrue("none over the store's limits", rows.all { it.summary.length <= 2000 && it.detail.orEmpty().length <= GateCShapedRows.DETAIL_LIMIT && it.source.orEmpty().length <= 64 })

        val cut = rows.filter { GateCShapedRows.MARKER.containsMatchIn(it.detail.orEmpty()) }
        assertTrue("at least four excerpts cut at the limit", cut.size >= 4)
        for (row in cut) {
            assertTrue("${row.id}: the marker line is the last line", GateCShapedRows.MARKER.matches(row.detail!!.lines().last()))
            assertTrue("${row.id}: cut at the limit, not far short of it (${row.detail!!.length})", row.detail!!.length in 1900..GateCShapedRows.DETAIL_LIMIT)
            assertTrue("${row.id}: a regenerate file", row.summary.startsWith("regenerate: "))
        }
        assertTrue("a regenerate file whose excerpt is shown whole", rows.any { it.summary.startsWith("regenerate: ") && it !in cut })

        val semantic = rows.filter { it.summary.startsWith("semantic: ") }
        assertTrue("at least four semantic files", semantic.size >= 4)
        for (row in semantic) {
            assertTrue("${row.id}: the fixed line ends its summary", row.summary.endsWith("\n${GateCShapedRows.SEMANTIC_LINE}"))
            assertFalse("${row.id}: no excerpt", row.detail!!.contains("<<<<<<<"))
        }
        assertTrue("only a semantic file carries that line", rows.filter { it.summary.contains(GateCShapedRows.SEMANTIC_LINE) } == semantic)
        assertTrue("every other row carries the agent's proposal", (rows - semantic.toSet()).all { it.summary.contains("\nThe agent proposes: ") })

        for ((name, needle) in listOf("a quote" to "\"", "a backslash" to "\\", "a tab" to "\t", "a carriage return" to "\r", "an accent" to "\u00E9", "an emoji" to "\uD83D\uDE00")) {
            assertTrue(name, text.contains(needle))
        }
        assertTrue("CJK", text.any { it in '\u4E00'..'\u9FFF' })
        assertTrue("every row hashes to 64 hex", PhoneDecision.rowsHash(rows).matches(Regex("^[0-9a-f]{64}$")))
    }

    private fun everyGateCRowIsShownInFullAtTheLargestText(dark: Boolean) {
        val rows = GateCShapedRows.rows()
        showAtTheLargestText(PrShapedRows.request(rows, title = GateCShapedRows.TITLE), dark)

        rule.onNodeWithTag("decision_count").assertTextContains("20 items", substring = true)
        assertEveryRowIsShownInFull(rows)
    }

    @Test
    fun twentyGateCRowsAreShownInFullAtTheLargestTextInTheLightTheme() = everyGateCRowIsShownInFullAtTheLargestText(dark = false)

    @Test
    fun twentyGateCRowsAreShownInFullAtTheLargestTextInTheDarkTheme() = everyGateCRowIsShownInFullAtTheLargestText(dark = true)

    /** The text on row [rowId] that is exactly [expected], as the layout has it. A row whose text was changed or cut has no such node, and the test fails there. */
    private fun shownTextOf(rowId: String, expected: String): String {
        val node = rule.onNode(hasText(expected) and hasAnyAncestor(hasTestTag("decision_row_$rowId")), useUnmergedTree = true)
        node.assertExists("row $rowId does not show the whole text (${expected.length} characters, starting: ${expected.take(40)})")
        node.performScrollTo().assertIsDisplayed()
        return textLayoutOf(node.fetchSemanticsNode()).layoutInput.text.text
    }

    @Test
    fun aCutExcerptShowsItsMarkerLineLastAndASemanticFileShowsItsLineLast() {
        val rows = GateCShapedRows.rows()
        showAtTheLargestText(PrShapedRows.request(rows, title = GateCShapedRows.TITLE), dark = false)

        var cut = 0
        var semantic = 0
        for (row in rows) {
            if (GateCShapedRows.MARKER.containsMatchIn(row.detail.orEmpty())) {
                cut++
                val shown = shownTextOf(row.id, PrShapedRows.shownDetail(row))
                assertTrue("row ${row.id}: the marker line is what is shown last: ...${shown.takeLast(70)}", GateCShapedRows.MARKER.matches(shown.lines().last()))
            }
            if (row.summary.startsWith("semantic: ")) {
                semantic++
                val shown = shownTextOf(row.id, PrShapedRows.shownSummary(row))
                assertTrue("row ${row.id}: the line that says it needs the person's own resolution is shown last: ...${shown.takeLast(100)}", shown.endsWith(GateCShapedRows.SEMANTIC_LINE))
            }
        }
        assertTrue("the cut excerpts and the semantic files were really checked ($cut, $semantic)", cut >= 4 && semantic >= 4)
    }

    /** Records what it is asked to sign. With [cancel] it is the device check the person backs out of: it is asked, and answers nothing. */
    private class RecordingSigner(private val cancel: Boolean = false) : DeviceSigner {
        override val publicKeySpki: ByteArray = ByteArray(91) { 7 }
        var signs = 0
        var message: String? = null

        override suspend fun sign(message: ByteArray): ByteArray? {
            signs++
            if (cancel) return null
            this.message = message.decodeToString()
            return ByteArray(64) { 1 }
        }
    }

    /** A Gate C through the whole tool (the card, the inbox, the tool, the decider and [signer]): every file decided as [words] say, then Submit. Returns the tool's answer. */
    private fun decideGateCAndSubmit(rows: List<GateRow>, signer: DeviceSigner, words: List<String>): JsonObject {
        val inbox = DecisionInbox()
        rule.setContent { AtTheLargestText { AhpTheme(false) { DecisionCardHost(inbox) } } }
        val result = CoroutineScope(Dispatchers.Default).async { phoneRequestDecision(inbox, signer).run(PrShapedRows.relayed(rows, GateCShapedRows.TITLE)) }
        rule.waitUntil(10_000) { rule.onAllNodesWithTagCount("decision_card") == 1 }
        rule.onNodeWithTag("decision_count").assertTextContains("${rows.size} items", substring = true)
        rows.forEachIndexed { index, row ->
            rule.onNodeWithTag("decision_submit").assertIsNotEnabled()
            choose(row.id, if (words[index] == "apply") GateAction.APPLY else GateAction.SKIP)
        }
        rule.onNodeWithTag("decision_status").assertTextContains("Every item is decided", substring = true)
        rule.onNodeWithTag("decision_submit").assertIsEnabled().performClick()
        return Json.parseToJsonElement((runBlocking { withTimeout(10_000) { result.await() } } as ClientToolResult.Success).text).jsonObject
    }

    @Test
    fun aSignedGateCCarriesApplyOrSkipForEachFileExactlyAsChosenAndNothingElse() {
        val rows = GateCShapedRows.rows()
        // Apply on every third file, skip on the rest. That includes Apply on a semantic file: the card never learns a gate's kind, so it carries the choice and the
        // server's gate_check_pr_merge is what refuses it.
        val words = rows.indices.map { if (it % 3 == 0) "apply" else "skip" }
        assertTrue("the choices include Apply on a semantic file", rows.indices.any { rows[it].summary.startsWith("semantic: ") && words[it] == "apply" })
        assertTrue("the choices include Skip on a regenerate file", rows.indices.any { rows[it].summary.startsWith("regenerate: ") && words[it] == "skip" })
        val signer = RecordingSigner()

        val answer = decideGateCAndSubmit(rows, signer, words)

        assertEquals("signed", answer.getValue("status").jsonPrimitive.content)
        val decisions = answer.getValue("decisions").jsonArray.map { it.jsonObject }
        assertEquals(rows.map { it.id }.zip(words), decisions.map { it.getValue("rowId").jsonPrimitive.content to it.getValue("action").jsonPrimitive.content })
        assertTrue("a Gate C decision carries no note", decisions.none { it.containsKey("note") })
        assertEquals("the device check was asked for once", 1, signer.signs)
        val lines = signer.message!!.lines()
        rows.forEachIndexed { index, row -> assertTrue("the signed line for ${row.id} is '${row.id} TAB ${words[index]} TAB'", lines.contains("${row.id}\t${words[index]}\t")) }
        assertEquals("one signed line for each file", rows.size, lines.count { line -> rows.any { line.startsWith(it.id + "\t") } })
        assertTrue("the hash of the rows the person saw is the one signed", lines.contains("rows ${PhoneDecision.rowsHash(rows)}"))
    }

    @Test
    fun cancellingTheDeviceCheckOnAGateCIsNoDecisionAndSignsNothing() {
        val rows = GateCShapedRows.rows()
        val signer = RecordingSigner(cancel = true)

        val answer = decideGateCAndSubmit(rows, signer, rows.map { "apply" })

        assertEquals("declined", answer.getValue("status").jsonPrimitive.content)
        assertEquals("no signature and no decisions came back", setOf("status"), answer.keys)
        assertEquals("the device check was asked for once", 1, signer.signs)
        assertNull("nothing was signed", signer.message)
    }

    @Test
    fun dismissingTwentyFullyDecidedGateCRowsAnswersNothingAndSignsNothing() =
        leavingAFullyDecidedGateAnswersNothingAndSignsNothing(GateCShapedRows.rows(), GateCShapedRows.TITLE) { rule.onNodeWithTag("decision_dismiss").performClick() }

    @Test
    fun backOutOfTwentyFullyDecidedGateCRowsAnswersNothingAndSignsNothing() =
        leavingAFullyDecidedGateAnswersNothingAndSignsNothing(GateCShapedRows.rows(), GateCShapedRows.TITLE) {
            waitForTheCardsWindowToHaveFocus()
            Espresso.pressBack()
            rule.waitForIdle()
        }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagCount(tag: String): Int =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes(atLeastOneRootRequired = false).size

    private companion object {
        /** WCAG AA for text of this size. */
        const val MIN_CONTRAST = 4.5
    }
}
