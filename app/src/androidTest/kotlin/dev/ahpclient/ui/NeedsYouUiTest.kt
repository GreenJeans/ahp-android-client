package dev.ahpclient.ui

import android.os.Build
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.SessionSummary
import dev.ahpclient.app.HostRef
import dev.ahpclient.direct.DirectHost
import dev.ahpclient.state.ConnState
import dev.ahpclient.state.HostSessionEntry
import dev.ahpclient.state.NeedsYouCopy
import dev.ahpclient.state.SessionFilter
import dev.ahpclient.tunnel.TunnelInfo
import dev.ahpclient.ui.theme.AhpTheme
import java.time.Instant
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The needs-you line at the head of the sessions list, and the waiting-only filter it opens. */
@RunWith(AndroidJUnit4::class)
class NeedsYouUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val tunnel = TunnelInfo("t-online", "usw2", "dev-box", 6, 1, listOf(31546))
    private val host = HostRef.Tunnel(tunnel)
    private val laptop = HostRef.Direct(DirectHost("direct:2", "Laptop", "ws://192.168.1.20:9187"))
    private val now = Instant.parse("2026-10-26T10:30:00Z")

    private fun summary(uri: String, title: String, status: Int, modified: String = "2026-10-26T10:00:00.000Z"): SessionSummary =
        Ahp.json.decodeFromString(
            SessionSummary.serializer(),
            """{"resource":"$uri","provider":"copilotcli","title":"$title","status":$status,"createdAt":"2026-10-20T10:00:00.000Z","modifiedAt":"$modified"}""",
        )

    // 56 = INPUT_NEEDED | IS_READ, 40 = IN_PROGRESS | IS_READ, 32 = idle and read.
    private val waitingA = summary("ahp-session:/a", "Waiting A", 56)
    private val waitingB = summary("ahp-session:/b", "Waiting B", 56, "2026-10-26T10:05:00.000Z")
    private val working = summary("ahp-session:/k", "Working", 40, "2026-10-26T10:25:00.000Z")
    private val done = summary("ahp-session:/d", "Done", 32, "2026-10-26T09:00:00.000Z")

    private fun answered(session: SessionSummary) = session.copy(status = working.status)

    private val sessions = mutableStateOf(listOf(waitingA, waitingB, working, done))
    private val connection = mutableStateOf<ConnState>(ConnState.Online)
    private val seeded = mutableStateOf(true)
    private val entries = mutableStateOf<List<HostSessionEntry>>(emptyList())
    private val filter = mutableStateOf(SessionFilter.DEFAULT)
    private val dark = mutableStateOf(false)

    private fun show() {
        rule.setContent {
            AhpTheme(dark.value) {
                DrawerContent(
                    host = host,
                    connection = connection.value,
                    sessions = sessions.value,
                    now = now,
                    selected = null,
                    showArchived = false,
                    onToggleArchived = {},
                    query = "",
                    onQueryChange = {},
                    listState = rememberLazyListState(),
                    manage = null,
                    onOpenHost = {},
                    onOpenSession = {},
                    onOpenSettings = {},
                    entries = entries.value,
                    filter = filter.value,
                    onFilterChange = { filter.value = it },
                    sessionsSeeded = seeded.value,
                )
            }
        }
    }

    private fun line() = rule.onNodeWithTag("needs_you_line", useUnmergedTree = false)

    @Test
    fun tappingTheLineFiltersToWaitingSessionsAndTheChipRestoresTheList() {
        show()
        rule.onAllNodesWithTag("session_row").assertCountEquals(4)
        rule.onNodeWithTag("needs_you_clear").assertDoesNotExist()

        line().assertHasClickAction().performClick()

        rule.onAllNodesWithTag("session_row").assertCountEquals(2)
        rule.onNodeWithText("Waiting A").assertIsDisplayed()
        rule.onNodeWithText("Waiting B").assertIsDisplayed()
        rule.onNodeWithText("Working").assertDoesNotExist()
        rule.onNodeWithTag("needs_you_clear").assertIsDisplayed()

        rule.onNodeWithTag("needs_you_clear").performClick()

        rule.onAllNodesWithTag("session_row").assertCountEquals(4)
        rule.onNodeWithTag("needs_you_clear").assertDoesNotExist()
    }

    @Test
    fun answeringASessionDropsItsRowFromTheFilteredListLive() {
        show()
        line().performClick()
        rule.onAllNodesWithTag("session_row").assertCountEquals(2)

        sessions.value = listOf(answered(waitingA), waitingB, working, done)
        rule.waitForIdle()

        rule.onAllNodesWithTag("session_row").assertCountEquals(1)
        rule.onNodeWithText("Waiting A").assertDoesNotExist()
        rule.onNodeWithText("Waiting B").assertIsDisplayed()
        rule.onNodeWithText(NeedsYouCopy.line(1, "dev-box"), substring = true).assertIsDisplayed()

        sessions.value = listOf(answered(waitingA), answered(waitingB), working, done)
        rule.waitForIdle()

        rule.onAllNodesWithTag("session_row").assertCountEquals(0)
        rule.onNodeWithText(NeedsYouCopy.FILTER_EMPTY).assertIsDisplayed()
        line().assertTextEquals(NeedsYouCopy.line(0, "dev-box"))
        // The chip stays, so the full list is one tap away.
        rule.onNodeWithTag("needs_you_clear").performClick()
        rule.onAllNodesWithTag("session_row").assertCountEquals(4)
    }

    @Test
    fun aNewlyWaitingSessionJoinsTheFilteredListLive() {
        show()
        line().performClick()
        rule.onAllNodesWithTag("session_row").assertCountEquals(2)

        sessions.value = listOf(waitingA, waitingB, working.copy(status = waitingA.status), done)
        rule.waitForIdle()

        rule.onAllNodesWithTag("session_row").assertCountEquals(3)
    }

    @Test
    fun theLineNamesTheHostAndCountsOnlyItsOwnSessions() {
        // Another connected host's waiting session is in the merged list, but not in this host's count or its filtered list.
        entries.value = listOf(waitingA, waitingB, working, done).map { HostSessionEntry(host, it) } +
            HostSessionEntry(laptop, summary("ahp-session:/other", "Other host waiting", 56))
        show()

        line().assertTextEquals(NeedsYouCopy.line(2, "dev-box"))
        line().performClick()

        rule.onAllNodesWithTag("session_row").assertCountEquals(2)
        rule.onNodeWithText("Other host waiting").assertDoesNotExist()
    }

    @Test
    fun aSavedFacetDoesNotHideAWaitingSessionWhileFiltering() {
        filter.value = SessionFilter.DEFAULT.copy(providers = setOf("claude"))
        show()
        rule.onAllNodesWithTag("session_row").assertCountEquals(0)

        line().performClick()

        rule.onAllNodesWithTag("session_row").assertCountEquals(2)
    }

    @Test
    fun zeroWaitingIsAQuietLineThatCannotBeTapped() {
        sessions.value = listOf(working, done)
        show()

        line().assertTextEquals(NeedsYouCopy.line(0, "dev-box")).assertHasNoClickAction()
    }

    @Test
    fun nothingIsShownBeforeTheListHasSeeded() {
        seeded.value = false
        show()
        line().assertDoesNotExist()

        seeded.value = true
        rule.waitForIdle()
        line().assertTextEquals(NeedsYouCopy.line(2, "dev-box"))
    }

    @Test
    fun nothingIsShownWhileNotOnline() {
        listOf(ConnState.Connecting, ConnState.Reconnecting(1, null), ConnState.WaitingForNetwork, ConnState.Stopped).forEach { state ->
            connection.value = state
            if (state == ConnState.Connecting) show() else rule.waitForIdle()
            line().assertDoesNotExist()
        }
        sessions.value = emptyList()
        rule.waitForIdle()
        line().assertDoesNotExist()

        connection.value = ConnState.Online
        rule.waitForIdle()
        line().assertTextEquals(NeedsYouCopy.line(0, "dev-box"))
    }

    @Test
    fun theLineAndTheClearChipPassAccessibilityInBothThemes() {
        assumeTrue("Compose accessibility checks need API 34 or newer", Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        rule.enableAccessibilityChecks()
        show()
        line().performClick()
        listOf(false, true).forEach { theme ->
            dark.value = theme
            rule.waitForIdle()
            rule.onRoot().tryPerformAccessibilityChecks()
        }
        // The quiet line too.
        sessions.value = listOf(working, done)
        listOf(false, true).forEach { theme ->
            dark.value = theme
            rule.waitForIdle()
            rule.onRoot().tryPerformAccessibilityChecks()
        }
    }
}
