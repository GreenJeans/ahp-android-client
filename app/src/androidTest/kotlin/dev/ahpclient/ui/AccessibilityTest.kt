package dev.ahpclient.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ahpclient.app.HostRef
import dev.ahpclient.app.AppState
import dev.ahpclient.app.DirectEntry
import dev.ahpclient.app.HostCatalog
import dev.ahpclient.app.HostEntry
import dev.ahpclient.app.HostList
import dev.ahpclient.direct.DirectHost
import dev.ahpclient.app.SignInStep
import dev.ahpclient.clienttools.PhoneSessionChoice
import dev.ahpclient.clienttools.PhoneToolsController
import dev.ahpclient.clienttools.Presence
import dev.ahpclient.phone.DeviceKeyStatus
import dev.ahpclient.phone.GateAction
import dev.ahpclient.phone.GateRow
import dev.ahpclient.phone.PairingInfo
import dev.ahpclient.phone.PhoneDecision
import dev.ahpclient.phone.PhoneDecisionRequest
import dev.ahpclient.state.ActivityState
import dev.ahpclient.state.AgentChoice
import dev.ahpclient.state.ApprovalTarget
import dev.ahpclient.state.ChangeStats
import dev.ahpclient.state.DecisionOption
import dev.ahpclient.state.Inbox
import dev.ahpclient.state.InboxItem
import dev.ahpclient.state.RequestRead
import dev.ahpclient.state.SessionRow
import dev.ahpclient.state.ChatConfigView
import dev.ahpclient.state.ConfigChoice
import dev.ahpclient.state.ConfigControl
import dev.ahpclient.state.ConfigKind
import dev.ahpclient.state.ChatGoneException
import dev.ahpclient.state.ConnState
import dev.ahpclient.state.DispatchOutcome
import dev.ahpclient.state.InputRequestView
import dev.ahpclient.state.InteractResult
import dev.ahpclient.state.ManageResult
import dev.ahpclient.state.ModelOption
import dev.ahpclient.state.ToolState
import dev.ahpclient.state.Transcript
import dev.ahpclient.state.TranscriptItem
import dev.ahpclient.state.TurnOutcome
import dev.ahpclient.tunnel.TunnelInfo
import dev.ahpclient.ui.chat.ChatActionsUi
import dev.ahpclient.ui.chat.ChatPane
import dev.ahpclient.ui.chat.ChatScreen
import dev.ahpclient.state.FinishedWatch
import dev.ahpclient.ui.theme.AhpTheme
import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.SessionState
import com.microsoft.agenthostprotocol.generated.SessionSummary
import com.microsoft.agenthostprotocol.generated.ToolCallState
import java.time.Instant
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs the Accessibility Test Framework over every screen as rendered: touch target size, text contrast against the
 * actual background, missing labels and duplicate descriptions. A failure here is a real accessibility defect; it
 * complements, and does not replace, a pass with TalkBack on a device.
 */
@RunWith(AndroidJUnit4::class)
class AccessibilityTest {
    @get:Rule
    val rule = createComposeRule()

    private val host = TunnelInfo("t-online", "usw2", "dev-box", 6, 1, listOf(31546))
    private val now = Instant.parse("2026-10-26T10:30:00Z")

    private fun summary(uri: String, title: String, status: Int, extra: String = ""): SessionSummary = Ahp.json.decodeFromString(
        SessionSummary.serializer(),
        """{"resource":"$uri","provider":"copilotcli","title":"$title","status":$status,"createdAt":"2026-10-20T10:00:00.000Z","modifiedAt":"2026-10-26T10:00:00.000Z"$extra}""",
    )

    private val sessions = listOf(
        summary("ahp-session:/w", "Needs answer", 56, ""","project":{"uri":"file:///w","displayName":"repo-w"},"_meta":{"git":{"branchName":"feature/phone","outgoingChanges":2}}"""),
        summary("ahp-session:/k", "Working", 40, ""","activity":"Running tests""""),
        summary("ahp-session:/e", "Failed run", 2),
        summary("ahp-session:/u", "Unread one", 1),
        summary("ahp-session:/a", "Old one", 97),
    )

    private fun detail(): SessionState = Ahp.json.decodeFromString(
        SessionState.serializer(),
        """{"provider":"copilotcli","title":"Fix the build","status":56,"lifecycle":"ready","activeClients":[],"activity":"Waiting on you",
            "project":{"uri":"file:///work/repo","displayName":"repo"},"workingDirectories":["file:///work/repo"],
            "chats":[{"resource":"ahp-chat://default/x","title":"Main chat","status":56,"modifiedAt":"2026-10-26T10:29:00.000Z"}],
            "inputNeeded":[{"kind":"chatInput","id":"r1","chat":"c","request":{"id":"q","message":"Which branch?","questions":[
                {"kind":"single-select","id":"a","message":"Which branch?","options":[{"id":"m","label":"main","recommended":true},{"id":"d","label":"develop"}]}]}}],
            "_meta":{"model":"claude-sonnet-4","git":{"branchName":"feature/phone","outgoingChanges":2,"uncommittedChanges":3,"pullRequests":[
                {"url":"https://github.com/org/repo/pull/42","state":"open","branchName":"feature/phone"},
                {"url":"https://evil.example/pull/9","state":"merged"}]}}}""",
    )

    @Before
    fun turnOnTheChecker() {
        // The checks are silently skipped below API 34, which would turn every test here into a false pass.
        assumeTrue("Compose accessibility checks need API 34 or newer", Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        // Without this, tryPerformAccessibilityChecks() quietly does nothing; the canary test below proves it now bites.
        rule.enableAccessibilityChecks()
    }

    private fun check() = rule.onRoot().tryPerformAccessibilityChecks()

    @Test
    fun signInScreens() {
        val states = listOf(
            AppState.SignedOut(SignInStep.Idle, null),
            AppState.SignedOut(SignInStep.Idle, "Your GitHub sign-in expired. Sign in again."),
            AppState.SignedOut(SignInStep.AwaitingApproval("ABCD-1234", "https://github.com/login/device", now), null),
            AppState.SignedOut(SignInStep.Failed("The code expired before it was approved. Start again."), null),
        )
        checkEach(*states.map { state -> @Composable { SignInScreen(state, {}, {}, {}, {}) } }.toTypedArray())
    }

    @Composable
    private fun DrawerFor(
        connected: TunnelInfo? = host,
        connection: ConnState? = ConnState.Online,
        list: List<SessionSummary> = sessions,
        showArchived: Boolean = false,
        query: String = "",
        manage: ManageActionsUi? = null,
        watched: Set<String> = emptySet(),
        inboxCount: Int? = null,
    ) = DrawerContent(
        connected?.let(HostRef::Tunnel), connection, list, now, selected = null, showArchived = showArchived, onToggleArchived = {}, query = query, onQueryChange = {},
        listState = rememberLazyListState(), manage = manage, onOpenHost = {}, onOpenSession = {}, onOpenSettings = {}, onSessionCreated = {}, watched = watched, inboxCount = inboxCount,
    )

    @Test
    fun theInboxInEveryState() {
        fun row(n: Int, state: ActivityState, changes: ChangeStats? = null) =
            SessionRow("ahp-session:/s$n", "Session $n", "repo-$n", state, isRead = false, isArchived = false, whenText = "${n}h", chatCount = 1, changes = changes)
        val tool = ApprovalTarget("ahp-chat:/c1", "call-1")
        val options = ApprovalTarget("ahp-chat:/c2", "call-2", listOf(DecisionOption("no", "Not now", false), DecisionOption("once", "Allow once", true)))
        val waiting = listOf(InboxItem(row(1, ActivityState.NEEDS_INPUT), "a"), InboxItem(row(2, ActivityState.NEEDS_INPUT), "b"), InboxItem(row(3, ActivityState.NEEDS_INPUT), "c"))
        val finished = listOf(InboxItem(row(4, ActivityState.IDLE, ChangeStats(1072, 8, 3)), "d"), InboxItem(row(5, ActivityState.ERROR), "e"))
        val details = mapOf("ahp-session:/s1" to RequestRead("Run in Terminal: ls", tool), "ahp-session:/s2" to RequestRead("Which season?", null), "ahp-session:/s3" to RequestRead("Run it", options))
        val manage = manageActions()
        checkEach(
            { InboxScreen(Inbox(emptyList(), emptyList()), emptyMap(), {}, {}, canDecide = true, onDecide = { _, _, _, _ -> InteractResult.Sent(DispatchOutcome.Accepted) }, manage = null) },
            { InboxScreen(Inbox(waiting, finished), details, {}, {}, canDecide = true, onDecide = { _, _, _, _ -> InteractResult.Sent(DispatchOutcome.Accepted) }, manage = manage) },
            { InboxScreen(Inbox(waiting, finished), details, {}, {}, canDecide = false, onDecide = { _, _, _, _ -> InteractResult.Sent(DispatchOutcome.Accepted) }, manage = null) },
            { InboxScreen(Inbox(waiting, emptyList()), emptyMap(), {}, {}, canDecide = true, onDecide = { _, _, _, _ -> InteractResult.Sent(DispatchOutcome.Accepted) }, manage = manage) },
        )
    }

    @Test
    fun theInboxEntry() {
        checkEach(
            { DrawerFor(inboxCount = 2) },
            { DrawerFor(inboxCount = 0) },
        )
    }

    @Test
    fun theDrawerActionRowInBothThemes() {
        var dark by mutableStateOf(false)
        var showArchived by mutableStateOf(false)
        rule.setContent { AhpTheme(dark) { DrawerFor(manage = manageActions(), inboxCount = 2, showArchived = showArchived) } }
        listOf(false, true).forEach { theme ->
            dark = theme
            listOf(false, true).forEach { archived ->
                showArchived = archived
                rule.waitForIdle()
                check()
            }
        }
    }

    @Test
    fun theHostSheetInEveryStateInBothThemes() {
        val offline = TunnelInfo("t-off", "usw2", "old-laptop", 5, 0, listOf(31546))
        val laptop = DirectHost("direct:11111111-aaaa", "Laptop", "ws://192.168.1.20:9187")
        val server = DirectHost("direct:22222222-bbbb", "Server", "wss://agents.example.com")
        val direct = listOf(DirectEntry(laptop, isLastUsed = false), DirectEntry(server, isLastUsed = false))
        val listed = HostCatalog(HostList.Loaded(listOf(HostEntry(host, isLastUsed = true), HostEntry(offline, isLastUsed = false))), direct)
        fun sheet(catalog: HostCatalog, connected: HostRef? = null, connection: ConnState? = null, onSignIn: (() -> Unit)? = {}) = @Composable {
            HostSheet(catalog, connected, connection, {}, {}, {}, {}, {}, onAddHost = { _, _, _ -> null }, onSignIn = onSignIn)
        }
        val screens = listOf(
            sheet(listed, HostRef.Tunnel(host), ConnState.Online),
            sheet(listed, HostRef.Direct(laptop), ConnState.Reconnecting(2, null)),
            sheet(listed),
            sheet(HostCatalog(HostList.Loading, direct)),
            sheet(HostCatalog(HostList.Empty, direct)),
            sheet(HostCatalog(HostList.NotSignedIn, direct)),
            sheet(HostCatalog(HostList.NotSignedIn, direct), HostRef.Direct(laptop), ConnState.Online, onSignIn = null),
            sheet(HostCatalog(HostList.Failed("Could not reach the Dev Tunnels service."), direct)),
        )
        var dark by mutableStateOf(false)
        var current by mutableStateOf<@Composable () -> Unit>({})
        rule.setContent { AhpTheme(dark) { current() } }
        listOf(false, true).forEach { theme ->
            dark = theme
            screens.forEach {
                current = it
                rule.waitForIdle()
                check()
            }
        }
    }

    @Test
    fun theHomeDrawerWithNoSessionInBothThemes() {
        // The drawer held open over the empty background: with a host, and with none to choose yet.
        var dark by mutableStateOf(false)
        var connected by mutableStateOf<TunnelInfo?>(host)
        rule.setContent {
            AhpTheme(dark) {
                val menu = rememberHomeMenu(session = null, pageOpen = false)
                HomeDrawer(
                    menu, session = null, pageOpen = false, overlayOpen = false, onClosePage = {}, onLeaveApp = {},
                    drawerContent = { DrawerFor(connected = connected, manage = manageActions(), inboxCount = 2) },
                    content = { androidx.compose.material3.Surface(Modifier, color = androidx.compose.material3.MaterialTheme.colorScheme.background) {} },
                )
            }
        }
        listOf(false, true).forEach { theme ->
            dark = theme
            listOf(host, null).forEach { shown ->
                connected = shown
                rule.waitForIdle()
                check()
            }
        }
    }

    @Test
    fun sessionListInEveryConnectionState() {
        val states = listOf(
            ConnState.Online,
            ConnState.Connecting,
            ConnState.Reconnecting(2, null),
            ConnState.WaitingForNetwork,
            ConnState.Failed(IllegalStateException("no running agent host")),
        )
        checkEach(*states.map { connection -> @Composable { DrawerFor(connection = connection, showArchived = true) } }.toTypedArray())
    }

    @Test
    fun sessionListSearchedAndEmpty() {
        checkEach(
            { DrawerFor(query = "no such session") },
            { DrawerFor(list = emptyList()) },
            { DrawerFor(connected = null, connection = null, list = emptyList()) },
            { DrawerFor(manage = manageActions()) },
            { DrawerFor(watched = setOf("ahp-session:/k", "ahp-session:/u")) },
        )
    }

    @Test
    fun settingsInEveryState() {
        checkEach(
            { SettingsScreen({}) },
            { SettingsScreen({}, monitorEnabled = true, notificationsAllowed = false) },
            { SettingsScreen({}, monitorEnabled = true, interactionAllowed = true, managementAllowed = true) },
            { SettingsScreen({}, interactionSupported = false) },
            { SettingsScreen({}, monitorEnabled = true, finishedAll = true) },
            { SettingsScreen({}, monitorEnabled = false, finishedAll = true) },
        )
    }

    @Test
    fun settingsHostsInEveryStateInBothThemes() {
        val laptop = DirectHost("direct:11111111-aaaa", "Laptop", "ws://192.168.1.20:9187")
        val server = DirectHost("direct:22222222-bbbb", "Server", "wss://agents.example.com")
        val direct = listOf(DirectEntry(laptop, isLastUsed = true), DirectEntry(server, isLastUsed = false))
        val add: suspend (String, String, String) -> String? = { _, _, _ -> null }
        val screens = listOf<@Composable () -> Unit>(
            { SettingsScreen({}, signedIn = true, renews = true, direct = direct, onAddHost = add) },
            { SettingsScreen({}, signedIn = true, tokenExpiresAt = now.plusSeconds(3600), direct = direct, onAddHost = add) },
            { SettingsScreen({}, signedIn = true) },
            { SettingsScreen({}, signedIn = false, onSignIn = {}, direct = direct, onAddHost = add) },
            { SettingsScreen({}, signedIn = false, onSignIn = null, direct = direct, onAddHost = add) },
            { SettingsScreen({}, signedIn = false, onSignIn = {}, onAddHost = add) },
        )
        var dark by mutableStateOf(false)
        var current by mutableStateOf<@Composable () -> Unit>({})
        rule.setContent { AhpTheme(dark) { current() } }
        listOf(false, true).forEach { theme ->
            dark = theme
            screens.forEach {
                current = it
                rule.waitForIdle()
                check()
            }
        }
    }

    @Test
    fun sessionDetailWithAQuestionAndWithout() {
        checkEach(
            { SessionScreen(detail(), null, ConnState.Online, now, {}) },
            { SessionScreen(null, null, ConnState.Online, now, {}) },
            { SessionScreen(null, IllegalStateException("x"), ConnState.Reconnecting(1, null), now, {}) },
        )
    }

    private val twoChatSession: SessionState = Ahp.json.decodeFromString(
        SessionState.serializer(),
        """{"provider":"copilotcli","title":"Fix the build","status":56,"lifecycle":"ready","activeClients":[],"defaultChat":"ahp-chat://default/x",
            "project":{"uri":"file:///work/repo","displayName":"repo"},"workingDirectories":["file:///work/repo"],
            "changesets":[{"label":"Uncommitted","uriTemplate":"ahp-changeset:/c1","changeKind":"uncommitted"}],
            "chats":[{"resource":"ahp-chat://default/x","title":"Main chat","status":1,"modifiedAt":"2026-10-26T10:29:00.000Z"},
                     {"resource":"ahp-chat://default/y","title":"Side chat waiting","status":56,"modifiedAt":"2026-10-26T10:28:00.000Z"}]}""",
    )

    private val planAgent = AgentChoice("file:///a/plan.agent.md", "plan", "Plan first, then act")

    private fun chatActions(running: Boolean = false, agents: List<AgentChoice> = emptyList(), agentInUse: String? = null, config: ChatConfigView = ChatConfigView.NONE) = ChatActionsUi(
        running = running,
        send = { _, _, _, _ -> InteractResult.Sent(DispatchOutcome.Accepted) },
        steer = { _, _, _, _ -> InteractResult.Sent(DispatchOutcome.Accepted) },
        cancel = { InteractResult.Sent(DispatchOutcome.Accepted) },
        approve = { _, _ -> InteractResult.Sent(DispatchOutcome.Accepted) },
        deny = { _, _ -> InteractResult.Sent(DispatchOutcome.Accepted) },
        approveResult = { InteractResult.Sent(DispatchOutcome.Accepted) },
        denyResult = { InteractResult.Sent(DispatchOutcome.Accepted) },
        answer = { _, _ -> InteractResult.Sent(DispatchOutcome.Accepted) },
        saveDraft = { _, _, _ -> InteractResult.Sent(DispatchOutcome.Accepted) },
        decline = { InteractResult.Sent(DispatchOutcome.Accepted) },
        dismiss = { InteractResult.Sent(DispatchOutcome.Accepted) },
        models = listOf(ModelOption("auto", "Auto", emptyList())),
        agents = agents,
        agentInUse = agentInUse,
        config = config,
    )

    private fun configView(mode: String, approvals: String, writable: Boolean = true, withheld: Set<String> = emptySet()) = ChatConfigView(
        ConfigControl(
            ConfigKind.MODE, "mode",
            listOf(ConfigChoice("interactive", "Interactive", "Step-by-step collaboration", true), ConfigChoice("plan", "Plan", null, true), ConfigChoice("autopilot", "Autopilot", null, true)),
            mode, writable,
        ),
        ConfigControl(
            ConfigKind.APPROVALS, "autoApprove",
            listOf(
                ConfigChoice("default", "Manual", null, true), ConfigChoice("assisted", "Assisted", null, "assisted" !in withheld),
                ConfigChoice("autoApprove", "Allow all", "Runs tool calls without asking", "autoApprove" !in withheld),
            ),
            approvals, writable,
        ),
    )

    @Test
    fun theModeAndApprovalsChipsAreAccessible() {
        checkEach(
            { ChatPane(everyRow, null, false, null, ConnState.Online, {}, {}, actions = chatActions(config = configView("plan", "default"))) },
            { ChatPane(everyRow, null, false, null, ConnState.Online, {}, {}, actions = chatActions(config = configView("interactive", "autoApprove"))) },
            { ChatPane(everyRow, null, false, null, ConnState.Online, {}, {}, actions = chatActions(agents = listOf(planAgent), agentInUse = planAgent.uri, config = configView("autopilot", "autoApprove"))) },
        )
    }

    @Test
    fun theOptionsPopUpIsAccessibleInEveryState() {
        val states = mutableStateOf(configView("interactive", "default"))
        rule.setContent { AhpTheme { ChatPane(everyRow, null, false, null, ConnState.Online, {}, {}, actions = chatActions(agents = listOf(planAgent), config = states.value)) } }
        rule.onNodeWithTag("agent_button").performClick()
        rule.waitForIdle()
        check()

        rule.onNodeWithTag("config_approvals_autoApprove").performClick()
        rule.onNodeWithTag("config_mode_autopilot").performClick()
        rule.waitForIdle()
        check()

        // The host withholds a level, and a chat whose settings this app may not change: both are disabled, and still readable.
        states.value = configView("plan", "assisted", withheld = setOf("autoApprove"))
        rule.waitForIdle()
        check()
        states.value = configView("plan", "autoApprove", writable = false)
        rule.waitForIdle()
        check()
    }

    @Test
    fun theAgentChipAndItsPickerAreAccessible() {
        rule.setContent { AhpTheme { ChatPane(everyRow, null, false, null, ConnState.Online, {}, {}, actions = chatActions(agents = listOf(planAgent), agentInUse = planAgent.uri)) } }
        check()

        rule.onNodeWithTag("agent_button").performClick()
        rule.waitForIdle()
        check()
    }

    @Test
    fun sessionScreenWithTheChatSwitcherAndAChat() {
        val chat = Transcript(
            "Fix the build",
            ActivityState.IN_PROGRESS,
            "Running tests",
            listOf(TranscriptItem.User("u1", "Please fix the failing build."), TranscriptItem.Markdown("m0", "All done.")),
            hasOlder = false,
            running = true,
        )
        checkEach(
            {
                SessionScreen(twoChatSession, null, ConnState.Online, now, {}, shownChat = "ahp-chat://default/x") {
                    ChatPane(chat, null, false, null, ConnState.Online, {}, {})
                }
            },
            {
                SessionScreen(twoChatSession, null, ConnState.Online, now, {}, shownChat = "ahp-chat://default/y") {
                    ChatPane(chat, null, false, null, ConnState.Reconnecting(1, null), {}, {}, actions = chatActions())
                }
            },
            {
                SessionScreen(twoChatSession, null, ConnState.Online, now, {}, shownChat = "ahp-chat://default/x") {
                    ChatPane(chat, null, false, null, ConnState.Online, {}, {}, actions = chatActions(running = true))
                }
            },
        )
    }

    @Test
    fun sessionScreenWithItsMenuOpen() {
        rule.setContent { AhpTheme { SessionScreen(twoChatSession, null, ConnState.Online, now, {}, shownChat = "ahp-chat://default/y", manage = manageActions(), sessionUri = "ahp-session:/s") {} } }
        rule.onNodeWithTag("session_menu").performClick()
        rule.waitForIdle()

        check()
    }

    private val relatedChatSession: SessionState = Ahp.json.decodeFromString(
        SessionState.serializer(),
        """{"provider":"copilotcli","title":"Fix the build","status":56,"lifecycle":"ready","activeClients":[],"defaultChat":"ahp-chat://default/x",
            "chats":[{"resource":"ahp-chat://default/x","title":"Main chat","status":33,"modifiedAt":"2026-10-26T10:29:00.000Z"},
                     {"resource":"ahp-chat://default/f","title":"Try plan B","status":1,"modifiedAt":"2026-10-26T10:28:00.000Z","origin":{"kind":"fork","chat":"ahp-chat://default/x","turnId":"t1"}},
                     {"resource":"ahp-chat://default/w","title":"Side chat waiting","status":56,"modifiedAt":"2026-10-26T10:28:00.000Z","origin":{"kind":"sideChat","chat":"ahp-chat://default/x","turnId":"t2"}},
                     {"resource":"ahp-chat://default/a","title":"Explore the repo","status":33,"modifiedAt":"2026-10-26T10:28:00.000Z","origin":{"kind":"tool","chat":"ahp-chat://default/x","toolCallId":"c1"}},
                     {"resource":"ahp-chat://default/h","title":"Index the repo","status":33,"modifiedAt":"2026-10-26T10:28:00.000Z","interactivity":"hidden"}]}""",
    )

    @Test
    fun theChatSwitcherAndItsSheetAreAccessible() {
        rule.setContent { AhpTheme { SessionScreen(relatedChatSession, null, ConnState.Online, now, {}, shownChat = "ahp-chat://default/f") {} } }
        check()

        rule.onNodeWithTag("chat_switcher_open").performClick()
        rule.waitForIdle()
        check()

        // The agent's chats, folded at first, are checked unfolded too.
        rule.onNodeWithTag("chat_switcher_group_toggle").performClick()
        rule.waitForIdle()
        check()

        // And with the hidden chats shown, the toggle on and their group listed.
        rule.onNodeWithTag("chat_switcher_show_hidden").performScrollTo().performClick()
        rule.waitForIdle()
        check()
    }

    @Test
    fun sessionScreenWithItsMenuOpenAndTheAlertItemInEveryState() {
        var watch by mutableStateOf(FinishedWatch())
        rule.setContent {
            AhpTheme {
                SessionScreen(
                    twoChatSession, null, ConnState.Online, now, {}, shownChat = "ahp-chat://default/y", sessionUri = "ahp-session:/s",
                    alerts = FinishedAlertsUi(watch, monitoring = true),
                ) {}
            }
        }
        rule.onNodeWithTag("session_menu").performClick()
        // The menu stays open while only the choice changes, so each way the alert item can look is checked.
        listOf(FinishedWatch(), FinishedWatch(sessions = setOf("ahp-session:/s")), FinishedWatch(all = true)).forEach {
            watch = it
            rule.waitForIdle()
            check()
        }
    }

    @Test
    fun sessionScreenWithItsDetailsSheetOpen() {
        var dark by mutableStateOf(false)
        rule.setContent { AhpTheme(dark) { SessionScreen(detail(), null, ConnState.Online, now, {}, shownChat = "ahp-chat://default/x") {} } }
        rule.onNodeWithTag("session_menu").performClick()
        rule.onNodeWithTag("menu_details").performClick()
        listOf(false, true).forEach { theme ->
            dark = theme
            rule.waitForIdle()
            check()
        }
    }

    @Test
    fun sessionScreenWithAnUnreadableAndAnArchivedSession() {
        val archived: SessionState = Ahp.json.decodeFromString(
            SessionState.serializer(),
            """{"provider":"copilotcli","title":"Old one","status":97,"lifecycle":"ready","activeClients":[],"chats":[]}""",
        )
        val starting: SessionState = Ahp.json.decodeFromString(
            SessionState.serializer(),
            """{"provider":"copilotcli","title":"New one","status":1,"lifecycle":"creating","activeClients":[],"chats":[]}""",
        )
        checkEach(
            { SessionScreen(archived, null, ConnState.Online, now, {}) },
            { SessionScreen(starting, null, ConnState.Online, now, {}) },
        )
    }

    private fun manageActions() = ManageActionsUi(
        agents = emptyList(),
        folders = emptyList(),
        setRead = { _, _ -> ManageResult.Done() },
        setArchived = { _, _ -> ManageResult.Done() },
        newChat = { ManageResult.Done() },
        newSession = { _, _, _ -> ManageResult.Done() },
        disposeSession = { ManageResult.Done() },
        disposeChat = { _, _ -> ManageResult.Done() },
    )

    private val everyRow = Transcript(
        title = "Fix the build",
        state = ActivityState.NEEDS_INPUT,
        activity = "Waiting on you",
        hasOlder = true,
        running = true,
        items = listOf(
            TranscriptItem.User("u1", "Please fix the failing build."),
            TranscriptItem.Reasoning("r1", "thinking", live = true),
            TranscriptItem.Reasoning("r0", "thought", live = false),
            TranscriptItem.Tool("t1", "Run in Terminal", "List the files", ToolState.WAITING_FOR_APPROVAL),
            TranscriptItem.Tool("t2", "Read file", "Open the build script", ToolState.RUNNING),
            TranscriptItem.Tool("t3", "Edit file", null, ToolState.FAILED),
            TranscriptItem.Tool("t4", "Search", "Find the setting", ToolState.DONE),
            TranscriptItem.Tool("t5", "Fetch page", null, ToolState.SIGN_IN_REQUIRED),
            TranscriptItem.Notice("n1", "Context was compacted"),
            TranscriptItem.Notice("n2", "Ended with an error", isError = true),
            TranscriptItem.Markdown("m0", "All **done**. The build now passes."),
            TranscriptItem.TurnEnd("e1", TurnOutcome.DONE, 64_000),
            TranscriptItem.TurnEnd("e2", TurnOutcome.STOPPED, null),
            TranscriptItem.TurnEnd("e3", TurnOutcome.FAILED, 4_000),
            TranscriptItem.Question("q1", InputRequestView("Question", "Which branch?", emptyList()), answered = false),
            TranscriptItem.Other("o1", "Content this app cannot show"),
        ),
    )

    @Test
    fun chatScreenInEveryState() {
        val plain = Transcript("Fix the build", ActivityState.IN_PROGRESS, null, listOf(TranscriptItem.User("u1", "Hello")), hasOlder = false)
        checkEach(
            { ChatScreen(everyRow, null, false, null, ConnState.Online, {}, {}, {}) },
            { ChatScreen(everyRow, null, true, null, ConnState.Online, {}, {}, {}) },
            { ChatScreen(everyRow, null, false, java.io.IOException("offline"), ConnState.Online, {}, {}, {}) },
            { ChatScreen(plain, null, false, null, ConnState.Reconnecting(2, null), {}, {}, {}) },
            { ChatScreen(Transcript("Chat", ActivityState.IDLE, null, emptyList(), false), null, false, null, ConnState.Online, {}, {}, {}) },
            { ChatScreen(null, null, false, null, ConnState.Online, {}, {}, {}) },
            { ChatScreen(null, ChatGoneException("ahp-chat:/x"), false, null, ConnState.Online, {}, {}, {}) },
            { ChatScreen(null, IllegalStateException("x"), false, null, ConnState.Online, {}, {}, {}) },
        )
    }

    @Test
    fun chatScreenOnceMarkdownHasRendered() {
        val withMarkdown = Transcript(
            "Fix the build", ActivityState.IN_PROGRESS, null,
            listOf(TranscriptItem.Markdown("m1", "# Plan\n\nRun the **build** and read [the docs](https://example.com/docs).\n\n- one\n- two\n\n```kotlin\nval x = 1\n```")),
            hasOlder = false,
        )
        rule.setContent { AhpTheme { ChatScreen(withMarkdown, null, false, null, ConnState.Online, {}, {}, {}) } }
        rule.waitUntil(timeoutMillis = 10_000) { rule.onAllNodesWithText("Plan").fetchSemanticsNodes().isNotEmpty() }

        check()
    }

    @Test
    fun chatScreenWithEveryBlockOpen() {
        val common = """"toolCallId":"c1","toolName":"run_in_terminal","displayName":"Run in Terminal""""
        val content = listOf(
            """{"type":"text","text":"file one\nfile two"}""",
            """{"type":"terminal","resource":"ahp-terminal:/a","title":"Build","isPty":false,"result":{"exitCode":2,"preview":"error: no such file","truncated":true}}""",
            """{"type":"terminal","resource":"ahp-terminal:/b","title":"Server","isPty":true}""",
            """{"type":"fileEdit","before":{"uri":"file:///work/repo/a.txt","content":{"uri":"ahp-content:/1"}},"after":{"uri":"file:///work/repo/a.txt","content":{"uri":"ahp-content:/2"}},"diff":{"added":12,"removed":3}}""",
            """{"type":"subagent","resource":"ahp-chat:/s","title":"Explore","agentName":"explore","description":"Look around the repo"}""",
            """{"type":"embeddedResource","contentType":"image/png","data":"AAAA"}""",
            """{"type":"hologram","x":1}""",
        ).joinToString(",")
        val done = Ahp.json.decodeFromString(
            ToolCallState.serializer(),
            """{"status":"completed",$common,"invocationMessage":"Run it","toolInput":${JsonPrimitive("""{"command":"ls -la","timeout":30}""")},"confirmed":"not-needed","success":false,"pastTenseMessage":"Ran it","content":[$content],"error":{"message":"the build failed"}}""",
        )
        val waiting = Ahp.json.decodeFromString(
            ToolCallState.serializer(),
            """{"status":"pending-confirmation",$common,"invocationMessage":"Run it","toolInput":"{}","confirmationTitle":"Run this command?","options":[]}""",
        )
        val open = Transcript(
            "Fix the build", ActivityState.NEEDS_INPUT, null, hasOlder = false,
            items = listOf(
                TranscriptItem.Reasoning("r1", "I compared the two build scripts.", live = false),
                TranscriptItem.Tool("t1", "Run in Terminal", "List the files", ToolState.FAILED, done),
                TranscriptItem.Tool("t2", "Run in Terminal", "Apply the fix", ToolState.WAITING_FOR_APPROVAL, waiting),
            ),
        )
        rule.setContent { AhpTheme { ChatScreen(open, null, false, null, ConnState.Online, {}, {}, {}, expanded = setOf("r1", "t1", "t2"), onToggle = {}) } }
        rule.waitUntil(timeoutMillis = 10_000) { rule.onAllNodesWithText("compared the two build scripts", substring = true).fetchSemanticsNodes().isNotEmpty() }

        check()
    }

    @Test
    fun chatScreenWithEveryBlockClosed() {
        val closed = Transcript(
            "Fix the build", ActivityState.IN_PROGRESS, null, hasOlder = false,
            items = listOf(
                TranscriptItem.Reasoning("r1", "I compared the two build scripts.", live = true),
                TranscriptItem.Tool("t1", "Run in Terminal", "List the files", ToolState.DONE, Ahp.json.decodeFromString(
                    ToolCallState.serializer(),
                    """{"status":"completed","toolCallId":"c1","toolName":"x","displayName":"Run in Terminal","invocationMessage":"Run it","toolInput":"{}","confirmed":"not-needed","success":true,"pastTenseMessage":"Ran it"}""",
                )),
            ),
        )
        rule.setContent { AhpTheme { ChatScreen(closed, null, false, null, ConnState.Online, {}, {}, {}) } }
        rule.waitForIdle()

        check()
    }

    @Test
    fun chatScreenWithFoldedAndOpenRunsOfStepsAndAComposerWithSteer() {
        val steps = Transcript(
            "Fix the build", ActivityState.IN_PROGRESS, null, hasOlder = false,
            items = listOf(
                TranscriptItem.User("u1", "Fix it"),
                TranscriptItem.Tool("t1", "Read file", "a.txt", ToolState.DONE),
                TranscriptItem.Tool("t2", "Run in Terminal", "dotnet build", ToolState.FAILED),
                TranscriptItem.Markdown("m1", "The build failed."),
                TranscriptItem.Reasoning("r1", "Look at the log.", live = false),
                TranscriptItem.Tool("t3", "Read file", "log.txt", ToolState.DONE),
                TranscriptItem.Notice("n1", "Context was compacted"),
                TranscriptItem.Tool("t4", "Edit", "b.txt", ToolState.RUNNING),
                TranscriptItem.Tool("t5", "Run in Terminal", "dotnet build", ToolState.RUNNING),
            ),
        )
        rule.setContent {
            AhpTheme { ChatScreen(steps, null, false, null, ConnState.Online, {}, {}, {}, expanded = setOf("steps:r1"), onToggle = {}, actions = chatActions(running = true)) }
        }
        rule.onNodeWithTag("composer_input").performTextInput("Also lint")
        rule.waitForIdle()

        check()
    }

    private val phoneKey = PhoneToolsController.PairingView(
        DeviceKeyStatus.READY,
        PairingInfo("0123456789abcdef0123456789abcdef", "0123 4567 89AB CDEF 0123 4567 89AB CDEF", "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEfD4pYvJm0m4oUZtqE7xX8mJqVn5l0xkq7r2s0o3u8v9wY1zA2bC3dE4fG5hI6jK7lM8nO9pQ0rS1tU2vW3xY4w=="),
    )

    private val phoneSessions = listOf(
        PhoneSessionChoice("ahp-session:/a", "Fix the build", "repo-a"),
        PhoneSessionChoice("ahp-session:/b", "Untitled session"),
    )

    private fun phoneTools(
        allowed: Boolean,
        acting: Boolean = true,
        supported: Boolean = true,
        notifications: Boolean = true,
        pairing: PhoneToolsController.PairingView? = phoneKey,
        picked: Set<String> = emptySet(),
        sessions: List<PhoneSessionChoice> = phoneSessions,
    ) = PhoneToolsSettings(
        allowed = allowed, onAllowedChange = {}, supported = supported, actingAllowed = acting, notificationsAllowed = notifications,
        presence = Presence.AWAY, onPresenceChange = {}, sessions = sessions, picked = picked, onPick = { _, _ -> },
        pairing = pairing, onMakeKey = {}, onCopyKey = {}, onShareKey = {},
    )

    @Test
    fun thePhoneToolsTileInEveryStateAtNormalAndAtTheLargestText() {
        val states = listOf(
            phoneTools(allowed = false),
            phoneTools(allowed = false, acting = false),
            phoneTools(allowed = false, supported = false),
            phoneTools(allowed = true),
            phoneTools(allowed = true, notifications = false, picked = setOf("ahp-session:/a")),
            phoneTools(allowed = true, pairing = PhoneToolsController.PairingView(DeviceKeyStatus.MISSING, null)),
            phoneTools(allowed = true, pairing = PhoneToolsController.PairingView(DeviceKeyStatus.MISSING, null, error = "the phone could not make a decision key; is a screen lock set?")),
            phoneTools(allowed = true, pairing = PhoneToolsController.PairingView(DeviceKeyStatus.INVALIDATED, null)),
            phoneTools(allowed = true, pairing = PhoneToolsController.PairingView(DeviceKeyStatus.UNSUPPORTED, null)),
            phoneTools(allowed = true, pairing = null, sessions = emptyList()),
        )
        var current by mutableStateOf(states.first())
        var scale by mutableStateOf(1f)
        var dark by mutableStateOf(false)
        rule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = scale)) {
                AhpTheme(dark) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        TileCard(shape = connectedShape(0, 1)) { Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { PhoneToolsSection(current) } }
                    }
                }
            }
        }
        for (theme in listOf(false, true)) {
            dark = theme
            for (fontScale in listOf(1f, 2f)) {
                scale = fontScale
                for (state in states) {
                    current = state
                    rule.waitForIdle()
                    // Only what is on screen is checked, so each part of a tall tile is brought into view in turn.
                    for (tag in listOf("phone_tools_toggle", "phone_presence_section", "phone_pair_section", "phone_sessions_section", "phone_session_ahp-session:/b")) {
                        if (rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()) {
                            rule.onNodeWithTag(tag).performScrollTo()
                            check()
                        }
                    }
                }
            }
        }
    }

    @Test
    fun theSettingsScreenWithThePhoneToolsTileOn() {
        checkEach(
            { SettingsScreen({}, monitorEnabled = true, interactionAllowed = true, managementAllowed = true, phoneTools = phoneTools(allowed = false)) },
            { SettingsScreen({}, interactionAllowed = true, managementAllowed = true, phoneTools = phoneTools(allowed = true)) },
        )
    }

    @Test
    fun theDecisionCardInEveryStateAtNormalAndAtTheLargestText() {
        val rows = listOf(
            GateRow("1", "Guard null user in the profile loader", detail = "Adds a null check in UserService.cs before the lookup.", source = "bot"),
            GateRow("2", "Rename helper"),
            GateRow("3", "Drop the legacy flag", detail = "line one\nline two"),
        )
        val request = PhoneDecisionRequest("g-0123456789abcdef", "Cycle 1 of 3", rows, PhoneDecision.rowsHash(rows), "ab".repeat(32))
        var scale by mutableStateOf(1f)
        var dark by mutableStateOf(false)
        rule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = scale)) {
                AhpTheme(dark) { DecisionCard(request, onSubmit = {}, onDismiss = {}) }
            }
        }

        fun cardCheck() = rule.onNodeWithTag("decision_card").tryPerformAccessibilityChecks()
        fun choose(row: String, action: GateAction) { rule.onNodeWithTag("decision_${row}_${action.wire}").performScrollTo().performClick() }
        for (theme in listOf(false, true)) {
            dark = theme
            for (fontScale in listOf(1f, 2f)) {
                scale = fontScale
                rule.waitForIdle()
                cardCheck()
                rule.onNodeWithTag("decision_text_3").performScrollTo()
                cardCheck()
            }
        }
        // Deciding, an edit with no note (an error), the note, and the whole thing decided, at the largest text.
        scale = 2f
        dark = false
        choose("1", GateAction.APPLY)
        choose("2", GateAction.EDIT)
        rule.waitForIdle()
        cardCheck()
        rule.onNodeWithTag("decision_2_note").performScrollTo().performTextInput("rename it to tidy")
        choose("3", GateAction.SKIP)
        rule.waitForIdle()
        cardCheck()
        rule.onNodeWithTag("decision_submit").assertIsEnabled()
        cardCheck()
    }

    /**
     * Rows the way the PR gates build them (PrShapedRows: long, awkward text and a 64-character source) at the largest text, in both themes, at the top and at
     * the last row, and then with every row decided and Submit offered. This is the structure check (touch targets, labels, order); that the text is legible
     * in each theme is asserted in DecisionCardTest, because the contrast check here does not see text painted in the background colour.
     */
    private fun theDecisionCardOfAPrGateChecksAtTheLargestText(rows: List<GateRow>, gateId: String, title: String = "PR 1234: ${rows.size} review threads") {
        val request = PrShapedRows.request(rows, title = title, gateId = gateId)
        var dark by mutableStateOf(false)
        rule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                AhpTheme(dark) { DecisionCard(request, onSubmit = {}, onDismiss = {}) }
            }
        }
        fun cardCheck() = rule.onNodeWithTag("decision_card").tryPerformAccessibilityChecks()

        for (theme in listOf(false, true)) {
            dark = theme
            rule.waitForIdle()
            cardCheck()
            rule.onNodeWithTag("decision_text_${rows.last().id}").performScrollTo()
            cardCheck()
        }
        rows.forEach { rule.onNodeWithTag("decision_${it.id}_apply").performScrollTo().performClick() }
        rule.waitForIdle()
        rule.onNodeWithTag("decision_submit").assertIsEnabled()
        cardCheck()
    }

    @Test
    fun theDecisionCardWithTwentyPrShapedRowsInBothThemesAtTheLargestText() =
        theDecisionCardOfAPrGateChecksAtTheLargestText(PrShapedRows.gateA(), "g-0123456789abcdef")

    @Test
    fun theDecisionCardWithAGateBInBothThemesAtTheLargestText() =
        theDecisionCardOfAPrGateChecksAtTheLargestText(PrShapedRows.gateB(), "g-0123456789abcdee")

    @Test
    fun theDecisionCardWithTwentyGateCRowsInBothThemesAtTheLargestText() =
        theDecisionCardOfAPrGateChecksAtTheLargestText(GateCShapedRows.rows(), "g-0123456789abcdef", GateCShapedRows.TITLE)

    /** A check that can never fail proves nothing, so this feeds it a screen with a defect and expects it to object. */
    @Test
    fun theCheckerItselfCatchesADefect() {
        rule.setContent { Box(Modifier.size(16.dp).clickable { }) }

        val failed = runCatching { check() }.isFailure

        assertTrue("a 16 dp clickable with no label should fail the accessibility checks", failed)
    }

    /** One `setContent` per test is all Compose allows, so the screen is swapped through state and checked after each swap. */
    private fun checkEach(vararg screens: @Composable () -> Unit) {
        var current by mutableStateOf<@Composable () -> Unit>({})
        rule.setContent { AhpTheme { current() } }
        screens.forEach {
            current = it
            rule.waitForIdle()
            check()
        }
    }
}
