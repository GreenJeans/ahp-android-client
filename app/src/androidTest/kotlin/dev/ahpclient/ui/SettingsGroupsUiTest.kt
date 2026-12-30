package dev.ahpclient.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ahpclient.app.HostAlertRow
import dev.ahpclient.app.HostCatalog
import dev.ahpclient.app.HostList
import dev.ahpclient.app.HostRef
import dev.ahpclient.app.SettingsGroup
import dev.ahpclient.push.PushToggleView
import dev.ahpclient.state.ConnState
import dev.ahpclient.tunnel.TunnelInfo
import dev.ahpclient.ui.theme.AhpTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Settings grouped by task, and the per-host notification switches on the host's own card and nowhere else. */
@RunWith(AndroidJUnit4::class)
class SettingsGroupsUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val pushOn = PushToggleView(checked = true, enabled = true, hint = "On.")
    private val pushOff = PushToggleView(checked = false, enabled = true, hint = "Off.")

    private fun SemanticsNodeInteraction.assertTouchTargetAtLeast(minimum: Dp): SemanticsNodeInteraction {
        val bounds = fetchSemanticsNode().touchBoundsInRoot
        val minimumPx = with(rule.density) { minimum.toPx() }
        assertTrue("touch target is ${bounds.width} x ${bounds.height} px, smaller than $minimum", bounds.height + 0.5f >= minimumPx && bounds.width + 0.5f >= minimumPx)
        return this
    }

    private fun show(content: @Composable () -> Unit) = rule.setContent { AhpTheme { Column(Modifier.verticalScroll(rememberScrollState())) { content() } } }

    private fun top(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().positionInRoot.y

    // ---- the groups -------------------------------------------------------------------------------------------

    @Test
    fun theFiveGroupsAreShownInTheRuledOrderAndEachSettingIsUnderItsOwn() {
        rule.setContent { AhpTheme { SettingsScreen({}, signedIn = true) } }

        val groups = SettingsGroup.entries.map { "settings_group_${it.name.lowercase()}" }
        SettingsGroup.entries.forEachIndexed { index, group -> rule.onNodeWithTag(groups[index]).assertTextEquals(group.title) }
        val tops = groups.map(::top)
        assertEquals(tops.sorted(), tops)
        val members = listOf(
            listOf("notifications_note"),
            listOf("github_section", "no_direct_hosts"),
            listOf("theme_section", "keep_awake_toggle", "show_host_toggle"),
            listOf("quick_reply_row", "interaction_toggle", "management_toggle"),
            listOf("about_button", "feedback_button"),
        )
        members.forEachIndexed { index, tags ->
            tags.forEach { tag ->
                val at = top(tag)
                assertTrue("$tag is above its group", at > tops[index])
                if (index < tops.lastIndex) assertTrue("$tag is below the next group", at < tops[index + 1])
            }
        }
    }

    @Test
    fun theHostSwitchesAreNotInSettings() {
        rule.setContent { AhpTheme { SettingsScreen({}, hostAlerts = listOf(HostAlertRow("t", "dev-box", "Push on · Monitored"))) } }

        listOf("push_toggle", "monitor_toggle", "finished_all_toggle").forEach { rule.onAllNodesWithTag(it).assertCountEquals(0) }
    }

    @Test
    fun theNotificationsGroupListsTheHostsAndLeadsToThem() {
        var opened = 0
        rule.setContent {
            AhpTheme { SettingsScreen({}, hostAlerts = listOf(HostAlertRow("t", "dev-box", "Monitored"), HostAlertRow("u", "build-box", "All off")), onOpenHosts = { opened++ }) }
        }

        rule.onNodeWithTag("host_alerts_t").assertIsDisplayed().assertTextContains("dev-box").assertTextContains("Monitored").assertTouchTargetAtLeast(48.dp).performClick()
        rule.onNodeWithTag("host_alerts_u").assertTextContains("All off")
        assertEquals(1, opened)
        rule.onNodeWithTag("notifications_blocked").assertDoesNotExist()
    }

    @Test
    fun withNoHostsOrBlockedNotificationsTheGroupSaysSo() {
        rule.setContent { AhpTheme { SettingsScreen({}, notificationsAllowed = false) } }

        rule.onNodeWithTag("notifications_blocked").assertIsDisplayed()
        rule.onNodeWithTag("notifications_note").assertTextContains("No hosts yet", substring = true)
    }

    // ---- the host's switches ----------------------------------------------------------------------------------

    @Test
    fun aHostsSwitchesAreInItsOwnCardAndReportForThatHost() {
        val first = HostRef.Tunnel(TunnelInfo("t", "usw2", "dev-box", 6, 1, emptyList()))
        val second = HostRef.Tunnel(TunnelInfo("u", "usw2", "build-box", 6, 1, emptyList()))
        val changes = mutableListOf<String>()
        rule.setContent {
            AhpTheme {
                HostSheet(
                    HostCatalog(HostList.Empty), first, ConnState.Online, {}, {}, {}, {}, {},
                    connectedHosts = listOf(first to ConnState.Online, second to ConnState.Online),
                    onConnectHost = { changes += "focus ${it.id}" },
                    onDisconnectHost = {},
                    hostControls = { host ->
                        HostAlertControls(
                            monitoring = host.id == "t", { changes += "monitor ${host.id} $it" },
                            finishedAll = false, { changes += "finished ${host.id} $it" },
                            shown = host.id == "t", push = pushOff, onPush = { changes += "push ${host.id} $it" },
                        )
                    },
                )
            }
        }

        val inCard = hasAnyAncestor(hasTestTag("connected_host"))
        listOf("push_toggle", "monitor_toggle", "finished_all_toggle").forEach { tag ->
            rule.onAllNodes(hasTestTag(tag)).assertCountEquals(2)
            rule.onAllNodes(hasTestTag(tag) and inCard).assertCountEquals(2)
        }
        rule.onAllNodesWithTag("monitor_toggle")[0].performScrollTo().assertIsOn()
        rule.onAllNodesWithTag("monitor_toggle")[1].performScrollTo().assertIsOff().performClick()
        rule.onAllNodesWithTag("finished_all_toggle")[1].performScrollTo().performClick()
        rule.onAllNodesWithTag("push_toggle")[0].performScrollTo().performClick()
        assertEquals(listOf("monitor u true", "finished u true", "push t true"), changes)
    }

    @Test
    fun theFinishedAlertSwitchIsOffByDefaultAndTurnsOnWithAFullWidthTouchTarget() {
        val changes = mutableListOf<Boolean>()
        show { HostAlertControls(monitoring = true, {}, finishedAll = false, { changes += it }) }

        rule.onNodeWithTag("finished_all_toggle").performScrollTo().assertIsOff().assertTouchTargetAtLeast(48.dp).performClick()

        assertEquals(listOf(true), changes)
        rule.onNodeWithTag("finished_all_hint").assertTextContains("Off", substring = true)
    }

    @Test
    fun anOnFinishedAlertTurnsOffAndSaysWhatItDoes() {
        val changes = mutableListOf<Boolean>()
        show { HostAlertControls(monitoring = true, {}, finishedAll = true, { changes += it }) }

        rule.onNodeWithTag("finished_all_toggle").performScrollTo().assertIsOn().performClick()

        assertEquals(listOf(false), changes)
        rule.onNodeWithTag("finished_all_hint").assertTextContains("told when a session stops", substring = true)
    }

    @Test
    fun theFinishedAlertSaysItNeedsMonitoringOrPushWhenBothAreOff() {
        show { HostAlertControls(monitoring = false, {}, finishedAll = true, {}) }

        rule.onNodeWithTag("finished_all_hint").performScrollTo().assertTextContains("needs Monitor in background", substring = true)
    }

    @Test
    fun theFinishedAlertIsHeardByPushAlone() {
        show { HostAlertControls(monitoring = false, {}, finishedAll = true, {}, push = pushOn) }

        rule.onNodeWithTag("finished_all_hint").performScrollTo().assertTextContains("told when a session stops", substring = true)
    }

    @Test
    fun theMonitorSwitchIsOffByDefaultAndTurnsOnWithAFullWidthTouchTarget() {
        val changes = mutableListOf<Boolean>()
        show { HostAlertControls(monitoring = false, { changes += it }, finishedAll = false, {}) }

        rule.onNodeWithTag("monitor_toggle").assertIsOff().assertTouchTargetAtLeast(48.dp).performClick()

        assertEquals(listOf(true), changes)
        rule.onNodeWithTag("monitor_hint").assertTextContains("Off", substring = true)
    }

    @Test
    fun anEnabledMonitorTurnsOffAndSaysWhatItDoes() {
        val changes = mutableListOf<Boolean>()
        show { HostAlertControls(monitoring = true, { changes += it }, finishedAll = false, {}) }

        rule.onNodeWithTag("monitor_toggle").assertIsOn().performClick()

        assertEquals(listOf(false), changes)
        rule.onNodeWithTag("monitor_hint").assertTextContains("notifies you when a session needs you", substring = true)
    }

    @Test
    fun blockedNotificationsAreStatedSoTheUserKnowsTheyWillNotBeTold() {
        show { HostAlertControls(monitoring = true, {}, finishedAll = false, {}, notificationsAllowed = false) }

        rule.onNodeWithTag("monitor_hint").assertTextContains("notifications are blocked", substring = true)
    }

    @Test
    fun withoutProTheSwitchesAreDisabledAndSayWhy() {
        show { HostAlertControls(monitoring = false, {}, finishedAll = false, {}, proUnlocked = false) }

        rule.onNodeWithTag("monitor_toggle").assertIsNotEnabled()
        rule.onNodeWithTag("finished_all_toggle").assertIsNotEnabled()
        rule.onNodeWithTag("monitor_hint").assertTextContains("Requires Pro.")
        rule.onNodeWithTag("push_toggle").assertDoesNotExist()
    }

    @Test
    fun thePushRowSaysWhenAPushLastArrivedWhileItIsOn() {
        show { HostAlertControls(monitoring = false, {}, finishedAll = false, {}, push = pushOn, lastPush = "Last push arrived 3h ago.") }

        rule.onNodeWithTag("push_last_arrived").assertIsDisplayed().assertTextEquals("Last push arrived 3h ago.")
    }

    @Test
    fun aPushSwitchThatIsOffSaysNothingOfArrivals() {
        show { HostAlertControls(monitoring = false, {}, finishedAll = false, {}, push = pushOff, lastPush = "Last push arrived 3h ago.") }

        rule.onNodeWithTag("push_last_arrived").assertDoesNotExist()
    }
}
