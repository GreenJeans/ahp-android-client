package dev.ahpclient.push

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PushToggleTest {
    private fun off(
        connected: Boolean = true,
        offers: Boolean = true,
        allowed: Boolean = true,
        pro: Boolean = true,
        service: Boolean = true,
    ) = PushToggle.view(connected, on = false, hostOffers = offers, notificationsAllowed = allowed, proUnlocked = pro, pushServiceAvailable = service, status = null)

    @Test
    fun `off and able to turn on says what on would do`() {
        val view = off()
        assertTrue(view.enabled)
        assertFalse(view.checked)
        assertEquals(PushToggle.HINT_OFF, view.hint)
    }

    @Test
    fun `each reason it cannot be turned on is shown, with the switch disabled`() {
        mapOf(
            off(connected = false) to PushToggle.NEEDS_HOST,
            off(offers = false) to PushToggle.NEEDS_NEWER_HOST,
            off(allowed = false) to PushToggle.NEEDS_PERMISSION,
            off(pro = false) to PushToggle.NEEDS_PRO,
            off(service = false) to PushToggle.NO_PUSH_SERVICE,
        ).forEach { (view, reason) ->
            assertFalse(view.enabled, reason)
            assertEquals(reason, view.hint)
        }
        assertTrue("0.16" in PushToggle.NEEDS_NEWER_HOST)
    }

    @Test
    fun `the on copy states the audience and that a new push address pauses alerts until the next connection`() {
        assertTrue("every session of yours on this host" in PushToggle.HINT_ON)
        assertTrue("pause until the app next connects" in PushToggle.HINT_ON)
    }

    @Test
    fun `on, it can be turned off whatever else holds, and says where registration stands`() {
        fun on(status: PushStatus?, allowed: Boolean = true) =
            PushToggle.view(connected = true, on = true, hostOffers = false, notificationsAllowed = allowed, proUnlocked = false, pushServiceAvailable = false, status = status)
        assertTrue(on(PushStatus.Registered).enabled)
        assertEquals("Registered on this host.", on(PushStatus.Registered).status)
        assertEquals(PushToggle.NOT_ALLOWED, on(PushStatus.NotAllowedByHost).status)
        assertNull(on(PushStatus.NotAllowedByHost).copyable)
        val relay = on(PushStatus.RelayNotAllowed)
        assertEquals(PushToggle.RELAY_NOT_ALLOWED, relay.status)
        assertEquals("\"relayHosts\": [\"hostline-push-relay.greenjeans.workers.dev\"]", relay.copyable)
        assertEquals("boom", on(PushStatus.Failed("boom")).status)
        assertEquals(PushToggle.NEEDS_PERMISSION, on(null, allowed = false).hint)
    }

    @Test
    fun `iOS names Apple's push service and iOS Settings, and the on copy keeps the audience and the pause`() {
        fun view(on: Boolean, allowed: Boolean = true, service: Boolean = true, status: PushStatus? = null) = PushToggle.view(
            connected = true, on = on, hostOffers = true, notificationsAllowed = allowed, proUnlocked = true, pushServiceAvailable = service,
            status = status, words = PushToggle.IOS,
        )
        assertEquals(PushToggle.NEEDS_PERMISSION_IOS, view(on = false, allowed = false).hint)
        assertEquals(PushToggle.NO_PUSH_SERVICE_IOS, view(on = false, service = false).hint)
        assertEquals(PushToggle.NO_PUSH_SERVICE_IOS, view(on = true, status = PushStatus.NoPushService).status)
        assertEquals(PushToggle.HINT_ON_IOS, view(on = true).hint)
        assertTrue("APNs" in PushToggle.HINT_ON_IOS)
        assertTrue("every session of yours on this host" in PushToggle.HINT_ON_IOS)
        assertTrue("pause until the app next connects" in PushToggle.HINT_ON_IOS)
        assertFalse("Google" in PushToggle.HINT_ON_IOS || "Android" in PushToggle.NEEDS_PERMISSION_IOS)
        // Android's words are the default and unchanged.
        assertEquals(PushToggle.HINT_ON, PushToggle.view(true, true, true, true, true, true, null).hint)
    }
}
