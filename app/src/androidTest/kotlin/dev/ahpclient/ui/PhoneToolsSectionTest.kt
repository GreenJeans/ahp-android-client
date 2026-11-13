package dev.ahpclient.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ahpclient.clienttools.PhoneSessionChoice
import dev.ahpclient.clienttools.PhoneToolsController
import dev.ahpclient.clienttools.Presence
import dev.ahpclient.phone.DeviceKeyStatus
import dev.ahpclient.phone.PairingInfo
import dev.ahpclient.ui.theme.AhpTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The "Phone tools" tile: off until turned on in a dialog that says what it allows, usable only with "Act for me" (and Pro, and Android 11), and, once on,
 * the person's presence, the decision key, and one switch per session (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, AC2 and M14).
 */
@RunWith(AndroidJUnit4::class)
class PhoneToolsSectionTest {
    @get:Rule
    val rule = createComposeRule()

    private class Seen {
        val allowed = mutableListOf<Boolean>()
        val presence = mutableListOf<Presence>()
        val picks = mutableListOf<Pair<String, Boolean>>()
        val copied = mutableListOf<String>()
        val shared = mutableListOf<String>()
        var madeKey = 0
    }

    private val seen = Seen()
    private val sessions = listOf(PhoneSessionChoice("ahp-session:/a", "Fix the build", "repo-a"), PhoneSessionChoice("ahp-session:/b", "Untitled session"))
    private val key = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEexample="
    private val ready = PhoneToolsController.PairingView(
        DeviceKeyStatus.READY,
        PairingInfo("0123456789abcdef0123456789abcdef", "0123 4567 89AB CDEF 0123 4567 89AB CDEF", key),
    )
    private val missing = PhoneToolsController.PairingView(DeviceKeyStatus.MISSING, null)

    private fun show(
        allowed: Boolean = false,
        supported: Boolean = true,
        acting: Boolean = true,
        pro: Boolean = true,
        notifications: Boolean = true,
        presence: Presence = Presence.AT_DESK,
        sessions: List<PhoneSessionChoice> = this.sessions,
        picked: Set<String> = emptySet(),
        pairing: PhoneToolsController.PairingView? = ready,
        updating: Boolean = false,
    ) {
        rule.setContent {
            var on by remember { mutableStateOf(allowed) }
            var where by remember { mutableStateOf(presence) }
            var chosen by remember { mutableStateOf(picked) }
            AhpTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    PhoneToolsSection(
                        PhoneToolsSettings(
                            allowed = on,
                            onAllowedChange = { seen.allowed += it; on = it },
                            supported = supported,
                            actingAllowed = acting,
                            notificationsAllowed = notifications,
                            presence = where,
                            onPresenceChange = { seen.presence += it; where = it },
                            sessions = sessions,
                            picked = chosen,
                            onPick = { uri, pick -> seen.picks += uri to pick; chosen = if (pick) chosen + uri else chosen - uri },
                            pairing = pairing,
                            onMakeKey = { seen.madeKey++ },
                            onCopyKey = { seen.copied += it },
                            onShareKey = { seen.shared += it },
                            listUpdating = updating,
                        ),
                        proUnlocked = pro,
                    )
                }
            }
        }
    }

    private fun click(tag: String) {
        rule.onNodeWithTag(tag).performScrollTo().performClick()
    }

    // --- the switch -------------------------------------------------------------------------------------------------

    @Test
    fun itIsOffAndOffersNothingBeneathIt() {
        show()

        rule.onNodeWithTag("phone_tools_toggle").assertIsOff().assertIsEnabled()
        rule.onNodeWithTag("phone_tools_hint").assertTextContains("no agent can use your phone", substring = true)
        rule.onNodeWithTag("phone_presence_section").assertDoesNotExist()
        rule.onNodeWithTag("phone_pair_section").assertDoesNotExist()
        rule.onNodeWithTag("phone_sessions_section").assertDoesNotExist()
        rule.onNodeWithTag("phone_session_ahp-session:/a").assertDoesNotExist()
    }

    @Test
    fun withoutActForMeItCannotBeTurnedOnAndSaysWhy() {
        show(acting = false)

        rule.onNodeWithTag("phone_tools_toggle").assertIsNotEnabled()
        rule.onNodeWithTag("phone_tools_hint").assertTextContains("Act for me", substring = true)
        click("phone_tools_toggle")

        rule.onNodeWithTag("phone_tools_dialog_text").assertDoesNotExist()
        assertEquals(emptyList<Boolean>(), seen.allowed)
    }

    @Test
    fun withoutProItCannotBeTurnedOnAndSaysWhy() {
        show(pro = false)

        rule.onNodeWithTag("phone_tools_toggle").assertIsNotEnabled()
        rule.onNodeWithTag("phone_tools_hint").assertTextContains("Requires Pro", substring = true)
    }

    @Test
    fun beforeAndroid11ItCannotBeTurnedOnAndSaysWhy() {
        show(supported = false)

        rule.onNodeWithTag("phone_tools_toggle").assertIsNotEnabled()
        rule.onNodeWithTag("phone_tools_hint").assertTextContains("Android 11", substring = true)
    }

    @Test
    fun turningItOnAsksFirstAndSaysWhatItAllows() {
        show()

        click("phone_tools_toggle")

        rule.onNodeWithTag("phone_tools_dialog_text").assertTextContains("notification", substring = true)
        rule.onNodeWithTag("phone_tools_dialog_text").assertTextContains("fingerprint, face or screen lock", substring = true)
        rule.onNodeWithTag("phone_tools_dialog_text").assertTextContains("short note, which an agent can read, that you are on a phone", substring = true)
        rule.onNodeWithTag("phone_tools_dialog_text").assertTextContains("Nothing is offered to a session until you switch it on", substring = true)
        rule.onNodeWithTag("phone_tools_dialog_text").assertTextContains("camera, microphone, location", substring = true)
        assertEquals("nothing changes until it is confirmed", emptyList<Boolean>(), seen.allowed)
        rule.onNodeWithTag("phone_tools_toggle").assertIsOff()
    }

    @Test
    fun cancellingTheDialogLeavesItOff() {
        show()

        click("phone_tools_toggle")
        rule.onNodeWithTag("phone_tools_cancel").performClick()

        assertEquals(emptyList<Boolean>(), seen.allowed)
        rule.onNodeWithTag("phone_tools_toggle").assertIsOff()
        rule.onNodeWithTag("phone_presence_section").assertDoesNotExist()
    }

    @Test
    fun confirmingTurnsItOnAndShowsWhatIsUnderIt() {
        show()

        click("phone_tools_toggle")
        rule.onNodeWithTag("phone_tools_confirm").performClick()

        assertEquals(listOf(true), seen.allowed)
        rule.onNodeWithTag("phone_tools_toggle").assertIsOn()
        rule.onNodeWithTag("phone_presence_section").assertExists()
        rule.onNodeWithTag("phone_pair_section").assertExists()
        rule.onNodeWithTag("phone_sessions_section").assertExists()
    }

    @Test
    fun turningItOffNeedsNoQuestion() {
        show(allowed = true)

        click("phone_tools_toggle")

        assertEquals(listOf(false), seen.allowed)
        rule.onNodeWithTag("phone_tools_toggle").assertIsOff()
        rule.onNodeWithTag("phone_tools_confirm").assertDoesNotExist()
        rule.onNodeWithTag("phone_sessions_section").assertDoesNotExist()
    }

    @Test
    fun blockedNotificationsAreSaidOnlyWhileItIsOn() {
        show(allowed = true, notifications = false)
        rule.onNodeWithTag("phone_tools_notifications").assertTextContains("blocked", substring = true)
    }

    @Test
    fun allowedNotificationsSayNothing() {
        show(allowed = true, notifications = true)
        rule.onNodeWithTag("phone_tools_notifications").assertDoesNotExist()
    }

    @Test
    fun blockedNotificationsAreNotMentionedWhileItIsOff() {
        show(allowed = false, notifications = false)
        rule.onNodeWithTag("phone_tools_notifications").assertDoesNotExist()
    }

    // --- presence ---------------------------------------------------------------------------------------------------

    @Test
    fun presenceIsAThreeWayChoiceAndTheSavedOneIsSelected() {
        show(allowed = true, presence = Presence.AWAY)

        rule.onNodeWithTag("phone_presence_at_desk").assertIsNotSelected()
        rule.onNodeWithTag("phone_presence_away").assertIsSelected()
        rule.onNodeWithTag("phone_presence_do_not_disturb").assertIsNotSelected()
    }

    @Test
    fun choosingWhereYouAreChangesIt() {
        show(allowed = true)

        click("phone_presence_away")
        click("phone_presence_do_not_disturb")
        click("phone_presence_at_desk")

        assertEquals(listOf(Presence.AWAY, Presence.DO_NOT_DISTURB, Presence.AT_DESK), seen.presence)
        rule.onNodeWithTag("phone_presence_at_desk").assertIsSelected()
        rule.onNodeWithTag("phone_presence_away").assertIsNotSelected()
    }

    @Test
    fun presenceIsOnlyWhatThePersonSays() {
        show(allowed = true)

        rule.onNodeWithTag("phone_presence_hint").assertTextContains("nothing on the phone is detected", substring = true)
    }

    // --- sessions ---------------------------------------------------------------------------------------------------

    @Test
    fun everySessionHasItsOwnSwitchAndNoneIsOnUntilPicked() {
        show(allowed = true)

        rule.onNodeWithTag("phone_session_ahp-session:/a").assertIsOff()
        rule.onNodeWithTag("phone_session_ahp-session:/b").assertIsOff()
        rule.onNodeWithTag("phone_sessions_hint").assertTextContains("None is picked until you pick it", substring = true)
    }

    @Test
    fun pickingAndUnpickingASessionIsReportedForThatSessionOnly() {
        show(allowed = true)

        click("phone_session_ahp-session:/a")
        rule.onNodeWithTag("phone_session_ahp-session:/a").assertIsOn()
        rule.onNodeWithTag("phone_session_ahp-session:/b").assertIsOff()
        click("phone_session_ahp-session:/a")

        assertEquals(listOf("ahp-session:/a" to true, "ahp-session:/a" to false), seen.picks)
        rule.onNodeWithTag("phone_session_ahp-session:/a").assertIsOff()
    }

    @Test
    fun aSessionAlreadyPickedIsShownOn() {
        show(allowed = true, picked = setOf("ahp-session:/b"))

        rule.onNodeWithTag("phone_session_ahp-session:/a").assertIsOff()
        rule.onNodeWithTag("phone_session_ahp-session:/b").assertIsOn()
    }

    @Test
    fun withNoSessionsItSaysSo() {
        show(allowed = true, sessions = emptyList())

        rule.onNodeWithTag("phone_sessions_empty").assertTextContains("no sessions", substring = true)
    }

    @Test
    fun whileTheListIsOnlyWhatWasSavedLastTimeNoSessionCanBePicked() {
        show(allowed = true, updating = true)

        rule.onNodeWithTag("phone_sessions_updating").assertTextContains("Waiting for the host", substring = true)
        rule.onNodeWithTag("phone_session_ahp-session:/a").assertDoesNotExist()
        rule.onNodeWithTag("phone_sessions_empty").assertDoesNotExist()
    }

    // --- the decision key -------------------------------------------------------------------------------------------

    @Test
    fun withNoKeyItOffersToMakeOneAndShowsNothingToPair() {
        show(allowed = true, pairing = missing)

        rule.onNodeWithTag("phone_pair_status").assertTextContains("Not paired", substring = true)
        rule.onNodeWithTag("phone_pair_fingerprint").assertDoesNotExist()
        rule.onNodeWithTag("phone_pair_key").assertDoesNotExist()
        click("phone_pair_make")

        assertEquals(1, seen.madeKey)
    }

    @Test
    fun aReadyKeyShowsItsFingerprintAndItsKeyAndHowToPairThem() {
        show(allowed = true)

        rule.onNodeWithTag("phone_pair_fingerprint").assertTextContains("0123 4567 89AB CDEF 0123 4567 89AB CDEF")
        rule.onNodeWithTag("phone_pair_key").assertTextContains(key)
        rule.onNodeWithTag("phone_pair_steps").assertTextContains("phone-pair.mjs", substring = true)
        rule.onNodeWithTag("phone_pair_steps").assertTextContains("last 8 characters", substring = true)
        rule.onNodeWithTag("phone_pair_make").assertDoesNotExist()
    }

    @Test
    fun copyAndShareGiveTheKeyExactly() {
        show(allowed = true)

        click("phone_pair_copy")
        click("phone_pair_share")

        assertEquals(listOf(key), seen.copied)
        assertEquals(listOf(key), seen.shared)
    }

    @Test
    fun makingANewKeyAsksFirstBecauseTheComputerMustBePairedAgain() {
        show(allowed = true)

        click("phone_pair_replace")
        rule.onNodeWithTag("phone_pair_replace_text").assertTextContains("pair the new key", substring = true)
        assertEquals(0, seen.madeKey)

        rule.onNodeWithTag("phone_pair_replace_cancel").performClick()
        assertEquals(0, seen.madeKey)

        click("phone_pair_replace")
        rule.onNodeWithTag("phone_pair_replace_confirm").performClick()
        assertEquals(1, seen.madeKey)
    }

    @Test
    fun aLostKeyIsSaidAndAnotherCanBeMade() {
        show(allowed = true, pairing = PhoneToolsController.PairingView(DeviceKeyStatus.INVALIDATED, null))

        rule.onNodeWithTag("phone_pair_status").assertTextContains("fingerprint or face was added", substring = true)
        click("phone_pair_make")

        assertEquals(1, seen.madeKey)
    }

    @Test
    fun onAPhoneThatCannotSignItSaysSoAndOffersNoKey() {
        show(allowed = true, pairing = PhoneToolsController.PairingView(DeviceKeyStatus.UNSUPPORTED, null))

        rule.onNodeWithTag("phone_pair_status").assertTextContains("Android 11", substring = true)
        rule.onNodeWithTag("phone_pair_make").assertDoesNotExist()
    }

    @Test
    fun beforeTheKeyStoreHasBeenReadItSaysItIsChecking() {
        show(allowed = true, pairing = null)

        rule.onNodeWithTag("phone_pair_status").assertTextContains("Checking", substring = true)
        rule.onNodeWithTag("phone_pair_make").assertDoesNotExist()
    }

    @Test
    fun whyAKeyCouldNotBeMadeIsShown() {
        show(allowed = true, pairing = PhoneToolsController.PairingView(DeviceKeyStatus.MISSING, null, error = "is a screen lock set?"))

        rule.onNodeWithTag("phone_pair_error").assertTextContains("screen lock", substring = true)
    }
}
