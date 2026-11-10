package dev.ahpclient.app

import dev.ahpclient.ahp.CapabilityDeniedException
import dev.ahpclient.ahp.CapabilityPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * The switch that lets the person offer the phone's own tools to chosen sessions (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md,
 * AC2 and M14). It is the third choice after acting for the user and looking after sessions: separate, off by default, saved, and never on
 * while acting is off. It changes the tier a new connection is made under, and only to the same tier plus the three provide actions.
 */
class InteractionConsentProvidingTest {
    private class Rig(val consent: InteractionConsent, val interact: FakeInteractionSettings, val manage: FakeInteractionSettings, val providing: FakeInteractionSettings)

    private fun rig(interact: Boolean = true, manage: Boolean = false, providing: Boolean = false, supported: Boolean = true, entitled: () -> Boolean = { true }): Rig {
        val i = FakeInteractionSettings(interact)
        val m = FakeInteractionSettings(manage)
        val p = FakeInteractionSettings(providing)
        return Rig(InteractionConsent(i, supported, m, entitled, p), i, m, p)
    }

    private fun CapabilityPolicy.allows(type: String, channel: String): Boolean = try {
        check("dispatchAction", type, channel)
        true
    } catch (_: CapabilityDeniedException) {
        false
    }

    // --- off by default -----------------------------------------------------------------------------------------

    @Test
    fun `it is off by default and the tier is exactly the one it was, whatever was saved before it existed`() = runTest {
        val r = rig(interact = true, manage = true)
        r.consent.load()

        assertFalse(r.consent.providingAllowed.value)
        assertSame(CapabilityPolicy.MANAGE, r.consent.policy())
        assertEquals(emptySet(), r.consent.providingSessions.wanted.value)
    }

    @Test
    fun `with it off, neither tier can carry a provide action on any channel`() = runTest {
        val r = rig(interact = true)
        r.consent.load()
        r.consent.providingSessions.permit("s", Any(), setOf("s", "c"))

        for (type in CapabilityPolicy.PROVIDE_ACTIONS) assertFalse(r.consent.policy().allows(type, "s"), type)
    }

    // --- turning it on ------------------------------------------------------------------------------------------

    @Test
    fun `turned on it adds the provide actions to the interact tier, and to the manage tier when that is on`() = runTest {
        val r = rig(interact = true)
        r.consent.load()

        assertTrue(r.consent.setProviding(true))
        assertTrue(r.consent.providingAllowed.value)
        assertEquals("INTERACT+PROVIDE", r.consent.policy().name)
        assertTrue(r.providing.saved)

        assertTrue(r.consent.setManagement(true))
        assertEquals("MANAGE+PROVIDE", r.consent.policy().name)
        assertTrue(r.consent.policy().canManage)
    }

    @Test
    fun `the tier is the same object each time it is read, so a comparison of two reads never sees a change that did not happen`() = runTest {
        val r = rig(interact = true)
        r.consent.load()
        r.consent.setProviding(true)

        assertSame(r.consent.policy(), r.consent.policy())
        r.consent.setManagement(true)
        val manage = r.consent.policy()
        assertSame(manage, r.consent.policy())
        r.consent.setManagement(false)
        assertNotSame(manage, r.consent.policy())
    }

    @Test
    fun `turning it off again gives back exactly the tier there was`() = runTest {
        val r = rig(interact = true)
        r.consent.load()
        r.consent.setProviding(true)

        assertTrue(r.consent.setProviding(false))

        assertSame(CapabilityPolicy.INTERACT, r.consent.policy())
        assertFalse(r.providing.saved)
    }

    @Test
    fun `the provide actions go only on the channels the serving code has granted`() = runTest {
        val r = rig(interact = true)
        r.consent.load()
        r.consent.setProviding(true)
        val owner = Any()

        for (type in CapabilityPolicy.PROVIDE_ACTIONS) assertFalse(r.consent.policy().allows(type, "s"), "$type before any grant")
        r.consent.providingSessions.permit("s", owner, setOf("s", "c"))
        for (type in CapabilityPolicy.PROVIDE_ACTIONS) {
            assertTrue(r.consent.policy().allows(type, "s"), type)
            assertTrue(r.consent.policy().allows(type, "c"), type)
            assertFalse(r.consent.policy().allows(type, "other"), type)
        }
        r.consent.providingSessions.release("s", owner)
        for (type in CapabilityPolicy.PROVIDE_ACTIONS) assertFalse(r.consent.policy().allows(type, "s"), "$type after the grant ends")
    }

    // --- it needs acting for the user -----------------------------------------------------------------------------

    @Test
    fun `it cannot be turned on while acting for the user is off, and nothing is written`() = runTest {
        val r = rig(interact = false)
        r.consent.load()

        assertFalse(r.consent.setProviding(true))

        assertFalse(r.consent.providingAllowed.value)
        assertTrue(r.providing.writes.isEmpty())
        assertSame(CapabilityPolicy.READ, r.consent.policy())
    }

    @Test
    fun `it cannot be turned on without the entitlement, or on a phone that cannot run the device check`() = runTest {
        val locked = rig(interact = true, entitled = { false })
        locked.consent.load()
        assertFalse(locked.consent.setProviding(true))
        assertTrue(locked.providing.writes.isEmpty())

        val old = rig(interact = true, supported = false)
        old.consent.load()
        assertFalse(old.consent.setProviding(true))
        assertTrue(old.providing.writes.isEmpty())
        assertSame(CapabilityPolicy.READ, old.consent.policy())
    }

    @Test
    fun `turning acting for the user off turns it off too, and un-picks every session`() = runTest {
        val r = rig(interact = true)
        r.consent.load()
        r.consent.setProviding(true)
        r.consent.setSessionProviding("s1", true)

        r.consent.set(false)

        assertFalse(r.consent.providingAllowed.value)
        assertEquals(emptySet(), r.consent.providingSessions.wanted.value)
        assertFalse(r.providing.saved, "the saved choice goes with it, so turning acting back on does not bring this back")
        assertSame(CapabilityPolicy.READ, r.consent.policy())
    }

    // --- saved ----------------------------------------------------------------------------------------------------

    @Test
    fun `a saved yes gives the tier on the next start, but no session is picked`() = runTest {
        val r = rig(interact = true, providing = true)

        r.consent.load()

        assertTrue(r.consent.providingAllowed.value)
        assertEquals("INTERACT+PROVIDE", r.consent.policy().name)
        assertEquals(emptySet(), r.consent.providingSessions.wanted.value, "after a restart nothing is picked")
    }

    @Test
    fun `a saved yes is ignored while acting for the user is off, on an old phone, and without the entitlement`() = runTest {
        for (r in listOf(rig(interact = false, providing = true), rig(interact = true, providing = true, supported = false), rig(interact = true, providing = true, entitled = { false }))) {
            r.consent.load()
            assertFalse(r.consent.providingAllowed.value)
            assertSame(CapabilityPolicy.READ, r.consent.policy())
        }
    }

    @Test
    fun `a saved choice that cannot be read counts as off, and one that cannot be saved is not granted`() = runTest {
        val unreadable = rig(interact = true, providing = true)
        unreadable.providing.failReads = true
        unreadable.consent.load()
        assertFalse(unreadable.consent.providingAllowed.value)
        assertSame(CapabilityPolicy.INTERACT, unreadable.consent.policy())

        val unwritable = rig(interact = true)
        unwritable.consent.load()
        unwritable.providing.failWrites = true
        assertFalse(unwritable.consent.setProviding(true))
        assertFalse(unwritable.consent.providingAllowed.value)
        assertSame(CapabilityPolicy.INTERACT, unwritable.consent.policy())
    }

    @Test
    fun `turning it off takes effect even when the saved choice cannot be written`() = runTest {
        val r = rig(interact = true, providing = true)
        r.consent.load()
        r.consent.setSessionProviding("s1", true)
        r.providing.failWrites = true

        assertFalse(r.consent.setProviding(false), "the choice was not saved")

        assertFalse(r.consent.providingAllowed.value)
        assertEquals(emptySet(), r.consent.providingSessions.wanted.value)
        assertSame(CapabilityPolicy.INTERACT, r.consent.policy())
    }

    // --- the entitlement and removal -----------------------------------------------------------------------------

    @Test
    fun `losing the entitlement turns it off and un-picks, and getting it back restores the saved yes but not the picks`() = runTest {
        val r = rig(interact = true, providing = true)
        r.consent.load()
        r.consent.setSessionProviding("s1", true)

        r.consent.revokeEntitlement()
        assertFalse(r.consent.providingAllowed.value)
        assertEquals(emptySet(), r.consent.providingSessions.wanted.value)
        assertTrue(r.providing.saved, "losing Pro is not the person taking their consent back")

        r.consent.restoreEntitlement()
        assertTrue(r.consent.providingAllowed.value)
        assertEquals(emptySet(), r.consent.providingSessions.wanted.value)
    }

    @Test
    fun `forgetting a host takes the saved choice and the picks away`() = runTest {
        val r = rig(interact = true, providing = true)
        r.consent.load()
        r.consent.setSessionProviding("s1", true)

        r.consent.forget()

        assertFalse(r.consent.providingAllowed.value)
        assertEquals(emptySet(), r.consent.providingSessions.wanted.value)
        assertFalse(r.providing.saved)
    }

    // --- picking a session ----------------------------------------------------------------------------------------

    @Test
    fun `a session can be picked only while it is on, and un-picking always works`() = runTest {
        val r = rig(interact = true)
        r.consent.load()

        assertFalse(r.consent.setSessionProviding("s1", true))
        assertEquals(emptySet(), r.consent.providingSessions.wanted.value)

        r.consent.setProviding(true)
        assertTrue(r.consent.setSessionProviding("s1", true))
        assertTrue(r.consent.setSessionProviding("s2", true))
        assertEquals(setOf("s1", "s2"), r.consent.providingSessions.wanted.value)

        assertTrue(r.consent.setSessionProviding("s1", false))
        assertEquals(setOf("s2"), r.consent.providingSessions.wanted.value)
        assertTrue(r.consent.setSessionProviding("never-picked", false))
    }

    @Test
    fun `turning it off un-picks every session at once`() = runTest {
        val r = rig(interact = true)
        r.consent.load()
        r.consent.setProviding(true)
        r.consent.setSessionProviding("s1", true)
        r.consent.setSessionProviding("s2", true)

        r.consent.setProviding(false)

        assertEquals(emptySet(), r.consent.providingSessions.wanted.value)
        assertFalse(r.consent.setSessionProviding("s1", true), "and none can be picked again until it is back on")
    }

    @Test
    fun `it is a choice of its own, looking after sessions does not need it and it does not need looking after sessions`() = runTest {
        val r = rig(interact = true, manage = true)
        r.consent.load()
        assertSame(CapabilityPolicy.MANAGE, r.consent.policy())
        r.consent.setProviding(true)
        r.consent.setManagement(false)
        assertEquals("INTERACT+PROVIDE", r.consent.policy().name)
        assertTrue(r.consent.providingAllowed.value)
    }
}
