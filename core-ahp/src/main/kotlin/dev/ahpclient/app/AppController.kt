package dev.ahpclient.app
import dev.ahpclient.platform.randomUuid

import dev.ahpclient.platform.platformSynchronized
import dev.ahpclient.ahp.CapabilityDeniedException

import dev.ahpclient.platform.Synchronized

import kotlin.concurrent.Volatile

import com.microsoft.agenthostprotocol.generated.AutomationOperation
import com.microsoft.agenthostprotocol.generated.AutomationRunLifecyclePending
import com.microsoft.agenthostprotocol.generated.AutomationRunLifecycleRunning
import com.microsoft.agenthostprotocol.generated.ChatSource
import com.microsoft.agenthostprotocol.generated.Message
import dev.ahpclient.state.Automations
import dev.ahpclient.push.HostPushHooks
import dev.ahpclient.state.HostWideConfirmation
import dev.ahpclient.state.MasterSwitch
import dev.ahpclient.state.MasterSwitchBlock
import dev.ahpclient.state.MasterSwitchView
import dev.ahpclient.state.RootWriteResult
import dev.ahpclient.auth.DeviceFlowResult
import dev.ahpclient.auth.GitHubAuthException
import dev.ahpclient.auth.GitHubDeviceAuth
import dev.ahpclient.auth.GitHubToken
import dev.ahpclient.auth.RefreshResult
import dev.ahpclient.auth.Secret
import dev.ahpclient.direct.DirectHost
import dev.ahpclient.direct.DirectHostCodec
import dev.ahpclient.direct.DirectHostStore
import dev.ahpclient.direct.ExportedHost
import dev.ahpclient.direct.HostAddress
import dev.ahpclient.direct.HostAddressCheck
import dev.ahpclient.direct.HostExportCodec
import dev.ahpclient.direct.HostExportEntry
import dev.ahpclient.direct.HostExportRead
import dev.ahpclient.direct.InMemoryDirectHostStore
import dev.ahpclient.security.AccountRecords
import dev.ahpclient.security.DirectHostVault
import dev.ahpclient.security.GitHubAccountStore
import dev.ahpclient.security.InMemoryGitHubAccountStore
import dev.ahpclient.security.SavedTunnelHost
import dev.ahpclient.security.StoredAccount
import dev.ahpclient.security.SessionListCache
import dev.ahpclient.security.TokenVault
import dev.ahpclient.security.VaultCryptoException
import dev.ahpclient.security.VaultLoad
import dev.ahpclient.state.Backoff
import dev.ahpclient.state.ConnState
import dev.ahpclient.state.CustomAgents
import dev.ahpclient.state.ApprovalGate
import dev.ahpclient.state.ChatConfig
import dev.ahpclient.state.RequestRead
import dev.ahpclient.state.ApprovalTarget
import dev.ahpclient.state.SeenCall
import dev.ahpclient.state.QuestionTarget
import dev.ahpclient.state.ChannelStore
import dev.ahpclient.state.AnnotationActions
import dev.ahpclient.state.ChangesetDiffs
import dev.ahpclient.state.ChangesetEntry
import dev.ahpclient.state.ChangesetReviewer
import dev.ahpclient.state.DispatchOutcome
import dev.ahpclient.state.ChatInteractor
import dev.ahpclient.state.ChatStore
import dev.ahpclient.state.ExpansionState
import dev.ahpclient.state.HostSession
import dev.ahpclient.state.InteractResult
import dev.ahpclient.state.LiveTerminal
import dev.ahpclient.state.ManageResult
import dev.ahpclient.state.ManagementCommands
import dev.ahpclient.state.ModelOption
import dev.ahpclient.state.ModelOptions
import dev.ahpclient.state.SessionManager
import dev.ahpclient.state.SubagentLinks
import dev.ahpclient.state.TerminalLinks
import dev.ahpclient.state.Transcript
import dev.ahpclient.state.displayPath
import dev.ahpclient.state.extras
import dev.ahpclient.tunnel.DemoAhpHost
import dev.ahpclient.tunnel.DevTunnelsClient
import dev.ahpclient.tunnel.DevTunnelsException
import dev.ahpclient.tunnel.TunnelInfo
import dev.ahpclient.platform.IOException
import dev.ahpclient.platform.Duration
import dev.ahpclient.platform.durationBetween
import dev.ahpclient.platform.durationOfDays
import dev.ahpclient.platform.durationOfMinutes
import dev.ahpclient.platform.seconds
import dev.ahpclient.platform.INSTANT_EPOCH
import dev.ahpclient.platform.Instant
import dev.ahpclient.platform.instantNow
import dev.ahpclient.platform.parseInstant
import dev.ahpclient.platform.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement

/**
 * Everything between launching the app and looking at a host: restore the saved sign-in, sign in with GitHub, list the
 * user's hosts, connect to one. Screens render [state] and call the methods; nothing else decides what is shown.
 *
 * Rules worth knowing:
 * - A sign-in GitHub or the Dev Tunnels service no longer accepts (401) wipes the saved token and goes back to the
 *   sign-in screen with a notice, from any point, including mid-session.
 * - The token lives in memory only while signed in, and in the [TokenVault] at rest. It never appears in [state].
 * - Failures are shown as messages here, never thrown to the caller, because the callers are UI event handlers.
 * - A saved sign-in restored at process start connects to the last host by itself, once, if [autoConnect] allows and that host is
 *   online. Going back to the host list, refreshing it or signing in afresh never does.
 */
class AppController(
    private val auth: GitHubDeviceAuth,
    private val vault: TokenVault,
    private val devTunnels: DevTunnelsClient,
    private val lastHost: LastHostStore,
    private val sessions: HostSessionFactory,
    private val scope: CoroutineScope,
    private val now: () -> Instant = ::instantNow,
    private val interaction: InteractionConsent = InteractionConsent(),
    /** The device check in front of every tool approval. The default refuses everything, so a build with no gate can never approve. */
    private val approvalGate: ApprovalGate = ApprovalGate { false },
    /** How close to running out a sign-in is renewed. */
    private val renewBefore: Duration = durationOfMinutes(5),
    /** Where renewals are noted, for a debug build's log: only what happened, never a token. */
    private val note: (String) -> Unit = {},
    /** How long the app must be out of sight before the live session lets go of its chats and channels (see [HostSession.park]). */
    private val parkGraceMs: Long = ParkScheduler.DEFAULT_GRACE_MS,
    /**
     * Whether the app may connect to the last host by itself: after the process was restarted, and for a notification button when no
     * connection is live. On Android it is the Monitoring switch. It never signs in and never changes what the app is allowed to do.
     */
    private val autoConnect: suspend () -> Boolean = { false },
    /**
     * Runs after the user's own Sign out, once it has taken effect; not after a sign-in that GitHub or the host refused. On Android it
     * turns Monitoring off, so nothing keeps asking the person to resume what they chose to leave. A failure to save is not reported.
     */
    private val afterSignOut: suspend () -> Unit = {},
    /**
     * Where the sessions' lists are kept between runs. The controller only wipes it, at sign-out, so no session title outlives the sign-in;
     * the sessions made by [sessions] are given the same cache, keyed by their host, to read and write.
     */
    private val sessionCache: SessionListCache? = null,
    /** The hosts added by address. With none given (and no [directSessions]) the app has only its tunnel hosts. */
    private val directStore: DirectHostStore = InMemoryDirectHostStore(),
    /** Where the connection tokens of those hosts are kept encrypted. Null keeps none, which suits a host that takes no token. */
    private val directVault: DirectHostVault? = null,
    /** Builds the connection to one of them, under that host's own permission. Null means direct hosts cannot be connected to. */
    private val directSessions: DirectSessionFactory? = null,
    /** The permission of one direct host, kept apart from every other host's. Read once per host, so loading it makes it stick. */
    private val directConsent: (DirectHost) -> InteractionConsent = { InteractionConsent() },
    /** How long to wait between retries when the cold-start host list fails to load while [autoConnect] is pending. */
    private val backoff: Backoff = Backoff(),
    /** Controls whether Pro features (act/manage, background monitoring, and concurrent multi-host) are unlocked. */
    private val pro: ProEntitlement = ProEntitlement(),
    /** Platform billing gateway for purchasing or restoring the Pro entitlement. */
    private val billing: BillingGateway = UnavailableBillingGateway,
    /** Told before hosts are left for good and when Pro changes, so push registrations can be taken back. The default does nothing. */
    private val pushHooks: HostPushHooks = HostPushHooks.NONE,
    /**
     * The GitHub login the sign-in belongs to ([GitHubDeviceAuth.login]), asked only when the tunnel list comes back empty, for the empty
     * list to say which account it looked in. Null (or a failure) shows no login. The default asks nothing.
     */
    private val accountLogin: suspend (Secret) -> String? = { null },
    /**
     * Where the GitHub accounts after the first are kept (sealed), with the account each tunnel host belongs to. The first account's
     * token stays in [vault]. The default keeps them for this process only.
     */
    private val accountStore: GitHubAccountStore = InMemoryGitHubAccountStore(),
    /**
     * How many GitHub accounts may be held at once. The store has no limit of its own; the screens are written for two. The default of one
     * keeps a shell that has not opted in (wired a lasting [accountStore] and asked for more) to the single sign-in it has always had.
     */
    val maxAccounts: Int = 1,
) {
    private val _state = MutableStateFlow<AppState>(AppState.Restoring)
    val state: StateFlow<AppState> = _state.asStateFlow()

    private val _hosts = MutableStateFlow(HostCatalog(HostList.Loading))

    /**
     * The hosts that can be connected to: the account's tunnel hosts and the ones added by address. It lives outside [state] so that it
     * can be read, and refreshed with [refreshHosts], while a host is connected. It holds no tunnel hosts once signed out.
     */
    val hosts: StateFlow<HostCatalog> = _hosts.asStateFlow()

    private val _connectedHosts = MutableStateFlow<List<ConnectedHost>>(emptyList())

    /**
     * All currently connected hosts, in connection order. When one host is connected this holds that one [ConnectedHost]; when more
     * than one host is connected via [connectHost], all stay online concurrently so their session lists merge in the drawer and can
     * be filtered by host. [state] holds the currently focused host (and its [OpenSession], if any).
     */
    val connectedHosts: StateFlow<List<ConnectedHost>> = _connectedHosts.asStateFlow()

    /**
     * The permission of the host that is connected: a direct host has its own, and with none connected (or a tunnel host) it is the one
     * for the signed-in account's tunnel hosts. Everything below that asks "may this app act" asks this.
     */
    private fun consentOf(state: AppState): InteractionConsent {
        val direct = (state as? AppState.Connected)?.host as? HostRef.Direct ?: return interaction
        return consentFor(direct.host)
    }

    private val directConsents = HashMap<String, InteractionConsent>()

    private fun consentFor(host: DirectHost): InteractionConsent = platformSynchronized(directConsents) { directConsents.getOrPut(host.id) { directConsent(host) } }

    private val activeConsent get() = consentOf(_state.value)

    /** Whether the user has allowed this app to act for them, on the host that is connected. Off until they turn it on, and off again after signing out (for the tunnel hosts). */
    val interactionAllowed: StateFlow<Boolean> = ActiveFlag({ activeConsent.allowed.value }, _state.map { consentOf(it).allowed })

    /** False on a phone that cannot run the device check in front of approvals (Android before 11): the switch is shown but cannot be turned on. */
    val interactionSupported: Boolean get() = interaction.supported

    /** Whether the user has also allowed this app to look after sessions (mark read, archive, start and remove). Only ever on while [interactionAllowed] is. */
    val managementAllowed: StateFlow<Boolean> = ActiveFlag({ activeConsent.managementAllowed.value }, _state.map { consentOf(it).managementAllowed })

    /**
     * Why [session]'s host is held to READ, or null when nothing is: [InteractionConsent.withheldBy] of that host's own consent (a direct host's,
     * or the tunnel hosts' one), followed as Pro and the switch change. Null for a session that is not one of [connectedHosts]. A screen pairs
     * this with [HostSession.canInteract] ([WriteGatePointer.shown]) so it speaks only while the live connection really is read-only.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun writeGate(session: HostSession): Flow<WriteGate?> =
        _connectedHosts.map { hosts -> hosts.firstOrNull { it.session === session }?.host }
            .distinctUntilChanged()
            .flatMapLatest { host ->
                if (host == null) {
                    flowOf(null)
                } else {
                    val consent = when (host) {
                        is HostRef.Direct -> consentFor(host.host)
                        is HostRef.Tunnel -> interaction
                    }
                    combine(pro.unlocked, consent.allowed) { _, _ -> consent.withheldBy() }
                }
            }
            .distinctUntilChanged()

    /** What the permissions on the Settings screen apply to: the connected direct host's name, or null for the tunnel hosts. */
    val consentScope: String? get() = ((_state.value as? AppState.Connected)?.host as? HostRef.Direct)?.host?.name

    /** Whether a GitHub sign-in is held. A direct host needs none. */
    val isSignedIn: Boolean get() = anySignedIn

    /** Whether Pro features (acting, managing, background monitoring, and concurrent multi-host) are unlocked. */
    val proUnlocked: StateFlow<Boolean> get() = pro.unlocked

    private fun connectedSession(): HostSession? = (_state.value as? AppState.Connected)?.session

    private fun allLiveSessions(): List<HostSession> =
        (_connectedHosts.value.map { it.session } + listOfNotNull(connectedSession())).distinct()

    private fun liveSession(): HostSession = connectedSession() ?: throw IOException("Not connected to the host")

    /** Parks whichever sessions are live once the app has been out of sight for [parkGraceMs], and takes them up again when the app returns. */
    private val parking = ParkScheduler(
        scope,
        parkGraceMs,
        park = { allLiveSessions().forEach { it.park() } },
        unpark = { allLiveSessions().forEach { it.unpark() } },
    )

    /**
     * Tells the controller whether the app can be seen, from the process lifecycle so that another screen of this app in front counts.
     * Out of sight for the grace period, the live session stops streaming chats and channels it was keeping for the screen, and the
     * host list and alerts carry on; coming back subscribes them again. Nothing on screen changes: a chat keeps what it showed until
     * its new snapshot replaces it.
     */
    fun setAppVisible(visible: Boolean) = parking.visible(visible)

    /** Looks after sessions and chats on the live host. Every request checks the tier, the target and, where it matters, the device check first. */
    val manager = SessionManager(
        // Never from a list that is only what was saved last time: the host may no longer have those sessions.
        allowed = { connectedSession()?.let { it.canManage.value && !it.root.stale.value } == true },
        sessions = { connectedSession()?.root?.sessions?.value.orEmpty() },
        agents = { connectedSession()?.root?.root?.value?.agents.orEmpty() },
        sessionState = { uri -> (_state.value as? AppState.Connected)?.open?.takeIf { it.uri == uri }?.store?.state?.value },
        dispatch = { channel, action -> liveSession().dispatch(channel, action) },
        commands = object : ManagementCommands {
            override suspend fun createSession(uri: String, provider: String?, workingDirectories: List<String>?, config: Map<String, JsonElement>?) =
                liveSession().createSession(uri, provider, workingDirectories, config)

            override suspend fun resolveSessionConfig(provider: String, workingDirectory: String?, config: Map<String, JsonElement>?) =
                liveSession().resolveSessionConfig(provider, workingDirectory, config)

            override suspend fun sessionConfigCompletions(provider: String, workingDirectory: String?, config: Map<String, JsonElement>?, property: String, query: String?) =
                liveSession().sessionConfigCompletions(provider, workingDirectory, config, property, query)

            override suspend fun createChat(sessionUri: String, chatUri: String, source: ChatSource?, initialMessage: Message?) =
                liveSession().createChat(sessionUri, chatUri, source, initialMessage)

            override suspend fun disposeSession(uri: String) = liveSession().disposeSession(uri)

            override suspend fun disposeChat(uri: String) = liveSession().disposeChat(uri)
        },
        gate = approvalGate,
        refusals = { connectedSession()?.refusals },
    )

    /** Creates a [SessionManager] bound to [session], so multi-host dialogs can query or start sessions on any connected host. */
    fun managerFor(session: HostSession): SessionManager = SessionManager(
        allowed = { session.canManage.value && !session.root.stale.value },
        sessions = { session.root.sessions.value },
        agents = { session.root.root.value?.agents.orEmpty() },
        sessionState = { uri -> (_state.value as? AppState.Connected)?.open?.takeIf { it.uri == uri }?.store?.state?.value },
        dispatch = { channel, action -> session.dispatch(channel, action) },
        commands = object : ManagementCommands {
            override suspend fun createSession(uri: String, provider: String?, workingDirectories: List<String>?, config: Map<String, JsonElement>?) =
                session.createSession(uri, provider, workingDirectories, config)

            override suspend fun resolveSessionConfig(provider: String, workingDirectory: String?, config: Map<String, JsonElement>?) =
                session.resolveSessionConfig(provider, workingDirectory, config)

            override suspend fun sessionConfigCompletions(provider: String, workingDirectory: String?, config: Map<String, JsonElement>?, property: String, query: String?) =
                session.sessionConfigCompletions(provider, workingDirectory, config, property, query)

            override suspend fun createChat(sessionUri: String, chatUri: String, source: ChatSource?, initialMessage: Message?) =
                session.createChat(sessionUri, chatUri, source, initialMessage)

            override suspend fun disposeSession(uri: String) = session.disposeSession(uri)

            override suspend fun disposeChat(uri: String) = session.disposeChat(uri)
        },
        gate = approvalGate,
        refusals = { session.refusals },
    )

    /**
     * Reads the two sides of a changed file of the open changeset, for its line-by-line changes. It is asked only for files the
     * open changeset lists, and reads only the content addresses that file's own entry names.
     */
    private val diffs = ChangesetDiffs(
        files = { (_state.value as? AppState.Connected)?.open?.changeset?.store?.state?.value?.files.orEmpty() },
        read = { uri -> liveSession().readResource(uri) },
    )

    /** Marks changed files of the open changeset reviewed. Needs the manage tier and a changeset the host says is reviewable. */
    private val reviewer = ChangesetReviewer(
        allowed = { connectedSession()?.canManage?.value == true },
        reviewableFiles = { uri ->
            (_state.value as? AppState.Connected)?.open?.changeset
                ?.takeIf { it.uri == uri && it.reviewable }
                ?.store?.state?.value?.files?.map { it.id }?.toSet()
        },
        operations = { uri ->
            (_state.value as? AppState.Connected)?.open?.changeset
                ?.takeIf { it.uri == uri }
                ?.store?.state?.value?.operations
        },
        files = { uri ->
            (_state.value as? AppState.Connected)?.open?.changeset
                ?.takeIf { it.uri == uri }
                ?.store?.state?.value?.files
        },
        gate = approvalGate,
        invoke = { uri, operationId, target ->
            liveSession().invokeChangesetOperation(uri, operationId, target)
        },
        dispatch = { channel, action -> liveSession().dispatch(channel, action) },
    )

    /** Sets the reviewed flag of one file of the open changeset. Nothing is shown as changed until the host echoes it. */
    suspend fun setFileReviewed(fileId: String, reviewed: Boolean): ManageResult {
        val uri = (_state.value as? AppState.Connected)?.open?.changeset?.uri ?: return ManageResult.NoSuchTarget
        return reviewer.setReviewed(uri, fileId, reviewed)
    }

    /** Runs [operationId] on the open changeset, or on [fileId] within it when [fileId] is given. */
    suspend fun invokeChangesetOperation(operationId: String, fileId: String? = null): ManageResult {
        val uri = (_state.value as? AppState.Connected)?.open?.changeset?.uri ?: return ManageResult.NoSuchTarget
        return reviewer.invokeOperation(uri, operationId, fileId)
    }

    private fun newSlot(login: String?, token: GitHubToken?): AccountSlot =
        AccountSlot(login, token, auth, now, renewBefore, note, persist = { slot, renewed -> persistSlot(slot, renewed) }, adopted = { slot, renewed -> slotAdopted(slot, renewed) })

    /**
     * The GitHub accounts held, in slot order. Slot #1 is always there (with no token when nobody is signed in) and keeps its token in [vault],
     * as the one sign-in always has; the others are kept in [accountStore]. The same slot #1 object stays across sign-outs, so a renewal still
     * in flight lands where it always did.
     */
    @Volatile
    private var slots: List<AccountSlot> = listOf(newSlot(null, null))

    private val primary: AccountSlot get() = slots.first()

    /** Whether any account holds a token: the app is signed in to GitHub as long as one does. */
    private val anySignedIn: Boolean get() = slots.any { it.signedIn }

    /** More than one account is held (signed in or remembered): the screens show them one by one. With one, nothing differs from before. */
    private val multiAccount: Boolean get() = slots.size > 1

    /** The login of the sign-in held in slot #1, once asked for ([accountLogin]); cleared with every sign-in and sign-out. Memory only. */
    @Volatile
    private var signedInLogin: String? = null

    /** Each tunnel host as last saved with the account it belongs to (see [SavedTunnelHost]); written as discovery finds them. */
    @Volatile
    private var savedHosts: List<SavedTunnelHost> = emptyList()

    /** The account each listed tunnel host came from, by tunnel id, as the last merged listing tagged it. */
    @Volatile
    private var tunnelOwners: Map<String, AccountSlot> = emptyMap()

    private val recordsLock = Mutex()
    private var addAccountJob: Job? = null
    private var signInJob: Job? = null
    private var hostsJob: Job? = null
    private var watchJob: Job? = null
    private var diffJob: Job? = null

    /** Set when a saved sign-in is restored and taken by the first host list that loads after it, so that only the cold start auto-connects. */
    private val autoConnectPending = AtomicBoolean(false)

    /** Which blocks the user opened in each chat, kept while connected so leaving a chat and coming back finds them as they were. */
    private val expansions = LinkedHashMap<String, ExpansionState>()

    fun start() {
        // The saved choice is read before anything can connect, so the first connection already uses the right tier.
        scope.launch {
            pro.load()
            interaction.load()
            pushHooks.load()
            loadDirectHosts()
            restore()
        }
    }

    /**
     * Allows or forbids this app to send messages, answers and approvals as the user, and reconnects the live session so
     * the new tier applies now rather than at the next drop. Turning it off ends the connection that held the permission.
     *
     * @return true when the choice was saved. Turning it off takes effect either way.
     */
    suspend fun setInteraction(on: Boolean): Boolean {
        if (on && !pro.unlocked.value) return false
        val at = _state.value
        val consent = consentOf(at)
        val saved = consent.set(on)
        // Reconnect only when the permission really changed: a turn-on that could not be saved changed nothing.
        if (consent.allowed.value == on) restartIfStillConnected(at)
        return saved
    }

    /** Reconnects the session of [at], the state a permission was changed in, unless a switch has since moved to another host: that one's permission did not change. */
    private fun restartIfStillConnected(at: AppState) {
        val connected = at as? AppState.Connected ?: return
        if (connected.host is HostRef.Tunnel) {
            val tunnels = _connectedHosts.value.filter { it.host is HostRef.Tunnel }.map { it.session }
            if (tunnels.isNotEmpty()) {
                tunnels.forEach { it.restart() }
                return
            }
        }
        val session = connected.session
        if ((_state.value as? AppState.Connected)?.session === session) session.restart()
    }

    /**
     * Allows or forbids this app to look after sessions (mark read, archive, start and remove) as well, and reconnects the live
     * session so the new tier applies now. Refused, with nothing changed, unless the app may already act for the user.
     *
     * @return true when the choice was saved. Turning it off takes effect either way.
     */
    suspend fun setManagement(on: Boolean): Boolean {
        if (on && !pro.unlocked.value) return false
        val at = _state.value
        val consent = consentOf(at)
        val saved = consent.setManagement(on)
        if (consent.managementAllowed.value == on) restartIfStillConnected(at)
        return saved
    }

    /**
     * Grants or revokes the Pro entitlement. When revoked (on == false), active write/management permissions are turned off,
     * any extra background hosts in [connectedHosts] are disconnected so at most one host stays connected, and the remaining
     * session reconnects on the read-only tier. The user's saved choices are kept, so when Pro comes back the permissions they
     * had given hold again and the live sessions reconnect under them.
     */
    suspend fun setProUnlocked(on: Boolean): Boolean {
        val wasUnlocked = pro.unlocked.value
        // Taken back while the connections that hold the grant are still up, before any of them is stopped below.
        if (!on && wasUnlocked) pushHooks.proLapsed(liveHosts())
        val saved = pro.setUnlocked(on)
        if (pro.unlocked.value) {
            val consents = listOf(interaction) + platformSynchronized(directConsents) { directConsents.values.toList() }
            val before = consents.map { it.policy() }
            consents.forEach { it.restoreEntitlement() }
            if (consents.map { it.policy() } != before) allLiveSessions().forEach { it.restart() }
            if (!wasUnlocked) pushHooks.proRestored(liveHosts())
        } else {
            val hadWrite = interaction.allowed.value || platformSynchronized(directConsents) { directConsents.values.any { it.allowed.value } }
            interaction.revokeEntitlement()
            val directs = platformSynchronized(directConsents) { directConsents.values.toList() }
            directs.forEach { it.revokeEntitlement() }
            keepOnlyFocusedHost()
            if (hadWrite) {
                allLiveSessions().forEach { it.restart() }
            }
            if (wasUnlocked) pushHooks.afterProLapsed(liveHosts())
        }
        return saved
    }

    /**
     * Launches the platform purchase flow for the Pro unlock ([BillingGateway.PRODUCT_ID]), persisting the unlock if purchased.
     */
    suspend fun purchasePro(): BillingResult {
        val result = billing.purchasePro()
        if (result is BillingResult.Unlocked && !setProUnlocked(true)) {
            return BillingResult.Unavailable("Could not save the setting on this phone.")
        }
        return result
    }

    /**
     * Queries the platform billing store to restore an existing Pro purchase ([BillingGateway.PRODUCT_ID]), persisting the unlock if found.
     */
    suspend fun restorePro(): BillingResult {
        val result = billing.restorePurchases()
        if (result is BillingResult.Unlocked && !setProUnlocked(true)) {
            return BillingResult.Unavailable("Could not save the setting on this phone.")
        }
        return result
    }

    /**
     * Reconciles the local Pro entitlement against the platform billing store on cold start:
     * - [BillingResult.Unlocked]: unlocks Pro and persists `true`.
     * - [BillingResult.NotFound]: revokes Pro and persists `false` (for example after a store refund).
     * - [BillingResult.Unavailable] / [BillingResult.Cancelled]: leaves the cached entitlement unchanged so offline use is unaffected.
     */
    suspend fun reconcileProEntitlement(): BillingResult {
        val result = billing.restorePurchases()
        when (result) {
            BillingResult.Unlocked -> setProUnlocked(true)
            BillingResult.NotFound -> setProUnlocked(false)
            BillingResult.Cancelled, is BillingResult.Unavailable -> Unit
        }
        return result
    }

    @Synchronized
    private fun keepOnlyFocusedHost() {
        val current = _state.value as? AppState.Connected ?: return
        val extra = _connectedHosts.value.filter { it.host.id != current.host.id }
        if (extra.isEmpty()) return
        extra.forEach { it.session.stop() }
        _connectedHosts.value = listOf(ConnectedHost(current.host, current.session))
        launchWatch()
    }

    fun signIn() {
        val current = _state.value
        // From the host list of a person who has not signed in (they came for a host added by address), signing in starts from the sign-in screen.
        if (current is AppState.Hosts && _hosts.value.list == HostList.NotSignedIn) {
            if (_state.compareAndSet(current, AppState.SignedOut(SignInStep.Idle, null))) launchSignIn()
            return
        }
        if (current is AppState.Connected && !anySignedIn) {
            val step = _hosts.value.signInStep
            if (step is SignInStep.RequestingCode || step is SignInStep.AwaitingApproval) return
            launchSignIn()
            return
        }
        if (current !is AppState.SignedOut) return
        if (current.step is SignInStep.RequestingCode || current.step is SignInStep.AwaitingApproval) return
        launchSignIn()
    }

    /**
     * Skips the GitHub sign-in to use only the hosts added by address. Ignored while a sign-in is under way. Nothing is signed in afterwards:
     * Remote Tunnel Access hosts are not listed until the person signs in, and signing in from the host list is [signIn].
     */
    fun useDirectHosts() {
        val current = _state.value as? AppState.SignedOut ?: return
        if (current.step is SignInStep.RequestingCode || current.step is SignInStep.AwaitingApproval) return
        _hosts.value = HostCatalog(HostList.NotSignedIn, directEntries())
        _state.compareAndSet(current, AppState.Hosts)
    }

    /**
     * Connects to the built-in offline [DemoAhpHost] (`ws://localhost:9187/demo`) and opens its primary demo session so reviewers
     * and new users can explore transcripts, diffs, tool approvals, and customizations without setting up a live host first.
     */
    fun openDemoWorkspace() {
        if (directSessions == null) return
        scope.launch {
            val existing = directHosts.firstOrNull { it.url == DemoAhpHost.URL }
            val demoHost = existing ?: when (val added = addDirectHost(DemoAhpHost.NAME, DemoAhpHost.URL, "")) {
                is AddHostResult.Added -> added.host
                else -> return@launch
            }
            val consent = consentFor(demoHost)
            consent.set(true)
            consent.setManagement(true)
            if (_state.value is AppState.SignedOut) {
                useDirectHosts()
            }
            switchHost(HostRef.Direct(demoHost))
            showSession(DemoAhpHost.PRIMARY_SESSION_URI)
        }
    }

    /** What [addDirectHost] came to. */
    sealed interface AddHostResult {
        data class Added(val host: DirectHost) : AddHostResult

        /** [reason] is written for the person who typed it. */
        data class Invalid(val reason: String) : AddHostResult

        /** The host or its token could not be saved on this phone. Nothing was added. */
        data object NotSaved : AddHostResult
    }

    /**
     * Adds a host by address and keeps its [token] (if any) encrypted in the vault, under its own id; the address is checked by
     * [HostAddress.check] first. A new host starts with no permission to act: that is chosen per host, after it is connected to.
     */
    suspend fun addDirectHost(name: String, address: String, token: String): AddHostResult {
        if (directSessions == null) return AddHostResult.Invalid("Adding a host by its address is not available here.")
        val checked = HostAddress.check(address)
        val ok = checked as? HostAddressCheck.Ok ?: return AddHostResult.Invalid((checked as HostAddressCheck.Refused).reason)
        val current = directHosts
        if (current.size >= DirectHostCodec.MAX_HOSTS) return AddHostResult.Invalid("That is as many hosts as can be kept (${DirectHostCodec.MAX_HOSTS}). Remove one first.")
        current.firstOrNull { it.url == ok.url }?.let { return AddHostResult.Invalid("That address is already added as “${it.name}”.") }
        val host = DirectHost(DirectHost.ID_PREFIX + randomUuid(), DirectHostCodec.cleanName(name).ifEmpty { ok.host }, ok.url)
        val secret = token.trim()
        return try {
            if (secret.isNotEmpty()) (directVault ?: return AddHostResult.NotSaved).put(host.id, Secret(secret))
            fileDirectHosts(listOf(host))
            AddHostResult.Added(host)
        } catch (_: IOException) {
            AddHostResult.NotSaved
        } catch (_: VaultCryptoException) {
            AddHostResult.NotSaved
        }
    }

    /**
     * Saves [added], new hosts whose tokens are already in the vault, after the ones held, and lists them. Each has its permission read,
     * which for a new id is none.
     *
     * @throws IOException when they cannot be saved: none is added, and their tokens are taken back out of the vault.
     */
    private suspend fun fileDirectHosts(added: List<DirectHost>) {
        val all = directHosts + added
        try {
            directStore.save(all)
        } catch (e: IOException) {
            // The token is not kept for a host that was not added.
            added.forEach { host ->
                try { directVault?.remove(host.id) } catch (_: IOException) {} catch (_: VaultCryptoException) {}
            }
            throw e
        }
        directHosts = all
        added.forEach { consentFor(it).load() }
        publishDirect()
    }

    /**
     * The hosts added by address as a hosts file ([HostExportCodec]), **with their connection tokens in the clear**: a file without them
     * could not restore a host that asks for one. The built-in demo is left out. Ids and permissions are not in it.
     *
     * @throws IOException when the tokens cannot be read, rather than make a file that quietly lacks them.
     * @throws VaultCryptoException likewise.
     */
    suspend fun exportHosts(): String {
        val hosts = directHosts.filter(HostExportCodec::isExportable).map { ExportedHost(it.name, it.url, directVault?.get(it.id)) }
        return HostExportCodec.encode(hosts, now())
    }

    /**
     * Adds the hosts of a hosts file on the terms of [addDirectHost]: each address is checked, one already saved is skipped, and no more
     * than [DirectHostCodec.MAX_HOSTS] are kept. Each gets a new id and its token goes into the vault. Whatever the file says, an added
     * host starts with no permission to act. What cannot be added is counted and never stops the rest.
     *
     * Once begun it runs to its end even if the caller goes away, so no token is left in the vault for a host that was never saved.
     */
    suspend fun importHosts(json: String): ImportSummary {
        if (directSessions == null) return ImportSummary.Refused("Adding a host by its address is not available here.")
        val entries = when (val read = HostExportCodec.decode(json)) {
            is HostExportRead.Refused -> return ImportSummary.Refused(read.reason)
            is HostExportRead.Entries -> read.entries
        }
        return withContext(NonCancellable) {
            val held = directHosts
            val urls = held.mapTo(HashSet()) { it.url }
            val added = ArrayList<DirectHost>()
            val invalid = ArrayList<HostExportEntry.Invalid>()
            var alreadyPresent = 0
            var overLimit = 0
            var notSaved = 0
            for (entry in entries) {
                val host = when (entry) {
                    is HostExportEntry.Invalid -> { invalid += entry; continue }
                    is HostExportEntry.Valid -> entry.host
                }
                if (host.url in urls) { alreadyPresent++; continue }
                if (held.size + added.size >= DirectHostCodec.MAX_HOSTS) { overLimit++; continue }
                val new = DirectHost(DirectHost.ID_PREFIX + randomUuid(), host.name, host.url)
                if (host.token != null && !keepToken(new.id, host.token)) { notSaved++; continue }
                urls += new.url
                added += new
            }
            val saved = added.isEmpty() || try {
                fileDirectHosts(added)
                true
            } catch (_: IOException) {
                false
            }
            ImportSummary.Done(if (saved) added.size else 0, alreadyPresent, invalid, overLimit, if (saved) notSaved else notSaved + added.size)
        }
    }

    /** Puts [token] in the vault for the host with [id]; false when it cannot be kept. */
    private suspend fun keepToken(id: String, token: Secret): Boolean = try {
        directVault?.put(id, token) != null
    } catch (_: IOException) {
        false
    } catch (_: VaultCryptoException) {
        false
    }

    /** What [editDirectHost] came to. */
    sealed interface EditHostResult {
        data class Saved(val host: DirectHost) : EditHostResult

        /** [reason] is written for the person who typed it. Nothing was changed. */
        data class Invalid(val reason: String) : EditHostResult

        /** The change or the new token could not be saved on this phone. The saved host is as it was. */
        data object NotSaved : EditHostResult
    }

    /**
     * Changes the saved direct host with [id] in place: its [name], its [address] (checked by [HostAddress.check], as when it was added)
     * and, when [token] is not null and not blank, its token. A null or blank [token] keeps the one saved. The id does not change, so the
     * host keeps its permission tier, its place in the saved list and its "last used" mark.
     *
     * The next connection reads the host and its token afresh, so it uses what was saved here. If the host is connected when its address
     * or token changes, that connection (made to the old address or with the old token) is ended; a new name alone is shown in place.
     */
    suspend fun editDirectHost(id: String, name: String, address: String, token: String?): EditHostResult {
        if (directSessions == null) return EditHostResult.Invalid("Changing a host added by its address is not available here.")
        val current = directHosts
        val index = current.indexOfFirst { it.id == id }
        if (index < 0) return EditHostResult.Invalid("That host is no longer saved.")
        val old = current[index]
        val checked = HostAddress.check(address)
        val ok = checked as? HostAddressCheck.Ok ?: return EditHostResult.Invalid((checked as HostAddressCheck.Refused).reason)
        current.firstOrNull { it.id != id && it.url == ok.url }?.let { return EditHostResult.Invalid("That address is already added as “${it.name}”.") }
        val updated = old.copy(name = DirectHostCodec.cleanName(name).ifEmpty { ok.host }, url = ok.url)
        val newToken = token?.trim()?.takeIf { it.isNotEmpty() }
        val list = current.toMutableList().also { it[index] = updated }
        return try {
            val previousToken = if (newToken != null) {
                val vault = directVault ?: return EditHostResult.NotSaved
                vault.get(id).also { vault.put(id, Secret(newToken)) }
            } else {
                null
            }
            try {
                directStore.save(list)
            } catch (e: IOException) {
                // The host was not changed, so neither is its token.
                if (newToken != null) {
                    try {
                        if (previousToken != null) directVault?.put(id, previousToken) else directVault?.remove(id)
                    } catch (_: IOException) {
                    } catch (_: VaultCryptoException) {
                    }
                }
                throw e
            }
            directHosts = list
            if (updated.url != old.url || newToken != null) {
                disconnectFrom(id)
            } else if (updated.name != old.name) {
                showRenamed(updated)
            }
            publishDirect()
            EditHostResult.Saved(updated)
        } catch (_: IOException) {
            EditHostResult.NotSaved
        } catch (_: VaultCryptoException) {
            EditHostResult.NotSaved
        }
    }

    /** Whether a token is saved for the direct host with [id]; false when the vault cannot be read. */
    suspend fun directHostHasToken(id: String): Boolean = try {
        directVault?.has(id) == true
    } catch (_: IOException) {
        false
    } catch (_: VaultCryptoException) {
        false
    }

    /** Puts [host]'s new name on its live connection, if it has one, without reconnecting. */
    @Synchronized
    private fun showRenamed(host: DirectHost) {
        val ref = HostRef.Direct(host)
        _connectedHosts.update { list -> list.map { if (it.host.id == host.id) it.copy(host = ref) else it } }
        _state.update { s -> if (s is AppState.Connected && s.host.id == host.id) s.copy(host = ref) else s }
    }

    /**
     * Removes a direct host: its token, its saved permissions and the saved session list go with it. If it is connected, its
     * connection is ended first. Signing out of GitHub never does any of this.
     */
    suspend fun removeDirectHost(id: String) {
        val host = directHosts.firstOrNull { it.id == id } ?: return
        // Its push registration is taken back on its own live connection, if any, before that connection is ended.
        pushHooks.hostRemoved(id, sessionOf(id))
        disconnectFrom(id)
        directHosts = directHosts.filter { it.id != id }
        try {
            directStore.save(directHosts)
        } catch (_: IOException) {
            // Gone for this run; if it was not saved it comes back at the next start, token already removed, and can be removed again.
        }
        try {
            directVault?.remove(id)
        } catch (_: IOException) {
        } catch (_: VaultCryptoException) {
        }
        platformSynchronized(directConsents) { directConsents.remove(id) }?.forget() ?: directConsent(host).forget()
        safeClearCache()
        publishDirect()
    }

    /** The live session of the host with [id], whether it is focused or connected in the background, or null. */
    private fun sessionOf(id: String): HostSession? =
        _connectedHosts.value.firstOrNull { it.host.id == id }?.session ?: (_state.value as? AppState.Connected)?.takeIf { it.host.id == id }?.session

    /** Leaves the host with [id] if it is connected when this gets the lock: another connected host stays up. */
    @Synchronized
    private fun disconnectFrom(id: String) {
        if (_connectedHosts.value.size > 1 && _connectedHosts.value.any { it.host.id == id }) {
            disconnectHost(id)
        } else if ((_state.value as? AppState.Connected)?.host?.id == id) {
            disconnect()
        }
    }

    /** The hosts added by address, with the last used first and the rest by name. */
    private fun directEntries(): List<DirectEntry> =
        directHosts.map { DirectEntry(it, isLastUsed = it.id == lastId) }.sortedWith(compareByDescending<DirectEntry> { it.isLastUsed }.thenBy { it.host.name.lowercase() })

    /** Puts the current direct hosts into the catalog, whatever is showing. */
    private fun publishDirect() {
        _hosts.update { it.copy(direct = directEntries()) }
    }

    @Volatile
    private var directHosts: List<DirectHost> = emptyList()

    /** The id of the last host connected to, tunnel or direct, as saved. Read at start and set at each connection. */
    @Volatile
    private var lastId: String? = null

    private suspend fun loadDirectHosts() {
        directHosts = try {
            directStore.load()
        } catch (_: IOException) {
            emptyList()
        }
        lastId = try {
            lastHost.get()
        } catch (_: IOException) {
            null
        }
        // Each host's permission is read before it can be connected to, so the first connection is already made under the right tier.
        directHosts.forEach { consentFor(it).load() }
    }

    fun cancelSignIn() {
        cancelSignInJob()
        _state.update { if (it is AppState.SignedOut) AppState.SignedOut(SignInStep.Idle, null) else it }
        _hosts.update { if (it.signInStep !is SignInStep.Idle) it.copy(signInStep = SignInStep.Idle) else it }
    }

    /**
     * Loads the tunnel hosts again, from the host list or while connected (a load never changes [state]). A list already loaded stays in
     * [hosts] while the new one loads, so that looking again shows no spinner, and stays if the new one fails; a failed or missing one is
     * replaced by [HostList.Loading].
     */
    @Synchronized
    fun refreshHosts() {
        if (_state.value !is AppState.Hosts && _state.value !is AppState.Connected) return
        markLoading(keepList = true)
        launchHostsLoad()
    }

    /** Connects to [tunnel] from the host list; from any other screen it is ignored. [switchHost] is how a connected host is left for another. */
    @Synchronized
    fun connect(tunnel: TunnelInfo) {
        if (_state.value !is AppState.Hosts) return
        switchHost(HostRef.Tunnel(tunnel))
    }

    /**
     * Connects to [host], one added by address, from the host list, on the same terms as [connect]. It needs no GitHub sign-in and asks
     * for no token from GitHub or the Dev Tunnels service; it is made under that host's own permission, which starts as read only.
     */
    @Synchronized
    fun connect(host: DirectHost) {
        if (_state.value !is AppState.Hosts) return
        switchHost(HostRef.Direct(host))
    }

    /**
     * Connects to [target], from the host list or from another host that is connected: the exclusive switch that stops the previous host.
     * From a connected host it goes straight to the next, with no host list in between: the old session is stopped (it saves its list)
     * and the new one is made under the target's own permission, never the old host's. The switch to the new session happens only if the
     * screen is still the old connection at that moment: a sign-out that landed while the session was being made wins, and the new
     * session is stopped. The host already connected, and a direct host that is no longer saved, are ignored.
     */
    @Synchronized
    fun switchHost(target: HostRef) {
        val from = _state.value
        if (from !is AppState.Hosts && !(from is AppState.Connected && from.host.id != target.id)) return
        val host = connectable(target) ?: return
        val previous = (_connectedHosts.value.map { it.session } + listOfNotNull((from as? AppState.Connected)?.session)).distinct()
        if (from is AppState.Connected) {
            cancelWatchJob()
            forgetExpansions()
            cancelDiffJob()
            previous.forEach { it.stop() }
            _connectedHosts.value = emptyList()
        }
        swapToConnected(from, host, newSession(host))
    }

    /**
     * Connects to [target] while keeping any already-connected hosts live in [connectedHosts], so the user can view and filter sessions
     * across several hosts at once. If [target] is already in [connectedHosts], makes it the focused host without reconnecting.
     */
    @Synchronized
    fun connectHost(target: HostRef) {
        val from = _state.value
        if (from is AppState.Hosts || !pro.unlocked.value) {
            switchHost(target)
            return
        }
        val current = from as? AppState.Connected ?: return
        if (current.host.id == target.id) return
        val existing = _connectedHosts.value.firstOrNull { it.host.id == target.id }
        if (existing != null) {
            if (current.open != null) closeSession()
            dropHostTerminal()
            val afterClose = _state.value as? AppState.Connected ?: return
            if (_state.compareAndSet(afterClose, AppState.Connected(existing.host, existing.session))) {
                rememberLastHost(existing.host.id)
                launchWatch()
            }
            return
        }
        val host = connectable(target) ?: return
        if (current.open != null) closeSession()
        dropHostTerminal()
        val afterClose = _state.value as? AppState.Connected ?: return
        val session = newSession(host)
        session.start()
        if (!_state.compareAndSet(afterClose, AppState.Connected(host, session))) {
            session.stop()
            return
        }
        _connectedHosts.update { list ->
            val withCurrent = if (list.none { it.host.id == afterClose.host.id }) {
                list + ConnectedHost(afterClose.host, afterClose.session)
            } else {
                list
            }
            withCurrent.filter { it.host.id != host.id } + ConnectedHost(host, session)
        }
        parking.ifParked(session::park)
        autoConnectPending.set(false)
        rememberLastHost(host.id)
        launchWatch()
    }

    /**
     * Disconnects the host with [hostId]. When other hosts remain in [connectedHosts], they stay online and the most recent remaining
     * host becomes the focused connection; when [hostId] is the last connected host, returns to [AppState.Hosts] as [disconnect] does.
     */
    @Synchronized
    fun disconnectHost(hostId: String) {
        val current = _state.value as? AppState.Connected ?: return
        val list = _connectedHosts.value
        val target = list.firstOrNull { it.host.id == hostId }
            ?: if (current.host.id == hostId) ConnectedHost(current.host, current.session) else return
        val remaining = list.filter { it.host.id != hostId }
        if (remaining.isEmpty()) {
            if (current.host.id == hostId) disconnect()
            return
        }
        if (current.host.id == hostId) {
            if (current.open != null) closeSession()
            dropHostTerminal()
            cancelDiffJob()
            val afterClose = _state.value as? AppState.Connected ?: return
            val next = remaining.last()
            target.session.stop()
            _connectedHosts.value = remaining
            if (_state.compareAndSet(afterClose, AppState.Connected(next.host, next.session))) {
                rememberLastHost(next.host.id)
                launchWatch()
            }
        } else {
            target.session.stop()
            _connectedHosts.value = remaining
            launchWatch()
        }
    }

    /** [target] as the app holds it now, or null when it cannot be connected to: a direct host removed since the caller got it, or no way to build one. */
    private fun connectable(target: HostRef): HostRef? = when (target) {
        // With more than one account, a tunnel host is connected to only while the account it belongs to is signed in.
        is HostRef.Tunnel -> if (multiAccount && ownerSlotOf(target.id)?.signedIn != true) null else target
        is HostRef.Direct -> if (directSessions == null) null else directHosts.firstOrNull { it.id == target.host.id }?.let { HostRef.Direct(it) }
    }

    private fun newSession(host: HostRef): HostSession = when (host) {
        is HostRef.Tunnel -> {
            // The account the host belongs to is fixed here, and only its token is ever asked for this connection: never another account's,
            // not even when this one is signed out (the connection then fails as signed out) or when no account owns the host.
            val owner = ownerSlotOf(host.info.tunnelId)
            sessions.create(host.info) { (owner ?: throw IOException(NO_OWNING_ACCOUNT)).fresh().access }
        }
        is HostRef.Direct -> checkNotNull(directSessions).create(host.host, { directVault?.get(host.host.id) }, consentFor(host.host))
    }

    private fun swapToConnected(from: AppState, host: HostRef, session: HostSession) {
        session.start()
        if (!_state.compareAndSet(from, AppState.Connected(host, session))) {
            session.stop()
            return
        }
        _connectedHosts.value = listOf(ConnectedHost(host, session))
        // The app may have gone out of sight before this session existed: it starts parked rather than waiting for another trip away.
        parking.ifParked(session::park)
        autoConnectPending.set(false)
        rememberLastHost(host.id)
        launchWatch()
    }

    private fun rememberLastHost(id: String) {
        lastId = id
        republishLastUsed()
        scope.launch {
            try {
                lastHost.set(id)
            } catch (_: IOException) {
                // Remembering the last host is a convenience; failing to save it must not disturb a live connection.
            }
        }
    }

    /**
     * Opens the detail for [uri]. Ignored unless connected with no detail open, so a double tap cannot subscribe twice. A host terminal
     * on screen is left first: the session asked for (from a notification, say) is what must be seen.
     */
    @Synchronized
    fun openSession(uri: String) {
        if ((_state.value as? AppState.Connected)?.open != null) return
        dropHostTerminal()
        val current = _state.value as? AppState.Connected ?: return
        if (current.open != null) return
        val store = current.session.openSession(uri)
        if (!_state.compareAndSet(current, current.copy(open = OpenSession(uri, store)))) current.session.closeSession(uri)
    }

    /** Every connected host, the focused one included. */
    private fun liveHosts(): List<ConnectedHost> {
        val current = _state.value as? AppState.Connected
        val list = _connectedHosts.value
        return if (current == null || list.any { it.host.id == current.host.id }) list else list + ConnectedHost(current.host, current.session)
    }

    @Volatile
    private var pushOpenJob: Job? = null

    /**
     * Opens what a push notification points at: [uri], a session on the host [hostId] (the host whose key opened the notification). Unlike
     * [focusSession] it does not need the app to be connected yet, which on a cold start it is not: it waits for the saved sign-in to be
     * restored, connects to [hostId] (switching to it, or adding it alongside with Pro), waits for that host's own session list, and opens [uri]
     * only if that host lists it; otherwise it shows that host's inbox. A host the app does not know (removed since, or another account's) is
     * ignored. A later tap replaces an earlier one still waiting.
     */
    fun openFromPush(hostId: String, uri: String?, waitMs: Long = PUSH_OPEN_WAIT_MS) {
        pushOpenJob?.cancel()
        pushOpenJob = scope.launch {
            withTimeoutOrNull(waitMs) {
                _state.first { it !is AppState.Restoring }
                val target = pushTarget(hostId) ?: return@withTimeoutOrNull
                val session = connectForPush(target) ?: return@withTimeoutOrNull
                session.connection.first { it == ConnState.Online }
                session.root.stale.first { !it }
                val listed = uri != null && session.root.sessions.value.any { it.resource == uri }
                val current = _state.value as? AppState.Connected ?: return@withTimeoutOrNull
                if (current.session !== session) return@withTimeoutOrNull
                if (listed) focusSession(uri!!) else closeSession()
            }
        }
    }

    /** The host a notification names, as the app knows it now: one connected, one added by address, or one of the account's tunnel hosts. */
    private suspend fun pushTarget(hostId: String): HostRef? {
        liveHosts().firstOrNull { it.host.id == hostId }?.let { return it.host }
        directHosts.firstOrNull { it.id == hostId }?.let { return HostRef.Direct(it) }
        if (!anySignedIn) return null
        val loaded = _hosts.first { it.list !is HostList.Loading }.list as? HostList.Loaded ?: return null
        return loaded.hosts.firstOrNull { it.tunnel.tunnelId == hostId }?.let { HostRef.Tunnel(it.tunnel) }
    }

    /** Makes [target] the focused host, connecting to it if it is not; null when the screen cannot get there (signed out meanwhile). */
    private fun connectForPush(target: HostRef): HostSession? {
        if (_state.value is AppState.SignedOut && target is HostRef.Direct) useDirectHosts()
        val live = liveHosts().firstOrNull { it.host.id == target.id }
        when (val now = _state.value) {
            is AppState.Connected -> if (now.host.id != target.id) {
                if (live != null) connectHost(target) else if (pro.unlocked.value) connectHost(target) else switchHost(target)
            }
            AppState.Hosts -> switchHost(target)
            else -> return null
        }
        return (_state.value as? AppState.Connected)?.takeIf { it.host.id == target.id }?.session
    }

    /** Opens the session a notification points at, replacing any detail already open. Ignores a session no connected host lists. */
    @Synchronized
    fun focusSession(uri: String) {
        val current = _state.value as? AppState.Connected ?: return
        if (current.session.root.sessions.value.any { it.resource == uri }) {
            if (current.open?.uri == uri) {
                // The session is already open, perhaps under a host terminal: that is left so the session is seen.
                dropHostTerminal()
                return
            }
            if (current.open != null) closeSession()
            openSession(uri)
            return
        }
        val owner = _connectedHosts.value.firstOrNull { entry -> entry.session.root.sessions.value.any { it.resource == uri } } ?: return
        showSession(uri, owner.host.id)
    }

    /**
     * Opens [uri] on the currently focused host, leaving the session that is open, if any, so the side menu can go from one session to
     * another. Unlike [focusSession] it does not need the host to list the session yet: one just started is not listed until the host says so.
     */
    @Synchronized
    fun showSession(uri: String) {
        val current = _state.value as? AppState.Connected ?: return
        if (current.open?.uri == uri) return
        if (current.open != null) closeSession()
        openSession(uri)
    }

    /**
     * Opens [uri] on the connected host identified by [hostId] (or the currently focused host when [hostId] is null), switching focus to
     * that host without disconnecting any other connected hosts.
     */
    @Synchronized
    fun showSession(uri: String, hostId: String?) {
        val current = _state.value as? AppState.Connected ?: return
        if (hostId == null || current.host.id == hostId) {
            showSession(uri)
            return
        }
        val target = _connectedHosts.value.firstOrNull { it.host.id == hostId } ?: return
        if (current.open != null) closeSession()
        dropHostTerminal()
        val afterClose = _state.value as? AppState.Connected ?: return
        if (_state.compareAndSet(afterClose, AppState.Connected(target.host, target.session))) {
            openSession(uri)
        }
    }

    /** Leaves the open detail and stays connected. */
    @Synchronized
    fun closeSession() {
        val current = _state.value as? AppState.Connected ?: return
        val open = current.open ?: return
        if (_state.compareAndSet(current, current.copy(open = null))) {
            // Every chat of the chain (a subagent's transcript and the ones it was opened from) holds a subscription.
            generateSequence(open.chat) { it.parent }.forEach { current.session.closeChat(it.uri) }
            open.warm.forEach { current.session.closeChat(it.uri) }
            cancelDiffJob()
            open.changeset?.let { current.session.closeChannel(it.uri) }
            open.terminal?.let { current.session.closeChannel(it.uri) }
            open.canvas?.let { current.session.closeChannel(it.uri) }
            open.annotations?.let { current.session.closeChannel(it.uri) }
            current.session.closeSession(open.uri)
        }
    }

    /** Opens only a canvas referenced by the currently shown chat. */
    @Synchronized
    fun openCanvas(uri: String) {
        val current = _state.value as? AppState.Connected ?: return
        val open = current.open ?: return
        val chat = open.chat ?: return
        if (open.canvas != null || open.terminal != null || open.changeset != null || uri.length > MAX_CHANNEL_URI) return
        val state = chat.store.state.value ?: return
        if (Transcript.canvasesOf(state).none { it.resource == uri }) return
        val store = current.session.openCanvas(uri)
        if (!_state.compareAndSet(current, current.copy(open = open.copy(canvas = OpenCanvas(uri, store))))) current.session.closeChannel(uri)
    }

    /** Leaves the canvas viewer. */
    @Synchronized
    fun closeCanvas() {
        val current = _state.value as? AppState.Connected ?: return
        val open = current.open ?: return
        val canvas = open.canvas ?: return
        if (_state.compareAndSet(current, current.copy(open = open.copy(canvas = null)))) current.session.closeChannel(canvas.uri)
    }

    /** Opens the annotations channel named by the current session snapshot. */
    @Synchronized
    fun openAnnotations() {
        val current = _state.value as? AppState.Connected ?: return
        val open = current.open ?: return
        if (open.annotations != null) return
        val uri = open.store.state.value?.annotations?.resource ?: return
        if (uri.isBlank() || uri.length > MAX_CHANNEL_URI) return
        val store = current.session.openAnnotations(uri)
        if (!_state.compareAndSet(current, current.copy(open = open.copy(annotations = OpenAnnotations(uri, store))))) current.session.closeChannel(uri)
    }

    /** Closes the annotations sheet and its channel subscription. */
    @Synchronized
    fun closeAnnotations() {
        val current = _state.value as? AppState.Connected ?: return
        val open = current.open ?: return
        val annotations = open.annotations ?: return
        if (_state.compareAndSet(current, current.copy(open = open.copy(annotations = null)))) current.session.closeChannel(annotations.uri)
    }

    /** Adds a plain-text comment to a live annotation after checking the current INTERACT capability and channel state. */
    suspend fun addAnnotationEntry(annotationId: String, text: String): ManageResult {
        val current = _state.value as? AppState.Connected ?: return ManageResult.NoSuchTarget
        val open = current.open ?: return ManageResult.NoSuchTarget
        val channel = open.annotations ?: return ManageResult.NoSuchTarget
        val trimmed = text.trim()
        val annotations = channel.store.state.value?.annotations ?: return ManageResult.NoSuchTarget
        if (trimmed.isEmpty() || trimmed.length > MAX_ANNOTATION_TEXT || annotations.none { it.id == annotationId }) {
            return ManageResult.InvalidChoice
        }
        return dispatchAnnotation(current.session, channel.uri, AnnotationActions.setEntry(annotationId, randomUuid(), trimmed))
    }

    /** Removes an entry only when the current annotations snapshot still contains it. */
    suspend fun removeAnnotationEntry(annotationId: String, entryId: String): ManageResult {
        val current = _state.value as? AppState.Connected ?: return ManageResult.NoSuchTarget
        val open = current.open ?: return ManageResult.NoSuchTarget
        val channel = open.annotations ?: return ManageResult.NoSuchTarget
        val annotation = channel.store.state.value?.annotations?.firstOrNull { it.id == annotationId } ?: return ManageResult.InvalidChoice
        // An annotation must keep at least one entry, so its last comment is not this action's to remove.
        if (annotation.entries.size < 2 || annotation.entries.none { it.id == entryId }) return ManageResult.InvalidChoice
        return dispatchAnnotation(current.session, channel.uri, AnnotationActions.removeEntry(annotationId, entryId))
    }

    /**
     * Turns the triggers of the automation at [resource] on or off (P7), on the focused host. Only an automation the catalogue holds and
     * lets be changed, on the manage tier; nothing else of its definition is sent (and the policy refuses anything else).
     */
    suspend fun setAutomationEnabled(resource: String, enabled: Boolean): ManageResult {
        val current = _state.value as? AppState.Connected ?: return ManageResult.NoSuchTarget
        val session = current.session
        if (session.automations.value == null) return ManageResult.NoSuchTarget
        if (!session.canManage.value) return ManageResult.NotAllowed
        val catalogue = session.openAutomations()
        try {
            val entry = catalogue.state.value?.entries?.firstOrNull { it.resource == resource } ?: return ManageResult.NoSuchTarget
            if (AutomationOperation.UPDATE !in entry.operations) return ManageResult.NotAllowed
            if (entry.definition.enabled == enabled) return ManageResult.Done()
            return dispatchManaged(session, Automations.CHANNEL, Automations.setEnabled(resource, enabled))
        } finally {
            session.closeChannel(Automations.CHANNEL)
        }
    }

    /**
     * Asks the focused host to cancel the run at [run] (P7). Only a run the catalogue lists as waiting or running, on a host that takes
     * cancellations, on the manage tier. Sent on the run's own channel, held only while the answer comes back.
     */
    suspend fun cancelAutomationRun(run: String): ManageResult {
        val current = _state.value as? AppState.Connected ?: return ManageResult.NoSuchTarget
        val session = current.session
        val capabilities = session.automations.value ?: return ManageResult.NoSuchTarget
        if (capabilities.runCancellation == null || !session.canManage.value) return ManageResult.NotAllowed
        val catalogue = session.openAutomations()
        try {
            val summary = catalogue.state.value?.entries?.flatMap { it.runs }?.firstOrNull { it.resource == run } ?: return ManageResult.NoSuchTarget
            val active = summary.lifecycle is AutomationRunLifecyclePending || summary.lifecycle is AutomationRunLifecycleRunning
            if (!active || !run.startsWith("ahp-automation-run:")) return ManageResult.InvalidChoice
            session.openAutomationRun(run)
            try {
                return dispatchManaged(session, run, Automations.cancelRun())
            } finally {
                session.closeChannel(run)
            }
        } finally {
            session.closeChannel(Automations.CHANNEL)
        }
    }

    /**
     * The automations master switch on one connected host, as [MasterSwitch.view] sees it now, with that host's own session. Null when
     * [hostId] is not connected. The relay inputs are left at their closed defaults: no source for them exists yet.
     */
    fun masterSwitch(hostId: String): Pair<ConnectedHost, MasterSwitchView>? {
        val target = connectedHost(hostId) ?: return null
        val session = target.session
        return target to MasterSwitch.view(
            automations = session.automations.value,
            root = session.root.root.value,
            transport = target.host.transport,
            connection = session.connection.value,
            canManage = session.canManage.value,
            pending = session.rootConfig.pending.value,
        )
    }

    /**
     * Turns the automations master switch on or off on the host the [confirmation] names: only from a yes to the host-wide confirm
     * ([MasterSwitch.prompt]), and bound to that host, never the focused one. Sent only when the switch is still shown and writable there
     * (connected, manage tier, a boolean key that is allowlisted and not read-only, and not over a relay until relay writes are proven),
     * merge-only, and never shown as done before the host's echo.
     */
    suspend fun setAutomationsEnabled(confirmation: HostWideConfirmation): RootWriteResult {
        val (target, view) = masterSwitch(confirmation.hostId) ?: return RootWriteResult.NotAllowed
        if (view !is MasterSwitchView.Shown) return RootWriteResult.NotAllowed
        if (view.block == MasterSwitchBlock.PENDING) return RootWriteResult.Busy
        if (!view.writable) return RootWriteResult.NotAllowed
        return target.session.rootConfig.setBoolean(MasterSwitch.KEY, confirmation.enabled)
    }

    private fun connectedHost(hostId: String): ConnectedHost? =
        _connectedHosts.value.firstOrNull { it.host.id == hostId }
            ?: (_state.value as? AppState.Connected)?.takeIf { it.host.id == hostId }?.let { ConnectedHost(it.host, it.session) }

    private suspend fun dispatchManaged(session: HostSession, uri: String, action: com.microsoft.agenthostprotocol.generated.StateAction): ManageResult =
        try {
            when (val result = session.dispatch(uri, action)) {
                DispatchOutcome.Accepted -> ManageResult.Done()
                else -> ManageResult.Unconfirmed(result)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: CapabilityDeniedException) {
            ManageResult.NotAllowed
        } catch (e: IOException) {
            ManageResult.NotSent(e)
        }

    private suspend fun dispatchAnnotation(session: HostSession, uri: String, action: com.microsoft.agenthostprotocol.generated.StateAction): ManageResult {
        if (!session.canInteract.value) return ManageResult.NotAllowed
        return try {
            when (val result = session.dispatch(uri, action)) {
                DispatchOutcome.Accepted -> ManageResult.Done()
                else -> ManageResult.Unconfirmed(result)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: CapabilityDeniedException) {
            ManageResult.NotAllowed
        } catch (e: IOException) {
            ManageResult.NotSent(e)
        }
    }

    /**
     * Opens a changeset the open session advertises, to look at the files it changed. Read only. Only a changeset that the
     * session itself lists, whose address needs nothing filled in, is opened, and not a second one, nor over a terminal or a
     * subagent's transcript. It may open over the session's own chat: that chat is the session's main view.
     */
    @Synchronized
    fun openChangeset(uri: String) {
        val current = _state.value as? AppState.Connected ?: return
        val open = current.open ?: return
        if (open.changeset != null || open.terminal != null || open.canvas != null || open.chat?.parent != null) return
        val entry = ChangesetEntry.merge(
            open.store.state.value?.changesets.orEmpty().map(ChangesetEntry::from),
            open.chat?.store?.state?.value?.changesets.orEmpty().map(ChangesetEntry::from),
        ).firstOrNull { it.uri == uri }
        if (entry == null || uri.length > MAX_CHANNEL_URI) return
        val store = current.session.openChangeset(uri)
        if (!_state.compareAndSet(current, current.copy(open = open.copy(changeset = OpenChangeset(uri, store, entry.reviewable))))) current.session.closeChannel(uri)
    }

    /**
     * Opens the line-by-line changes of one file of the open changeset, over it. Ignored unless the changeset lists that file
     * and no file is open, so a stale or made-up id reads nothing and a double tap does not read twice. The reading happens
     * in the background; the screen follows [OpenDiff.load].
     */
    @Synchronized
    fun openDiff(fileId: String) {
        val current = _state.value as? AppState.Connected ?: return
        val open = current.open ?: return
        val changeset = open.changeset ?: return
        if (changeset.diff != null) return
        val file = changeset.store.state.value?.files?.firstOrNull { it.id == fileId } ?: return
        val load = MutableStateFlow<DiffLoad>(DiffLoad.Loading)
        val shown = OpenDiff(fileId, displayPath(file.edit.after?.uri ?: file.edit.before?.uri ?: file.id), load.asStateFlow())
        if (!_state.compareAndSet(current, current.copy(open = open.copy(changeset = changeset.copy(diff = shown))))) return
        diffJob?.cancel()
        diffJob = scope.launch { load.value = DiffLoad.Loaded(diffs.load(fileId)) }
    }

    /** Leaves the file and returns to the changeset's files. Anything still being read is dropped. */
    @Synchronized
    fun closeDiff() {
        val current = _state.value as? AppState.Connected ?: return
        val open = current.open ?: return
        val changeset = open.changeset ?: return
        if (changeset.diff == null) return
        if (_state.compareAndSet(current, current.copy(open = open.copy(changeset = changeset.copy(diff = null))))) cancelDiffJob()
    }

    /** Leaves the changeset and returns to the session detail. */
    @Synchronized
    fun closeChangeset() {
        val current = _state.value as? AppState.Connected ?: return
        val open = current.open ?: return
        val changeset = open.changeset ?: return
        if (_state.compareAndSet(current, current.copy(open = open.copy(changeset = null)))) {
            cancelDiffJob()
            current.session.closeChannel(changeset.uri)
        }
    }

    /** Opens the transcript of one of the open session's chats. Ignores a chat the session does not list, and a second tap while one is open. */
    @Synchronized
    fun openChat(uri: String) {
        val current = _state.value as? AppState.Connected ?: return
        val open = current.open ?: return
        if (open.chat != null) return
        val listed = open.store.state.value?.chats?.any { it.resource == uri } == true
        if (!listed) return
        val next = newChat(current.session, uri, parent = null)
        if (!_state.compareAndSet(current, current.copy(open = open.copy(chat = next)))) current.session.closeChat(uri)
    }

    /**
     * Makes [uri], one of the open session's chats, the one on screen: opens it when none is, or swaps it for the one that
     * is (which stays subscribed in [OpenSession.warm], with what the person had expanded in it). The session screen is the chat plus the
     * tabs that call this, so it is the way between chats. Ignored for a chat the session does not list, the chat already
     * shown, and while a subagent's transcript, a terminal or a changeset is over the chat: those are left first.
     */
    @Synchronized
    fun selectChat(uri: String) {
        val current = _state.value as? AppState.Connected ?: return
        val open = current.open ?: return
        val shown = open.chat
        if (shown == null) return openChat(uri)
        if (shown.parent != null || shown.uri == uri || open.terminal != null || open.canvas != null || open.changeset != null) return
        val listed = open.store.state.value?.chats?.map { it.resource }?.toSet().orEmpty()
        if (uri !in listed) return
        val back = open.warm.firstOrNull { it.uri == uri }
        val next = back ?: newChat(current.session, uri, parent = null)
        // The chat left behind stays subscribed, so its tab is instant when the person comes back. One that has left the session is let go,
        // and so is the oldest beyond a few, so a long session does not hold a subscription for every chat it ever had.
        val kept = (open.warm.filter { it !== back } + shown).filter { it.uri in listed }.takeLast(MAX_WARM_CHATS)
        val dropped = (open.warm + shown).filter { it !== next && it !in kept }
        if (!_state.compareAndSet(current, current.copy(open = open.copy(chat = next, warm = kept)))) {
            if (back == null) current.session.closeChat(uri)
            return
        }
        dropped.forEach { current.session.closeChat(it.uri) }
    }

    /**
     * Opens the transcript of a subagent the open chat started, on top of it. Only an address that a subagent result in the
     * open chat names is accepted, never one that came from anywhere else, and never one that is already open above it.
     */
    @Synchronized
    fun openSubagentChat(uri: String) {
        val current = _state.value as? AppState.Connected ?: return
        val open = current.open ?: return
        val parent = open.chat ?: return
        if (generateSequence(parent) { it.parent }.count() > MAX_SUBAGENT_DEPTH) return
        if (generateSequence(parent) { it.parent }.any { it.uri == uri }) return
        val shown = parent.store.state.value ?: return
        if (uri !in SubagentLinks.referencedBy(shown)) return
        val next = newChat(current.session, uri, parent)
        if (!_state.compareAndSet(current, current.copy(open = open.copy(chat = next)))) current.session.closeChat(uri)
    }

    private fun newChat(session: HostSession, uri: String, parent: OpenChat?): OpenChat {
        val store = session.openChat(uri)
        return OpenChat(uri, store, expansionFor(uri), interactorFor(session, uri, store), parent)
    }

    private fun interactorFor(session: HostSession, uri: String, store: ChatStore) = ChatInteractor(
        chatUri = uri,
        // A copy kept from the last visit is shown, never acted on: until the host's snapshot replaces it, the chat is not usable.
        chat = { store.state.value.takeUnless { store.cached.value } },
        canInteract = { session.canInteract.value },
        dispatch = session::dispatch,
        gate = approvalGate,
        models = { modelsFor(session) },
        agents = { CustomAgents.of((_state.value as? AppState.Connected)?.open?.store?.state?.value) },
        config = {
            val open = (_state.value as? AppState.Connected)?.open
            // `chat/configChanged` is protocol 1.1.0: on a connection that negotiated less, the settings are shown but not offered for change.
            ChatConfig.view(open?.store?.state?.value, uri, open?.store?.chatMutableKeys?.value.orEmpty(), store.ownConfig.value, session.canWriteChatConfig.value)
        },
        sessionModel = { sessionModelFor(session) },
        // The host's @ and / suggestions are a Pro feature (U8): without Pro no trigger is offered, so the host is never asked.
        completionTriggers = { if (pro.unlocked.value) session.completionTriggers.value else emptyList() },
        completions = session::completions,
    )

    /** The model the host reports on the open session's state or summary (E6), used when the chat itself has not named one yet. */
    private fun sessionModelFor(session: HostSession): String? {
        val open = (_state.value as? AppState.Connected)?.open ?: return null
        return open.store.state.value?.extras?.model
            ?: session.root.sessions.value.firstOrNull { it.resource == open.uri }?.extras?.model
    }

    /** The models the host offers for the agent of the session on screen; none when no session is open or the agent is not listed. */
    private fun modelsFor(session: HostSession): List<ModelOption> {
        val provider = (_state.value as? AppState.Connected)?.open?.store?.state?.value?.provider ?: return emptyList()
        return ModelOptions.forProvider(session.root.root.value?.agents.orEmpty(), provider)
    }

    /**
     * Approves or denies one waiting tool call for a notification button, with no screen showing it. The chat is opened for
     * as long as it takes to read the call and send the answer, then closed again (a chat already open is only shared, never
     * closed). The same [ChatInteractor] that the chat screen uses does the deciding, so everything that guards it there guards
     * this: the write tier must be on, the call must still be waiting in the live chat, an approval goes through the device
     * check (and is looked up again after it), denying needs none, and nothing counts as done until the host echoes it. With an
     * [optionId] it is one of the host's own options, and only if the host offers it now and it means what the button says.
     *
     * With [background] set, for a caller with no screen in front of the person, there may be no live connection when the button is
     * pressed (the process was killed): [ensureConnected] makes one first (within [CONNECT_MS]) when monitoring allows it, and when it
     * cannot the result is [InteractResult.NotConnected] with nothing sent. Reaching the host and reading the chat together take at
     * most [PREPARE_MS], so the answer is not left waiting behind a connection that came up late. The in-app inbox leaves it unset:
     * it neither connects nor waits for a connection to come back, and a connection that is down is [InteractResult.NotSent].
     *
     * [seen] is the request as the person read it, and [onSending] is told when it goes out: see [ChatInteractor.approve].
     */
    suspend fun decideToolCall(
        chatUri: String,
        toolCallId: String,
        approve: Boolean,
        optionId: String? = null,
        background: Boolean = false,
        seen: SeenCall? = null,
        onSending: () -> Unit = {},
    ): InteractResult {
        if (chatUri.isBlank() || chatUri.length > ApprovalTarget.MAX_CHAT_URI) return InteractResult.NotAllowed
        if (optionId != null && (optionId.isBlank() || optionId.length > ApprovalTarget.MAX_OPTION_ID)) return InteractResult.NotAllowed
        // Set once the chat is open, so that exactly what was opened is closed again.
        var opened: HostSession? = null
        try {
            val store = withTimeoutOrNull(PREPARE_MS) {
                val session = hostForChat(chatUri, background) ?: return@withTimeoutOrNull null
                // A background opener: this runs from a notification with the app out of sight, when a parked session would otherwise let the chat go.
                val chat = session.openChat(chatUri, background = true)
                opened = session
                // A chat a screen kept while the app was out of sight still shows the transcript from before: wait for the snapshot that replaces it.
                withTimeoutOrNull(CHAT_LOAD_MS) {
                    chat.subscribeNeeded.first { !it }
                    chat.state.first { it != null }
                } ?: return@withTimeoutOrNull null
                chat
            }
            val session = opened ?: return if (background && autoConnect()) InteractResult.NotConnected else InteractResult.NotAllowed
            if (store == null) return InteractResult.NotSent(IOException("The chat did not load in time"))
            if (store.error.value != null) return InteractResult.NotSent(IOException("The chat could not be loaded"))
            val interactor = interactorFor(session, chatUri, store)
            return if (approve) interactor.approve(toolCallId, optionId, seen, onSending) else interactor.deny(toolCallId, optionId, seen, onSending)
        } finally {
            opened?.closeChat(chatUri, background = true)
        }
    }

    /**
     * Answers one waiting free-text question for a notification's text field, with no screen showing it. Like [decideToolCall],
     * the chat is opened long enough to read the live request and send the answer, then closed again, and the same
     * [ChatInteractor] checks that the write tier is on, the question is still waiting and still a single free-text question,
     * and the answer meets its bounds. Answering a question needs no device check: it only replies to what the agent asked.
     */
    suspend fun answerQuestion(chatUri: String, requestId: String, text: String, background: Boolean = false): InteractResult {
        if (chatUri.isBlank() || chatUri.length > ApprovalTarget.MAX_CHAT_URI) return InteractResult.NotAllowed
        if (requestId.isBlank() || requestId.length > QuestionTarget.MAX_REQUEST_ID) return InteractResult.NotAllowed
        if (text.isBlank()) return InteractResult.Blank
        if (text.length > QuestionTarget.MAX_ANSWER_CHARS) return InteractResult.NotAllowed
        var opened: HostSession? = null
        try {
            val store = withTimeoutOrNull(PREPARE_MS) {
                val session = hostForChat(chatUri, background) ?: return@withTimeoutOrNull null
                val chat = session.openChat(chatUri, background = true)
                opened = session
                withTimeoutOrNull(CHAT_LOAD_MS) {
                    chat.subscribeNeeded.first { !it }
                    chat.state.first { it != null }
                } ?: return@withTimeoutOrNull null
                chat
            }
            val session = opened ?: return if (background && autoConnect()) InteractResult.NotConnected else InteractResult.NotAllowed
            if (store == null) return InteractResult.NotSent(IOException("The chat did not load in time"))
            if (store.error.value != null) return InteractResult.NotSent(IOException("The chat could not be loaded"))
            return interactorFor(session, chatUri, store).answerText(requestId, text)
        } finally {
            opened?.closeChat(chatUri, background = true)
        }
    }

    /**
     * What a session that needs the person is waiting for, read once and closed again; null when not connected, gone, or nothing is
     * pending. [background] is as for [decideToolCall]: only then does it wait for a connection to be made.
     */
    suspend fun readWaiting(resource: String, background: Boolean = false): RequestRead? {
        val session = hostForResource(resource, background) ?: return null
        if (resource.isBlank() || resource.length > ApprovalTarget.MAX_CHAT_URI) return null
        return WaitingRequests.read(session, resource)
    }

    /**
     * The live session, for a caller that acts on it; a [background] caller first waits for one to be made (see [ensureConnected]). A
     * session still showing the list saved last time is not one to act on: the sessions in it may be gone.
     */
    private suspend fun hostFor(background: Boolean): HostSession? {
        if (background && !ensureConnected(CONNECT_MS)) return null
        return connectedSession()?.takeUnless { it.root.stale.value }
    }

    private suspend fun hostForResource(resource: String, background: Boolean): HostSession? {
        val primary = hostFor(background) ?: return null
        if (primary.root.sessions.value.any { it.resource == resource }) return primary
        return _connectedHosts.value
            .map { it.session }
            .firstOrNull { !it.root.stale.value && it.root.sessions.value.any { s -> s.resource == resource } }
            ?: primary
    }

    private suspend fun hostForChat(chatUri: String, background: Boolean): HostSession? {
        val primary = hostFor(background) ?: return null
        if (primary.root.sessions.value.any { s -> s.chats.orEmpty().any { it.resource == chatUri } || s.defaultChat == chatUri }) return primary
        return _connectedHosts.value
            .map { it.session }
            .firstOrNull { !it.root.stale.value && it.root.sessions.value.any { s -> s.chats.orEmpty().any { it.resource == chatUri } || s.defaultChat == chatUri } }
            ?: primary
    }

    /**
     * For background callers (a notification button): makes sure there is a live host connection, waiting at most [timeoutMs]. It waits
     * for the saved sign-in to be restored, and from the host list connects to the last host the way the cold start does, if
     * [autoConnect] allows and that host is online. Then it waits for the connection to be online.
     *
     * @return true when connected and online. False on timeout, when signed out, when [autoConnect] says no, when the host is offline
     * or not listed, or when the connection fails for good. It never signs in, never changes what the app is allowed to do and shows nothing.
     */
    suspend fun ensureConnected(timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs) { reachOnline() } ?: false

    private suspend fun reachOnline(): Boolean {
        var current = combine(_state, _hosts) { state, catalog -> state to catalog }
            .first { (state, catalog) -> state !is AppState.Restoring && !(state is AppState.Hosts && (catalog.list is HostList.Loading || catalog.autoConnectPending)) }
            .first
        if (current is AppState.Hosts) {
            if (!connectToLastHost()) return false
            current = _state.value
        }
        val session = (current as? AppState.Connected)?.session ?: return false
        return session.connection.first { it == ConnState.Online || it is ConnState.Failed || it == ConnState.Stopped } == ConnState.Online
    }

    /**
     * Connects to the last used host from the host list when [autoConnect] allows and that host is a direct one or an online tunnel host;
     * the one place both the cold start and [ensureConnected] do it. Does nothing, and says so, for an offline or unlisted host, or a
     * screen that has moved on from the host list.
     *
     * @return true when the app is connected afterwards.
     */
    private suspend fun connectToLastHost(): Boolean {
        val catalog = _hosts.value
        // A host added by address is tried whether or not it is known to be up: nothing tells the app that before it connects. A tunnel host must be online.
        val lastDirect = catalog.direct.firstOrNull { it.isLastUsed }
        val lastTunnel = (catalog.list as? HostList.Loaded)?.hosts?.firstOrNull { it.isLastUsed && it.tunnel.isOnline }
        if (lastDirect == null && lastTunnel == null) return false
        if (!autoConnect()) return false
        if (lastDirect != null) connect(lastDirect.host) else connect(lastTunnel!!.tunnel)
        return _state.value is AppState.Connected
    }

    /**
     * Opens the live output of a terminal. Read only: the terminal is only ever watched, and typing into one is not something this
     * app can do at any tier. Only an address the app was shown is opened, so a host cannot make the app subscribe to one of its
     * choosing by putting it somewhere else: one that a tool result in the open chat names opens over that chat, and one the host
     * lists as its own in its root state ([TerminalLinks.listedBy]) opens over whatever is on screen, with or without a session.
     * Never a second one over an open one, nor over a canvas or a changeset.
     */
    @Synchronized
    fun openTerminal(uri: String) {
        val current = _state.value as? AppState.Connected ?: return
        if (current.terminal != null) return
        val open = current.open
        if (open != null && (open.terminal != null || open.canvas != null || open.changeset != null)) return
        val shown = open?.chat?.store?.state?.value
        if (open != null && shown != null && uri in TerminalLinks.referencedBy(shown)) {
            val store = current.session.openTerminal(uri)
            if (!_state.compareAndSet(current, current.copy(open = open.copy(terminal = OpenTerminal(uri, store))))) current.session.closeChannel(uri)
            return
        }
        if (uri !in TerminalLinks.listedBy(current.session.root.root.value)) return
        val store = current.session.openTerminal(uri)
        if (!_state.compareAndSet(current, current.copy(terminal = OpenTerminal(uri, store)))) current.session.closeChannel(uri)
    }

    /**
     * Watches the terminal at [uri] for the live tail in a running tool call's block in the open chat (U7), alongside the terminal
     * screen if that is open too: the subscription is shared and counted. The same rules as [openTerminal] apply, so only an
     * address a tool result in the open chat names is watched, and only to read. Null when there is no such chat or address.
     * Pair every result with [LiveTerminal.close].
     */
    @Synchronized
    fun watchTerminal(uri: String): LiveTerminal? {
        val current = _state.value as? AppState.Connected ?: return null
        val shown = current.open?.chat?.store?.state?.value ?: return null
        if (uri !in TerminalLinks.referencedBy(shown)) return null
        val session = current.session
        val store = session.openTerminal(uri)
        return LiveTerminal(store.state) { session.closeChannel(uri) }
    }

    /** Leaves the terminal and returns to where it was opened from: the host's own one first, else the one over the chat. */
    @Synchronized
    fun closeTerminal() {
        val current = _state.value as? AppState.Connected ?: return
        if (current.terminal != null) {
            dropHostTerminal()
            return
        }
        val open = current.open ?: return
        val terminal = open.terminal ?: return
        if (_state.compareAndSet(current, current.copy(open = open.copy(terminal = null)))) current.session.closeChannel(terminal.uri)
    }

    /**
     * Leaves the host's own terminal, if one is on screen, and lets go of its channel. Called before the screen moves to another
     * host or to a session, since a host kept connected in the background would otherwise keep sending a terminal nobody sees.
     */
    @Synchronized
    private fun dropHostTerminal() {
        val current = _state.value as? AppState.Connected ?: return
        val terminal = current.terminal ?: return
        if (_state.compareAndSet(current, current.copy(terminal = null))) current.session.closeChannel(terminal.uri)
    }

    /** Leaves the open transcript and returns to where it was opened from: the chat above it for a subagent's, else the session detail. */
    @Synchronized
    fun closeChat() {
        val current = _state.value as? AppState.Connected ?: return
        val open = current.open ?: return
        val chat = open.chat ?: return
        // A terminal opened from the chat goes with it.
        if (_state.compareAndSet(current, current.copy(open = open.copy(chat = chat.parent, terminal = null, canvas = null)))) {
            open.terminal?.let { current.session.closeChannel(it.uri) }
            open.canvas?.let { current.session.closeChannel(it.uri) }
            current.session.closeChat(chat.uri)
        }
    }

    /** Leaves all live hosts and returns to the host list, unless a sign-out took the screen first: then that stands. */
    @Synchronized
    fun disconnect() {
        val connected = _state.value as? AppState.Connected ?: return
        val sessionsToStop = (_connectedHosts.value.map { it.session } + connected.session).distinct()
        cancelWatchJob()
        forgetExpansions()
        cancelDiffJob()
        _connectedHosts.value = emptyList()
        sessionsToStop.forEach { it.stop() }
        showHosts(from = connected)
    }

    /**
     * Signs out of GitHub, and only GitHub: the account's tunnel hosts go, but a connected host added by address never used the sign-in, so
     * it stays up, keeps the screen, and keeps background monitoring on. With no such host connected, it is back to the sign-in screen.
     */
    fun signOut() {
        scope.launch { signOutEverywhere() }
    }

    /** [signOut], from a coroutine already running: every account goes. */
    private suspend fun signOutEverywhere() {
        if (liveHosts().any { it.host is HostRef.Direct }) {
            dropSignInKeepingConnection()
            // As endSignIn does, after the tunnel sessions are stopped: none of their session titles stays on the phone.
            safeClearCache()
            return
        }
        endSignIn(notice = null, offerRevoke = true)
        try {
            afterSignOut()
        } catch (_: IOException) {
            // The sign-out has happened; a setting that could not be saved must not look like it failed.
        }
    }

    /**
     * Signs in one more GitHub account while one is held already, with the device flow again; the first sign-in is [signIn]. Whichever
     * account GitHub signs in is filed by its login: one already held (one that was signed out, say) gets its token back in its own slot,
     * and a new one gets a slot of its own, up to [maxAccounts]. Its progress is [HostCatalog.addAccountStep]. Ignored while one is under way.
     */
    fun addAccount() {
        if (!anySignedIn) return
        val step = _hosts.value.addAccountStep
        if (step is SignInStep.RequestingCode || step is SignInStep.AwaitingApproval) return
        platformSynchronized(this) {
            addAccountJob?.cancel()
            addAccountJob = scope.launch { runAddAccount() }
        }
    }

    /** Stops adding an account; nothing that is held changes. */
    fun cancelAddAccount() {
        cancelAddAccountJob()
        setAddStep(SignInStep.Idle)
    }

    private fun cancelAddAccountJob() {
        platformSynchronized(this) {
            addAccountJob?.cancel()
            addAccountJob = null
        }
    }

    private fun setAddStep(step: SignInStep) = _hosts.update { if (anySignedIn) it.copy(addAccountStep = step) else it.copy(addAccountStep = SignInStep.Idle) }

    private suspend fun runAddAccount() {
        setAddStep(SignInStep.RequestingCode)
        try {
            // Slot #1's login first: the new account has to be told apart from it, and the hosts saved so far adopt it.
            if (primary.login == null) {
                val first = primary.takeIf { it.signedIn }?.let { loginOf(it.fresh().access) }
                if (first == null) {
                    setAddStep(SignInStep.Failed("Could not check which GitHub account is signed in now. Try again."))
                    return
                }
                adoptPrimaryLogin(first)
            }
            val code = auth.start()
            setAddStep(SignInStep.AwaitingApproval(code.userCode, code.verificationUri, now().plusSeconds(code.expiresInSeconds.toLong())))
            when (val result = auth.poll(code)) {
                is DeviceFlowResult.Success -> fileAccount(result.token)
                DeviceFlowResult.Expired -> setAddStep(SignInStep.Failed("The code expired before it was approved. Start again."))
                DeviceFlowResult.Denied -> setAddStep(SignInStep.Failed("The sign-in was denied on GitHub."))
                is DeviceFlowResult.Failed -> setAddStep(SignInStep.Failed("GitHub refused the sign-in (${result.error})."))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: GitHubAuthException) {
            setAddStep(SignInStep.Failed(e.message ?: "GitHub returned an unexpected response."))
        } catch (e: DevTunnelsException.AuthExpired) {
            setAddStep(SignInStep.Failed("Could not check which GitHub account is signed in now. Try again."))
        } catch (e: IOException) {
            setAddStep(SignInStep.Failed("Could not reach GitHub. Check the connection and try again."))
        } catch (e: VaultCryptoException) {
            setAddStep(SignInStep.Failed("Signed in, but the token could not be stored securely on this device."))
        } catch (e: Exception) {
            setAddStep(SignInStep.Failed("Sign-in failed unexpectedly (${(e::class.simpleName ?: "Exception")})."))
        }
    }

    /** Files a token the device flow returned under the account it belongs to (see [addAccount]), then lists that account's hosts. */
    private suspend fun fileAccount(token: GitHubToken) {
        val login = loginOf(token.access)
        if (login == null) {
            setAddStep(SignInStep.Failed("Signed in, but GitHub did not say which account it is. Try again."))
            return
        }
        val held = slots.firstOrNull { it.isLogin(login) }
        if (held == null && slots.size >= maxAccounts) {
            setAddStep(
                SignInStep.Failed(
                    if (maxAccounts <= 1) "Only one GitHub account can be signed in here." else "$maxAccounts GitHub accounts are held already. Remove one in Settings first.",
                ),
            )
            return
        }
        val wasSignedIn = held?.signedIn == true
        val slot = held ?: newSlot(login, null)
        if (slot === primary) vault.save(token)
        slot.signedIn(token)
        if (held == null) slots = slots + slot
        val saved = slot === primary || try {
            saveRecords()
            true
        } catch (_: IOException) {
            false
        } catch (_: VaultCryptoException) {
            false
        }
        setAddStep(
            if (!saved) {
                // Held for this run, so its hosts are listed now; the next start will not find it.
                SignInStep.Failed("Signed in as $login, but the account could not be saved on this phone. Sign in again after the app restarts.")
            } else if (wasSignedIn) {
                // The browser was still signed in to GitHub as this account: its sign-in is renewed, and nothing is added.
                SignInStep.Failed("GitHub signed in $login again, which is already here. To add another account, sign out of GitHub in the browser (or use a private window), then try again.")
            } else {
                SignInStep.Idle
            },
        )
        markLoading(keepList = true)
        republishAccounts()
        launchHostsLoad()
    }

    /**
     * Signs the account [login] out, and only it, while another stays signed in: its hosts stay listed as signed out until it is signed in
     * again ([addAccount]) or removed ([removeAccount]). When it is the only account signed in, this is [signOut].
     */
    fun signOutAccount(login: String?) {
        scope.launch {
            val slot = slotFor(login) ?: return@launch
            if (slots.none { it !== slot && it.signedIn }) {
                signOutEverywhere()
                return@launch
            }
            degradeAccount(slot, null)
        }
    }

    /**
     * Forgets the account [login]: its token, and the hosts saved for it. When it is slot #1, the next account becomes slot #1. When it is
     * the only account signed in, this is [signOut].
     */
    fun removeAccount(login: String?) {
        scope.launch {
            val slot = slotFor(login) ?: return@launch
            if (slots.none { it !== slot && it.signedIn }) {
                signOutEverywhere()
                return@launch
            }
            if (slot.signedIn) degradeAccount(slot, null)
            savedHosts = savedHosts.filter { slotFor(it.owner) !== slot }
            tunnelOwners = tunnelOwners.filterValues { it !== slot }
            if (slot === primary) {
                slots = slots.drop(1)
                promoteToFirst(primary)
            } else {
                slots = slots.filter { it !== slot }
                trySaveRecords()
            }
            markLoading(keepList = true)
            republishAccounts()
        }
    }

    private suspend fun restore() {
        // The accounts after the first, with the owner of each saved tunnel host. One that cannot be read is simply not there.
        val records = try {
            accountStore.load()
        } catch (_: IOException) {
            AccountRecords.EMPTY
        }
        val others = records.extra.map { newSlot(it.login, it.token) }
        // Another account still signed in keeps the app signed in whatever became of slot #1's sign-in: only slot #1 is then signed out.
        val othersHeld = others.any { it.signedIn }
        val loaded = try {
            vault.load()
        } catch (e: IOException) {
            if (!othersHeld) {
                _state.value = AppState.SignedOut(SignInStep.Idle, "The saved sign-in could not be read. Sign in again.")
                return
            }
            restoreAccounts(records, null, others, "The saved sign-in could not be read. Sign in again.")
            return
        }
        when (loaded) {
            is VaultLoad.Present -> {
                val saved = loaded.token
                // An expired token that can be renewed is kept: it is renewed when it is first needed, which is when the hosts are listed.
                if (saved.refresh == null && saved.expiresAt?.let { !now().isBefore(it) } == true) {
                    safeClear()
                    if (othersHeld) {
                        restoreAccounts(records, null, others, "Your GitHub sign-in expired. Sign in again.")
                    } else {
                        safeClearCache()
                        safeClearRecords(records)
                        _state.value = AppState.SignedOut(SignInStep.Idle, "Your GitHub sign-in expired. Sign in again.")
                    }
                } else {
                    restoreAccounts(records, saved, others, null)
                }
            }
            VaultLoad.Absent -> {
                if (othersHeld) {
                    restoreAccounts(records, null, others, null)
                } else {
                    safeClearRecords(records)
                    if (directHosts.isEmpty()) {
                        _state.value = AppState.SignedOut(SignInStep.Idle, null)
                    } else {
                        // Nobody is signed in, but hosts were added by address: they are what the app opens on, and the last one is connected to by itself like any other.
                        _hosts.value = HostCatalog(HostList.NotSignedIn, directEntries())
                        _state.value = AppState.Hosts
                        connectToLastHost()
                    }
                }
            }
            is VaultLoad.Unreadable -> {
                // The vault has wiped itself, and with it the key to the saved session lists.
                safeClearCache()
                if (othersHeld) {
                    restoreAccounts(records, null, others, "The saved sign-in could not be read and was removed. Sign in again.")
                } else {
                    safeClearRecords(records)
                    _state.value = AppState.SignedOut(SignInStep.Idle, "The saved sign-in could not be read and was removed. Sign in again.")
                }
            }
        }
    }

    /**
     * Holds the saved accounts and shows the host list: slot #1 with [primaryToken] (or remembered as signed out, saying [primaryProblem]),
     * then [others]. A slot #1 with neither a token nor a login could not be told apart from any account, so the next account takes its place.
     */
    private suspend fun restoreAccounts(records: AccountRecords, primaryToken: GitHubToken?, others: List<AccountSlot>, primaryProblem: String?) {
        val first = primary
        first.login = records.primaryLogin
        if (primaryToken != null) first.signedIn(primaryToken) else first.drop(primaryProblem ?: SIGNED_OUT)
        savedHosts = records.hosts
        signedInLogin = null
        if (primaryToken == null && records.primaryLogin == null && others.isNotEmpty()) {
            savedHosts = savedHosts.filter { it.owner != null }
            slots = others
            promoteToFirst(others.first())
        } else {
            slots = listOf(first) + others.filter { other -> !first.isLogin(other.login) }
        }
        // Once per process start: when a last host is saved and autoConnect allows, the first list that loads connects to it.
        autoConnectPending.set(lastId != null && autoConnect())
        showHosts()
    }

    /** [slot] is slot #1 now: the records say so first, then its token moves into the vault, so a crash in between leaves it signed out, never mislabelled. */
    private suspend fun promoteToFirst(slot: AccountSlot) {
        trySaveRecords()
        val token = slot.token ?: return
        try {
            vault.save(token)
        } catch (_: IOException) {
            // Held in memory for this run; the next start finds slot #1 signed out and asks for it again.
        } catch (_: VaultCryptoException) {
            // As above.
        }
    }

    /** Wipes saved account records that no signed-in account is left to use; nothing is written when there were none. */
    private suspend fun safeClearRecords(records: AccountRecords) {
        if (records == AccountRecords.EMPTY) return
        try {
            accountStore.clear()
        } catch (_: IOException) {
            // Read again at the next start, and wiped again then.
        }
    }

    @Synchronized
    private fun launchSignIn() {
        signInJob?.cancel()
        signInJob = scope.launch { runSignIn() }
    }

    private suspend fun runSignIn() {
        setStep(SignInStep.RequestingCode)
        try {
            val code = auth.start()
            setStep(SignInStep.AwaitingApproval(code.userCode, code.verificationUri, now().plusSeconds(code.expiresInSeconds.toLong())))
            when (val result = auth.poll(code)) {
                is DeviceFlowResult.Success -> {
                    vault.save(result.token)
                    primary.login = null
                    primary.signedIn(result.token)
                    signedInLogin = null
                    if (_state.value is AppState.Connected) {
                        markLoading(keepList = false)
                        launchHostsLoad()
                    } else
                    showHosts()
                }
                DeviceFlowResult.Expired -> failSignIn("The code expired before it was approved. Start again.")
                DeviceFlowResult.Denied -> failSignIn("The sign-in was denied on GitHub.")
                is DeviceFlowResult.Failed -> failSignIn("GitHub refused the sign-in (${result.error}).")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: GitHubAuthException) {
            failSignIn(e.message ?: "GitHub returned an unexpected response.")
        } catch (e: IOException) {
            failSignIn("Could not reach GitHub. Check the connection and try again.")
        } catch (e: VaultCryptoException) {
            failSignIn("Signed in, but the token could not be stored securely on this device.")
        } catch (e: Exception) {
            failSignIn("Sign-in failed unexpectedly (${(e::class.simpleName ?: "Exception")}).")
        }
    }

    private fun setStep(step: SignInStep) {
        _state.update { if (it is AppState.SignedOut) AppState.SignedOut(step, null) else it }
        _hosts.update { if (!anySignedIn && _state.value !is AppState.SignedOut) it.copy(signInStep = step) else it.copy(signInStep = SignInStep.Idle) }
    }

    private fun failSignIn(message: String) {
        _state.update { if (it is AppState.SignedOut) AppState.SignedOut(SignInStep.Failed(message), null) else it }
        _hosts.update { if (!anySignedIn && _state.value !is AppState.SignedOut) it.copy(signInStep = SignInStep.Failed(message)) else it.copy(signInStep = SignInStep.Idle) }
    }

    /**
     * Keeps [slot]'s renewed pair at rest: slot #1's in [vault], where the one sign-in has always been kept, every other slot's in
     * [accountStore]. A slot no longer held (removed while it was renewing) is not written back.
     */
    private suspend fun persistSlot(slot: AccountSlot, renewed: GitHubToken) {
        when {
            slot === primary -> vault.save(renewed)
            slots.any { it === slot } -> saveRecords()
        }
    }

    /** After a renewal: slot #1's expiry is what the single-account screens show; with more than one account each one's is shown. */
    private fun slotAdopted(slot: AccountSlot, renewed: GitHubToken) {
        // Not after a sign-out, which has taken the token (and the catalog's expiry with it) while this was renewing.
        _hosts.update {
            val withExpiry = if (slot === primary && slot.token === renewed) it.copy(tokenExpiresAt = renewed.expiresAt, renews = renewed.refresh != null) else it
            if (multiAccount) withExpiry.copy(accounts = accountViews()) else withExpiry
        }
    }

    /** Writes the account records as they are in memory now. Throws as [GitHubAccountStore.save] does; callers decide what a failure costs. */
    private suspend fun saveRecords() = recordsLock.withLock {
        accountStore.save(
            AccountRecords(
                primaryLogin = primary.login,
                extra = slots.drop(1).mapNotNull { slot -> slot.login?.let { StoredAccount(it, slot.token) } },
                hosts = savedHosts,
            ),
        )
    }

    /** As [saveRecords], for a write that is only a convenience: a failure loses the saved copy, never what is in memory. */
    private suspend fun trySaveRecords() {
        try {
            saveRecords()
        } catch (_: IOException) {
            // What is in memory is still right; the next write tries again.
        } catch (_: VaultCryptoException) {
            // As above.
        }
    }

    /** Shows the host list and loads it. With [from], only that state is replaced; if the screen has moved on, the change that moved it stands. */
    @Synchronized
    private fun showHosts(from: AppState? = null) {
        markLoading(keepList = false)
        if (from == null) _state.value = AppState.Hosts else if (!_state.compareAndSet(from, AppState.Hosts)) return
        launchHostsLoad()
    }

    /** Puts the catalog into the shape of a load that is about to start; with [keepList], a list already loaded stays in it meanwhile. */
    private fun markLoading(keepList: Boolean) {
        val signedIn = primary.token ?: slots.firstNotNullOfOrNull { it.token }
        _hosts.update {
            if (signedIn == null) {
                // Not signed in: the way here is a host added by address, which is listed on its own.
                HostCatalog(HostList.NotSignedIn, directEntries(), signInStep = it.signInStep)
            } else {
                val shown = if (keepList && (it.list is HostList.Loaded || it.list is HostList.Empty)) it.list else HostList.Loading
                HostCatalog(
                    shown, directEntries(), signedIn.expiresAt, signedIn.refresh != null, autoConnectPending.get(), signedInAs = signedInLogin,
                    accounts = accountViews(), signedOutHosts = signedOutEntries(), addAccountStep = it.addAccountStep,
                )
            }
        }
    }

    private fun launchHostsLoad() {
        if (!anySignedIn) return
        hostsJob?.cancel()
        hostsJob = scope.launch { loadHosts() }
    }

    /** Slot #1's login, or null when it cannot be had: it only adds to what the screen says, so nothing here may fail the load. */
    private suspend fun lookUpLogin(): String? = try {
        loginOf(primary.fresh().access)?.also { if (primary.login == null) adoptPrimaryLogin(it) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** The login [token] belongs to, or null when GitHub will not say (or says something that is not a login). Never throws, apart from cancellation. */
    private suspend fun loginOf(token: Secret): String? = try {
        accountLogin(token)?.takeIf { GITHUB_LOGIN.matches(it) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /**
     * Slot #1's login is known now: it is kept with the slot, and every saved tunnel host with no owner adopts it, since slot #1 is the only
     * account such a host could have come from (an install from before more than one account existed).
     */
    private suspend fun adoptPrimaryLogin(login: String) {
        primary.login = login
        savedHosts = savedHosts.map { if (it.owner == null) it.copy(owner = login) else it }
        trySaveRecords()
    }

    private suspend fun loadHosts() {
        var attempt = 0
        while (true) {
            val list = (if (multiAccount) listMerged() else listSingle()) ?: return
            val direct = directEntries()
            // While the cold start still needs the tunnel list to reach the last host, a failed load stays pending and is retried with backoff.
            val retryAutoConnect = list is HostList.Failed && autoConnectPending.get() && _state.value is AppState.Hosts && direct.none { it.isLastUsed }
            if (!retryAutoConnect) {
                // Taken by the first list that loads (or when a direct host is the last used), so a later refresh or a return to the list never connects on its own.
                val connectNow = autoConnectPending.getAndSet(false) && _state.value is AppState.Hosts
                // Kept whether or not a host got connected meanwhile, since the list is read while connected; not after a sign-out, which emptied the catalog.
                // A refresh that fails leaves the list that was on show (it was good a moment ago); only a first load says why it failed.
                _hosts.update {
                    if (anySignedIn) {
                        it.copy(
                            list = if (list is HostList.Failed && it.list is HostList.Loaded) it.list else list, direct = direct, autoConnectPending = connectNow,
                            signedInAs = signedInLogin, accounts = accountViews(), signedOutHosts = signedOutEntries(),
                        )
                    } else {
                        it
                    }
                }
                if (connectNow && !connectToLastHost()) {
                    _hosts.update { it.copy(autoConnectPending = false) }
                }
                return
            }
            _hosts.update {
                if (anySignedIn) {
                    it.copy(
                        list = if (it.list is HostList.Loaded) it.list else list, direct = direct, autoConnectPending = autoConnectPending.get(),
                        accounts = accountViews(), signedOutHosts = signedOutEntries(),
                    )
                } else {
                    it
                }
            }
            attempt++
            delay(backoff.delayMs(attempt))
            if (!autoConnectPending.get() || _state.value !is AppState.Hosts || !anySignedIn) return
        }
    }

    /** The one account's tunnel hosts, listed as they always have been: a sign-in GitHub refuses here ends it. Null when it did. */
    private suspend fun listSingle(): HostList? = try {
        val slot = primary
        val tunnels = devTunnels.listAgentHostTunnels(slot.fresh().access)
        val last = try {
            lastHost.get()
        } catch (_: IOException) {
            null
        }
        slot.tunnels = tunnels
        slot.problem = null
        val owned = tunnels.map { OwnedTunnel(it, slot.login) }
        recordListing(owned)
        val hosts = ordered(owned, last)
        // An empty list says which account it looked in, since the wrong account is one of the ways to see nothing.
        if (hosts.isEmpty() && signedInLogin == null) signedInLogin = lookUpLogin()
        if (hosts.isEmpty()) HostList.Empty else HostList.Loaded(hosts)
    } catch (e: CancellationException) {
        throw e
    } catch (e: DevTunnelsException.AuthExpired) {
        // A direct host needs no GitHub sign-in, so one that is connected stays up; its screen is not the sign-in's to take.
        val hasDirect = (_state.value as? AppState.Connected)?.host is HostRef.Direct || _connectedHosts.value.any { it.host is HostRef.Direct }
        if (hasDirect) dropSignInKeepingConnection() else endSignIn("GitHub no longer accepts this sign-in. Sign in again.")
        null
    } catch (e: Exception) {
        HostList.Failed(listingFailure(e))
    }

    /** What one account's listing came to. */
    private sealed interface Listing {
        data class Found(val tunnels: List<TunnelInfo>) : Listing

        /** GitHub or the Dev Tunnels service no longer accepts this account's sign-in. */
        data object Refused : Listing

        data class Failed(val message: String) : Listing
    }

    /**
     * Every signed-in account's tunnel hosts, each account listed with its own token at the same time, merged into one list ([TunnelMerge]).
     * One account's failure stays that account's: a refused sign-in signs that account out (unless it was the last one signed in, which
     * is a plain sign-out as with one account), and any other failure is shown on that account alone. Null when the app was signed out.
     */
    private suspend fun listMerged(): HostList? {
        val held = slots.filter { it.signedIn }
        val outcomes = coroutineScope { held.map { slot -> async { slot to listOne(slot) } }.awaitAll() }
        for ((slot, outcome) in outcomes) {
            if (outcome is Listing.Refused && !accountRefused(slot, "GitHub no longer accepts this sign-in. Sign in again.")) return null
        }
        val last = try {
            lastHost.get()
        } catch (_: IOException) {
            null
        }
        outcomes.forEach { (slot, outcome) ->
            when (outcome) {
                is Listing.Found -> {
                    slot.tunnels = outcome.tunnels
                    slot.problem = null
                }
                is Listing.Failed -> {
                    slot.tunnels = null
                    slot.problem = outcome.message
                }
                Listing.Refused -> Unit
            }
        }
        if (outcomes.none { it.second is Listing.Found }) {
            val failure = outcomes.firstNotNullOfOrNull { (it.second as? Listing.Failed)?.message } ?: return HostList.Empty
            return HostList.Failed(failure)
        }
        val merged = mergedTunnels()
        recordListing(merged)
        val hosts = ordered(merged, last)
        return if (hosts.isEmpty()) HostList.Empty else HostList.Loaded(hosts)
    }

    private suspend fun listOne(slot: AccountSlot): Listing = try {
        Listing.Found(devTunnels.listAgentHostTunnels(slot.fresh().access))
    } catch (e: CancellationException) {
        throw e
    } catch (_: DevTunnelsException.AuthExpired) {
        Listing.Refused
    } catch (e: Exception) {
        Listing.Failed(listingFailure(e))
    }

    private fun listingFailure(e: Exception): String = when (e) {
        is DevTunnelsException.Forbidden -> "GitHub refused access (403). If your organization uses SSO, authorize this app for it, then try again."
        is DevTunnelsException -> e.message ?: "The Dev Tunnels service returned an unexpected response."
        is IOException -> "Could not reach the Dev Tunnels service. Check the connection and try again."
        else -> "Could not load your hosts (${(e::class.simpleName ?: "Exception")})."
    }

    /** What the signed-in accounts listed last, merged and tagged with their accounts, in slot order. */
    private fun mergedTunnels(): List<OwnedTunnel> = TunnelMerge.merge(
        slots.filter { it.signedIn }.mapNotNull { slot -> slot.tunnels?.let { slot.login to it } },
        savedHosts.associate { it.tunnel.tunnelId to it.owner },
    )

    /**
     * Notes which account each listed tunnel host belongs to, in memory ([tunnelOwners]) and at rest ([savedHosts]): an account that listed
     * its hosts now replaces the ones saved for it, and an account that did not (failed, signed out) keeps the ones saved before.
     */
    private suspend fun recordListing(merged: List<OwnedTunnel>) {
        tunnelOwners = merged.mapNotNull { owned -> slotFor(owned.owner)?.let { owned.tunnel.tunnelId to it } }.toMap()
        val listing = slots.filter { it.signedIn && it.tunnels != null }
        val listedIds = merged.map { it.tunnel.tunnelId }.toSet()
        val kept = savedHosts.filter { saved -> saved.tunnel.tunnelId !in listedIds && listing.none { it === slotFor(saved.owner) } }
        // Saved as never online: whether a host is up is only ever what its account lists now.
        val next = kept + merged.map { SavedTunnelHost(it.owner, it.tunnel.copy(hostConnectionCount = 0)) }
        if (next != savedHosts) {
            savedHosts = next
            trySaveRecords()
        }
    }

    /** The slot an owner login names: null is slot #1 (a host saved before its login was known), and an unknown login is no slot. */
    private fun slotFor(owner: String?): AccountSlot? = if (owner == null) primary else slots.firstOrNull { it.isLogin(owner) }

    /**
     * The account a tunnel host belongs to: the one the last listing tagged it with, else the one it was saved with. With a single account
     * that account owns every tunnel host, as it always has. Null when no account held owns it: then nothing may connect to it.
     */
    private fun ownerSlotOf(tunnelId: String): AccountSlot? =
        tunnelOwners[tunnelId]?.takeIf { owner -> slots.any { it === owner } }
            ?: savedHosts.firstOrNull { it.tunnel.tunnelId == tunnelId }?.let { slotFor(it.owner) }
            ?: primary.takeIf { !multiAccount }

    /** Every account, for the screens, once there is more than one. */
    private fun accountViews(): List<GitHubAccountView> =
        if (!multiAccount) emptyList() else slots.map { GitHubAccountView(it.login, it.signedIn, it.problem, it.token?.expiresAt, it.token?.refresh != null) }

    /** The remembered hosts of the accounts that are signed out, by name. */
    private fun signedOutEntries(): List<HostEntry> =
        if (!multiAccount) {
            emptyList()
        } else {
            savedHosts.filter { saved -> slotFor(saved.owner)?.signedIn == false }
                .sortedBy { it.tunnel.name.lowercase() }
                .map { HostEntry(it.tunnel, isLastUsed = false, account = it.owner ?: primary.login) }
        }

    /** Every tunnel host known to belong to [slot]: listed now, saved, or tagged by the last listing. */
    private fun knownTunnelIds(slot: AccountSlot): Set<String> =
        slot.tunnels.orEmpty().map { it.tunnelId }.toSet() +
            savedHosts.filter { slotFor(it.owner) === slot }.map { it.tunnel.tunnelId } +
            tunnelOwners.filterValues { it === slot }.keys

    /** Shows the accounts as they are now: the list holds only signed-in accounts' hosts, and the signed-out ones' are listed apart. */
    private fun republishAccounts() {
        _hosts.update { catalog ->
            if (!anySignedIn) return@update catalog
            val list = catalog.list
            val relisted = if (list is HostList.Loaded || list is HostList.Empty) {
                val hosts = ordered(mergedTunnels(), lastId)
                if (hosts.isEmpty()) HostList.Empty else HostList.Loaded(hosts)
            } else {
                list
            }
            val shown = primary.token ?: slots.firstNotNullOfOrNull { it.token }
            catalog.copy(
                list = relisted, accounts = accountViews(), signedOutHosts = signedOutEntries(),
                tokenExpiresAt = shown?.expiresAt, renews = shown?.refresh != null,
            )
        }
    }

    /**
     * GitHub no longer accepts [slot]'s sign-in. With another account still signed in only [slot] is signed out ([degradeAccount]); when it
     * was the last one, it is the sign-out a single account has always had. True when the app is still signed in afterwards.
     */
    private suspend fun accountRefused(slot: AccountSlot, notice: String): Boolean {
        if (slots.any { it !== slot && it.signedIn }) {
            degradeAccount(slot, notice)
            return true
        }
        val hasDirect = (_state.value as? AppState.Connected)?.host is HostRef.Direct || _connectedHosts.value.any { it.host is HostRef.Direct }
        if (hasDirect) dropSignInKeepingConnection() else endSignIn(notice)
        return false
    }

    /**
     * Signs one account out while another stays signed in: its token is forgotten (in memory and at rest), its connected hosts are left
     * (their push registrations taken back first, and their saved session list wiped), and its hosts stay listed as signed out until it is
     * signed in again or removed. Nothing of any other account changes. Not cancellable, for the same reason as [endSignIn].
     */
    private suspend fun degradeAccount(slot: AccountSlot, why: String?) = withContext(NonCancellable) {
        val ids = knownTunnelIds(slot)
        val gone = liveHosts().filter { it.host is HostRef.Tunnel && (it.host.id in ids || ownerSlotOf(it.host.id) === slot) }
        slot.drop(why ?: SIGNED_OUT)
        if (slot === primary) safeClear() else trySaveRecords()
        gone.forEach { pushHooks.hostRemoved(it.host.id, it.session) }
        (ids - gone.map { it.host.id }.toSet()).forEach { pushHooks.hostRemoved(it, null) }
        if (gone.isNotEmpty()) leaveHosts(gone)
        try {
            sessionCache?.clearIfFor(ids + gone.map { it.host.id })
        } catch (_: IOException) {
            // A list that cannot be removed now is dropped at the next load that finds it unreadable or for another host.
        }
        tunnelOwners = tunnelOwners.filterValues { it !== slot }
        republishAccounts()
    }

    /** Stops [gone] for good and moves the screen to a host that is still connected, or to the host list when none is. */
    private suspend fun leaveHosts(gone: List<ConnectedHost>) {
        gone.forEach { it.session.stopAndForget() }
        moveOffHosts(gone.map { it.host.id }.toSet())
    }

    @Synchronized
    private fun moveOffHosts(ids: Set<String>) {
        val remaining = _connectedHosts.value.filter { it.host.id !in ids }
        val current = _state.value as? AppState.Connected
        if (current != null && current.host.id in ids) {
            cancelDiffJob()
            if (remaining.isEmpty()) {
                cancelWatchJob()
                forgetExpansions()
                _connectedHosts.value = emptyList()
                showHosts(from = current)
            } else {
                _connectedHosts.value = remaining
                val next = remaining.last()
                _state.compareAndSet(current, AppState.Connected(next.host, next.session))
                launchWatch()
            }
        } else {
            _connectedHosts.value = remaining
            launchWatch()
        }
    }

    /** The tunnel hosts as the catalog lists them: the last used first, then the online ones, then by name. */
    private fun ordered(tunnels: List<OwnedTunnel>, last: String?): List<HostEntry> =
        tunnels
            .sortedWith(compareByDescending<OwnedTunnel> { it.tunnel.tunnelId == last }.thenByDescending { it.tunnel.isOnline }.thenBy { it.tunnel.name.lowercase() })
            .map { HostEntry(it.tunnel, isLastUsed = it.tunnel.tunnelId == last, account = it.owner) }

    /** Puts the catalog's last-used marks and order in step with [lastId], after a switch that did not pass through the host list. */
    private fun republishLastUsed() {
        _hosts.update { catalog ->
            val list = catalog.list
            val remarked = if (list is HostList.Loaded) HostList.Loaded(ordered(list.hosts.map { OwnedTunnel(it.tunnel, it.account) }, lastId)) else list
            catalog.copy(list = remarked, direct = directEntries(), autoConnectPending = autoConnectPending.get())
        }
    }

    @Synchronized
    private fun launchWatch() {
        watchJob?.cancel()
        val watched = liveHosts()
        if (watched.isEmpty()) return
        watchJob = scope.launch {
            watched.forEach { entry ->
                launch {
                    entry.session.connection.collect { connection ->
                        val stillCurrent = allLiveSessions().any { it === entry.session }
                        if (stillCurrent && connection is ConnState.Failed && connection.cause is DevTunnelsException.AuthExpired) {
                            // With more than one account, only the account the host belongs to was refused: the others carry on.
                            val owner = (entry.host as? HostRef.Tunnel)?.let { ownerSlotOf(it.id) }
                            if (multiAccount && owner != null && slots.any { it !== owner && it.signedIn }) {
                                degradeAccount(owner, "GitHub no longer accepts this sign-in. Sign in again.")
                            } else {
                                val hasDirect = _connectedHosts.value.any { it.host is HostRef.Direct }
                                if (hasDirect) dropSignInKeepingConnection() else endSignIn("GitHub no longer accepts this sign-in. Sign in again.")
                            }
                        }
                    }
                }
            }
        }
    }

    /** Forgets every account: slot #1 is emptied (and kept, see [slots]), the others go, and so does what was saved about their hosts. */
    private suspend fun forgetAccounts() {
        cancelAddAccountJob()
        val first = primary
        first.drop(null)
        first.login = null
        slots = listOf(first)
        signedInLogin = null
        savedHosts = emptyList()
        tunnelOwners = emptyMap()
        try {
            accountStore.clear()
        } catch (_: IOException) {
            // The tokens in it are wiped with its key at the next sign-in's save; nothing reads them meanwhile.
        }
    }

    /**
     * Back to the sign-in screen: stops any live session, forgets the token in memory and on disk. It is often called by the very job
     * it cancels (the host list that was refused, the watch of a connection that lost its sign-in), so it must not be cancellable:
     * it would stop at the first disk write, leave the screen as it was and the expired token in memory.
     */
    private suspend fun endSignIn(notice: String?, offerRevoke: Boolean = false) = withContext(NonCancellable) {
        cancelSignInJob()
        cancelHostsJob()
        cancelWatchJob()
        forgetExpansions()
        // The tunnel hosts' push registrations are taken back while their connections are still up.
        pushHooks.signedOut(liveHosts())
        // Stopped without saving its session list: the cache is wiped below, and nothing may write it again after that.
        val activeSessions = allLiveSessions()
        _connectedHosts.value = emptyList()
        activeSessions.forEach { it.stopAndForget() }
        cancelDiffJob()
        interaction.set(false)
        autoConnectPending.set(false)
        forgetAccounts()
        safeClear()
        // The host list stayed tappable while the disk was written, so a connection may have been made meanwhile: it is displaced, and stopped.
        val displaced = _state.getAndUpdate { AppState.SignedOut(SignInStep.Idle, notice, offerRevoke) }
        val displacedHosts = _connectedHosts.getAndUpdate { emptyList() }
        // The account's tunnel hosts are not kept past its sign-in; the hosts added by address are.
        _hosts.value = HostCatalog(HostList.NotSignedIn, directEntries())
        (displaced as? AppState.Connected)?.session?.stopAndForget()
        displacedHosts.forEach { it.session.stopAndForget() }
        // After every session is stopped, so none is left to write it again; no session title stays on the phone.
        safeClearCache()
        cancelWatchJob()
    }

    /**
     * A refused GitHub sign-in while a direct host is connected: as [endSignIn] it forgets the token and the account's tunnel hosts, but
     * leaves the direct connection(s) and their saved session list alone, since those hosts never used the sign-in. The sign-in screen is not shown.
     */
    private suspend fun dropSignInKeepingConnection() = withContext(NonCancellable) {
        cancelHostsJob()
        pushHooks.signedOut(liveHosts())
        interaction.set(false)
        autoConnectPending.set(false)
        forgetAccounts()
        safeClear()
        val tunnels = _connectedHosts.value.filter { it.host is HostRef.Tunnel }
        val directs = _connectedHosts.value.filter { it.host is HostRef.Direct }
        tunnels.forEach { it.session.stopAndForget() }
        _connectedHosts.value = directs
        val current = _state.value as? AppState.Connected
        if (current != null && current.host is HostRef.Tunnel && directs.isNotEmpty()) {
            val next = directs.last()
            _state.compareAndSet(current, AppState.Connected(next.host, next.session))
        }
        _hosts.value = HostCatalog(HostList.NotSignedIn, directEntries())
    }

    @Synchronized
    private fun cancelDiffJob() {
        diffJob?.cancel()
        diffJob = null
    }

    /** A storage error while wiping must not keep the user signed in: the in-memory token is already gone. */
    private suspend fun safeClear() {
        try {
            vault.clear()
        } catch (_: IOException) {
            // The next launch reads the old blob; if it is still valid the user is simply signed in again, which is safe.
        }
    }

    /** As [safeClear], for the saved session lists: a list that cannot be removed now is only a stale convenience, and is replaced or dropped at the next load. */
    private suspend fun safeClearCache() {
        try {
            sessionCache?.clear()
        } catch (_: IOException) {
            // The list is useless without the key the vault wipe has just destroyed.
        }
    }

    @Synchronized
    private fun cancelSignInJob() {
        signInJob?.cancel()
        signInJob = null
    }

    @Synchronized
    private fun cancelHostsJob() {
        hostsJob?.cancel()
        hostsJob = null
    }

    @Synchronized
    private fun cancelWatchJob() {
        watchJob?.cancel()
        watchJob = null
    }

    @Synchronized
    private fun expansionFor(chatUri: String): ExpansionState {
        expansions[chatUri]?.let { return it }
        // A phone user opens a handful of chats; the cap only stops a long session from growing this without bound.
        if (expansions.size >= MAX_REMEMBERED_CHATS) expansions.remove(expansions.keys.first())
        return ExpansionState().also { expansions[chatUri] = it }
    }

    @Synchronized
    private fun forgetExpansions() {
        expansions.clear()
    }

    private companion object {
        const val MAX_REMEMBERED_CHATS = 20

        /** Why a remembered account's hosts are not listed when it was signed out on purpose. */
        const val SIGNED_OUT = "Signed out."

        /** A tunnel host no account held owns: nothing may connect to it, with any account's token. */
        const val NO_OWNING_ACCOUNT = "No signed-in GitHub account owns this host."

        /** What a GitHub login can be (letters, digits and single hyphens, at most 39): anything else is not shown. */
        val GITHUB_LOGIN = Regex("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})$")

        /** How long a tapped push notification waits for the sign-in, the connection and the host's own list before giving up. */
        const val PUSH_OPEN_WAIT_MS = 30_000L

        /** How many chats a session keeps subscribed besides the one on screen. */
        const val MAX_WARM_CHATS = 3

        /** How many subagent transcripts may be opened on top of one another. */
        const val MAX_SUBAGENT_DEPTH = 4

        /** How long a notification button waits for the chat's first snapshot before giving up. */
        const val CHAT_LOAD_MS = 8_000L

        /** How long a background caller waits for a connection to be made or restored before it gives up. */
        const val CONNECT_MS = 10_000L

        /** How long a notification button may spend reaching the host and reading the chat in all, a little under the 12 s its receiver is held open. */
        const val PREPARE_MS = 11_000L

        /** No channel address this app opens is longer than this. */
        const val MAX_CHANNEL_URI = 512
        const val MAX_ANNOTATION_TEXT = 4_000
    }
}
