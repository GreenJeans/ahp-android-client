package dev.ahpclient.push

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import dev.ahpclient.platform.Instant
import dev.ahpclient.platform.epochSecond
import dev.ahpclient.platform.instantOfEpochMilli
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

/** When a push last arrived from each host, as `push_last.<hostId>` = seconds since 1970. A time and nothing of the message. */
class PrefsPushArrivalStore(private val dataStore: DataStore<Preferences>) : PushArrivalStore {
    // A damaged preferences file reads as "none recorded".
    override val last: Flow<Map<String, Instant>> = dataStore.data.map { prefs ->
        prefs.asMap().mapNotNull { (key, value) ->
            val hostId = key.name.removePrefix(PREFIX).takeIf { key.name.startsWith(PREFIX) && it.isNotEmpty() }
            if (hostId != null && value is Long) hostId to instantOfEpochMilli(value * 1_000) else null
        }.toMap()
    }.catch { emit(emptyMap()) }

    override suspend fun record(hostId: String, at: Instant) {
        dataStore.edit { it[longPreferencesKey(PREFIX + hostId)] = at.epochSecond }
    }

    override suspend fun forget(hostId: String) {
        dataStore.edit { it.remove(longPreferencesKey(PREFIX + hostId)) }
    }

    private companion object {
        const val PREFIX = "push_last."
    }
}
