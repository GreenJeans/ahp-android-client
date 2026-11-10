package dev.ahpclient.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.ahpclient.clienttools.Presence
import dev.ahpclient.clienttools.PresenceReading
import dev.ahpclient.clienttools.PresenceStore
import dev.ahpclient.platform.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * Where the person says they are (at their desk, away, do not disturb), kept across restarts. A statement the person made, not a reading
 * from a sensor, and not a secret. Anything unreadable or damaged reads as nothing saved, which [dev.ahpclient.clienttools.PhonePresence]
 * turns into "at the desk": the one state that sends nothing to the phone.
 */
class PrefsPresenceStore(private val dataStore: DataStore<Preferences>) : PresenceStore {
    override suspend fun load(): PresenceReading? {
        val prefs = try {
            dataStore.data.first()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IOException(e)
        }
        val state = Presence.entries.firstOrNull { it.wire == prefs[STATE] } ?: return null
        val since = prefs[SINCE] ?: return null
        return if (since < 0) null else PresenceReading(state, since)
    }

    override suspend fun save(reading: PresenceReading) {
        try {
            // One edit, so the state and its time are never saved apart.
            dataStore.edit {
                it[STATE] = reading.state.wire
                it[SINCE] = reading.sinceEpochMillis
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IOException(e)
        }
    }

    companion object {
        val STATE = stringPreferencesKey("phone_presence")
        val SINCE = longPreferencesKey("phone_presence_since")
    }
}
