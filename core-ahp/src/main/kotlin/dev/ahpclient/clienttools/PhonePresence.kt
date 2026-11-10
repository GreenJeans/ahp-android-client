package dev.ahpclient.clienttools

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import dev.ahpclient.platform.IOException
import dev.ahpclient.platform.currentTimeMillis

/*
 * What the person has said about where they are (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 5: phone_presence).
 * It is a choice they make, never a reading from a sensor, and it only ever reports itself to an agent they have switched the phone's tools on for.
 */

/** Keeps the person's last statement across restarts. A store that fails is not fatal: the statement then lasts until the process ends. */
interface PresenceStore {
    /** @return null when nothing is saved. @throws IOException when it cannot be read. */
    suspend fun load(): PresenceReading?

    /** @throws IOException when it cannot be saved. */
    suspend fun save(reading: PresenceReading)
}

class InMemoryPresenceStore : PresenceStore {
    private var saved: PresenceReading? = null

    override suspend fun load(): PresenceReading? = saved

    override suspend fun save(reading: PresenceReading) {
        saved = reading
    }
}

/**
 * The presence the person set. At their desk until they say otherwise, which is also what an unreadable or damaged saved value means:
 * the one state that sends nothing to the phone. Setting it is the person's own act, so it takes effect at once; only whether it was
 * saved can fail, and then it lasts until the process ends, which can only ever return it to the desk.
 */
class PhonePresence(
    private val store: PresenceStore = InMemoryPresenceStore(),
    private val nowMillis: () -> Long = ::currentTimeMillis,
) : PresenceSource {
    private val _reading = MutableStateFlow(PresenceReading(Presence.AT_DESK, nowMillis()))

    /** What an agent is told now, and what the settings screen shows. */
    val reading: StateFlow<PresenceReading> = _reading.asStateFlow()

    /** Reads the saved statement. Call once at start. */
    suspend fun load() {
        val saved = try {
            store.load()
        } catch (_: IOException) {
            null
        } ?: return
        // A time in the future is a clock that moved or a damaged value: the statement stands, but it is dated now.
        val now = nowMillis()
        _reading.value = if (saved.sinceEpochMillis > now) saved.copy(sinceEpochMillis = now) else saved
    }

    /**
     * Says where the person is. A change of nothing keeps the original time.
     *
     * @return true when it was saved.
     */
    suspend fun set(state: Presence): Boolean {
        if (_reading.value.state == state) return true
        val next = PresenceReading(state, nowMillis())
        _reading.value = next
        return try {
            store.save(next)
            true
        } catch (_: IOException) {
            false
        }
    }

    override suspend fun current(): PresenceReading = _reading.value
}
