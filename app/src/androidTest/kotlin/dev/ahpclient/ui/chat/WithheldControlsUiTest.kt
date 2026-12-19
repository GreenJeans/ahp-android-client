package dev.ahpclient.ui.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.ToolCallState
import dev.ahpclient.app.WriteGate
import dev.ahpclient.app.WriteGatePointer
import dev.ahpclient.app.WriteGatePointer.Control
import dev.ahpclient.state.ActivityState
import dev.ahpclient.state.ConnState
import dev.ahpclient.state.InputRequestView
import dev.ahpclient.state.InteractResult
import dev.ahpclient.state.ToolState
import dev.ahpclient.state.Transcript
import dev.ahpclient.state.TranscriptItem
import dev.ahpclient.ui.theme.AhpTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** F1: a chat whose connection is read-only says, in place of each control it leaves out, which gate holds it back and where that opens. */
@RunWith(AndroidJUnit4::class)
class WithheldControlsUiTest {
    @get:Rule
    val rule = createComposeRule()

    private fun call(body: String): ToolCallState = Ahp.json.decodeFromString(ToolCallState.serializer(), "{$body}")

    private val waiting = TranscriptItem.Tool(
        "t1/c1", "Run in Terminal", "Run the tests", ToolState.WAITING_FOR_APPROVAL,
        call(""""status":"pending-confirmation","toolCallId":"c1","toolName":"run_in_terminal","displayName":"Run in Terminal","invocationMessage":"Run it","toolInput":"{}","confirmationTitle":"Run?","options":[]"""),
    )

    private val question = TranscriptItem.Question("q1", InputRequestView("Question", "Which season?"), answered = false, form = null)

    private val transcript = Transcript("Fix the build", ActivityState.NEEDS_INPUT, null, listOf(question, waiting), hasOlder = false)

    private val nothing: suspend () -> InteractResult = { InteractResult.NotAllowed }

    private val allowed = ChatActionsUi(
        running = false,
        send = { _, _, _, _ -> InteractResult.NotAllowed },
        steer = { _, _, _, _ -> InteractResult.NotAllowed },
        cancel = nothing,
        approve = { _, _ -> InteractResult.NotAllowed },
        deny = { _, _ -> InteractResult.NotAllowed },
        approveResult = { InteractResult.NotAllowed },
        denyResult = { InteractResult.NotAllowed },
        answer = { _, _ -> InteractResult.NotAllowed },
        saveDraft = { _, _, _ -> InteractResult.NotAllowed },
        decline = { InteractResult.NotAllowed },
        dismiss = { InteractResult.NotAllowed },
    )

    private fun show(actions: ChatActionsUi?, withheld: WriteGate?) = rule.setContent {
        AhpTheme { ChatScreen(transcript, null, false, null, ConnState.Online, {}, {}, {}, actions = actions, withheld = withheld) }
    }

    private fun assertPointers(gate: WriteGate) {
        rule.onNodeWithTag("composer_input").assertDoesNotExist()
        rule.onNodeWithTag("withheld_send", useUnmergedTree = true).assertIsDisplayed().assertTextEquals(WriteGatePointer.text(gate, Control.SEND))
        rule.onNodeWithTag("withheld_approve", useUnmergedTree = true).assertTextEquals(WriteGatePointer.text(gate, Control.APPROVE))
        rule.onNodeWithTag("withheld_answer", useUnmergedTree = true).assertTextEquals(WriteGatePointer.text(gate, Control.ANSWER))
    }

    @Test
    fun withActForMeOffEachMissingControlSaysToTurnItOn() {
        show(actions = null, withheld = WriteGate.CONSENT_OFF)

        assertPointers(WriteGate.CONSENT_OFF)
        rule.onNodeWithTag("withheld_send", useUnmergedTree = true).assertTextContains("Turn on Act for me", substring = true)
    }

    @Test
    fun withProLockedEachMissingControlSaysItNeedsPro() {
        show(actions = null, withheld = WriteGate.PRO_LOCKED)

        assertPointers(WriteGate.PRO_LOCKED)
        rule.onNodeWithTag("withheld_approve", useUnmergedTree = true).assertTextContains("Approve and deny need Pro", substring = true)
    }

    @Test
    fun whenTheControlsAreThereNothingIsPointedAt() {
        // Even handed a gate: with actions the controls are on screen, so there is nothing to explain.
        show(actions = allowed, withheld = WriteGate.CONSENT_OFF)

        rule.onNodeWithTag("composer_input").assertIsDisplayed()
        rule.onNodeWithTag("withheld_send", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag("withheld_approve", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun withNoGateNamedNothingIsGuessed() {
        show(actions = null, withheld = null)

        rule.onNodeWithTag("withheld_send", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag("withheld_approve", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag("withheld_answer", useUnmergedTree = true).assertDoesNotExist()
    }
}
