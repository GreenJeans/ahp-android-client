package dev.ahpclient.ui

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ahpclient.state.DispatchOutcome
import dev.ahpclient.state.MasterSwitchBlock
import dev.ahpclient.state.MasterSwitchMessages
import dev.ahpclient.state.MasterSwitchView
import dev.ahpclient.state.RootWriteResult
import dev.ahpclient.ui.theme.AhpTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The automations master switch on a host's card: hidden when not offered, a host-wide confirm before any write, and read-only over relay. */
@RunWith(AndroidJUnit4::class)
class MasterSwitchUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val sent = mutableListOf<Boolean>()

    private fun show(view: MasterSwitchView, answer: RootWriteResult = RootWriteResult.Done) = rule.setContent {
        AhpTheme { MasterSwitchControl("direct:studio", "Studio Mac", view) { confirmation -> sent += confirmation.enabled; answer } }
    }

    @Test
    fun hiddenDrawsNothing() {
        show(MasterSwitchView.Hidden)
        rule.onNodeWithTag("master_switch").assertDoesNotExist()
    }

    @Test
    fun aFlipIsSentOnlyAfterTheHostWideConfirmNamingTheHost() {
        show(MasterSwitchView.Shown(on = true, writable = true, block = null))

        rule.onNodeWithTag("master_switch_toggle").performClick()
        rule.onNodeWithText("Turn off automations on Studio Mac?").assertExists()
        rule.onNodeWithText("Runs already going will finish", substring = true).assertExists()
        assertTrue("nothing is sent before the confirm", sent.isEmpty())

        rule.onNodeWithTag("master_switch_confirm").performClick()
        rule.waitForIdle()
        assertEquals(listOf(false), sent)
    }

    @Test
    fun keepingItSendsNothing() {
        show(MasterSwitchView.Shown(on = false, writable = true, block = null))

        rule.onNodeWithTag("master_switch_toggle").performClick()
        rule.onNodeWithTag("master_switch_keep").performClick()
        rule.waitForIdle()
        assertTrue(sent.isEmpty())
        rule.onNodeWithTag("master_switch_toggle").assertIsOff()
    }

    @Test
    fun overRelayItIsShownDisabledWithTheReason() {
        show(MasterSwitchView.Shown(on = true, writable = false, block = MasterSwitchBlock.RELAY_READ_ONLY))

        rule.onNodeWithTag("master_switch_toggle").assertIsOn().assertIsNotEnabled()
        rule.onNodeWithText(MasterSwitchMessages.RELAY_READ_ONLY).assertExists()
        rule.onNodeWithTag("master_switch_toggle").performClick()
        rule.onNodeWithTag("master_switch_confirm_dialog").assertDoesNotExist()
    }

    @Test
    fun aRejectionIsSaidAndTheSwitchKeepsTheHostsValue() {
        show(MasterSwitchView.Shown(on = false, writable = true, block = null), RootWriteResult.Unconfirmed(DispatchOutcome.Rejected("no")))

        rule.onNodeWithTag("master_switch_toggle").performClick()
        rule.onNodeWithTag("master_switch_confirm").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("master_switch_notice").assertExists()
        rule.onNodeWithTag("master_switch_toggle").assertIsOff()
    }
}
