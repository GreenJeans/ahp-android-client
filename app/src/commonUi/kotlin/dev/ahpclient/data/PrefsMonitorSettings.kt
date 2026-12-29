package dev.ahpclient.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import dev.ahpclient.app.MonitorSettings
import dev.ahpclient.state.HostChoices
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

/** Which hosts to keep watching in the background. Off until the user turns a host on. Not a secret. */
class PrefsMonitorSettings(private val dataStore: DataStore<Preferences>) : MonitorSettings {
    // A damaged preferences file reads as "off": the safe default, since monitoring costs battery.
    override val choices: Flow<HostChoices> = dataStore.data.map { KEYS.read(it) }.catch { emit(HostChoices()) }

    override suspend fun setEnabled(hostId: String, on: Boolean) {
        dataStore.edit { KEYS.set(it, hostId, on) }
    }

    override suspend fun clear() {
        dataStore.edit { KEYS.clear(it) }
    }

    override suspend fun forget(hostId: String) {
        dataStore.edit { KEYS.forget(it, hostId) }
    }

    private companion object {
        val KEYS = HostChoiceKeys("monitor_in_background")
    }
}
