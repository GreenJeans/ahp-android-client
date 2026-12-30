package dev.ahpclient

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.Log
import androidx.datastore.preferences.preferencesDataStoreFile
import dev.ahpclient.ai.GeminiNanoQuickReplyProvider
import dev.ahpclient.app.AppController
import dev.ahpclient.app.BillingGateway
import dev.ahpclient.app.BillingResult
import dev.ahpclient.app.DirectSessionFactory
import dev.ahpclient.app.FinishedAlerts
import dev.ahpclient.app.HostSessionFactory
import dev.ahpclient.app.InteractionConsent
import dev.ahpclient.app.MonitorCoordinator
import dev.ahpclient.app.OnScreen
import dev.ahpclient.app.ProEntitlement
import dev.ahpclient.app.ResolvedNotices
import dev.ahpclient.app.StoreBillingGateway
import dev.ahpclient.app.WatchdogDecision
import dev.ahpclient.app.isOnForLast
import dev.ahpclient.auth.GitHubDeviceAuth
import dev.ahpclient.billing.PlayBillingDriver
import dev.ahpclient.data.PrefsDirectHostStore
import dev.ahpclient.data.PrefsEntitlementSettings
import dev.ahpclient.data.PrefsFinishedWatch
import dev.ahpclient.data.PrefsInteractionSettings
import dev.ahpclient.data.PrefsLastHostStore
import dev.ahpclient.data.dataStoreFor
import dev.ahpclient.data.UiSettings
import dev.ahpclient.data.PrefsMonitorSettings
import dev.ahpclient.monitor.AndroidMonitorService
import dev.ahpclient.monitor.AndroidNetworkMonitor
import dev.ahpclient.monitor.MonitorWatchdog
import dev.ahpclient.monitor.NotificationFinishedSink
import dev.ahpclient.monitor.NotificationInputNeededSink
import dev.ahpclient.monitor.NotificationMonitorProblemSink
import dev.ahpclient.monitor.SessionNotices
import dev.ahpclient.security.AndroidSessionListCache
import dev.ahpclient.direct.DirectHost
import dev.ahpclient.push.AndroidPushKeyring
import dev.ahpclient.push.FcmPushTokens
import dev.ahpclient.push.OkHttpPushRelay
import dev.ahpclient.push.PrefsPushArrivalStore
import dev.ahpclient.push.PrefsPushInstallStore
import dev.ahpclient.push.PushCoordinator
import dev.ahpclient.push.PushRegistrar
import android.util.Base64
import java.security.SecureRandom
import java.util.Locale
import dev.ahpclient.security.AndroidTokenVault
import dev.ahpclient.security.DataStoreBlobStore
import dev.ahpclient.security.dataStoreFor
import dev.ahpclient.security.DirectHostVault
import dev.ahpclient.security.FileBlobStore
import dev.ahpclient.security.KeystoreSecureBox
import dev.ahpclient.security.SealedGitHubAccountStore
import dev.ahpclient.security.BiometricApprovalGate
import dev.ahpclient.tunnel.DemoSocketOpener
import java.io.File
import dev.ahpclient.state.ConnState
import dev.ahpclient.state.DirectHostConnector
import dev.ahpclient.state.FinishedChoices
import dev.ahpclient.state.HostSession
import dev.ahpclient.state.InteractResult
import dev.ahpclient.state.TunnelHostConnector
import dev.ahpclient.state.WaitingEpisodesByHost
import dev.ahpclient.tunnel.DevTunnelsClient
import dev.ahpclient.tunnel.MethodLoggingSocketOpener
import dev.ahpclient.tunnel.OkHttpSocketOpener
import dev.ahpclient.tunnel.SocketOpener
import dev.ahpclient.tunnel.TunnelGateway
import dev.ahpclient.tunnel.describeFailure
import com.microsoft.agenthostprotocol.generated.Implementation
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/**
 * Builds the app's long-lived objects once per process, by plain constructor injection. DataStore allows only one
 * instance per file, so the vault and the preferences are created here and nowhere else.
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)

    // No redirect from https to http, or back: cleartext is allowed in the manifest for hosts added by address (see DirectHostConnector and
    // HostAddress, which decide which), so a redirect must not be the way a GitHub or Dev Tunnels request ends up unencrypted.
    private val http = OkHttpClient.Builder().followSslRedirects(false).build()
    private val wsHttp = http.newBuilder().pingInterval(WS_PING_SECONDS, TimeUnit.SECONDS).build()
    private val versionName: String = appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName ?: "0"
    private val debuggable: Boolean = appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    /**
     * True for the `github` product flavor (see `app/build.gradle.kts`): the sideloaded build distributed from
     * GitHub Releases / Obtainium. Google Play Billing does not work in a sideloaded APK, so this flavor includes
     * Pro free for the beta period instead of selling it through Play (see `docs/github-distribution.md`).
     */
    private val githubBuild: Boolean = BuildConfig.GITHUB_BUILD
    private val prefs by lazy { PrefsLastHostStore.dataStoreFor(appContext.preferencesDataStoreFile("ahp_prefs"), ioScope) }

    /** How the app looks. */
    val ui: UiSettings by lazy { UiSettings(appContext.getSharedPreferences("ahp_ui", Context.MODE_PRIVATE)) }

    private val googleAiVault by lazy {
        DirectHostVault(
            KeystoreSecureBox("ahp-android-client.google-ai-key.v1"),
            FileBlobStore(File(appContext.noBackupFilesDir, "google_ai_key.bin")),
        )
    }

    /** Quick-reply provider supporting both PowerToys-style Google AI (API key + model + system prompt) and on-device Gemini Nano. */
    val quickReplyProvider: GeminiNanoQuickReplyProvider by lazy {
        GeminiNanoQuickReplyProvider(
            scope = appScope,
            http = http,
            ui = ui,
            apiKeyVault = googleAiVault,
        )
    }

    /** The phone's own prompt in front of every tool approval. Attached to the activity while it is on screen. */
    val approvalGate = BiometricApprovalGate()

    /**
     * Pro entitlement state. Debug builds default to unlocked (`defaultUnlocked = true`) and allow toggling between Free and Pro in
     * Settings for testing; release builds default to locked (`false`) and read `pro_unlocked` from disk. The GitHub flavor is
     * always unlocked: Play Billing cannot sell the unlock in a sideloaded APK, so Pro is included free in that build for the
     * beta period (see `docs/github-distribution.md`).
     */
    val pro: ProEntitlement by lazy {
        ProEntitlement(
            settings = PrefsEntitlementSettings(prefs, defaultUnlocked = debuggable || githubBuild),
            alwaysUnlocked = githubBuild,
            initialUnlocked = debuggable || githubBuild,
        )
    }

    /** Google Play Billing driver; attached to the foreground activity while on screen. */
    val billingDriver: PlayBillingDriver by lazy {
        PlayBillingDriver(appContext) { purchases ->
            appScope.launch {
                if (storeBilling.evaluatePurchases(purchases) is BillingResult.Unlocked) {
                    controller.setProUnlocked(true)
                }
            }
        }
    }

    private val storeBilling: StoreBillingGateway by lazy { StoreBillingGateway(billingDriver) }

    private val billingGateway: BillingGateway by lazy {
        if (debuggable || githubBuild) {
            // Debug builds and the GitHub flavor never touch Play Billing: the GitHub build includes Pro free.
            object : BillingGateway {
                override suspend fun purchasePro(): BillingResult = BillingResult.Unlocked
                override suspend fun restorePurchases(): BillingResult = BillingResult.Unlocked
            }
        } else {
            storeBilling
        }
    }

    /** Held here, not by a connection: how long a session has waited is kept when its host is left and connected to again. */
    private val waitingEpisodes = WaitingEpisodesByHost()

    val controller: AppController by lazy {
        val devTunnels = DevTunnelsClient(http, userAgent = "ahp-android-client/$versionName")
        val gateway = TunnelGateway(withWireLog(OkHttpSocketOpener(wsHttp)))
        val clientInfo = Implementation(name = "ahp-android-client", version = versionName)
        val auth = GitHubDeviceAuth(http)
        AppController(
            auth = auth,
            vault = AndroidTokenVault.create(appContext, ioScope),
            devTunnels = devTunnels,
            lastHost = lastHost,
            sessions = HostSessionFactory { tunnel, accessToken ->
                HostSession(
                    // The tier, plus the Notifications consent of this host when it is on (and Pro is unlocked): see PushCoordinator.
                    TunnelHostConnector(devTunnels, gateway, tunnel, accessToken, policy = { interaction.policy().withPush(push.grantFor(tunnel.tunnelId)) }), appScope, clientInfo,
                    network = network.state, cache = sessionList, cacheKey = tunnel.tunnelId, episodes = waitingEpisodes.of(tunnel.tunnelId),
                    note = { if (debuggable) Log.i(CONN_TAG, it) },
                ).also { if (debuggable) logConnection(it) }
            },
            scope = appScope,
            interaction = interaction,
            approvalGate = approvalGate,
            // Debug builds only: says that a sign-in was renewed or refused, never anything of the token.
            note = { if (debuggable) Log.i(AUTH_TAG, it) },
            // A restarted process connects to the last host by itself only while the user has monitoring turned on for it and Pro is unlocked.
            autoConnect = { pro.unlocked.value && monitorSettings.isOnForLast(lastHost) },
            // Leaving on purpose ends monitoring, so the periodic check has nothing left to remind the person of.
            afterSignOut = { monitorSettings.clear() },
            sessionCache = sessionList,
            directStore = directHosts,
            directVault = directVault,
            directSessions = DirectSessionFactory { host, token, consent ->
                HostSession(
                    DirectHostConnector(directOpener, host, token, policy = { consent.policy().withPush(push.grantFor(host.id)) }), appScope, clientInfo,
                    network = network.state, cache = sessionList, cacheKey = host.id, episodes = waitingEpisodes.of(host.id),
                    note = { if (debuggable) Log.i(CONN_TAG, it) },
                ).also { if (debuggable) logConnection(it) }
            },
            // Each direct host is allowed (or not) to act on its own; a new one starts with neither, whatever is allowed for the tunnel hosts.
            directConsent = { host ->
                InteractionConsent(
                    PrefsInteractionSettings(prefs, PrefsInteractionSettings.interactionKeyFor(host.id)),
                    supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
                    managementSettings = PrefsInteractionSettings(prefs, PrefsInteractionSettings.managementKeyFor(host.id)),
                    entitled = { pro.unlocked.value },
                )
            },
            pro = pro,
            billing = billingGateway,
            pushHooks = push,
            // Asked only when the tunnel list is empty, to say which account was searched.
            accountLogin = auth::login,
            accountStore = githubAccounts,
            // Personal and work: the case the screens are written for.
            maxAccounts = 2,
        )
    }

    /**
     * The GitHub accounts after the first (slot #1 stays in the token vault), with the account each tunnel host belongs to. Their own
     * Keystore key and file: signing slot #1 out destroys the token vault's key, and the other accounts must outlive that.
     */
    private val githubAccounts by lazy {
        val file = appContext.preferencesDataStoreFile("ahp_github_accounts")
        SealedGitHubAccountStore(KeystoreSecureBox("ahp-android-client.github-accounts-key.v1"), DataStoreBlobStore(DataStoreBlobStore.dataStoreFor(file, ioScope)))
    }

    /** Each host's Web Push keys, sealed at rest, read by the push service to open a message. */
    val pushKeyring: AndroidPushKeyring by lazy { AndroidPushKeyring(appContext) }

    /** When a push last arrived from each host, written by the push service and read on the host's card. */
    val pushArrivals: PrefsPushArrivalStore by lazy { PrefsPushArrivalStore(prefs) }

    /** The phone's FCM token; none on a phone without Google Play services. */
    val pushTokens: FcmPushTokens by lazy { FcmPushTokens(appContext) }

    /**
     * Push registration: the per-host Notifications consent (off by default; Pro-gated), folded into each connection's policy, and the
     * registration it leads to on each connection (see [PushCoordinator]). The registration's record says `audience: person`.
     */
    val push: PushCoordinator by lazy {
        PushCoordinator(
            installs = PrefsPushInstallStore(prefs),
            registrar = PushRegistrar(pushKeyring, OkHttpPushRelay(http), pushTokens, lang = { Locale.getDefault().toLanguageTag() }),
            platform = "android",
            entitled = { pro.unlocked.value },
            scope = appScope,
            isDirect = { it.startsWith(DirectHost.ID_PREFIX) },
            // The last host's Notifications off, or Pro lapsing with any on: the FCM token goes, so a registration a host kept while offline
            // reaches nothing. Pro returning gets a fresh token and registers it again.
            onLastOff = { pushTokens.deleteToken() },
            arrivalStore = pushArrivals,
            // A direct host's id is never used again, so its choices go with it. A tunnel host comes back under its own id at the next
            // sign-in, and must find what was chosen for it.
            onForgotten = { hostId ->
                if (hostId.startsWith(DirectHost.ID_PREFIX)) {
                    monitorSettings.forget(hostId)
                    finishedWatch.forget(hostId)
                }
            },
        )
    }

    /**
     * A random value only this install knows, put in every push notification's intent: the activity is exported, so a push deep link (which
     * may connect to a saved host) is acted on only when it carries this. Made once and kept in the app's private preferences.
     */
    val pushIntentSecret: String by lazy {
        val stored = appContext.getSharedPreferences("ahp_push", Context.MODE_PRIVATE)
        stored.getString("intent_secret", null) ?: run {
            val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
            val made = Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)
            stored.edit().putString("intent_secret", made).apply()
            made
        }
    }

    /** What the push service needs beside a message: what to hear of when it finishes, and the name of the host it came from. */
    class PushContext(val finished: FinishedChoices, val place: String?)

    /**
     * The name is known for a connected host and for one added by address, whose names are saved. A tunnel host's is not kept on the phone, so
     * with the app closed a push from one names no place.
     */
    suspend fun pushContext(hostId: String?): PushContext {
        val place = hostId?.let { id ->
            // A process started just for the message has connected to nothing, and need not build the controller to say so.
            val connected = if (started.get()) controller.connectedHosts.value.firstOrNull { it.host.id == id }?.host?.name else null
            connected ?: directHosts.load().firstOrNull { it.id == id }?.name
        }
        return PushContext(finishedWatch.watch.first(), place)
    }

    /** The FCM token changed: live hosts with Notifications on register it now. */
    fun pushTokenChanged() {
        appScope.launch { push.tokenChanged(controller.connectedHosts.value) }
    }

    /** Turns Notifications on or off for [hostId], with its live session if it is connected. */
    fun setPush(hostId: String, on: Boolean, done: (Boolean) -> Unit = {}) {
        appScope.launch {
            val session = controller.connectedHosts.value.firstOrNull { it.host.id == hostId }?.session
            val saved = push.setEnabled(hostId, on, session)
            withContext(Dispatchers.Main) { done(saved) }
        }
    }

    /**
     * The tokens of the hosts added by address. Their own Keystore key and file, because signing out of GitHub destroys the key of the
     * GitHub vault and these must outlive that.
     */
    private val directVault by lazy {
        val file = appContext.preferencesDataStoreFile("ahp_direct_tokens")
        DirectHostVault(KeystoreSecureBox("ahp-android-client.direct-hosts-key.v1"), DataStoreBlobStore(DataStoreBlobStore.dataStoreFor(file, ioScope)))
    }

    private val directOpener by lazy { withWireLog(DemoSocketOpener(OkHttpSocketOpener(wsHttp))) }

    /** The session list kept encrypted between runs, so a cold start has something to show. One instance: every session writes it and sign-out wipes it. */
    private val sessionList by lazy { AndroidSessionListCache.create(appContext) }

    private val directHosts by lazy { PrefsDirectHostStore(prefs) }

    private val monitorSettings by lazy { PrefsMonitorSettings(prefs) }

    private val finishedWatch by lazy { PrefsFinishedWatch(prefs) }

    internal val lastHost by lazy { PrefsLastHostStore(prefs) }

    /** The one "monitoring stopped" or "could not start" notification, shared by the coordinator and the periodic check. */
    private val monitorProblems by lazy { NotificationMonitorProblemSink(appContext) }

    /** Off until the user turns it on, and off again at sign-out. Decides the tier of every new connection. */
    private val interaction by lazy {
        // The device check in front of approvals needs Android 11 (R); before that the tier can never be INTERACT.
        InteractionConsent(
            PrefsInteractionSettings(prefs),
            supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
            managementSettings = PrefsInteractionSettings(prefs, PrefsInteractionSettings.MANAGEMENT_KEY),
            entitled = { pro.unlocked.value },
        )
    }

    /** What the phone's network is doing, so a session makes no attempts without one and reconnects when it changes. Shared by every session, created once. */
    private val network by lazy { AndroidNetworkMonitor(appContext) }

    private val monitorService by lazy { AndroidMonitorService(appContext) }

    /** Decides when the foreground service and the "needs input" notifications run. Off until the user turns it on. */
    val monitor: MonitorCoordinator by lazy {
        MonitorCoordinator(
            state = controller.state,
            settings = monitorSettings,
            service = monitorService,
            // Buttons on a notification are offered only while the user has let the app act for them.
            sink = NotificationInputNeededSink(appContext, canDecide = { controller.interactionAllowed.value }),
            scope = appScope,
            // The session on screen is never alerted about, but only while the app is in front: pressing Home with it open is not looking.
            finished = FinishedAlerts(finishedWatch, NotificationFinishedSink(appContext), viewing = ::sessionOnScreen),
            problems = monitorProblems,
            entitled = pro.unlocked,
            lastHost = lastHost,
        )
    }

    /** Set by the activity as it comes to the front and leaves it. */
    @Volatile
    var inForeground = false

    /** The session the person is looking at; null with the app not in front. */
    fun sessionOnScreen(): String? = if (inForeground) OnScreen.session(true, controller.state.value) else null

    fun setWatchAll(hostId: String, on: Boolean) {
        appScope.launch { monitor.setWatchAll(hostId, on) }
    }

    fun setWatched(resource: String, on: Boolean) {
        appScope.launch { monitor.setWatched(resource, on) }
    }

    /**
     * Refuses one waiting tool call for a notification button, off the main thread, and reports back on it. The decision
     * itself is [AppController.decideToolCall]: nothing here adds a way around its checks. A process started just for the button has
     * not restored the sign-in, so that is begun first; the decision then waits for a connection.
     */
    fun denyFromNotification(chatUri: String, toolCallId: String, optionId: String?, done: (InteractResult) -> Unit) {
        start()
        appScope.launch {
            val result = try {
                controller.decideToolCall(chatUri, toolCallId, approve = false, optionId, background = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                InteractResult.NotSent(e)
            }
            withContext(Dispatchers.Main) { done(result) }
        }
    }

    /**
     * Answers one waiting free-text question for a notification's text field, off the main thread, and reports back on it.
     * The check and dispatch are [AppController.answerQuestion], after starting the container if the process was started just
     * for the reply.
     */
    fun answerFromNotification(chatUri: String, requestId: String, text: String, done: (InteractResult) -> Unit) {
        start()
        appScope.launch {
            val result = try {
                controller.answerQuestion(chatUri, requestId, text, background = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                InteractResult.NotSent(e)
            }
            withContext(Dispatchers.Main) { done(result) }
        }
    }

    /** Starts the service again if monitoring is on, which posts its notification afresh. Safe to repeat. */
    fun refreshMonitorNotification() = monitor.refreshService()

    /** The person has opened the app, which is what the warning asked for; it is posted again by the next failed start or check. */
    fun clearMonitorWarning() = monitorProblems.clear()

    /**
     * For the periodic check: monitoring is on for the host last used, yet this process has no live session and the app is not in front. In a process nothing
     * has started yet that is the case.
     */
    suspend fun monitoringStopped(): Boolean = WatchdogDecision.shouldWarn(pro.unlocked.value && monitorSettings.isOnForLast(lastHost), controller.state.value, appInFront = inForeground)

    fun setMonitoring(hostId: String, on: Boolean) {
        appScope.launch { monitor.setEnabled(hostId, on) }
    }

    /** Ends the monitoring that is running, from its notification or when Android's time for it is up. */
    fun stopMonitoring() {
        appScope.launch { monitor.stop() }
    }

    /**
     * Debug builds only: one logcat line per outbound frame under the tag `AhpWire`, holding the method name and nothing
     * else, so a run on a real device can show that only read-tier calls were sent. Release builds log nothing.
     */
    private fun withWireLog(opener: SocketOpener): SocketOpener {
        return if (debuggable) MethodLoggingSocketOpener(opener) { Log.i(WIRE_TAG, it) } else opener
    }

    /**
     * Debug builds only: one logcat line each time the connection changes state, under the tag `AhpConn`, with why it was lost
     * (the classes of the causes and a close code, see [describeFailure]). A reconnect loop is otherwise silent.
     */
    private fun logConnection(session: HostSession) {
        appScope.launch {
            session.connection.transformWhile { state -> emit(state); state != ConnState.Stopped }.collect { state ->
                Log.i(CONN_TAG, when (state) {
                    is ConnState.Reconnecting -> "reconnecting, attempt ${state.attempt}: ${state.cause?.let(::describeFailure) ?: "no cause"}"
                    is ConnState.Failed -> "failed: ${describeFailure(state.cause)}"
                    else -> state.javaClass.simpleName
                })
            }
        }
    }

    /** Safe to call from every Activity start: only the first call begins restoring the saved sign-in. */
    fun start() {
        if (started.compareAndSet(false, true)) {
            controller.start()
            push.attach(controller.connectedHosts)
            monitor.start()
            appScope.launch { ResolvedNotices(SessionNotices(appContext)).run(controller.connectedHosts) }
            if (!debuggable && !githubBuild) {
                // Reconcile any existing, newly completed, or refunded Google Play Pro purchase on cold start.
                // Skipped in the GitHub flavor: Pro is included there and there is no Play purchase to reconcile.
                appScope.launch {
                    controller.reconcileProEntitlement()
                }
            }
            // Scheduled while monitoring is on for any host, found on at start or turned on later, and taken away when it is turned off, together with
            // any warning it or the coordinator left showing: with monitoring off there is nothing to resume.
            appScope.launch {
                monitor.choices.map { it.any }.distinctUntilChanged().collect { on ->
                    if (on) {
                        MonitorWatchdog.schedule(appContext)
                    } else {
                        MonitorWatchdog.cancel(appContext)
                        monitorProblems.clear()
                    }
                }
            }
        }
    }

    companion object {
        const val WIRE_TAG = "AhpWire"
        const val CONN_TAG = "AhpConn"
        const val AUTH_TAG = "AhpAuth"

        /**
         * WebSocket keep-alive ping interval for tunnel and direct-host sockets: 75 % of the 60 s idle ceiling across
         * Dev Tunnels web-forwarding and mobile carrier NAT gateways, bounded to [25 s, 60 s] (see H3 in
         * `docs/hardening-spec.md` and `docs/verification/relay-idle.md`).
         */
        const val WS_PING_SECONDS = 45L
    }
}
