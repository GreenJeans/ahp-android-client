package dev.ahpclient.app

import dev.ahpclient.ahp.CapabilityDeniedException
import dev.ahpclient.ahp.CapabilityPolicy
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest

/** A saved choice a test can pre-set, break, and read back. */
internal class FakeInteractionSettings(saved: Boolean = false) : InteractionSettings {
    private val value = MutableStateFlow(saved)
    var failReads = false
    var failWrites = false

    /** While set, a write waits for it to complete, so a test can act between a choice being made and it being saved. */
    var hold: CompletableDeferred<Unit>? = null
    val writes = mutableListOf<Boolean>()

    val saved: Boolean get() = value.value

    override val enabled: Flow<Boolean> = flow {
        if (failReads) throw IOException("disk unavailable")
        emit(value.value)
    }

    override suspend fun setEnabled(on: Boolean) {
        hold?.await()
        if (failWrites) throw IOException("disk full")
        writes += on
        value.value = on
    }
}

class InteractionConsentTest {
    private fun both(interact: Boolean = false, manage: Boolean = false, supported: Boolean = true): Triple<InteractionConsent, FakeInteractionSettings, FakeInteractionSettings> {
        val i = FakeInteractionSettings(interact)
        val m = FakeInteractionSettings(manage)
        return Triple(InteractionConsent(i, supported, m), i, m)
    }

    @Test
    fun `looking after sessions is off by default and the tier stays interact until it is turned on`() = runTest {
        val (consent, _, _) = both(interact = true)
        consent.load()

        assertFalse(consent.managementAllowed.value)
        assertSame(CapabilityPolicy.INTERACT, consent.policy())

        assertTrue(consent.setManagement(true))

        assertTrue(consent.managementAllowed.value)
        assertSame(CapabilityPolicy.MANAGE, consent.policy())
    }

    @Test
    fun `it cannot be turned on while acting for the user is off, and nothing is written`() = runTest {
        val (consent, _, m) = both()
        consent.load()

        assertFalse(consent.setManagement(true))

        assertFalse(consent.managementAllowed.value)
        assertTrue(m.writes.isEmpty())
        assertSame(CapabilityPolicy.READ, consent.policy())
    }

    @Test
    fun `a saved yes to it is ignored while acting for the user is off`() = runTest {
        val (consent, _, _) = both(interact = false, manage = true)

        consent.load()

        assertFalse(consent.managementAllowed.value)
        assertSame(CapabilityPolicy.READ, consent.policy())
    }

    @Test
    fun `a saved yes to both gives the manage tier on the next start`() = runTest {
        val (consent, _, _) = both(interact = true, manage = true)

        consent.load()

        assertSame(CapabilityPolicy.MANAGE, consent.policy())
    }

    @Test
    fun `a saved yes to both is ignored on a phone that cannot run the device check`() = runTest {
        val (consent, _, _) = both(interact = true, manage = true, supported = false)

        consent.load()

        assertFalse(consent.managementAllowed.value)
        assertSame(CapabilityPolicy.READ, consent.policy())
    }

    @Test
    fun `looking after sessions cannot be turned on without being able to save it`() = runTest {
        val (consent, _, m) = both(interact = true)
        consent.load()
        m.failWrites = true

        assertFalse(consent.setManagement(true))

        assertFalse(consent.managementAllowed.value)
        assertSame(CapabilityPolicy.INTERACT, consent.policy())
    }

    @Test
    fun `a saved looking-after-sessions choice that cannot be read counts as off`() = runTest {
        val (consent, _, m) = both(interact = true, manage = true)
        m.failReads = true

        consent.load()

        assertFalse(consent.managementAllowed.value)
        assertSame(CapabilityPolicy.INTERACT, consent.policy())
    }

    @Test
    fun `turning looking after sessions off takes effect even when it cannot be saved`() = runTest {
        val (consent, _, m) = both(interact = true, manage = true)
        consent.load()
        m.failWrites = true

        assertFalse(consent.setManagement(false))

        assertFalse(consent.managementAllowed.value)
        assertSame(CapabilityPolicy.INTERACT, consent.policy())
    }

    @Test
    fun `turning acting for the user off turns looking after sessions off with it, on screen and on disk`() = runTest {
        val (consent, i, m) = both(interact = true, manage = true)
        consent.load()

        consent.set(false)

        assertFalse(consent.allowed.value)
        assertFalse(consent.managementAllowed.value)
        assertSame(CapabilityPolicy.READ, consent.policy())
        assertFalse(i.saved)
        assertFalse(m.saved, "the second permission must not be waiting to come back")
    }

    @Test
    fun `acting for the user turns off even when the second choice cannot be written`() = runTest {
        val (consent, _, m) = both(interact = true, manage = true)
        consent.load()
        m.failWrites = true

        consent.set(false)

        assertFalse(consent.allowed.value)
        assertFalse(consent.managementAllowed.value)
        assertSame(CapabilityPolicy.READ, consent.policy())
    }

    @Test
    fun `turning acting for the user back on does not bring looking after sessions back`() = runTest {
        val (consent, _, _) = both(interact = true, manage = true)
        consent.load()
        consent.set(false)

        consent.set(true)

        assertTrue(consent.allowed.value)
        assertFalse(consent.managementAllowed.value)
        assertSame(CapabilityPolicy.INTERACT, consent.policy())
    }

    @Test
    fun `it is off by default and the tier is read only`() {
        val consent = InteractionConsent(FakeInteractionSettings())

        assertFalse(consent.allowed.value)
        assertSame(CapabilityPolicy.READ, consent.policy())
    }

    @Test
    fun `the saved choice is read once and decides the tier`() = runTest {
        val consent = InteractionConsent(FakeInteractionSettings(saved = true))

        consent.load()

        assertTrue(consent.allowed.value)
        assertSame(CapabilityPolicy.INTERACT, consent.policy())
    }

    @Test
    fun `a saved choice that cannot be read counts as off`() = runTest {
        val settings = FakeInteractionSettings(saved = true).apply { failReads = true }
        val consent = InteractionConsent(settings)

        consent.load()

        assertFalse(consent.allowed.value)
        assertSame(CapabilityPolicy.READ, consent.policy())
    }

    @Test
    fun `turning it on is saved and then takes effect`() = runTest {
        val settings = FakeInteractionSettings()
        val consent = InteractionConsent(settings)

        assertTrue(consent.set(true))

        assertTrue(consent.allowed.value)
        assertSame(CapabilityPolicy.INTERACT, consent.policy())
        assertEquals(listOf(true), settings.writes)
    }

    @Test
    fun `turning it on without being able to save it grants nothing`() = runTest {
        val settings = FakeInteractionSettings().apply { failWrites = true }
        val consent = InteractionConsent(settings)

        assertFalse(consent.set(true))

        assertFalse(consent.allowed.value)
        assertSame(CapabilityPolicy.READ, consent.policy())
    }

    @Test
    fun `turning it off takes effect even when it cannot be saved`() = runTest {
        val settings = FakeInteractionSettings(saved = true)
        val consent = InteractionConsent(settings)
        consent.load()
        settings.failWrites = true

        assertFalse(consent.set(false), "the caller is told the choice was not saved")

        assertFalse(consent.allowed.value, "but the permission is gone now")
        assertSame(CapabilityPolicy.READ, consent.policy())
    }

    @Test
    fun `turning it off is saved`() = runTest {
        val settings = FakeInteractionSettings(saved = true)
        val consent = InteractionConsent(settings)
        consent.load()

        assertTrue(consent.set(false))

        assertFalse(consent.allowed.value)
        assertFalse(settings.saved)
    }

    @Test
    fun `on a phone that cannot run the device check it cannot be turned on, and nothing is written`() = runTest {
        val settings = FakeInteractionSettings()
        val consent = InteractionConsent(settings, supported = false)

        assertFalse(consent.supported)
        assertFalse(consent.set(true))

        assertFalse(consent.allowed.value)
        assertSame(CapabilityPolicy.READ, consent.policy())
        assertEquals(emptyList<Boolean>(), settings.writes)
    }

    @Test
    fun `a saved yes is ignored on a phone that cannot run the device check`() = runTest {
        val consent = InteractionConsent(FakeInteractionSettings(saved = true), supported = false)

        consent.load()

        assertFalse(consent.allowed.value)
        assertSame(CapabilityPolicy.READ, consent.policy())
    }

    @Test
    fun `turning it off still works on a phone that cannot run the device check`() = runTest {
        val settings = FakeInteractionSettings(saved = true)
        val consent = InteractionConsent(settings, supported = false)

        assertTrue(consent.set(false))

        assertFalse(settings.saved, "a stale yes is cleared on disk too")
    }

    @Test
    fun `a supported phone behaves as before`() = runTest {
        val consent = InteractionConsent(FakeInteractionSettings(saved = true), supported = true)

        consent.load()

        assertTrue(consent.supported)
        assertSame(CapabilityPolicy.INTERACT, consent.policy())
    }

    // ---- the two consents are set independently (Settings has a switch for each) ---------------------------------------------

    @Test
    fun `act for me on and look after sessions off is the interact tier, which refuses every manage-tier write`() = runTest {
        val (consent, _, _) = both(interact = true, manage = false)
        consent.load()

        assertTrue(consent.allowed.value)
        assertFalse(consent.managementAllowed.value)
        val policy = consent.policy()
        assertSame(CapabilityPolicy.INTERACT, policy)
        // Removing a session, and the host-wide automations master switch, are MANAGE-only.
        assertFailsWith<CapabilityDeniedException> { policy.check("disposeSession") }
        assertFailsWith<CapabilityDeniedException> { policy.check("createSession") }
        assertFailsWith<CapabilityDeniedException> { policy.check("dispatchAction", CapabilityPolicy.ROOT_CONFIG_CHANGED) }
        assertFailsWith<CapabilityDeniedException> { policy.check("dispatchAction", "session/isArchivedChanged") }
    }

    @Test
    fun `both consents on is the manage tier, which allows the manage-tier writes`() = runTest {
        val (consent, _, _) = both(interact = true, manage = true)
        consent.load()

        val policy = consent.policy()
        assertSame(CapabilityPolicy.MANAGE, policy)
        policy.check("disposeSession")
        policy.check("createSession")
        policy.check("dispatchAction", CapabilityPolicy.ROOT_CONFIG_CHANGED)
        policy.check("dispatchAction", "session/isArchivedChanged")
    }

    @Test
    fun `turning act for me on does not turn look after sessions on`() = runTest {
        val (consent, _, manageSaved) = both()
        consent.load()

        assertTrue(consent.set(true))

        assertTrue(consent.allowed.value)
        assertFalse(consent.managementAllowed.value)
        assertEquals(emptyList(), manageSaved.writes, "the second consent is not written by the first")
        assertSame(CapabilityPolicy.INTERACT, consent.policy())
    }

    @Test
    fun `turning look after sessions on or off does not touch act for me`() = runTest {
        val (consent, interactSaved, _) = both(interact = true)
        consent.load()

        assertTrue(consent.setManagement(true))
        assertTrue(consent.allowed.value)
        assertTrue(consent.setManagement(false))

        assertTrue(consent.allowed.value, "acting for the user stays on")
        assertTrue(interactSaved.saved)
        assertEquals(emptyList(), interactSaved.writes)
        assertSame(CapabilityPolicy.INTERACT, consent.policy())
    }

    @Test
    fun `a user who had the single combined switch on still has both consents after the switches are split`() = runTest {
        // The single switch wrote both saved choices on; nothing about how they are stored changed.
        val (consent, _, _) = both(interact = true, manage = true)

        consent.load()

        assertTrue(consent.allowed.value)
        assertTrue(consent.managementAllowed.value)
        assertSame(CapabilityPolicy.MANAGE, consent.policy())
    }

    @Test
    fun `withheldBy names the gate that makes the tier read, and nothing once it may act`() = runTest {
        var pro = false
        val i = FakeInteractionSettings(saved = true)
        val consent = InteractionConsent(i, supported = true, entitled = { pro })
        consent.load()
        assertEquals(WriteGate.PRO_LOCKED, consent.withheldBy())
        assertSame(CapabilityPolicy.READ, consent.policy())

        pro = true
        consent.restoreEntitlement()
        assertEquals(null, consent.withheldBy())
        assertSame(CapabilityPolicy.INTERACT, consent.policy())

        consent.set(false)
        assertEquals(WriteGate.CONSENT_OFF, consent.withheldBy())
        assertSame(CapabilityPolicy.READ, consent.policy())
    }

    @Test
    fun `a phone that cannot run the device check is named before Pro or the switch`() = runTest {
        val consent = InteractionConsent(FakeInteractionSettings(saved = true), supported = false, entitled = { false })
        consent.load()
        assertEquals(WriteGate.UNSUPPORTED, consent.withheldBy())
        assertSame(CapabilityPolicy.READ, consent.policy())
    }

    @Test
    fun `Pro is named before the switch, so the first thing to clear comes first`() = runTest {
        val consent = InteractionConsent(FakeInteractionSettings(saved = false), supported = true, entitled = { false })
        consent.load()
        assertEquals(WriteGate.PRO_LOCKED, consent.withheldBy())
    }
}
