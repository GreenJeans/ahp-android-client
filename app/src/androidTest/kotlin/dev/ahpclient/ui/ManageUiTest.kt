package dev.ahpclient.ui

import dev.ahpclient.app.HostRef
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.compose.ui.unit.dp
import dev.ahpclient.state.ChatRow
import dev.ahpclient.state.ConfigCompletions
import dev.ahpclient.state.ConfigField
import dev.ahpclient.state.ConfigOffer
import dev.ahpclient.state.ConfigOption
import dev.ahpclient.state.ConfigPick
import dev.ahpclient.state.ConnState
import dev.ahpclient.state.ManageResult
import dev.ahpclient.state.SessionConfigForm
import dev.ahpclient.state.SessionDetail
import dev.ahpclient.state.SessionPhase
import dev.ahpclient.tunnel.TunnelInfo
import dev.ahpclient.state.FinishedWatch
import dev.ahpclient.ui.theme.AhpTheme
import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.SessionState
import com.microsoft.agenthostprotocol.generated.SessionSummary
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Looking after sessions from the phone: the switch, the drawer's New session button, and the buttons on one session. The new-session page is in NewSessionScreenTest. */
@RunWith(AndroidJUnit4::class)
class ManageUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val now = Instant.parse("2026-10-26T10:30:00Z")
    private val uri = "ahp-session:/s1"

    private class Calls {
        val read = mutableListOf<Pair<String, Boolean>>()
        val archived = mutableListOf<Pair<String, Boolean>>()
        val chats = mutableListOf<String>()
        val sessions = mutableListOf<Pair<String, String?>>()
        val sessionPicks = mutableListOf<Map<String, ConfigPick>>()
        val asked = mutableListOf<Triple<String, String?, Map<String, ConfigPick>>>()
        var offer: suspend (provider: String, folder: String?, picks: Map<String, ConfigPick>) -> ConfigOffer = { _, _, _ -> ConfigOffer.NoSettings }
        val completionAsks = mutableListOf<Pair<String, String>>()
        var complete: (property: String, query: String) -> ConfigCompletions = { _, _ -> ConfigCompletions.SeedsOnly }
        val disposedSessions = mutableListOf<String>()
        val disposedChats = mutableListOf<Pair<String, String>>()
        val renamed = mutableListOf<Pair<String, String>>()
        val chatRead = mutableListOf<Triple<String, String, Boolean>>()
        val chatArchived = mutableListOf<Triple<String, String, Boolean>>()
        var result: ManageResult = ManageResult.Done()
        var created: String? = null
    }

    private fun actions(
        calls: Calls,
        agents: List<AgentOption> = listOf(AgentOption("copilotcli", "Copilot"), AgentOption("claude", "Claude")),
        folders: List<String> = listOf("file:///work/a", "file:///work/b"),
    ) = ManageActionsUi(
        agents = agents,
        folders = folders,
        setRead = { u, r -> calls.read += u to r; calls.result },
        setArchived = { u, a -> calls.archived += u to a; calls.result },
        newChat = { calls.chats += it; calls.result },
        newSession = { p, f, picks ->
            calls.sessions += p to f
            calls.sessionPicks += picks
            if (calls.result is ManageResult.Done) ManageResult.Done(calls.created) else calls.result
        },
        disposeSession = { calls.disposedSessions += it; calls.result },
        disposeChat = { s, c -> calls.disposedChats += s to c; calls.result },
        sessionSettings = { p, f, picks -> calls.asked += Triple(p, f, picks); calls.offer(p, f, picks) },
        settingCompletions = { _, _, _, property, query -> calls.completionAsks += property to query; calls.complete(property, query) },
        setTitle = { s, t -> calls.renamed += s to t; calls.result },
        setChatRead = { s, c, r -> calls.chatRead += Triple(s, c, r); calls.result },
        setChatArchived = { s, c, a -> calls.chatArchived += Triple(s, c, a); calls.result },
    )

    private fun detail(read: Boolean = false, archived: Boolean = false, phase: SessionPhase = SessionPhase.READY) = SessionDetail(
        title = "Fix the build", state = dev.ahpclient.state.ActivityState.IDLE, provider = "copilotcli", activity = null, project = null,
        workingDirectories = emptyList(), chats = emptyList(), inputNeeded = emptyList(), isArchived = archived, isRead = read, phase = phase,
    )

    // ---- the switch -------------------------------------------------------------------------------------------

    private val changes = mutableListOf<Boolean>()

    private fun showToggle(initial: Boolean, available: Boolean = true) {
        var allowed by mutableStateOf(initial)
        rule.setContent { AhpTheme { ManagementToggle(allowed, available, { changes += it; allowed = it }) } }
    }

    @Test
    fun theSwitchIsOffAndSaysNothingCanBeStartedArchivedOrRemoved() {
        showToggle(initial = false)

        rule.onNodeWithTag("management_toggle").assertIsOff()
        rule.onNodeWithTag("management_hint").assertTextContains("no starting, archiving or removing", substring = true)
    }

    @Test
    fun turningItOnAsksFirstAndChangesNothingUntilConfirmed() {
        showToggle(initial = false)

        rule.onNodeWithTag("management_toggle").performClick()
        rule.onNodeWithTag("management_dialog_text").assertIsDisplayed().assertTextContains("cannot be undone", substring = true)
        assertEquals(emptyList<Boolean>(), changes)

        rule.onNodeWithTag("management_cancel").performClick()
        rule.onNodeWithTag("management_dialog_text").assertDoesNotExist()
        assertEquals(emptyList<Boolean>(), changes)

        rule.onNodeWithTag("management_toggle").performClick()
        rule.onNodeWithTag("management_confirm").performClick()
        assertEquals(listOf(true), changes)
        rule.onNodeWithTag("management_toggle").assertIsOn()
    }

    @Test
    fun turningItOffNeedsNoQuestion() {
        showToggle(initial = true)

        rule.onNodeWithTag("management_toggle").performClick()

        assertEquals(listOf(false), changes)
        rule.onNodeWithTag("management_dialog_text").assertDoesNotExist()
    }

    @Test
    fun withoutActingForTheUserTheSwitchCannotBeUsedAndSaysWhy() {
        showToggle(initial = false, available = false)

        rule.onNodeWithTag("management_toggle").assertIsNotEnabled()
        rule.onNodeWithTag("management_hint").assertTextContains("Act for me", substring = true)
        rule.onNodeWithTag("management_toggle").performClick()

        rule.onNodeWithTag("management_dialog_text").assertDoesNotExist()
        assertEquals(emptyList<Boolean>(), changes)
    }

    // ---- one session ------------------------------------------------------------------------------------------

    private fun showBar(calls: Calls, detail: SessionDetail = detail(), onRemoved: () -> Unit = {}, shownChat: ChatRow? = null) {
        rule.setContent {
            var notice by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
            AhpTheme {
                androidx.compose.foundation.layout.Column {
                    SessionMenu(detail, uri, actions(calls), shownChat, onShowDetails = {}, onNotice = { notice = it }, onChatCreated = {}, onRemoved = onRemoved)
                    ManageNotice(notice, "manage_notice")
                }
            }
        }
    }

    private fun openMenu() {
        rule.onNodeWithTag("session_menu").performClick()
        rule.waitForIdle()
    }

    // ---- alert when done ---------------------------------------------------------------------------------------

    private fun showAlertMenu(alerts: FinishedAlertsUi?, detail: SessionDetail = detail(), manage: ManageActionsUi? = null) {
        rule.setContent {
            var notice by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
            AhpTheme {
                androidx.compose.foundation.layout.Column {
                    SessionMenu(detail, uri, manage, null, onShowDetails = {}, onNotice = { notice = it }, onChatCreated = {}, onRemoved = {}, alerts = alerts)
                    ManageNotice(notice, "manage_notice")
                }
            }
        }
    }

    private fun hasState(text: String) = SemanticsMatcher("state description is $text") { node ->
        node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.StateDescription) == text
    }

    @Test
    fun theMenuOffersAlertWhenDoneEvenWhenTheAppMayNotManageSessions() {
        showAlertMenu(FinishedAlertsUi(), manage = null)
        openMenu()

        rule.onNodeWithTag("toggle_alert").assertIsDisplayed().assertIsEnabled().assertTextEquals("Alert when done").assert(hasState("Off"))
        rule.onNodeWithTag("toggle_read").assertDoesNotExist()
    }

    @Test
    fun withoutTheChoiceGivenThereIsNoAlertItem() {
        showAlertMenu(null, manage = actions(Calls()))
        openMenu()

        rule.onNodeWithTag("menu_details").assertIsDisplayed()
        rule.onNodeWithTag("toggle_alert").assertDoesNotExist()
    }

    @Test
    fun choosingItAsksForTheSessionAndWarnsWhenMonitoringIsOff() {
        val chosen = mutableListOf<Pair<String, Boolean>>()
        showAlertMenu(FinishedAlertsUi(monitoring = false, onSession = { s, on -> chosen += s to on }))
        openMenu()

        rule.onNodeWithTag("toggle_alert").performClick()

        assertEquals(listOf(uri to true), chosen)
        rule.onNodeWithTag("manage_notice").assertTextContains("Monitor in background", substring = true)
    }

    @Test
    fun choosingItWithMonitoringOnSaysNothingMore() {
        val chosen = mutableListOf<Pair<String, Boolean>>()
        showAlertMenu(FinishedAlertsUi(monitoring = true, onSession = { s, on -> chosen += s to on }))
        openMenu()

        rule.onNodeWithTag("toggle_alert").performClick()

        assertEquals(listOf(uri to true), chosen)
        rule.onNodeWithTag("manage_notice").assertDoesNotExist()
    }

    @Test
    fun aSessionAlreadyChosenIsOnAndTheItemTurnsItOffWithoutAWarning() {
        val chosen = mutableListOf<Pair<String, Boolean>>()
        showAlertMenu(FinishedAlertsUi(FinishedWatch(sessions = setOf(uri)), monitoring = false, onSession = { s, on -> chosen += s to on }))
        openMenu()

        rule.onNodeWithTag("toggle_alert").assert(hasState("On")).performClick()

        assertEquals(listOf(uri to false), chosen)
        rule.onNodeWithTag("manage_notice").assertDoesNotExist()
    }

    @Test
    fun anotherSessionBeingChosenDoesNotMakeThisOneOn() {
        showAlertMenu(FinishedAlertsUi(FinishedWatch(sessions = setOf("ahp-session:/other"))))
        openMenu()

        rule.onNodeWithTag("toggle_alert").assert(hasState("Off"))
    }

    @Test
    fun whenEverySessionIsWatchedTheItemIsOnAndCannotBeChanged() {
        val chosen = mutableListOf<Pair<String, Boolean>>()
        showAlertMenu(FinishedAlertsUi(FinishedWatch(all = true), onSession = { s, on -> chosen += s to on }))
        openMenu()

        rule.onNodeWithTag("toggle_alert").assertIsNotEnabled().assert(hasState("On for every session")).performClick()

        assertEquals(emptyList<Pair<String, Boolean>>(), chosen)
    }

    @Test
    fun anArchivedSessionHasNoAlertItem() {
        showAlertMenu(FinishedAlertsUi(), detail = detail(archived = true))
        openMenu()

        rule.onNodeWithTag("menu_details").assertIsDisplayed()
        rule.onNodeWithTag("toggle_alert").assertDoesNotExist()
    }

    @Test
    fun markReadAndArchiveSayWhatTheyWillDoAndSendTheOppositeOfTheCurrentState() {
        val unread = Calls()
        showBar(unread, detail(read = false, archived = false))
        openMenu()
        rule.onNodeWithTag("toggle_read").assertTextEquals("Mark read").performClick()
        openMenu()
        rule.onNodeWithTag("toggle_archive").assertTextEquals("Archive").performClick()
        rule.onNodeWithTag("archive_confirm").performClick()
        rule.waitUntil(5_000) { unread.read.isNotEmpty() && unread.archived.isNotEmpty() }
        assertEquals(listOf(uri to true), unread.read)
        assertEquals(listOf(uri to true), unread.archived)
    }

    @Test
    fun archivingAsksFirstAndSaysWhatTheHostMayDoToTheWorkingCopy() {
        val calls = Calls()
        showBar(calls)

        openMenu()
        rule.onNodeWithTag("toggle_archive").performClick()
        rule.onNodeWithTag("archive_dialog_text")
            .assertTextContains("Fix the build", substring = true)
            .assertTextContains("working copy", substring = true)
            .assertTextContains("not bring the folder back", substring = true)
        assertTrue("nothing is sent before the answer", calls.archived.isEmpty())

        rule.onNodeWithTag("archive_cancel").performClick()
        rule.onNodeWithTag("archive_dialog_text").assertDoesNotExist()
        assertTrue(calls.archived.isEmpty())

        openMenu()
        rule.onNodeWithTag("toggle_archive").performClick()
        rule.onNodeWithTag("archive_confirm").performClick()
        rule.waitUntil(5_000) { calls.archived.isNotEmpty() }
        assertEquals(listOf(uri to true), calls.archived)
    }

    @Test
    fun restoringASessionNeedsNoQuestion() {
        val calls = Calls()
        showBar(calls, detail(archived = true))

        openMenu()
        rule.onNodeWithTag("toggle_archive").performClick()

        rule.waitUntil(5_000) { calls.archived.isNotEmpty() }
        rule.onNodeWithTag("archive_dialog_text").assertDoesNotExist()
        assertEquals(listOf(uri to false), calls.archived)
    }

    @Test
    fun aReadArchivedSessionOffersTheWayBack() {
        val calls = Calls()
        showBar(calls, detail(read = true, archived = true))

        openMenu()
        rule.onNodeWithTag("toggle_read").assertTextEquals("Mark unread").performClick()
        openMenu()
        rule.onNodeWithTag("toggle_archive").assertTextEquals("Restore").performClick()

        rule.waitUntil(5_000) { calls.read.isNotEmpty() && calls.archived.isNotEmpty() }
        assertEquals(listOf(uri to false), calls.read)
        assertEquals(listOf(uri to false), calls.archived)
    }

    @Test
    fun aNewChatIsOnlyOfferedOnceTheSessionIsReady() {
        val starting = Calls()
        showBar(starting, detail(phase = SessionPhase.CREATING))
        openMenu()
        rule.onNodeWithTag("new_chat").assertIsNotEnabled()
    }

    @Test
    fun aReadySessionStartsANewChat() {
        val calls = Calls()
        showBar(calls)

        openMenu()
        rule.onNodeWithTag("new_chat").assertIsEnabled().performClick()

        rule.waitUntil(5_000) { calls.chats.isNotEmpty() }
        assertEquals(listOf(uri), calls.chats)
    }

    @Test
    fun aRefusedActionShowsTheReasonInWords() {
        val calls = Calls().apply { result = ManageResult.Refused(-32009, "not yours") }
        showBar(calls)

        openMenu()
        rule.onNodeWithTag("toggle_read").performClick()

        rule.waitUntil(5_000) { rule.onAllNodesCount("manage_notice") == 1 }
        rule.onNodeWithTag("manage_notice").assertTextContains("The host refused it: not yours")
    }

    @Test
    fun removingASessionAsksFirstAndSendsNothingUntilConfirmed() {
        val calls = Calls()
        val removed = mutableListOf<Boolean>()
        showBar(calls, onRemoved = { removed += true })

        openMenu()
        rule.onNodeWithTag("remove_session").performClick()
        rule.onNodeWithTag("remove_dialog_text").assertTextContains("cannot be undone", substring = true).assertTextContains("Fix the build", substring = true)
        assertTrue(calls.disposedSessions.isEmpty())

        rule.onNodeWithTag("remove_cancel").performClick()
        rule.onNodeWithTag("remove_dialog_text").assertDoesNotExist()
        assertTrue(calls.disposedSessions.isEmpty() && removed.isEmpty())

        openMenu()
        rule.onNodeWithTag("remove_session").performClick()
        rule.onNodeWithTag("remove_confirm").performClick()
        rule.waitUntil(5_000) { calls.disposedSessions.isNotEmpty() }
        assertEquals(listOf(uri), calls.disposedSessions)
        rule.waitUntil(5_000) { removed.isNotEmpty() }
    }

    @Test
    fun aSessionThatCouldNotBeRemovedStaysAndSaysWhy() {
        val calls = Calls().apply { result = ManageResult.NotConfirmed }
        val removed = mutableListOf<Boolean>()
        showBar(calls, onRemoved = { removed += true })

        openMenu()
        rule.onNodeWithTag("remove_session").performClick()
        rule.onNodeWithTag("remove_confirm").performClick()

        rule.waitUntil(5_000) { rule.onAllNodesCount("manage_notice") == 1 }
        rule.onNodeWithTag("manage_notice").assertTextContains("device check", substring = true)
        assertTrue("it is still there, so the screen does not leave it", removed.isEmpty())
    }

    @Test
    fun removingAChatAsksFirstAndSendsNothingUntilConfirmed() {
        val calls = Calls()
        val side = ChatRow(uri = "ahp-chat:/c2", title = "Side chat", state = dev.ahpclient.state.ActivityState.IDLE, activity = null, whenText = "", removable = true)
        showBar(calls, detail().copy(chats = listOf(side)), shownChat = side)

        openMenu()
        rule.onNodeWithTag("remove_chat").performClick()
        rule.onNodeWithTag("remove_dialog_text").assertTextContains("Side chat", substring = true)
        assertTrue(calls.disposedChats.isEmpty())
        rule.onNodeWithTag("remove_cancel").performClick()
        assertTrue(calls.disposedChats.isEmpty())

        openMenu()
        rule.onNodeWithTag("remove_chat").performClick()
        rule.onNodeWithTag("remove_confirm").performClick()

        rule.waitUntil(5_000) { calls.disposedChats.isNotEmpty() }
        assertEquals(listOf(uri to "ahp-chat:/c2"), calls.disposedChats)
    }

    @Test
    fun theMenuOffersToRemoveTheChatOnScreenOnlyWhenTheHostWouldAllowIt() {
        val main = ChatRow(uri = "ahp-chat:/c1", title = "Main", state = dev.ahpclient.state.ActivityState.IDLE, activity = null, whenText = "", removable = false, isMain = true)
        showBar(Calls(), detail().copy(chats = listOf(main)), shownChat = main)

        openMenu()

        rule.onNodeWithTag("remove_session").assertIsDisplayed()
        rule.onAllNodesWithTag("remove_chat").assertCountEquals(0)
    }

    @Test
    fun aNewChatThatWasStartedIsHandedBackSoTheScreenCanShowIt() {
        val calls = Calls().apply { result = ManageResult.Done("ahp-chat:/new") }
        val handed = mutableListOf<String>()
        rule.setContent {
            AhpTheme { SessionMenu(detail(), uri, actions(calls), null, onShowDetails = {}, onNotice = {}, onChatCreated = { handed += it }, onRemoved = {}) }
        }

        openMenu()
        rule.onNodeWithTag("new_chat").performClick()

        rule.waitUntil(5_000) { handed.isNotEmpty() }
        assertEquals(listOf("ahp-chat:/new"), handed)
    }

    // ---- the screens ------------------------------------------------------------------------------------------

    private fun state(lifecycle: String, extra: String = ""): SessionState = Ahp.json.decodeFromString(
        SessionState.serializer(),
        """{"provider":"copilotcli","title":"Fix the build","status":1,"lifecycle":"$lifecycle","activeClients":[],"defaultChat":"ahp-chat://default/x",
            "chats":[{"resource":"ahp-chat://default/x","title":"Main chat","status":1,"modifiedAt":"2026-10-26T10:29:00.000Z"},
                     {"resource":"ahp-chat://default/y","title":"Side chat","status":1,"modifiedAt":"2026-10-26T10:29:00.000Z"}]$extra}""",
    )

    private fun showDetail(state: SessionState, manage: ManageActionsUi?, shown: String = "ahp-chat://default/x") =
        rule.setContent { AhpTheme { SessionScreen(state, null, ConnState.Online, now, {}, shownChat = shown, manage = manage, sessionUri = uri) {} } }

    @Test
    fun aReadOnlySessionHasNoManageItemsInItsMenu() {
        showDetail(state("ready"), manage = null)

        openMenu()

        rule.onNodeWithTag("menu_details").assertIsDisplayed()
        rule.onNodeWithTag("toggle_read").assertDoesNotExist()
        rule.onNodeWithTag("toggle_archive").assertDoesNotExist()
        rule.onNodeWithTag("new_chat").assertDoesNotExist()
        rule.onNodeWithTag("remove_chat").assertDoesNotExist()
        rule.onNodeWithTag("remove_session").assertDoesNotExist()
    }

    @Test
    fun aSessionThatMayBeManagedHasTheItemsAndARemoveItemOnlyWhenASideChatIsOnScreen() {
        showDetail(state("ready"), manage = actions(Calls()), shown = "ahp-chat://default/y")

        openMenu()

        rule.onNodeWithTag("toggle_read").assertIsDisplayed()
        rule.onNodeWithTag("remove_session").assertIsDisplayed()
        rule.onNodeWithTag("remove_chat").assertIsDisplayed()
    }

    @Test
    fun theMainChatOnScreenHasNoRemoveItemBecauseTheHostWouldRefuseIt() {
        showDetail(state("ready"), manage = actions(Calls()), shown = "ahp-chat://default/x")

        openMenu()

        rule.onNodeWithTag("remove_session").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesCount("remove_chat"))
    }

    @Test
    fun aSessionsOnlyChatHasNoRemoveItem() {
        val only: SessionState = Ahp.json.decodeFromString(
            SessionState.serializer(),
            """{"provider":"copilotcli","title":"Fix the build","status":1,"lifecycle":"ready","activeClients":[],
                "chats":[{"resource":"ahp-chat://default/x","title":"Main chat","status":1,"modifiedAt":"2026-10-26T10:29:00.000Z"}]}""",
        )
        showDetail(only, manage = actions(Calls()))

        openMenu()

        rule.onNodeWithTag("remove_session").assertIsDisplayed()
        rule.onNodeWithTag("remove_chat").assertDoesNotExist()
    }

    @Test
    fun aSessionStillStartingSaysSoAndThatItMayBeWaitingForTheFirstMessage() {
        showDetail(state("creating"), manage = actions(Calls()))

        rule.onNodeWithTag("session_starting").assertTextContains("may wait for your first message", substring = true)
        openMenu()
        rule.onNodeWithTag("new_chat").assertIsNotEnabled()
    }

    @Test
    fun aSessionThatFailedToStartSaysSoWithTheHostsReason() {
        showDetail(state("failed", ""","creationError":{"errorType":"E","message":"no licence"}"""), manage = null)

        rule.onNodeWithTag("session_failed").assertTextContains("Could not start this session.", substring = true).assertTextContains("no licence", substring = true)
    }

    @Test
    fun theDrawerOffersANewSessionOnlyWhenItMayBeManaged() {
        val host = TunnelInfo("t-online", "usw2", "dev-box", 6, 1, listOf(31546))
        var manage by mutableStateOf<ManageActionsUi?>(null)
        rule.setContent {
            AhpTheme {
                Drawer(host, emptyList(), manage)
            }
        }

        rule.onNodeWithTag("new_session").assertDoesNotExist()

        manage = actions(Calls())
        rule.waitForIdle()
        rule.onNodeWithTag("new_session").assertIsDisplayed()
    }

    @Test
    fun theDrawerOffersNoNewSessionWhileNotConnectedEvenWhenManaging() {
        rule.setContent { AhpTheme { Drawer(null, emptyList(), actions(Calls())) } }

        rule.onNodeWithTag("drawer_no_host").assertIsDisplayed()
        rule.onNodeWithTag("new_session").assertDoesNotExist()
    }

    private fun showPermissions(interaction: MutableList<Boolean>, management: MutableList<Boolean>, initialInteraction: Boolean = false, initialManagement: Boolean = false) {
        var acting by mutableStateOf(initialInteraction)
        var managing by mutableStateOf(initialManagement)
        rule.setContent {
            AhpTheme {
                SettingsScreen(
                    {},
                    interactionAllowed = acting,
                    // As the controller does: turning acting off takes looking after sessions with it.
                    onInteractionChange = { interaction += it; acting = it; if (!it) managing = false },
                    managementAllowed = managing,
                    onManagementChange = { management += it; managing = it },
                )
            }
        }
    }

    @Test
    fun settingsHasASeparateLookAfterSessionsSwitchThatNeedsActingForMeFirst() {
        val interaction = mutableListOf<Boolean>()
        val management = mutableListOf<Boolean>()
        showPermissions(interaction, management)

        rule.onNodeWithTag("management_toggle").performScrollTo().assertIsOff().assertIsNotEnabled()
        rule.onNodeWithTag("management_hint").assertTextContains("Act for me", substring = true)
        rule.onNodeWithTag("management_toggle").assertTextContains("Look after sessions", substring = true)
    }

    @Test
    fun turningOnActForMeLeavesLookAfterSessionsOff() {
        val interaction = mutableListOf<Boolean>()
        val management = mutableListOf<Boolean>()
        showPermissions(interaction, management)

        rule.onNodeWithTag("interaction_toggle").performScrollTo().performClick()
        rule.onNodeWithTag("interaction_confirm").performClick()

        assertEquals(listOf(true), interaction)
        assertEquals(emptyList<Boolean>(), management)
        rule.onNodeWithTag("interaction_toggle").assertIsOn()
        rule.onNodeWithTag("management_toggle").performScrollTo().assertIsOff().assertIsEnabled()
    }

    @Test
    fun lookAfterSessionsHasItsOwnDialogAndDoesNotTouchActForMe() {
        val interaction = mutableListOf<Boolean>()
        val management = mutableListOf<Boolean>()
        showPermissions(interaction, management, initialInteraction = true)

        rule.onNodeWithTag("management_toggle").performScrollTo().performClick()
        rule.onNodeWithTag("management_dialog_text").assertIsDisplayed()
        rule.onNodeWithTag("interaction_dialog_text").assertDoesNotExist()
        assertEquals(emptyList<Boolean>(), management)
        rule.onNodeWithTag("management_confirm").performClick()

        assertEquals(listOf(true), management)
        rule.onNodeWithTag("management_toggle").assertIsOn()

        rule.onNodeWithTag("management_toggle").performClick()
        assertEquals(listOf(true, false), management)
        assertEquals(emptyList<Boolean>(), interaction)
        rule.onNodeWithTag("interaction_toggle").assertIsOn()
    }

    @androidx.compose.runtime.Composable
    private fun Drawer(host: TunnelInfo?, sessions: List<SessionSummary>, manage: ManageActionsUi?) = DrawerContent(
        host?.let(HostRef::Tunnel), ConnState.Online, sessions, now, selected = null, showArchived = false, onToggleArchived = {}, query = "", onQueryChange = {},
        listState = rememberLazyListState(), manage = manage, onOpenHost = {}, onOpenSession = {}, onOpenSettings = {}, onNewSession = {},
    )

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesCount(tag: String) =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().size

    private fun listSummary(n: Int, title: String, status: Int): SessionSummary = Ahp.json.decodeFromString(
        SessionSummary.serializer(),
        """{"resource":"ahp-session:/$n","provider":"copilotcli","title":"$title","status":$status,"createdAt":"2026-10-20T10:00:00.000Z","modifiedAt":"2026-10-26T10:00:00.000Z"}""",
    )

    // A narrow phone with the long "Show archived (199)" chip: what hid the New session button on a real device.
    private fun showCrowdedList(width: androidx.compose.ui.unit.Dp, height: androidx.compose.ui.unit.Dp) {
        val host = TunnelInfo("t-online", "usw2", "dev-box", 6, 1, listOf(31546))
        val sessions = listOf(listSummary(0, "Visible one", 1), listSummary(1, "Visible two", 1)) + (2..200).map { listSummary(it, "Old $it", 97) }
        rule.setContent {
            AhpTheme {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.size(width, height)) {
                    Drawer(host, sessions, actions(Calls()))
                }
            }
        }
    }

    @Test
    fun theNewSessionButtonStaysOnTheScreenOnANarrowPhoneWithALongArchivedChip() {
        showCrowdedList(width = 360.dp, height = 800.dp)

        rule.onNodeWithTag("archived_toggle").assertIsDisplayed()
        rule.onNodeWithTag("new_session").assertIsDisplayed()
        val right = rule.onNodeWithTag("new_session").getUnclippedBoundsInRoot().right
        assertTrue("the New session button ends at $right, past the 360 dp screen", right <= 360.dp)
    }

    @Test
    fun renamingASessionPreFillsTheCurrentTitleAndSavesTheTrimmedTitle() {
        val calls = Calls()
        showBar(calls, detail())
        openMenu()

        rule.onNodeWithTag("rename_session").assertIsDisplayed().performClick()
        rule.onNodeWithTag("rename_session_dialog").assertIsDisplayed()
        rule.onNodeWithTag("rename_session_input").assertTextContains("Fix the build")
        rule.onNodeWithTag("rename_session_input").performTextReplacement("   ")
        rule.onNodeWithTag("rename_session_confirm").assertIsNotEnabled()
        rule.onNodeWithTag("rename_session_input").performTextReplacement("  Ship the release  ")
        rule.onNodeWithTag("rename_session_confirm").assertIsEnabled().performClick()

        rule.waitUntil(5_000) { calls.renamed.isNotEmpty() }
        assertEquals(listOf(uri to "Ship the release"), calls.renamed)
    }

    @Test
    fun multiChatSessionMenuTogglesChatReadArchiveAndShowArchivedChats() {
        val calls = Calls()
        val mainChat = ChatRow("ahp-chat:/c1", "Main", dev.ahpclient.state.ActivityState.IDLE, null, "1m", removable = false, isArchived = false, isRead = false)
        val sideChat = ChatRow("ahp-chat:/c2", "Side", dev.ahpclient.state.ActivityState.IDLE, null, "2m", removable = true, isArchived = true, isRead = true)
        val multiDetail = SessionDetail(
            title = "Multi",
            state = dev.ahpclient.state.ActivityState.IDLE,
            provider = "copilotcli",
            activity = null,
            project = null,
            workingDirectories = emptyList(),
            chats = listOf(mainChat, sideChat),
            inputNeeded = emptyList(),
            isArchived = false,
            isRead = true,
            phase = SessionPhase.READY,
        )
        var showArchivedChats by mutableStateOf(false)
        rule.setContent {
            AhpTheme {
                SessionMenu(
                    detail = multiDetail,
                    sessionUri = uri,
                    manage = actions(calls),
                    shownChat = sideChat,
                    onShowDetails = {},
                    onNotice = {},
                    onChatCreated = {},
                    onRemoved = {},
                    showArchivedChats = showArchivedChats,
                    onToggleArchivedChats = { showArchivedChats = !showArchivedChats },
                )
            }
        }
        openMenu()

        rule.onNodeWithTag("toggle_show_archived_chats").assertTextEquals("Show archived chats (1)").assert(hasState("Off")).performClick()
        assertTrue(showArchivedChats)

        openMenu()
        rule.onNodeWithTag("toggle_show_archived_chats").assertTextEquals("Show archived chats").assert(hasState("On"))
        rule.onNodeWithTag("toggle_chat_read").assertTextEquals("Mark chat unread").performClick()
        rule.waitUntil(5_000) { calls.chatRead.isNotEmpty() }
        assertEquals(listOf(Triple(uri, "ahp-chat:/c2", false)), calls.chatRead)

        openMenu()
        rule.onNodeWithTag("toggle_chat_archive").assertTextEquals("Restore chat").performClick()
        rule.waitUntil(5_000) { calls.chatArchived.isNotEmpty() }
        assertEquals(listOf(Triple(uri, "ahp-chat:/c2", false)), calls.chatArchived)
    }

    @Test
    fun aLongListStillScrollsToItsRowsOnASmallScreen() {
        showCrowdedList(width = 360.dp, height = 480.dp)

        rule.onNodeWithTag("session_list").performScrollToNode(androidx.compose.ui.test.hasText("Visible two"))
        rule.onNodeWithText("Visible two").assertIsDisplayed()
        rule.onNodeWithTag("new_session").assertIsDisplayed()
    }
}
