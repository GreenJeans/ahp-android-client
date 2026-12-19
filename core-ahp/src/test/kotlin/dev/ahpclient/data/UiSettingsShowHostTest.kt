package dev.ahpclient.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "Show host on sessions": off until turned on, and kept like the other display choices. */
class UiSettingsShowHostTest {
    /** Stands in for the device's preferences: a new [UiSettings] over the same store is the app opened again. */
    private class MemoryStore : KeyValueStore {
        val values = mutableMapOf<String, Any>()
        override fun getFloat(key: String, defaultValue: Float) = values[key] as? Float ?: defaultValue
        override fun putFloat(key: String, value: Float) { values[key] = value }
        override fun getString(key: String, defaultValue: String?) = values[key] as? String ?: defaultValue
        override fun putString(key: String, value: String) { values[key] = value }
        override fun getBoolean(key: String, defaultValue: Boolean) = values[key] as? Boolean ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) { values[key] = value }
        override fun contains(key: String) = key in values
        override fun remove(key: String) { values.remove(key) }
    }

    @Test
    fun `it is off on a fresh install and nothing is written until it is changed`() {
        val store = MemoryStore()
        assertFalse(UiSettings(store).showHostOnSessions.value)
        assertTrue(store.values.isEmpty())
    }

    @Test
    fun `turning it on is there when the app is opened again, and so is turning it back off`() {
        val store = MemoryStore()
        val first = UiSettings(store)

        first.setShowHostOnSessions(true)

        assertTrue(first.showHostOnSessions.value)
        // Saved under a fixed name, so a later rename in code cannot lose the choice.
        assertEquals(mapOf<String, Any>("show_host_on_sessions" to true), store.values)
        assertTrue(UiSettings(store).showHostOnSessions.value)

        UiSettings(store).setShowHostOnSessions(false)
        assertFalse(UiSettings(store).showHostOnSessions.value)
    }

    @Test
    fun `it is its own choice and leaves the other display choices alone`() {
        val store = MemoryStore()
        val settings = UiSettings(store)

        settings.setShowHostOnSessions(true)

        assertFalse(settings.keepAwake.value)
        assertEquals(dev.ahpclient.state.SessionFilter.DEFAULT, settings.sessionFilter.value)
    }
}
