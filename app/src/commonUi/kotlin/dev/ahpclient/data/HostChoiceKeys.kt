package dev.ahpclient.data

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import dev.ahpclient.state.HostChoices

/**
 * A per-host switch in the app's preferences: `<name>.<hostId>` for each host something was chosen for. The bare `<name>` is where the
 * switch was kept while it was one for the whole app: it is still read, as what a host with no choice of its own starts from, and never
 * written, so an update changes nothing until the person does.
 */
internal class HostChoiceKeys(private val name: String) {
    private val whole = booleanPreferencesKey(name)
    private val prefix = "$name."

    fun read(prefs: Preferences): HostChoices = HostChoices(
        carriedOver = prefs[whole] ?: false,
        byHost = prefs.asMap().mapNotNull { (key, value) ->
            val hostId = key.name.removePrefix(prefix).takeIf { key.name.startsWith(prefix) && it.isNotEmpty() }
            if (hostId != null && value is Boolean) hostId to value else null
        }.toMap(),
    )

    fun set(prefs: MutablePreferences, hostId: String, on: Boolean) {
        prefs[booleanPreferencesKey(prefix + hostId)] = on
    }

    fun forget(prefs: MutablePreferences, hostId: String) {
        prefs.remove(booleanPreferencesKey(prefix + hostId))
    }

    /** Off for every host. */
    fun clear(prefs: MutablePreferences) {
        prefs.asMap().keys.filter { it.name == name || it.name.startsWith(prefix) }.forEach { prefs.remove(it) }
    }
}
