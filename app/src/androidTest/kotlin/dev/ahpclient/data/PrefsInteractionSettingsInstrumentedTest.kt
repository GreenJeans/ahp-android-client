package dev.ahpclient.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The three saved choices (acting for the user, looking after sessions, offering the phone's tools) against a real DataStore file: each is off
 * until chosen, each is its own key, and a direct host's keys are its own (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, AC2).
 */
@RunWith(AndroidJUnit4::class)
class PrefsInteractionSettingsInstrumentedTest {
    private val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "interaction-settings-test.preferences_pb")
    private val job = Job()
    private val store by lazy { PrefsLastHostStore.dataStoreFor(file, CoroutineScope(job + Dispatchers.IO)) }

    @Before
    fun clean() {
        file.delete()
    }

    @After
    fun close() = runBlocking {
        job.cancelAndJoin()
        file.delete()
        Unit
    }

    private fun providing() = PrefsInteractionSettings(store, PrefsInteractionSettings.PROVIDING_KEY)

    private fun interact() = PrefsInteractionSettings(store)

    private fun manage() = PrefsInteractionSettings(store, PrefsInteractionSettings.MANAGEMENT_KEY)

    @Test
    fun offeringTheToolsIsOffUntilTheUserTurnsItOn() = runBlocking {
        assertFalse(providing().enabled.first())
    }

    @Test
    fun itRoundTripsAndClears() = runBlocking {
        val p = providing()

        p.setEnabled(true)
        assertTrue("read back through a fresh instance, as after a restart", providing().enabled.first())
        p.setEnabled(false)
        assertFalse(p.enabled.first())
        p.setEnabled(true)
        p.clear()
        assertFalse(p.enabled.first())
    }

    @Test
    fun theThreeChoicesAreSeparateKeys() = runBlocking {
        providing().setEnabled(true)
        assertFalse(interact().enabled.first())
        assertFalse(manage().enabled.first())

        interact().setEnabled(true)
        manage().setEnabled(true)
        providing().setEnabled(false)
        assertTrue(interact().enabled.first())
        assertTrue(manage().enabled.first())
        assertFalse(providing().enabled.first())
    }

    @Test
    fun aDirectHostKeepsItsOwnAndNeverInheritsAnother() = runBlocking {
        val a = PrefsInteractionSettings(store, PrefsInteractionSettings.providingKeyFor("host-a"))
        val b = PrefsInteractionSettings(store, PrefsInteractionSettings.providingKeyFor("host-b"))

        a.setEnabled(true)

        assertTrue(a.enabled.first())
        assertFalse(b.enabled.first())
        assertFalse("and not the tunnel hosts' either", providing().enabled.first())
        assertEquals("allow_providing.host-a", PrefsInteractionSettings.providingKeyFor("host-a").name)
        assertEquals("allow_providing", PrefsInteractionSettings.PROVIDING_KEY.name)
    }
}
