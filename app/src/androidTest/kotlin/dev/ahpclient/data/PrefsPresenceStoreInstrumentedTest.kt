package dev.ahpclient.data

import androidx.datastore.preferences.core.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ahpclient.clienttools.PhonePresence
import dev.ahpclient.clienttools.Presence
import dev.ahpclient.clienttools.PresenceReading
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Where the person says they are, against a real DataStore file: nothing is saved until they say, a statement and its time come back after a
 * restart, and a damaged value reads as nothing saved, which [PhonePresence] turns into "at the desk" (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 5).
 */
@RunWith(AndroidJUnit4::class)
class PrefsPresenceStoreInstrumentedTest {
    private val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "presence-test.preferences_pb")
    private val job = Job()
    private val dataStore by lazy { PrefsLastHostStore.dataStoreFor(file, CoroutineScope(job + Dispatchers.IO)) }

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
    fun nothingIsSavedUntilThePersonSays() = runBlocking {
        assertNull(PrefsPresenceStore(dataStore).load())
    }

    @Test
    fun aStatementAndItsTimeComeBackThroughAFreshStore() = runBlocking {
        PrefsPresenceStore(dataStore).save(PresenceReading(Presence.AWAY, 1_700_000_000_123))

        assertEquals(PresenceReading(Presence.AWAY, 1_700_000_000_123), PrefsPresenceStore(dataStore).load())
        PrefsPresenceStore(dataStore).save(PresenceReading(Presence.DO_NOT_DISTURB, 1_700_000_999_000))
        assertEquals(PresenceReading(Presence.DO_NOT_DISTURB, 1_700_000_999_000), PrefsPresenceStore(dataStore).load())
    }

    @Test
    fun everyStateRoundTrips() = runBlocking {
        val store = PrefsPresenceStore(dataStore)
        for (state in Presence.entries) {
            store.save(PresenceReading(state, 5))
            assertEquals(state, store.load()!!.state)
        }
    }

    @Test
    fun aWordThatIsNoStateOrATimeThatIsNegativeReadsAsNothingSaved() = runBlocking {
        val store = PrefsPresenceStore(dataStore)
        dataStore.edit { it[PrefsPresenceStore.STATE] = "everywhere"; it[PrefsPresenceStore.SINCE] = 5 }
        assertNull(store.load())

        dataStore.edit { it[PrefsPresenceStore.STATE] = Presence.AWAY.wire; it[PrefsPresenceStore.SINCE] = -1 }
        assertNull(store.load())

        dataStore.edit { it.remove(PrefsPresenceStore.SINCE) }
        assertNull(store.load())
    }

    @Test
    fun aDamagedValueLeavesThePersonAtTheirDesk() = runBlocking {
        dataStore.edit { it[PrefsPresenceStore.STATE] = "everywhere" }
        val presence = PhonePresence(PrefsPresenceStore(dataStore), nowMillis = { 42 })

        presence.load()

        assertEquals(PresenceReading(Presence.AT_DESK, 42), presence.current())
    }

    @Test
    fun thePersonsStatementSurvivesARestartOfThePresence() = runBlocking {
        val first = PhonePresence(PrefsPresenceStore(dataStore), nowMillis = { 1_000 })
        assertTrue(first.set(Presence.AWAY))

        val second = PhonePresence(PrefsPresenceStore(dataStore), nowMillis = { 9_000 })
        second.load()

        assertEquals(PresenceReading(Presence.AWAY, 1_000), second.current())
    }
}
