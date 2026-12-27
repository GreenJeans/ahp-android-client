package dev.ahpclient.data

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ahpclient.platform.instantOfEpochMilli
import dev.ahpclient.push.PrefsPushArrivalStore
import dev.ahpclient.state.FinishedChoices
import dev.ahpclient.state.HostChoices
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

/** Each host's own switches against a real DataStore file, and what an update from the app-wide switches keeps. */
@RunWith(AndroidJUnit4::class)
class HostChoicesInstrumentedTest {
    private val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "host-choices-test.preferences_pb")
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

    @Test
    fun onANewInstallEveryHostIsOff() = runBlocking {
        assertEquals(HostChoices(), PrefsMonitorSettings(store).choices.first())
        assertEquals(FinishedChoices(), PrefsFinishedWatch(store).watch.first())
    }

    @Test
    fun oneHostIsTurnedOnAndTheOthersStayOff() = runBlocking {
        val monitor = PrefsMonitorSettings(store)
        monitor.setEnabled("direct:a.b", true)

        assertTrue(monitor.choices.first().isOn("direct:a.b"))
        assertFalse(monitor.choices.first().isOn("t"))
        assertFalse("the two switches are apart", PrefsFinishedWatch(store).watch.first().all.any)
    }

    @Test
    fun whatWasOnForTheWholeAppStaysOnForEveryHostUntilOneIsTurnedOff() = runBlocking {
        store.edit {
            it[booleanPreferencesKey("monitor_in_background")] = true
            it[booleanPreferencesKey("finished_watch_all")] = true
        }
        val monitor = PrefsMonitorSettings(store)
        val finished = PrefsFinishedWatch(store)
        assertTrue(monitor.choices.first().isOn("t"))
        assertTrue(finished.watch.first().forHost("t").all)

        monitor.setEnabled("t", false)
        finished.setAll("t", false)

        assertFalse(monitor.choices.first().isOn("t"))
        assertTrue(monitor.choices.first().isOn("u"))
        assertFalse(finished.watch.first().forHost("t").all)
        assertTrue(finished.watch.first().forHost("u").all)
    }

    @Test
    fun clearingTurnsMonitoringOffEverywhereAndTouchesNothingElse() = runBlocking {
        store.edit { it[booleanPreferencesKey("monitor_in_background")] = true }
        val monitor = PrefsMonitorSettings(store)
        val finished = PrefsFinishedWatch(store)
        monitor.setEnabled("t", true)
        finished.setAll("t", true)

        monitor.clear()

        assertEquals(HostChoices(), monitor.choices.first())
        assertTrue(finished.watch.first().all.isOn("t"))
    }

    @Test
    fun forgettingAHostDropsOnlyItsOwnChoice() = runBlocking {
        val monitor = PrefsMonitorSettings(store)
        monitor.setEnabled("a", true)
        monitor.setEnabled("b", true)

        monitor.forget("a")

        assertEquals(mapOf("b" to true), monitor.choices.first().byHost)
    }

    @Test
    fun theLastArrivalOfEachHostIsKeptAndForgottenOnItsOwn() = runBlocking {
        val arrivals = PrefsPushArrivalStore(store)
        val at = instantOfEpochMilli(1_700_000_000_000)
        assertTrue(arrivals.last.first().isEmpty())

        arrivals.record("a", at)
        arrivals.record("b", at)
        arrivals.record("a", at.plusSeconds(60))
        assertEquals(mapOf("a" to at.plusSeconds(60), "b" to at), arrivals.last.first())

        arrivals.forget("a")
        assertEquals(mapOf("b" to at), arrivals.last.first())
    }
}
