package dev.ahpclient.push

import dev.ahpclient.ahp.PushDeviceChange
import dev.ahpclient.ahp.PushGrant
import dev.ahpclient.app.ConnectedHost
import dev.ahpclient.app.PushArrivals
import dev.ahpclient.platform.IOException
import dev.ahpclient.platform.Instant
import dev.ahpclient.platform.randomUuid
import dev.ahpclient.state.ConnState
import dev.ahpclient.state.HostSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Which hosts the person turned Notifications on for, each with this install's own id on that host. Saved per host; nothing is on until
 * turned on. The id is made when Notifications are turned on and is what the host knows this phone by (`push://devices/<id>`).
 */
interface PushInstallStore {
    /** Every host with Notifications on, by host id, with its install id. */
    suspend fun load(): Map<String, String>

    /** Saves [installId] for [hostId], or takes it away when null. @throws IOException when it cannot be saved. */
    suspend fun save(hostId: String, installId: String?)
}

class InMemoryPushInstallStore : PushInstallStore {
    private val ids = HashMap<String, String>()

    override suspend fun load(): Map<String, String> = ids.toMap()

    override suspend fun save(hostId: String, installId: String?) {
        if (installId == null) ids.remove(hostId) else ids[hostId] = installId
    }
}

/** When a push last arrived from each host, kept between runs. Only a message one host's key opened counts: any other names no host. */
interface PushArrivalStore {
    val last: Flow<Map<String, Instant>>

    /** @throws IOException when it cannot be saved. */
    suspend fun record(hostId: String, at: Instant)

    /** @throws IOException when it cannot be saved. */
    suspend fun forget(hostId: String)
}

/**
 * The life of push registration across hosts: the per-host Notifications consent, and what follows from it on each live connection.
 *
 * - The consent is its own switch, not a tier. It is folded into a connection's policy by [grantFor] when the connection is made, so turning
 *   it on or off reconnects that host's session ([HostSession.restart]), as the other permissions do.
 * - Every time a host's session comes online with the consent on, [PushRegistrar.ensure] runs on it; its outcome is [status].
 * - Turning it off takes this install off the host (on the connection that still holds the grant), wipes the host's keys and reconnects.
 * - Pro lapsing takes this install off every live host but keeps the consent and the keys; Pro returning reconnects so they register again.
 * - A host removed, or a tunnel host at sign-out, is taken off best effort and its keys and consent are wiped.
 *
 * With the consent off (the default) nothing here sends anything: [grantFor] is null, so the policy admits no push call.
 */
class PushCoordinator(
    private val installs: PushInstallStore,
    private val registrar: PushRegistrar,
    /** The platform this app registers as: `android` or `ios`. */
    private val platform: String,
    private val entitled: () -> Boolean,
    private val scope: CoroutineScope,
    /** Whether [hostId] is a host added by address (its consent survives a GitHub sign-out). */
    private val isDirect: (hostId: String) -> Boolean = { false },
    /** How long a best-effort removal may hold up a sign-out or a host's removal. */
    private val removeTimeoutMs: Long = 3_000,
    /**
     * Stops delivery to this phone: on Android it deletes the FCM token, so a registration a host still holds (it was offline when it was
     * taken back, or Pro lapsed while it was offline and `remove` could no longer be sent) reaches a dead token rather than this phone. Runs
     * when the last host with Notifications on is turned off, forgotten or signed out of, and when Pro lapses with any host on (the consents
     * are kept; delivery stops; Pro returning registers a fresh token). Best effort within [tokenDeleteTimeoutMs]; a failure is ignored.
     */
    private val onLastOff: suspend () -> Unit = {},
    /** How long [onLastOff] may take: the FCM token deletion's own limit, not [removeTimeoutMs]. */
    private val tokenDeleteTimeoutMs: Long = 15_000,
    /** Where arrivals are kept; null on a platform that cannot record them. A host's is dropped when its Notifications go off. */
    private val arrivalStore: PushArrivalStore? = null,
    /** Told of each host that is gone for good (removed, or its account signed out), to drop what else is kept for it. */
    private val onForgotten: suspend (hostId: String) -> Unit = {},
) : HostPushHooks {
    /** When a push last arrived from each host, or that this platform does not record it. */
    val arrivals: Flow<PushArrivals> = arrivalStore?.last?.map { PushArrivals.Recorded(it) } ?: flowOf(PushArrivals.NotRecorded)

    private val _installIds = MutableStateFlow<Map<String, String>>(emptyMap())

    /** The hosts with Notifications on, by host id, with this install's id on each. */
    val installIds: StateFlow<Map<String, String>> = _installIds.asStateFlow()

    private val _status = MutableStateFlow<Map<String, PushStatus>>(emptyMap())

    /** Where Notifications stand for each host this run has tried; a host not in it is [PushStatus.Off], or not yet tried. */
    val status: StateFlow<Map<String, PushStatus>> = _status.asStateFlow()

    private val lock = Mutex()
    private var watchJob: Job? = null

    /** Reads the saved consents. Called before the first connection is made, so it is made with the right grant. */
    override suspend fun load() {
        _installIds.value = try {
            installs.load().filter { (_, id) -> dev.ahpclient.ahp.PushProtocol.isInstallId(id) }
        } catch (_: IOException) {
            emptyMap()
        }
    }

    fun isOn(hostId: String): Boolean = hostId in _installIds.value

    /** What a new connection to [hostId] may register, or null: Notifications off, or Pro not unlocked. */
    fun grantFor(hostId: String): PushGrant? {
        if (!entitled()) return null
        val id = _installIds.value[hostId] ?: return null
        return PushGrant(installId = id, platform = platform)
    }

    /** Starts watching [hosts]: each live session that comes online with Notifications on is registered. Safe to call once. */
    fun attach(hosts: StateFlow<List<ConnectedHost>>) {
        if (watchJob != null) return
        watchJob = scope.launch {
            hosts.collectLatest { list ->
                coroutineScope { list.forEach { entry -> launch { watch(entry.host.id, entry.session) } } }
            }
        }
    }

    private suspend fun watch(hostId: String, session: HostSession): Unit = coroutineScope {
        launch {
            session.pushDeviceChanges.collect { change ->
                val own = session.push.grant?.installId
                if (change.change == PushDeviceChange.REMOVED && change.id == own) {
                    setStatus(hostId, PushStatus.Failed("The host took this phone off. It registers again the next time the app connects."))
                }
            }
        }
        session.connection.collect { state -> if (state == ConnState.Online) register(hostId, session) }
    }

    /** Registers on [session] now, when Notifications are on for [hostId] and its connection was made with them. */
    suspend fun register(hostId: String, session: HostSession): PushStatus {
        if (!isOn(hostId) || session.push.grant == null) return _status.value[hostId] ?: PushStatus.Off
        setStatus(hostId, PushStatus.Working)
        val result = lock.withLock { registrar.ensure(hostId, session.push) }
        // A switch turned off, or Pro lapsing, while this ran wins: its Off is not overwritten.
        if (isOn(hostId) && entitled()) setStatus(hostId, result)
        return result
    }

    /**
     * Turns Notifications on or off for [hostId], with [session] its live session if it is connected. On saves a new install id and reconnects,
     * and the connection that follows registers. Off takes effect at once: the install is taken off the host on the connection that still
     * holds the grant, the keys are wiped, and the session reconnects without the grant. On is refused, with nothing saved, without Pro.
     *
     * @return true when the choice was saved. Off always takes effect.
     */
    suspend fun setEnabled(hostId: String, on: Boolean, session: HostSession?): Boolean {
        if (on) {
            if (!entitled()) return false
            if (isOn(hostId)) return true
            val id = randomUuid()
            try {
                installs.save(hostId, id)
            } catch (_: IOException) {
                return false
            }
            _installIds.update { it + (hostId to id) }
            setStatus(hostId, PushStatus.Working)
            session?.restart()
            return true
        }
        if (!isOn(hostId)) return true
        _installIds.update { it - hostId }
        setStatus(hostId, PushStatus.Off)
        lock.withLock { withTimeoutOrNull(removeTimeoutMs) { registrar.unregister(hostId, session?.push) } }
        session?.restart()
        lastOffIfNone()
        forgetArrival(hostId)
        return try {
            installs.save(hostId, null)
            true
        } catch (_: IOException) {
            false
        }
    }

    /** The phone's push token changed: every live host with Notifications on registers again with it. One not connected waits for its next connection. */
    suspend fun tokenChanged(live: List<ConnectedHost>) {
        live.forEach { entry -> if (entry.session.connection.value == ConnState.Online) register(entry.host.id, entry.session) }
    }

    override suspend fun proLapsed(live: List<ConnectedHost>) {
        live.filter { isOn(it.host.id) }.forEach { entry ->
            withTimeoutOrNull(removeTimeoutMs) { lock.withLock { registrar.removeOnly(entry.session.push) } }
            setStatus(entry.host.id, PushStatus.Off)
        }
    }

    override suspend fun afterProLapsed(live: List<ConnectedHost>) {
        // A host offline now cannot be sent `remove` once the grant is gone, so delivery is stopped at the token instead.
        if (_installIds.value.isNotEmpty()) stopDelivery()
        // Only now that Pro is off does a new connection come without the grant.
        live.filter { it.session.push.grant != null }.forEach { it.session.restart() }
    }

    override suspend fun proRestored(live: List<ConnectedHost>) {
        live.filter { isOn(it.host.id) }.forEach { it.session.restart() }
    }

    override suspend fun hostRemoved(hostId: String, live: HostSession?) {
        forget(hostId, live)
    }

    override suspend fun signedOut(live: List<ConnectedHost>) {
        val liveById = live.associateBy { it.host.id }
        _installIds.value.keys.filter { !isDirect(it) }.forEach { hostId -> forget(hostId, liveById[hostId]?.session) }
    }

    private suspend fun forget(hostId: String, session: HostSession?) {
        val wasOn = isOn(hostId)
        _installIds.update { it - hostId }
        _status.update { it - hostId }
        if (wasOn) lock.withLock { withTimeoutOrNull(removeTimeoutMs) { registrar.unregister(hostId, session?.push) } }
        try {
            installs.save(hostId, null)
        } catch (_: IOException) {
            // Gone for this run; an entry for a host that no longer exists is never read.
        }
        if (wasOn) lastOffIfNone()
        forgetArrival(hostId)
        try {
            onForgotten(hostId)
        } catch (_: IOException) {
            // As above: what is left is for a host that no longer exists.
        }
    }

    private suspend fun forgetArrival(hostId: String) {
        try {
            arrivalStore?.forget(hostId)
        } catch (_: IOException) {
            // An old time stays for a host whose switch is off, where it is not shown; the next arrival replaces it.
        }
    }

    /** Called right after one host's Notifications went off: when that was the last one on, delivery stops. */
    private suspend fun lastOffIfNone() {
        if (_installIds.value.isEmpty()) stopDelivery()
    }

    private suspend fun stopDelivery() {
        try {
            withTimeoutOrNull(tokenDeleteTimeoutMs) { onLastOff() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best effort: the token stays, and the delivery side drops what no key opens.
        }
    }

    private fun setStatus(hostId: String, status: PushStatus) {
        _status.update { it + (hostId to status) }
    }
}

/** What the app controller tells push about as hosts are left for good or Pro changes. Every call is best effort and bounded in time. */
interface HostPushHooks {
    /** Reads what is saved, before anything connects. */
    suspend fun load() {}

    /** Pro has gone: [live] are the hosts still connected, before any is stopped. */
    suspend fun proLapsed(live: List<ConnectedHost>) {}

    /** Pro has gone and the entitlement is off: [live] are the hosts still connected, so those holding a push grant reconnect without it. */
    suspend fun afterProLapsed(live: List<ConnectedHost>) {}

    suspend fun proRestored(live: List<ConnectedHost>) {}

    /** The host [hostId] is being removed; [live] is its session if it is connected, before it is stopped. */
    suspend fun hostRemoved(hostId: String, live: HostSession?) {}

    /** The GitHub sign-in is ending: [live] are the hosts still connected, before they are stopped. */
    suspend fun signedOut(live: List<ConnectedHost>) {}

    companion object {
        val NONE: HostPushHooks = object : HostPushHooks {}
    }
}
