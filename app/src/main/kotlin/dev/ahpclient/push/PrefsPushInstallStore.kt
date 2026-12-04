package dev.ahpclient.push

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first

/**
 * The Notifications consent of each host, kept in the app's preferences as `push_install.<hostId>` = this install's id on that host. No key
 * means off, which is the default for every host. The id is not a secret (the host lists it back); the keys it is registered with are kept
 * sealed in [AndroidPushKeyring].
 */
class PrefsPushInstallStore(private val dataStore: DataStore<Preferences>) : PushInstallStore {
    /** @throws java.io.IOException (the platform `IOException`) when the preferences cannot be read. */
    override suspend fun load(): Map<String, String> =
        dataStore.data.first().asMap().mapNotNull { (key, value) ->
            val hostId = key.name.removePrefix(PREFIX).takeIf { key.name.startsWith(PREFIX) && it.isNotEmpty() }
            if (hostId != null && value is String) hostId to value else null
        }.toMap()

    override suspend fun save(hostId: String, installId: String?) {
        dataStore.edit { prefs ->
            val key = keyFor(hostId)
            if (installId == null) prefs.remove(key) else prefs[key] = installId
        }
    }

    companion object {
        private const val PREFIX = "push_install."

        fun keyFor(hostId: String): Preferences.Key<String> = stringPreferencesKey("$PREFIX$hostId")
    }
}
