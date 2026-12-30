package dev.ahpclient.app

import dev.ahpclient.platform.IOException
import dev.ahpclient.state.ConnState
import dev.ahpclient.state.FinishedChoices
import dev.ahpclient.state.FinishedNotifier
import dev.ahpclient.state.FinishedSession
import dev.ahpclient.state.HostChoices
import dev.ahpclient.state.InputNeeded
import dev.ahpclient.state.InputNeededNotifier
import dev.ahpclient.state.MonitorStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** The saved choice of each host: keep watching it in the background, or only while the app is open. */
interface MonitorSettings {
    val choices: Flow<HostChoices>

    suspend fun setEnabled(hostId: String, on: Boolean)

    /** Off for every host, whatever was chosen or carried over. */
    suspend fun clear()

    /** Drops what was chosen for a host that is gone for good. */
    suspend fun forget(hostId: String)
}

/**
 * Whether monitoring is on for the host the app was last on: the one a restarted process may connect to by itself, and the one the
 * "monitoring stopped" check is about. False when there is none, or when it cannot be read.
 */
suspend fun MonitorSettings.isOnForLast(lastHost: LastHostStore): Boolean {
    val id = lastHost.idOrNull() ?: return false
    return choices.first().isOn(id)
}

private suspend fun LastHostStore.idOrNull(): String? = try {
    get()
} catch (_: IOException) {
    null
}

/** Starts and stops whatever keeps the process alive in the background (on Android, a foreground service). */
interface MonitorService {
    /** @return false when it could not be started (Android refuses a foreground service started from the background), true when it was asked to run. */
    fun start(): Boolean

    fun stop()
}

/** Where "monitoring is not running" is said when no screen shows it: a notification on the phone that opens the app. */
interface MonitorProblemSink {
    fun post(text: String)

    fun clear()
}

/** Where "a session needs you" goes: a notification on the phone. */
interface InputNeededSink {
    fun post(request: InputNeeded)

    fun clear(resource: String)
}

/** Which sessions to tell the user about when they finish, kept between runs. */
interface FinishedWatchSettings {
    val watch: Flow<FinishedChoices>

    /** Every session of [hostId], or only the ones picked. */
    suspend fun setAll(hostId: String, on: Boolean)

    suspend fun setSession(resource: String, on: Boolean)

    /** Drops what was chosen for a host that is gone for good. */
    suspend fun forget(hostId: String)
}

/** Where "a session finished" goes: a notification on the phone, taken away again if the session starts working. */
interface FinishedSink {
    fun post(finished: FinishedSession)

    fun clear(resource: String)
}

/**
 * The session the person is looking at: the open one, and only while the app is in front. With the app in the background (the
 * phone locked, another app on top) nothing is being looked at, even though the session is still "open" in the app.
 */
object OnScreen {
    fun session(inForeground: Boolean, state: AppState): String? = if (inForeground) (state as? AppState.Connected)?.open?.uri else null
}

/**
 * What "tell me when it finishes" needs besides the session list: the user's choice of sessions, where the alert goes, and which
 * session is on screen right now (null when none is, or the app is not in front), which never gets an alert.
 */
class FinishedAlerts(
    val settings: FinishedWatchSettings,
    val sink: FinishedSink,
    val viewing: () -> String? = { null },
)

/**
 * Decides when background monitoring runs and feeds it. Monitoring is on exactly while the user has turned it on for the
 * host that is shown and is [entitled] to Pro background monitoring: signing out, leaving the host, losing Pro
 * entitlement or turning it off stops it, with nothing left running. While it runs, [status] is the persistent
 * notification's text and sessions that start waiting on the user go to [sink]. With [finished] set, sessions the
 * user chose to watch (or all of them) also go to its sink when they stop working. When the service cannot be
 * started the status says so and [problems], if given, is told too, until a start works or monitoring ends.
 */
class MonitorCoordinator(
    private val state: StateFlow<AppState>,
    private val settings: MonitorSettings,
    private val service: MonitorService,
    private val sink: InputNeededSink,
    private val scope: CoroutineScope,
    private val debounceMs: Long = InputNeededNotifier.DEFAULT_DEBOUNCE_MS,
    private val finished: FinishedAlerts? = null,
    private val finishedDebounceMs: Long = FinishedNotifier.DEFAULT_DEBOUNCE_MS,
    private val problems: MonitorProblemSink? = null,
    /** Whether the user's Pro entitlement allows background monitoring and notifications. */
    private val entitled: StateFlow<Boolean> = MutableStateFlow(true),
    /** The host the app was last on, for a Stop that comes when none is connected (from a notification left by an earlier process). */
    private val lastHost: LastHostStore? = null,
) {
    private val _status = MutableStateFlow<MonitorStatus?>(null)
    private val startFailed = MutableStateFlow(false)

    /** Null when monitoring is off. */
    val status: StateFlow<MonitorStatus?> = _status.asStateFlow()

    /** The hosts monitoring is on for; none without Pro. */
    val choices: Flow<HostChoices> get() = combine(settings.choices, entitled) { chosen, allowed -> if (allowed) chosen else HostChoices() }

    suspend fun setEnabled(hostId: String, on: Boolean) {
        if (on && !entitled.value) return
        settings.setEnabled(hostId, on)
    }

    /**
     * Ends the monitoring that is running, as its notification's Stop does: off for the host shown, or with none connected for the one last
     * used. Other hosts keep their choice. When neither is known it goes off everywhere, since a Stop must stop.
     */
    suspend fun stop() {
        val hostId = (state.value as? AppState.Connected)?.host?.id ?: lastHost?.idOrNull()
        if (hostId != null) settings.setEnabled(hostId, false) else settings.clear()
    }

    /** The sessions the user wants a "finished" alert for. Kept whether or not monitoring is on; the alerts need it on. */
    val finishedWatch: Flow<FinishedChoices> get() = finished?.settings?.watch ?: flowOf(FinishedChoices())

    suspend fun setWatchAll(hostId: String, on: Boolean) {
        if (on && !entitled.value) return
        finished?.settings?.setAll(hostId, on)
    }

    suspend fun setWatched(resource: String, on: Boolean) {
        if (on && !entitled.value) return
        finished?.settings?.setSession(resource, on)
    }

    fun start() {
        scope.launch { run() }
    }

    /** Asks the service to run again while monitoring is on, which brings its notification back, and says so if it still cannot. Safe to repeat. */
    fun refreshService() {
        if (_status.value != null) startService()
    }

    private fun startService() {
        val started = service.start()
        startFailed.value = !started
        if (started) problems?.clear() else problems?.post(START_FAILED)
    }

    private suspend fun run() {
        // A warning is taken away only when monitoring that was running ends. The first look in a new process, with nothing connected yet,
        // is not that: the periodic check may have posted "Monitoring stopped", and nothing has brought monitoring back.
        var monitoring = false
        combine(state, choices) { current, chosen -> (current as? AppState.Connected)?.takeIf { chosen.isOn(it.host.id) } }
            .distinctUntilChanged { old, new -> old?.session === new?.session }
            .collectLatest { connected ->
                if (connected == null) {
                    _status.value = null
                    startFailed.value = false
                    if (monitoring) problems?.clear()
                    monitoring = false
                    service.stop()
                } else {
                    monitoring = true
                    monitor(connected)
                }
            }
    }

    private suspend fun monitor(connected: AppState.Connected) = coroutineScope {
        val session = connected.session
        // The status is set before the service starts, so the service never sees "off" while it is starting.
        _status.value = MonitorStatus.from(connected.host.name, session.root.sessions.value, session.connection.value)
        startService()
        launch {
            combine(session.connection, session.root.sessions, startFailed) { connection, list, failed ->
                MonitorStatus.from(connected.host.name, list, connection).let { if (failed) it.copy(text = START_FAILED) else it }
            }.collect { _status.value = it }
        }
        launch {
            // The list is complete once the connection is online, so what is waiting then is the baseline, not news.
            session.connection.first { it == ConnState.Online }
            InputNeededNotifier(
                sessions = session.root.sessions,
                notify = { sink.post(it.copy(place = connected.host.name)) },
                resolved = sink::clear,
                debounceMs = debounceMs,
                readDetail = { resource -> WaitingRequests.read(session, resource) },
            ).run()
        }
        finished?.let { alerts ->
            launch {
                session.connection.first { it == ConnState.Online }
                FinishedNotifier(
                    sessions = session.root.sessions,
                    watch = alerts.settings.watch.map { it.forHost(connected.host.id) },
                    notify = { alerts.sink.post(it.copy(place = connected.host.name)) },
                    cleared = alerts.sink::clear,
                    viewing = alerts.viewing,
                    debounceMs = finishedDebounceMs,
                ).run()
            }
        }
    }

    companion object {
        const val START_FAILED = "Monitoring could not start. Open the app."
    }
}
