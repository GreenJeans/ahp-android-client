package dev.ahpclient.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.microsoft.agenthostprotocol.generated.RootState
import com.microsoft.agenthostprotocol.generated.SessionState
import com.microsoft.agenthostprotocol.generated.SessionSummary
import dev.ahpclient.ai.QuickReplyController
import dev.ahpclient.app.AppController
import dev.ahpclient.direct.DirectHost
import dev.ahpclient.app.AppState
import dev.ahpclient.app.ConnectedHost
import dev.ahpclient.app.HostAlertRows
import dev.ahpclient.app.HostAlertText
import dev.ahpclient.app.HostCatalog
import dev.ahpclient.app.HostRef
import dev.ahpclient.app.OpenChat
import dev.ahpclient.app.PushArrivals
import dev.ahpclient.app.SignInStep
import dev.ahpclient.app.WriteGatePointer
import dev.ahpclient.data.UiSettings
import dev.ahpclient.platform.IOException
import dev.ahpclient.security.VaultCryptoException
import dev.ahpclient.state.ChangeStats
import dev.ahpclient.state.ChangesetEntry
import dev.ahpclient.state.ChatConfig
import dev.ahpclient.state.ChatInteractor
import dev.ahpclient.state.ChatSwitcher
import dev.ahpclient.state.ConnState
import dev.ahpclient.state.CustomAgents
import dev.ahpclient.state.CustomizationCategory
import dev.ahpclient.state.HostExtras
import dev.ahpclient.state.displayPath
import dev.ahpclient.state.isRead
import dev.ahpclient.state.HostFileTarget
import dev.ahpclient.state.HostSession
import dev.ahpclient.state.HostSessionEntry
import dev.ahpclient.state.HostTerminalEntry
import dev.ahpclient.state.Inbox
import dev.ahpclient.state.AskText
import dev.ahpclient.state.InboxReader
import dev.ahpclient.state.InteractMessages
import dev.ahpclient.state.ManageResult
import dev.ahpclient.state.ModelOptions
import dev.ahpclient.state.SlashCommands
import dev.ahpclient.state.Transcript
import dev.ahpclient.ui.chat.ChatActionsUi
import dev.ahpclient.ui.chat.ChatPane
import dev.ahpclient.ui.chat.ChatPlaceKeeper
import dev.ahpclient.ui.chat.ChatScreen
import dev.ahpclient.ui.chat.RichModalRequest
import dev.ahpclient.ui.chat.rememberTranscript
import dev.ahpclient.ui.theme.AhpTheme
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import dev.ahpclient.push.PushToggle

/** Picks the screen for the current [AppState]. Holds no state of its own beyond what the controller and the settings expose. */
@Composable
fun AppRoot(
    controller: AppController,
    ui: UiSettings,
    onOpenGitHub: (String) -> Unit,
    onCopyCode: (String) -> Unit,
    notificationsAllowed: Boolean = true,
    /** Each host's own monitoring and finished-alert switches. */
    hostAlerts: HostAlertsUi = HostAlertsUi(),
    /** How many notification taps asked for a session; each one closes the side menu, even when that session is already open. */
    sessionRequests: Int = 0,
    quickReplyProvider: QuickReplyController? = null,
    /** Push notifications from hosts, where the platform has them; null shows no Notifications switch. */
    push: PushSettingsUi? = null,
    /** The sideloaded GitHub build (Android's `github` flavor), where Pro is included: the platform says so, since shared code has no BuildConfig. */
    githubBuild: Boolean = false,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val catalog by controller.hosts.collectAsStateWithLifecycle()
    val theme by ui.theme.collectAsStateWithLifecycle()
    PlatformBackHandler(enabled = (state as? AppState.SignedOut)?.step is SignInStep.AwaitingApproval || catalog.signInStep is SignInStep.AwaitingApproval) { controller.cancelSignIn() }
    // The wrap choices are read where the text is drawn, deep in the chat and the viewers, so they are provided once here.
    CompositionLocalProvider(LocalLineWrap provides ui) {
        AhpTheme(theme) {
            // Every screen but the loading one brings its own bar and applies the system-bar insets itself.
            Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                when (val current = state) {
                    AppState.Restoring -> Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars).testTag("restoring"), contentAlignment = Alignment.Center) { Busy("Loading…") }
                    is AppState.SignedOut -> SignInScreen(current, controller::signIn, controller::cancelSignIn, onOpenGitHub, onCopyCode, onUseDirect = controller::useDirectHosts, onTryDemo = controller::openDemoWorkspace)
                    // One call for both, so that going from the host list to a host (and back) keeps the menu, and the sheet over it, as they are.
                    AppState.Hosts, is AppState.Connected -> Shell(controller, ui, catalog, current as? AppState.Connected, notificationsAllowed, hostAlerts, sessionRequests, quickReplyProvider, onOpenGitHub, onCopyCode, push, githubBuild)
                }
            }
        }
    }
}

/** The screens a signed-in person moves between: the main page (the open session, or nothing but the side menu) with the side menu, settings, and the inbox. */
private enum class Page { MAIN, SETTINGS, INBOX, NEW_SESSION }

/**
 * Everything once signed in: a side menu (the host, the inbox, a new session, Settings, the sessions) over the main page, which is the
 * open session. With no session the menu is the home page: open, and held open, over an empty background. The host row of the menu
 * opens the hosts in a sheet over it; Settings and the inbox are screens of their own, left by Back to the menu. [connected] is null
 * while no host is connected, and [hosts] is what can be connected to either way.
 */
@Composable
private fun Shell(
    controller: AppController,
    ui: UiSettings,
    hosts: HostCatalog,
    connected: AppState.Connected?,
    notificationsAllowed: Boolean,
    hostAlerts: HostAlertsUi,
    sessionRequests: Int,
    quickReplyProvider: QuickReplyController? = null,
    onOpenGitHub: (String) -> Unit = {},
    onCopyCode: (String) -> Unit = {},
    push: PushSettingsUi? = null,
    githubBuild: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    val platformUi = rememberPlatformUiActions()
    val proUnlocked by controller.proUnlocked.collectAsStateWithLifecycle()
    val interactionAllowed by controller.interactionAllowed.collectAsStateWithLifecycle()
    val managementAllowed by controller.managementAllowed.collectAsStateWithLifecycle()
    val textScale by ui.textScale.collectAsStateWithLifecycle()
    val theme by ui.theme.collectAsStateWithLifecycle()
    val keepAwake by ui.keepAwake.collectAsStateWithLifecycle()
    val showHostOnSessions by ui.showHostOnSessions.collectAsStateWithLifecycle()
    val quickReplyMode by ui.quickReplyMode.collectAsStateWithLifecycle()
    val googleAiConfig by ui.googleAiConfig.collectAsStateWithLifecycle()
    val nanoStatus = quickReplyProvider?.status?.collectAsStateWithLifecycle()?.value
    val savedFilter by ui.sessionFilter.collectAsStateWithLifecycle()
    val connectedHosts by controller.connectedHosts.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableStateOf(Page.MAIN) }
    var hostSheet by rememberSaveable { mutableStateOf(false) }
    var showArchived by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    // The label of the changeset being opened, kept here so the screen can name it; the host's own title is not needed.
    var changesetTitle by rememberSaveable { mutableStateOf<String?>(null) }
    // Kept here, above the page switch, so the list keeps its scroll position while the menu is closed and opened.
    val listState = rememberLazyListState()

    val pushIds by (push?.coordinator?.installIds ?: remember { MutableStateFlow(emptyMap()) }).collectAsStateWithLifecycle()
    val alerts = hostAlerts.forHost(connected?.host?.id, pushIds.keys)
    val pushStatus by (push?.coordinator?.status ?: remember { MutableStateFlow(emptyMap()) }).collectAsStateWithLifecycle()
    val pushArrivals by (push?.coordinator?.arrivals ?: remember { flowOf(PushArrivals.NotRecorded) }).collectAsStateWithLifecycle(PushArrivals.NotRecorded)
    val open = connected?.open
    // One of the host's own terminals, over the session or over nothing: it is the host's, not a session's.
    val hostTerminal = connected?.terminal
    // A session's own chat is part of the session page, left by leaving the session. Only a subagent's transcript is a screen over it.
    val screens = OverlayScreens(
        subagent = open?.chat?.parent != null,
        changeset = open?.changeset != null,
        diff = open?.changeset?.diff != null,
        terminal = open?.terminal != null || hostTerminal != null,
        canvas = open?.canvas != null,
    )
    val overlayOpen = screens.any
    OverlayBackHandlers(
        screens,
        onCloseChat = controller::closeChat,
        onCloseCanvas = controller::closeCanvas,
        onCloseTerminal = controller::closeTerminal,
        onCloseChangeset = controller::closeChangeset,
        onCloseDiff = controller::closeDiff,
    )
    // What is on the main page, for the menu: the session, or a host terminal opened with none. Either one lets the held-open menu close.
    val onScreen = open?.uri ?: hostTerminal?.uri
    val menu = rememberHomeMenu(onScreen, page != Page.MAIN)
    CloseMenuOnRequest(sessionRequests, menu)
    // A host that connects, or goes (removing the connected host from Settings), brings the menu back: Settings and the inbox are of the
    // host they were opened on.
    OnConnectionChange(connected != null) { if (page != Page.MAIN) page = Page.MAIN }
    OfferHostsOnce(connected != null, hosts) { hostSheet = true }

    val activeHostList = remember(connectedHosts, connected?.host, connected?.session) {
        if (connectedHosts.isNotEmpty()) {
            connectedHosts
        } else if (connected != null) {
            listOf(ConnectedHost(connected.host, connected.session))
        } else {
            emptyList()
        }
    }

    // When all connected hosts change completely, reset the transient search and archive toggle.
    var shownHostSet by rememberSaveable { mutableStateOf(activeHostList.map { it.host.id }.toSet()) }
    LaunchedEffect(activeHostList.map { it.host.id }.toSet()) {
        val currentIds = activeHostList.map { it.host.id }.toSet()
        if (currentIds.isEmpty() || (shownHostSet.isNotEmpty() && currentIds.intersect(shownHostSet).isEmpty())) {
            query = ""
            showArchived = false
            listState.scrollToItem(0)
        }
        shownHostSet = currentIds
    }

    val multiHostEntries = ArrayList<HostSessionEntry>()
    val hostConnections = ArrayList<Pair<HostRef, ConnState?>>(activeHostList.size)
    val rawManageTargets = ArrayList<HostManageTarget>(activeHostList.size)
    val offlineHosts = HashMap<String, String>()
    // Whether an empty inbox can be called empty: every connected host is online and has sent its own list.
    var gatesKnown = activeHostList.isNotEmpty()
    for (ch in activeHostList) {
        androidx.compose.runtime.key(ch.host.id) {
            val hostSessions by ch.session.root.sessions.collectAsStateWithLifecycle()
            val hostConn by ch.session.connection.collectAsStateWithLifecycle()
            val hostCanManage by ch.session.canManage.collectAsStateWithLifecycle()
            val hostStale by ch.session.root.stale.collectAsStateWithLifecycle()
            val hostSeeded by ch.session.root.seeded.collectAsStateWithLifecycle()
            if (hostConn != ConnState.Online || !hostSeeded) gatesKnown = false
            val hostRoot by ch.session.root.root.collectAsStateWithLifecycle()
            val hostMissingFolders by ch.session.refusals.missingFolders.collectAsStateWithLifecycle()
            val hostWaitingSince by ch.session.episodes.since.collectAsStateWithLifecycle()
            hostSessions.mapTo(multiHostEntries) { s -> HostSessionEntry(host = ch.host, summary = s, waitingSince = hostWaitingSince[s.resource]) }
            hostConnections += ch.host to hostConn
            AskText.offline(hostConn, hostStale)?.let { offlineHosts[ch.host.id] = it }
            if (hostCanManage && !hostStale) {
                val hostManager = remember(controller, ch.session) { controller.managerFor(ch.session) }
                val target = remember(hostManager, ch.host.id, ch.host.name, hostRoot, hostSessions, hostMissingFolders, hostSeeded) {
                    HostManageTarget(
                        hostId = ch.host.id,
                        hostName = ch.host.name,
                        agents = hostManager.offeredAgents().map { AgentOption(it.provider, it.displayName) },
                        folders = hostManager.offeredFolders(),
                        newSession = hostManager::newSession,
                        sessionSettings = hostManager::sessionSettings,
                        settingCompletions = hostManager::settingCompletions,
                        models = { provider -> ModelOptions.forProvider(hostRoot?.agents.orEmpty(), provider) },
                        customAgents = CustomAgents.of(null, hostRoot),
                        recents = if (hostSeeded) hostManager.offeredRecents() else null,
                    )
                }
                rawManageTargets += target
            }
        }
    }
    val orderedManageTargets = remember(rawManageTargets, connected?.host?.id) {
        val focusedId = connected?.host?.id
        rawManageTargets.sortedByDescending { it.hostId == focusedId }
    }

    val connection = connected?.let { it.session.connection.collectAsStateWithLifecycle().value }
    val canManage = connected?.let { it.session.canManage.collectAsStateWithLifecycle().value } == true
    val canInteract = connected?.let { it.session.canInteract.collectAsStateWithLifecycle().value } == true
    val rootState = connected?.let { it.session.root.root.collectAsStateWithLifecycle().value }
    val listed: List<SessionSummary> = connected?.let { it.session.root.sessions.collectAsStateWithLifecycle().value }.orEmpty()
    // The list is only what was saved last time until the host sends its own: to look at, with nothing in it to act on.
    val stale = connected?.let { it.session.root.stale.collectAsStateWithLifecycle().value } == true
    // Whether the host's own list has arrived: before it, the needs-you line says nothing rather than a false zero.
    val sessionsSeeded = connected?.let { it.session.root.seeded.collectAsStateWithLifecycle().value } == true
    val waitingSince = connected?.let { it.session.episodes.since.collectAsStateWithLifecycle().value }.orEmpty()
    // Once this host has refused to add a folder on this connection, "Add folder" is not offered again for it.
    val addFolderRefusal = connected?.let { it.session.refusals.addFolder.collectAsStateWithLifecycle().value }
    // The same for removing a folder, kept apart: each is hidden only after its own refusal.
    val removeFolderRefusal = connected?.let { it.session.refusals.removeFolder.collectAsStateWithLifecycle().value }
    // Folders the focused host has reported missing on this connection, so they drop out of the folder pickers at once.
    val missingFolders = connected?.let { it.session.refusals.missingFolders.collectAsStateWithLifecycle().value }.orEmpty()
    val now by rememberNow()
    // Where the person is needed, across all connected hosts: what waits on them, and what finished unread.
    val inbox = remember(multiHostEntries, now) { Inbox.fromEntries(multiHostEntries, now) }
    // Nothing to look after sessions with unless the connection is on the manage tier: no controls, not disabled ones. Nor from a stale list.
    val manageActions = if (canManage && !stale) {
        remember(controller.manager, rootState, listed, orderedManageTargets, addFolderRefusal, removeFolderRefusal, missingFolders, sessionsSeeded) {
            ManageActionsUi(
                agents = controller.manager.offeredAgents().map { AgentOption(it.provider, it.displayName) },
                folders = controller.manager.offeredFolders(),
                setRead = controller.manager::setRead,
                setArchived = controller.manager::setArchived,
                newChat = controller.manager::newChat,
                newSession = controller.manager::newSession,
                sessionSettings = controller.manager::sessionSettings,
                settingCompletions = controller.manager::settingCompletions,
                models = { provider -> ModelOptions.forProvider((rootState as? RootState)?.agents.orEmpty(), provider) },
                customAgents = CustomAgents.of(null, rootState as? RootState),
                disposeSession = controller.manager::disposeSession,
                disposeChat = controller.manager::disposeChat,
                hosts = orderedManageTargets,
                recents = if (sessionsSeeded) controller.manager.offeredRecents() else null,
                setTitle = controller.manager::setTitle,
                setChatRead = controller.manager::setChatRead,
                setChatArchived = controller.manager::setChatArchived,
                controlMcpServer = controller.manager::controlMcpServer,
                toggleCustomization = controller.manager::toggleCustomization,
                addWorkingDirectory = controller.manager::addWorkingDirectory,
                removeWorkingDirectory = controller.manager::removeWorkingDirectory,
                addFolderRefusal = addFolderRefusal,
                removeFolderRefusal = removeFolderRefusal,
            )
        }
    } else {
        null
    }
    // With no session the menu is held open, and the session that opens closes it (HomeMenu); over a session it is closed here, so that
    // picking the session that is already open, or another, closes it too.
    var drawerRequestedChat by rememberSaveable { mutableStateOf<String?>(null) }
    val showSession = { uri: String -> menu.close(); drawerRequestedChat = null; controller.showSession(uri) }
    val showSessionOnHost = { hostId: String?, uri: String -> menu.close(); drawerRequestedChat = null; controller.showSession(uri, hostId) }
    // The task typed on the new-session page, waiting for the new session's chat to take it. Held in memory only (it can carry files),
    // and dropped once another session is opened, so it is never sent anywhere but the session it was written for.
    var firstMessage by remember { mutableStateOf<FirstMessage?>(null) }
    LaunchedEffect(open?.uri) {
        val waiting = firstMessage
        if (waiting != null && open?.uri != null && open.uri != waiting.sessionUri) firstMessage = null
    }
    val showSubChatOnHost = { hostId: String?, sessionUri: String, chatUri: String ->
        menu.close()
        drawerRequestedChat = chatUri
        controller.showSession(sessionUri, hostId)
        controller.selectChat(chatUri)
    }
    val addHost: suspend (String, String, String) -> String? = { name, address, token ->
        when (val result = controller.addDirectHost(name, address, token)) {
            is AppController.AddHostResult.Added -> null
            is AppController.AddHostResult.Invalid -> result.reason
            AppController.AddHostResult.NotSaved -> "The host could not be saved on this phone."
        }
    }
    val editHost: suspend (DirectHost, String, String, String?) -> String? = { host, name, address, token ->
        when (val result = controller.editDirectHost(host.id, name, address, token)) {
            is AppController.EditHostResult.Saved -> null
            is AppController.EditHostResult.Invalid -> result.reason
            AppController.EditHostResult.NotSaved -> "The change could not be saved on this phone."
        }
    }

    // Kept here, not in Settings, because Settings can be left (its host went, say) while a system file screen is still over the app.
    var hostFileMessage by rememberSaveable { mutableStateOf<String?>(null) }
    val hostFiles = rememberHostFileDriver(
        export = {
            try {
                controller.exportHosts()
            } catch (_: IOException) {
                null
            } catch (_: VaultCryptoException) {
                null
            }
        },
        onPicked = { text -> scope.launch { hostFileMessage = controller.importHosts(text).describe() } },
        onProblem = { hostFileMessage = it },
    )
    hostFileMessage?.let { HostFileResultDialog(it, onDismiss = { hostFileMessage = null }) }

    // The focused host's own terminals: only from the host's live root state, never a saved list.
    val hostTerminals = remember(rootState) { HostTerminalEntry.of(rootState) }
    // The focused host's automations (P7), offered only when its last `initialize` said it has them.
    val automationsOffered = connected?.session?.automations?.collectAsStateWithLifecycle()?.value != null
    var automationsOpen by rememberSaveable { mutableStateOf(false) }

    HomeDrawer(
        menu = menu,
        session = onScreen,
        pageOpen = page != Page.MAIN,
        overlayOpen = overlayOpen,
        onClosePage = { page = Page.MAIN },
        onLeaveApp = { platformUi.leaveApp() },
        drawerContent = {
            DrawerContent(
                host = connected?.host,
                connection = connection,
                sessions = listed,
                now = now,
                selected = open?.uri,
                showArchived = showArchived,
                onToggleArchived = { showArchived = !showArchived },
                query = query,
                onQueryChange = { query = it },
                listState = listState,
                manage = manageActions,
                watched = alerts.watch.sessions,
                onOpenHost = { hostSheet = true },
                onOpenSession = showSession,
                onOpenSettings = { page = Page.SETTINGS; menu.close() },
                onNewSession = { page = Page.NEW_SESSION; menu.close() },
                inboxCount = if (connected != null) inbox.gateCount else null,
                onOpenInbox = { page = Page.INBOX; menu.close() },
                stale = stale,
                entries = multiHostEntries,
                connectedHosts = activeHostList.map { it.host },
                filter = savedFilter,
                onFilterChange = ui::setSessionFilter,
                onOpenSessionOnHost = showSessionOnHost,
                terminals = hostTerminals,
                onOpenTerminal = { uri -> menu.close(); controller.openTerminal(uri) },
                onOpenAutomations = if (automationsOffered) ({ automationsOpen = true }) else null,
                selectedChat = open?.chat?.uri,
                onOpenSubChat = showSubChatOnHost,
                sessionsSeeded = sessionsSeeded,
                waitingSince = waitingSince,
                showHost = showHostOnSessions,
            )
        },
    ) {
        if (automationsOpen && automationsOffered && connected != null) {
            AutomationsHost(
                session = connected.session,
                controller = controller,
                onOpenSession = { uri -> automationsOpen = false; showSession(uri) },
                onDismiss = { automationsOpen = false },
                host = connected.host,
                // The master switch lives on the host's card in the hosts sheet; the sheet's status line leads there.
                onOpenMasterSwitch = { automationsOpen = false; hostSheet = true },
            )
        }
        when (page) {
            Page.SETTINGS -> {
                if (quickReplyProvider != null) {
                    LaunchedEffect(quickReplyProvider) { quickReplyProvider.refreshStatus() }
                }
                SettingsScreen(
                    onBack = { page = Page.MAIN },
                    signedIn = controller.isSignedIn,
                    tokenExpiresAt = hosts.tokenExpiresAt,
                    renews = hosts.renews,
                    onSignIn = controller::signIn,
                    onSignOut = controller::signOut,
                    accounts = hosts.accounts,
                    maxAccounts = controller.maxAccounts,
                    onAddAccount = controller::addAccount,
                    onSignOutAccount = controller::signOutAccount,
                    onRemoveAccount = controller::removeAccount,
                    direct = hosts.direct,
                    onAddHost = addHost,
                    // Removing the host that is connected ends its connection first (the controller does that).
                    onRemoveHost = { host -> scope.launch { controller.removeDirectHost(host.id) } },
                    // Editing the connected host's address or token ends its connection (the controller does that); a rename does not.
                    onEditHost = editHost,
                    hasToken = controller::directHostHasToken,
                    hostFiles = hostFiles,
                    connectedId = connected?.host?.id,
                    hostAlerts = HostAlertRows.of(
                        connected = activeHostList.map { it.host },
                        catalog = hosts,
                        monitoring = hostAlerts.monitoring,
                        finished = hostAlerts.finished,
                        pushOn = pushIds.keys,
                        arrivals = pushArrivals,
                        proUnlocked = proUnlocked,
                        now = now,
                    ),
                    onOpenHosts = { hostSheet = true },
                    notificationsAllowed = push?.notificationsAllowed ?: notificationsAllowed,
                    interactionAllowed = interactionAllowed,
                    interactionSupported = controller.interactionSupported,
                    onInteractionChange = { on ->
                        scope.launch { if (!controller.setInteraction(on)) platformUi.showToast("Could not save the setting") }
                    },
                    managementAllowed = managementAllowed,
                    appliesTo = controller.consentScope,
                    onManagementChange = { on ->
                        scope.launch { if (!controller.setManagement(on)) platformUi.showToast("Could not save the setting") }
                    },
                    textScale = textScale,
                    onTextScale = ui::setTextScale,
                    theme = theme,
                    onTheme = ui::setTheme,
                    keepAwake = keepAwake,
                    onKeepAwake = ui::setKeepAwake,
                    showHostOnSessions = showHostOnSessions,
                    onShowHostOnSessions = ui::setShowHostOnSessions,
                    quickReplyMode = quickReplyMode,
                    onQuickReplyMode = ui::setQuickReplyMode,
                    nanoStatus = nanoStatus,
                    onDownloadNano = quickReplyProvider?.let { { it.triggerDownload() } },
                    googleAiConfig = googleAiConfig,
                    onSaveGoogleAiConfig = quickReplyProvider?.let { provider ->
                        { enabled, modelName, systemPrompt, newApiKey, clearKey ->
                            provider.saveGoogleAiConfig(enabled, modelName, systemPrompt, newApiKey, clearKey)
                        }
                    },
                    onSaveExternalAiConfig = quickReplyProvider?.let { provider ->
                        { enabled, providerKind, endpointUrl, modelName, systemPrompt, newApiKey, clearKey ->
                            provider.saveGoogleAiConfig(
                                enabled = enabled,
                                modelName = modelName,
                                systemPrompt = systemPrompt,
                                newApiKey = newApiKey,
                                clearKey = clearKey,
                                providerKind = providerKind,
                                endpointUrl = endpointUrl,
                            )
                        }
                    },
                    onFetchAvailableModels = quickReplyProvider?.let { provider ->
                        { providerKind, endpointUrl, overrideApiKey ->
                            provider.fetchAvailableModels(providerKind, endpointUrl, overrideApiKey)
                        }
                    },
                    proUnlocked = proUnlocked,
                    githubBuild = githubBuild,
                    onPurchasePro = controller::purchasePro,
                    onRestorePro = controller::restorePro,
                    onDebugProChange = if (platformUi.isDebuggable) {
                        { on -> scope.launch { controller.setProUnlocked(on) } }
                    } else null,
                )
            }
            Page.INBOX -> {
                val reader = remember(controller) { InboxReader(controller::readWaiting) }
                val details by reader.details.collectAsStateWithLifecycle()
                // Read again whenever a session starts waiting, stops waiting, or changes: what a card says it waits for must be what it waits for.
                // Not from a stale list: those sessions may be gone, and a read that came to nothing would be kept until the session changes.
                LaunchedEffect(stale, inbox.waiting.map { it.row.resource to it.stamp }) { if (!stale) reader.refresh(inbox.waiting) }
                InboxScreen(
                    inbox = inbox,
                    details = details,
                    onBack = { page = Page.MAIN },
                    onOpen = { uri ->
                        page = Page.MAIN
                        val targetHostId = (inbox.waiting + inbox.finished).firstOrNull { it.row.resource == uri }?.row?.hostId
                        controller.showSession(uri, targetHostId)
                    },
                    canDecide = interactionAllowed,
                    onDecide = { decision, onSending ->
                        controller.decideToolCall(decision.chat, decision.toolCallId, decision.approve, decision.optionId, seen = decision.seen, onSending = onSending)
                    },
                    offline = offlineHosts,
                    onReread = reader::reread,
                    now = now,
                    manage = manageActions,
                    stale = stale,
                    showHost = showHostOnSessions,
                    gatesKnown = gatesKnown,
                )
            }
            Page.NEW_SESSION -> if (manageActions != null) {
                NewSessionScreen(
                    manage = manageActions,
                    onBack = { page = Page.MAIN },
                    onStarted = { started ->
                        firstMessage = started
                        page = Page.MAIN
                        showSessionOnHost(started.hostId, started.sessionUri)
                    },
                )
            } else {
                // Starting sessions is no longer allowed here (the connection dropped to a lower tier, or went): back to the menu.
                LaunchedEffect(Unit) { page = Page.MAIN }
            }
            Page.MAIN -> if (connected != null && connection != null && hostTerminal != null) {
                val terminalState by hostTerminal.store.state.collectAsStateWithLifecycle()
                val terminalError by hostTerminal.store.error.collectAsStateWithLifecycle()
                TerminalScreen(terminalState, terminalError, connection, controller::closeTerminal, fromHost = true)
            } else if (connected != null && connection != null && open != null) {
                SessionPage(
                    controller, ui, connected, open, connection, rootState, canManage, canInteract, manageActions, listed, changesetTitle,
                    onChangesetTitle = { changesetTitle = it }, onMenu = menu::open, alerts = alerts,
                    // AI suggestions are a Pro feature (U8); without Pro the bar offers the plain, heuristic replies only.
                    quickReplyProvider = quickReplyProvider.takeIf { proUnlocked },
                    drawerRequestedChat = drawerRequestedChat,
                    onDrawerRequestedChatConsumed = { drawerRequestedChat = null },
                    firstMessage = firstMessage,
                    onFirstMessageTaken = { firstMessage = null },
                )
            } else {
                // The menu is the page here, held open over this strip of background; there is nothing to say behind it.
                Surface(modifier = Modifier.fillMaxSize().testTag("home_background"), color = MaterialTheme.colorScheme.background) {}
            }
        }
    }
    if (hostSheet) {
        HostSheet(
            catalog = hosts,
            connectedHost = connected?.host,
            connection = connection,
            onDismiss = { hostSheet = false },
            onRefresh = controller::refreshHosts,
            onSwitch = controller::switchHost,
            onDisconnect = controller::disconnect,
            // Settings is where hosts are managed; it opens over the menu as the gear does.
            onManageHosts = { page = Page.SETTINGS; menu.close() },
            onAddHost = addHost,
            onEditHost = editHost,
            hasToken = controller::directHostHasToken,
            onSignIn = controller::signIn,
            connectedHosts = hostConnections,
            onConnectHost = controller::connectHost,
            onDisconnectHost = controller::disconnectHost,
            onTryDemo = controller::openDemoWorkspace,
            // The automations master switch and the notification switches sit in each connected host's own card, and are that host's only.
            hostControls = { host ->
                activeHostList.firstOrNull { it.host.id == host.id }?.let { entry ->
                    MasterSwitchRow(entry.host, entry.session) { confirmation -> controller.setAutomationsEnabled(confirmation) }
                    val pushOffered by entry.session.pushOffered.collectAsStateWithLifecycle()
                    HostAlertControls(
                        monitoring = hostAlerts.monitoring.isOn(host.id),
                        onMonitor = { on -> hostAlerts.onMonitor(host.id, on) },
                        finishedAll = hostAlerts.finished.all.isOn(host.id),
                        onFinishedAll = { on -> hostAlerts.onFinishedAll(host.id, on) },
                        notificationsAllowed = notificationsAllowed,
                        proUnlocked = proUnlocked,
                        shown = host.id == connected?.host?.id,
                        push = push?.let {
                            PushToggle.view(
                                connected = true,
                                on = host.id in pushIds,
                                hostOffers = pushOffered,
                                notificationsAllowed = it.notificationsAllowed ?: notificationsAllowed,
                                proUnlocked = proUnlocked,
                                pushServiceAvailable = it.pushServiceAvailable(),
                                status = pushStatus[host.id],
                                words = it.words,
                            )
                        },
                        lastPush = HostAlertText.lastPush(pushArrivals, host.id, now),
                        onPush = { on -> push?.onChange?.invoke(host.id, on) { saved -> if (!saved) platformUi.showToast("Could not save the setting") } },
                        onCopyText = { text ->
                            platformUi.copyToClipboard("Push relay setting", text)
                            platformUi.showToast("Copied")
                        },
                    )
                }
            },
        )
    }
    if (hosts.signInStep !is SignInStep.Idle) {
        GitHubSignInDialog(
            step = hosts.signInStep,
            onRetry = controller::signIn,
            onCancel = controller::cancelSignIn,
            onOpenGitHub = onOpenGitHub,
            onCopyCode = onCopyCode,
        )
    }
    if (hosts.addAccountStep !is SignInStep.Idle) {
        // GitHub approves the code as whichever account the browser is signed in to, so the way to add the other one is said here.
        GitHubSignInDialog(
            step = hosts.addAccountStep,
            onRetry = controller::addAccount,
            onCancel = controller::cancelAddAccount,
            onOpenGitHub = onOpenGitHub,
            onCopyCode = onCopyCode,
            title = "Add a GitHub account",
            note = "GitHub approves this as the account signed in on that browser. To add a different account, sign in to it there first, or use a private window.",
        )
    }
}

/** The open session: its page (a bar, tabs, the chat), or the screen over it that a terminal, a set of changes or a subagent's transcript is. */
@Composable
private fun SessionPage(
    controller: AppController,
    ui: UiSettings,
    connected: AppState.Connected,
    open: dev.ahpclient.app.OpenSession,
    connection: ConnState,
    rootState: Any?,
    canManage: Boolean,
    canInteract: Boolean,
    manageActions: ManageActionsUi?,
    listed: List<SessionSummary>,
    changesetTitle: String?,
    onChangesetTitle: (String?) -> Unit,
    onMenu: () -> Unit,
    alerts: FinishedAlertsUi,
    quickReplyProvider: QuickReplyController? = null,
    drawerRequestedChat: String? = null,
    onDrawerRequestedChatConsumed: () -> Unit = {},
    firstMessage: FirstMessage? = null,
    onFirstMessageTaken: () -> Unit = {},
) {
    val chat = open.chat
    val sessionState by open.store.state.collectAsStateWithLifecycle()
    val chatMutable by open.store.chatMutableKeys.collectAsStateWithLifecycle()
    val canvas = open.canvas
    val annotationsOpen = open.annotations
    val annotationsState = annotationsOpen?.store?.state?.collectAsStateWithLifecycle()?.value
    val annotationsError = annotationsOpen?.store?.error?.collectAsStateWithLifecycle()?.value
    val changeset = open.changeset
    val terminal = open.terminal
    if (canvas != null) {
        val canvasState by canvas.store.state.collectAsStateWithLifecycle()
        val canvasError by canvas.store.error.collectAsStateWithLifecycle()
        val platformUi = rememberPlatformUiActions()
        CanvasScreen(
            state = canvasState,
            error = canvasError,
            connection = connection,
            onBack = controller::closeCanvas,
            onOpenLink = { link -> if (!platformUi.openLink(link)) platformUi.showToast("Nothing can open this link") },
            onShareLink = { link -> if (!platformUi.shareLink(link)) platformUi.showToast("Nothing can share this link") },
        )
    } else if (terminal != null) {
        val terminalState by terminal.store.state.collectAsStateWithLifecycle()
        val terminalError by terminal.store.error.collectAsStateWithLifecycle()
        TerminalScreen(terminalState, terminalError, connection, controller::closeTerminal)
    } else if (changeset != null) {
        val changesetState by changeset.store.state.collectAsStateWithLifecycle()
        val changesetError by changeset.store.error.collectAsStateWithLifecycle()
        val diff = changeset.diff
        if (diff != null) {
            val diffLoad by diff.load.collectAsStateWithLifecycle()
            val resourceOps = remember(changesetState) { changesetState?.let { dev.ahpclient.state.ChangesetView.from(it).resourceOperations }.orEmpty() }
            FileDiffScreen(
                path = diff.path,
                load = diffLoad,
                connection = connection,
                onBack = controller::closeDiff,
                operations = resourceOps,
                onInvokeOperation = if (canManage) { opId -> controller.invokeChangesetOperation(opId, diff.fileId) } else null,
            )
        } else {
            ChangesetScreen(
                title = changesetTitle ?: "Changes",
                state = changesetState,
                error = changesetError,
                connection = connection,
                onBack = controller::closeChangeset,
                onSetReviewed = if (canManage && changeset.reviewable) controller::setFileReviewed else null,
                onOpenFile = controller::openDiff,
                onInvokeOperation = if (canManage) { opId -> controller.invokeChangesetOperation(opId) } else null,
                onInvokeFileOperation = if (canManage) { fileId, opId -> controller.invokeChangesetOperation(opId, fileId) } else null,
            )
        }
    } else if (chat != null && chat.parent != null) {
        // A subagent's transcript is a screen of its own over the session.
        OpenChatView(open.uri, chat, connected.session, connection, rootState, sessionState, chatMutable, canManage, controller, ui, screen = true, quickReplyProvider = quickReplyProvider, modifier = Modifier)
    } else {
        val error by open.store.error.collectAsStateWithLifecycle()
        val now by rememberNow()
        val platformUi = rememberPlatformUiActions()
        val summary = remember(listed, open.uri) { listed.firstOrNull { it.resource == open.uri } }
        val changes = remember(summary) { ChangeStats.of(summary?.changes) }
        val openChatState = if (chat != null) {
            val s by chat.store.state.collectAsStateWithLifecycle()
            s
        } else {
            null
        }
        val chatUsage = remember(openChatState) { HostExtras.chatUsage(openChatState) }
        val chatChangeStats = remember(openChatState, changes) {
            if (openChatState?.changes != null) ChangeStats.of(openChatState.changes) else changes
        }
        val chatChangesets: List<ChangesetEntry> = remember(openChatState) {
            openChatState?.changesets.orEmpty().take(ChangesetEntry.MAX_ENTRIES).map { ChangesetEntry.from(it) }
        }
        val backgroundWork = remember(openChatState) { Transcript.backgroundWorkOf(openChatState) }
        val canvases = remember(openChatState) { Transcript.canvasesOf(openChatState) }
        var requestedChat by remember { mutableStateOf<String?>(null) }
        var prefillText by rememberSaveable { mutableStateOf<String?>(null) }
        var agentToUse by rememberSaveable { mutableStateOf<String?>(null) }
        var externalRichRequest by remember { mutableStateOf<RichModalRequest?>(null) }
        var openCustomizationsRequest by remember { mutableStateOf<Pair<CustomizationCategory?, String>?>(null) }
        SessionScreen(
            state = sessionState,
            error = error,
            connection = connection,
            now = now,
            onBack = controller::closeSession,
            onMenu = onMenu,
            changes = chatChangeStats,
            chatChangesets = chatChangesets,
            shownChat = chat?.uri,
            onSelectChat = controller::selectChat,
            manage = manageActions,
            sessionUri = open.uri,
            onRemoved = controller::closeSession,
            onOpenChangeset = { uri, label -> onChangesetTitle(label); controller.openChangeset(uri) },
            alerts = alerts,
            summary = summary,
            onOpenLink = { link -> if (!platformUi.openLink(link)) platformUi.showToast("Nothing can open this link") },
            onShareLink = { link -> if (!platformUi.shareLink(link)) platformUi.showToast("Nothing can share this link") },
            requestedChat = requestedChat ?: drawerRequestedChat,
            onRequestedChatConsumed = {
                requestedChat = null
                onDrawerRequestedChatConsumed()
            },
            rootState = rootState as? RootState,
            onUseSlashCommand = { name -> prefillText = "/$name " },
            onUseAgent = { uri -> agentToUse = uri },
            onViewHostFile = { target -> externalRichRequest = RichModalRequest.HostFile(target) },
            openCustomizationsRequest = openCustomizationsRequest,
            onCustomizationsRequestConsumed = { openCustomizationsRequest = null },
            chatUsage = chatUsage,
            backgroundWork = backgroundWork,
            canvases = canvases,
            chatWorkingDirectories = openChatState?.workingDirectories.orEmpty().map(::displayPath),
            onOpenCanvas = controller::openCanvas,
            annotationsOpen = annotationsOpen != null,
            annotations = annotationsState,
            annotationsError = annotationsError,
            canInteract = canInteract,
            onOpenAnnotations = controller::openAnnotations,
            onCloseAnnotations = controller::closeAnnotations,
            onAddAnnotationEntry = { annotationId, text ->
                controller.addAnnotationEntry(annotationId, text)
            },
            onRemoveAnnotationEntry = { annotationId, entryId ->
                controller.removeAnnotationEntry(annotationId, entryId)
            },
            onOpenSubagent = controller::openSubagentChat,
            onOpenTerminal = controller::openTerminal,
            // Only chats this app holds can have their turns counted: the one on screen and the few kept warm behind it.
            chatTurnNumber = { chatUri, turnId ->
                (listOfNotNull(chat) + open.warm).firstOrNull { it.uri == chatUri }?.store?.state?.value
                    ?.let { ChatSwitcher.turnNumberIn(it, turnId) }
            },
        ) {
            if (chat != null) {
                OpenChatView(
                    sessionUri = open.uri,
                    chat = chat,
                    session = connected.session,
                    connection = connection,
                    rootState = rootState as? RootState,
                    sessionState = sessionState,
                    chatMutable = chatMutable,
                    canManage = canManage,
                    controller = controller,
                    ui = ui,
                    screen = false,
                    onChatCreated = { requestedChat = it },
                    prefillText = prefillText,
                    onPrefillConsumed = { prefillText = null },
                    agentToUse = agentToUse,
                    onAgentToUseConsumed = { agentToUse = null },
                    externalRichRequest = externalRichRequest,
                    onExternalRichConsumed = { externalRichRequest = null },
                    onOpenCustomizations = { cat, q -> openCustomizationsRequest = cat to q },
                    quickReplyProvider = quickReplyProvider,
                    firstMessage = firstMessage?.takeIf { it.sessionUri == open.uri },
                    onFirstMessageTaken = onFirstMessageTaken,
                    // A first message the host did not take goes back in the message box, so the task is never lost.
                    onFirstMessageFailed = { text -> prefillText = text },
                    modifier = Modifier,
                )
            }
        }
    }
}

/** The chat the user has open, wired to what the host says about it and to what this app may do there. */
@Composable
private fun OpenChatView(
    sessionUri: String,
    chat: OpenChat,
    session: HostSession,
    connection: ConnState,
    rootState: Any?,
    sessionState: SessionState?,
    chatMutable: Set<String>,
    canManage: Boolean,
    controller: AppController,
    ui: UiSettings,
    screen: Boolean,
    onChatCreated: (String) -> Unit = {},
    prefillText: String? = null,
    onPrefillConsumed: () -> Unit = {},
    agentToUse: String? = null,
    onAgentToUseConsumed: () -> Unit = {},
    externalRichRequest: RichModalRequest? = null,
    onExternalRichConsumed: () -> Unit = {},
    onOpenCustomizations: ((CustomizationCategory?, String) -> Unit)? = null,
    quickReplyProvider: QuickReplyController? = null,
    firstMessage: FirstMessage? = null,
    onFirstMessageTaken: () -> Unit = {},
    onFirstMessageFailed: (String) -> Unit = {},
    modifier: Modifier,
) {
    val platformUi = rememberPlatformUiActions()
    val scope = rememberCoroutineScope()
    val transcript by rememberTranscript(chat.store)
    val expanded by chat.expansion.expanded.collectAsStateWithLifecycle()
    val error by chat.store.error.collectAsStateWithLifecycle()
    val loadingOlder by chat.store.loadingOlder.collectAsStateWithLifecycle()
    val olderError by chat.store.olderError.collectAsStateWithLifecycle()
    val chatState by chat.store.state.collectAsStateWithLifecycle()
    val fromCache by chat.store.cached.collectAsStateWithLifecycle()
    val dismissedQuickReplyTurnKey by chat.store.dismissedQuickReplyTurnKey.collectAsStateWithLifecycle()
    val canInteract by session.canInteract.collectAsStateWithLifecycle()
    val textScale by ui.textScale.collectAsStateWithLifecycle()
    val keepAwake by ui.keepAwake.collectAsStateWithLifecycle()
    val quickReplyMode by ui.quickReplyMode.collectAsStateWithLifecycle()
    val googleAiConfig by ui.googleAiConfig.collectAsStateWithLifecycle()
    val running = chatState?.activeTurn != null
    // The screen stays on while an agent works, when the person asked for that, and never otherwise.
    KeepScreenAwakeEffect(keepAwake && running)
    val models = remember(chat.interactor, rootState) { chat.interactor.modelOptions() }
    // The same answer the interactor gives, with the session's model (E6): a new chat starts on that one, or on the host's first model.
    val listedSessions by session.root.sessions.collectAsStateWithLifecycle()
    val inUse = remember(chatState, models, sessionState, listedSessions, fromCache) { chat.interactor.modelInUse() }
    val rootTyped = rootState as? RootState
    val agents = remember(sessionState, rootTyped) { CustomAgents.of(sessionState, rootTyped) }
    var localRichRequest by remember { mutableStateOf<RichModalRequest?>(null) }
    val agentInUse = CustomAgents.inUse(chatState)
    // The chat's own settings sit over the session's, so what is shown is what the host has in force for this chat.
    val ownConfig by chat.store.ownConfig.collectAsStateWithLifecycle()
    // `chat/configChanged` is protocol 1.1.0: on a connection that negotiated less, the settings are shown read-only.
    val canWriteChatConfig by session.canWriteChatConfig.collectAsStateWithLifecycle()
    val config = remember(sessionState, chat.uri, chatMutable, ownConfig, canWriteChatConfig) {
        ChatConfig.view(sessionState, chat.uri, chatMutable, ownConfig, canWriteChatConfig)
    }
    val canFork = remember(controller.manager, sessionState, sessionUri, canManage, screen) {
        !screen && canManage && controller.manager.canFork(sessionUri)
    }
    val canSideChat = remember(controller.manager, sessionState, sessionUri, canManage, screen) {
        !screen && canManage && controller.manager.canSideChat(sessionUri)
    }
    // Nothing to act with unless the connection allows it and the host shows this chat as interactive.
    val customizations = remember(sessionState, rootTyped) { SlashCommands.customizationsOf(sessionState, rootTyped) }
    val slashCommands = remember(sessionState, rootTyped, canFork, canSideChat) {
        SlashCommands.of(sessionState, rootTyped, canFork = canFork, canSideChat = canSideChat)
    }
    // A copy kept from the last visit is for reading only: no message box and no approvals until the host's snapshot replaces it.
    val actions = if (!fromCache && ChatInteractor.available(chatState, canInteract)) {
        remember(chat.interactor, running, models, inUse, agents, agentInUse, config, canFork, canSideChat, slashCommands, customizations, prefillText, agentToUse, sessionUri, chat.uri, quickReplyMode, googleAiConfig, quickReplyProvider, dismissedQuickReplyTurnKey) {
            ChatActionsUi(
                running = running,
                send = chat.interactor::send,
                steer = chat.interactor::steer,
                cancel = chat.interactor::cancel,
                approve = chat.interactor::approve,
                deny = chat.interactor::deny,
                approveResult = chat.interactor::approveResult,
                denyResult = chat.interactor::denyResult,
                answer = chat.interactor::answer,
                saveDraft = chat.interactor::saveDraft,
                decline = chat.interactor::declineInput,
                dismiss = chat.interactor::dismissInput,
                models = models,
                modelInUse = inUse,
                agents = agents,
                agentInUse = agentInUse,
                config = config,
                setConfig = chat.interactor::setConfig,
                restoreCheckpoint = chat.interactor::restoreCheckpoint,
                startOver = chat.interactor::startOver,
                editAndResend = chat.interactor::editAndResend,
                retryTurn = chat.interactor::retryTurn,
                stopAndSend = chat.interactor::stopAndSend,
                suggest = chat.interactor::suggest,
                removePending = chat.interactor::removePending,
                reorderQueue = chat.interactor::reorderQueue,
                canFork = canFork,
                forkFromTurn = { turnId ->
                    val res = controller.manager.forkChat(sessionUri, chat.uri, turnId)
                    (res as? ManageResult.Done)?.created?.let(onChatCreated)
                    res
                },
                editAsFork = { prevTurnId, newText, model, agent ->
                    val msg = chat.interactor.buildInitialMessage(newText, model, agent)
                    if (msg == null) {
                        ManageResult.InvalidChoice
                    } else {
                        val res = controller.manager.forkChat(sessionUri, chat.uri, prevTurnId, msg)
                        (res as? ManageResult.Done)?.created?.let(onChatCreated)
                        res
                    }
                },
                canSideChat = canSideChat,
                slashCommands = slashCommands,
                customizations = customizations,
                onOpenCustomizations = onOpenCustomizations,
                onViewHostFile = { target -> localRichRequest = RichModalRequest.HostFile(target) },
                prefillText = prefillText,
                onPrefillConsumed = onPrefillConsumed,
                agentToUse = agentToUse,
                onAgentToUseConsumed = onAgentToUseConsumed,
                quickReplyMode = quickReplyMode,
                quickReplyProvider = quickReplyProvider,
                quickReplyCacheKey = googleAiConfig.toString(),
                dismissedQuickReplyTurnKey = dismissedQuickReplyTurnKey,
                onDismissQuickReply = chat.store::setDismissedQuickReplyTurnKey,
                openSideChat = { turnId, initialText, model, agent ->
                    val msg = initialText?.let { chat.interactor.buildInitialMessage(it, model, agent) }
                    val res = controller.manager.createSideChat(sessionUri, chat.uri, turnId, msg)
                    (res as? ManageResult.Done)?.created?.let(onChatCreated)
                    res
                },
            )
        }
    } else {
        null
    }
    // With no actions on a live, interactive chat because the connection is read-only, the chat says which gate holds them back and where it
    // opens: the consent's own decision ([AppController.writeGate]), and only while the live connection really cannot act.
    val writeGate by remember(controller, session) { controller.writeGate(session) }.collectAsStateWithLifecycle(null)
    val withheld = if (actions == null && !fromCache && connection == ConnState.Online && ChatInteractor.available(chatState, canInteract = true)) {
        WriteGatePointer.shown(writeGate, canInteract)
    } else {
        null
    }
    // The task from the new-session page is sent once, as soon as the new session's chat can take a message. It is taken first, so a
    // chat that recomposes (or comes back after a dropped connection) never sends it twice; if the host refuses it, it goes back in the box.
    val sendFirst = firstMessage?.takeIf { !screen && actions != null }
    if (sendFirst != null && actions != null) {
        LaunchedEffect(sendFirst) {
            onFirstMessageTaken()
            scope.launch {
                val result = actions.send(sendFirst.text, sendFirst.model, sendFirst.agent, sendFirst.attachments)
                if (!InteractMessages.succeeded(result)) {
                    onFirstMessageFailed(sendFirst.text)
                    InteractMessages.describe(result)?.let(platformUi::showToast)
                }
            }
        }
    }
    val onOpenLink = { link: String -> if (!platformUi.openLink(link)) platformUi.showToast("Nothing can open this link") }
    val onShareLink = { link: String -> if (!platformUi.shareLink(link)) platformUi.showToast("Nothing can share this link") }
    // Read only: a running tool call's block watches its terminal through this for the end of the output as it arrives (U7).
    val liveTerminal = remember(controller) { { uri: String -> controller.watchTerminal(uri) } }
    // A chat left scrolled up opens where it was, and its place is kept with it as it moves (U1).
    val place = remember(chat.store) { ChatPlaceKeeper(chat.uri, chat.store.place) { chat.store.place = it } }
    val turnBranches = remember(sessionState, chat.uri) { ChatSwitcher.branchesFrom(sessionState, chat.uri) }
    val onViewedLatest: (() -> Unit)? = if (!fromCache && canManage && !screen) {
        {
            val currentChatSummary = sessionState?.chats?.firstOrNull { it.resource == chat.uri }
            val chatUnread = currentChatSummary?.status?.isRead == false
            val otherChatUnread = sessionState?.chats?.any { it.resource != chat.uri && !it.status.isRead } == true
            val sessionSummaryUnread = listedSessions.firstOrNull { it.resource == sessionUri }?.status?.isRead == false
            val sessionStateUnread = sessionState?.status?.isRead == false
            if (chatUnread) {
                scope.launch { controller.manager.setChatRead(sessionUri, chat.uri, true) }
            }
            if (!otherChatUnread && (sessionStateUnread || sessionSummaryUnread)) {
                scope.launch { controller.manager.setRead(sessionUri, true) }
            }
        }
    } else {
        null
    }
    if (screen) {
        ChatScreen(
            transcript = transcript,
            error = error,
            loadingOlder = loadingOlder,
            olderError = olderError,
            connection = connection,
            onBack = controller::closeChat,
            onLoadOlder = chat.store::loadOlder,
            onOpenLink = onOpenLink,
            onShareLink = onShareLink,
            onOpenCanvas = controller::openCanvas,
            expanded = expanded,
            onToggle = chat.expansion::toggle,
            actions = actions,
            onOpenSubagent = controller::openSubagentChat,
            onOpenTerminal = controller::openTerminal,
            onRetry = chat.store::retry,
            backLabel = "Back to chat",
            withheld = withheld,
            fromCache = fromCache,
            liveTerminal = liveTerminal,
            place = place,
            textScale = textScale,
            onTextScale = ui::setTextScale,
            onReadResource = session::readResource,
            workingDirectories = (sessionState?.workingDirectories.orEmpty() + chatState?.workingDirectories.orEmpty()).distinct(),
            externalRichRequest = externalRichRequest ?: localRichRequest,
            onExternalRichConsumed = {
                onExternalRichConsumed()
                localRichRequest = null
            },
            modifier = modifier,
        )
    } else {
        ChatPane(
            transcript = transcript,
            error = error,
            loadingOlder = loadingOlder,
            olderError = olderError,
            connection = connection,
            onLoadOlder = chat.store::loadOlder,
            onOpenLink = onOpenLink,
            onShareLink = onShareLink,
            expanded = expanded,
            onToggle = chat.expansion::toggle,
            actions = actions,
            onOpenSubagent = controller::openSubagentChat,
            onOpenTerminal = controller::openTerminal,
            onRetry = chat.store::retry,
            fromCache = fromCache,
            liveTerminal = liveTerminal,
            place = place,
            textScale = textScale,
            onTextScale = ui::setTextScale,
            onReadResource = session::readResource,
            workingDirectories = (sessionState?.workingDirectories.orEmpty() + chatState?.workingDirectories.orEmpty()).distinct(),
            externalRichRequest = externalRichRequest ?: localRichRequest,
            onExternalRichConsumed = {
                onExternalRichConsumed()
                localRichRequest = null
            },
            turnBranches = turnBranches,
            onSelectChat = controller::selectChat,
            onViewedLatest = onViewedLatest,
            withheld = withheld,
            modifier = modifier,
        )
    }
}
