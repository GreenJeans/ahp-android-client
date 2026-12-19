package dev.ahpclient.ui

import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.SessionSummary
import dev.ahpclient.app.HostRef
import dev.ahpclient.direct.DirectHost
import dev.ahpclient.state.ActivityState
import dev.ahpclient.state.ConnState
import dev.ahpclient.state.HostSessionEntry
import dev.ahpclient.state.Inbox
import dev.ahpclient.state.InboxItem
import dev.ahpclient.state.SessionFilter
import dev.ahpclient.state.SessionRow
import dev.ahpclient.tunnel.TunnelInfo
import dev.ahpclient.ui.theme.AhpTheme
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** "Show host on sessions": the Settings switch, and the host label on the side menu's rows and the inbox's cards. */
@RunWith(AndroidJUnit4::class)
class ShowHostOnSessionsUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val rig = HostRef.Tunnel(TunnelInfo("t-rig", "usw2", "rig", 6, 1, listOf(31546)))
    private val mac = HostRef.Direct(DirectHost("direct:2", "Mac", "ws://192.168.1.20:9191"))
    private val now = Instant.parse("2026-10-26T10:30:00Z")

    private fun summary(uri: String, title: String): SessionSummary =
        Ahp.json.decodeFromString(
            SessionSummary.serializer(),
            """{"resource":"$uri","provider":"copilotcli","title":"$title","status":32,"createdAt":"2026-10-20T10:00:00.000Z","modifiedAt":"2026-10-26T10:00:00.000Z"}""",
        )

    private val a = summary("ahp-session:/a", "Fix login")
    private val b = summary("ahp-session:/b", "Bench run")

    private fun drawer(entries: List<HostSessionEntry>, showHost: Boolean, filter: SessionFilter = SessionFilter.DEFAULT) {
        rule.setContent {
            AhpTheme {
                DrawerContent(
                    host = mac, connection = ConnState.Online, sessions = listOf(a), now = now, selected = null, showArchived = false,
                    onToggleArchived = {}, query = "", onQueryChange = {}, listState = rememberLazyListState(), manage = null,
                    onOpenHost = {}, onOpenSession = {}, onOpenSettings = {}, entries = entries, filter = filter, sessionsSeeded = true,
                    showHost = showHost,
                )
            }
        }
    }

    @Test
    fun offASingleHostsRowsNameNoHost() {
        drawer(listOf(HostSessionEntry(host = mac, summary = a)), showHost = false)
        rule.onAllNodesWithTag("session_row").assertCountEquals(1)
        rule.onAllNodesWithTag("row_host", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun offSeveralHostsRowsNameTheirHostAsBefore() {
        drawer(listOf(HostSessionEntry(host = mac, summary = a), HostSessionEntry(host = rig, summary = b)), showHost = false)
        rule.onAllNodesWithTag("row_host", useUnmergedTree = true).assertCountEquals(2)
    }

    @Test
    fun offCondensedRowsNameNoHostAsBefore() {
        drawer(listOf(HostSessionEntry(host = mac, summary = a), HostSessionEntry(host = rig, summary = b)), showHost = false, SessionFilter.DEFAULT.copy(condensed = true))
        rule.onAllNodesWithTag("row_host", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun onASingleHostsRowsNameTheHost() {
        drawer(listOf(HostSessionEntry(host = mac, summary = a)), showHost = true)
        rule.onNodeWithTag("row_host", useUnmergedTree = true).assertTextEquals("Mac")
    }

    @Test
    fun onCondensedRowsNameTheirHost() {
        drawer(listOf(HostSessionEntry(host = mac, summary = a), HostSessionEntry(host = rig, summary = b)), showHost = true, SessionFilter.DEFAULT.copy(condensed = true))
        rule.onAllNodesWithTag("row_host", useUnmergedTree = true).assertCountEquals(2)
    }

    private fun item(n: Int, state: ActivityState, host: String) = InboxItem(
        SessionRow(
            resource = "ahp-session:/s$n", title = "Session $n", subtitle = null, state = state, isRead = false, isArchived = false,
            whenText = "1h", chatCount = 1, hostId = "h$n", hostName = host,
        ),
        "stamp$n",
    )

    private val inbox = Inbox(listOf(item(1, ActivityState.NEEDS_INPUT, "rig")), listOf(item(2, ActivityState.IDLE, "Mac")))

    private fun inbox(showHost: Boolean) = rule.setContent {
        AhpTheme {
            InboxScreen(inbox = inbox, details = emptyMap(), onBack = {}, onOpen = {}, canDecide = false, onDecide = { _, _, _, _ -> error("unused") }, manage = null, showHost = showHost)
        }
    }

    @Test
    fun offTheInboxNamesNoHost() {
        inbox(showHost = false)
        rule.onAllNodesWithTag("inbox_host", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun onEachInboxCardNamesItsHost() {
        inbox(showHost = true)
        val labels = rule.onAllNodesWithTag("inbox_host", useUnmergedTree = true).fetchSemanticsNodes()
            .map { it.config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString { t -> t.text } }
        assertEquals(listOf("rig", "Mac"), labels)
    }

    @Test
    fun theSettingsSwitchIsOffByDefaultAndReportsATap() {
        val on = mutableStateOf(false)
        rule.setContent { AhpTheme { SettingsScreen({}, showHostOnSessions = on.value, onShowHostOnSessions = { on.value = it }) } }
        rule.onNodeWithTag("show_host_toggle").performScrollTo().assertIsOff().performClick()
        rule.onNodeWithTag("show_host_toggle").assertIsOn()
        assertEquals(true, on.value)
    }
}
