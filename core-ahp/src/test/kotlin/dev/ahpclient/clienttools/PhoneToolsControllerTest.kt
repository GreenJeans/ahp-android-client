package dev.ahpclient.clienttools

import dev.ahpclient.phone.DeviceKeyException
import dev.ahpclient.phone.DeviceKeyStatus
import dev.ahpclient.phone.PairingInfo
import dev.ahpclient.phone.PhonePairing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

class PhoneToolsControllerTest {
    private class FakePairing : PhonePairing {
        var status = DeviceKeyStatus.MISSING
        var onCreate: () -> Unit = { status = DeviceKeyStatus.READY }
        val info = PairingInfo("0123456789abcdef0123456789abcdef", "0123 4567 89AB CDEF 0123 4567 89AB CDEF", "QUJD")
        var created = 0

        override fun status() = status

        override fun pairingInfo(): PairingInfo? = if (status == DeviceKeyStatus.READY) info else null

        override fun createKey(): ByteArray {
            created++
            onCreate()
            return byteArrayOf(1)
        }
    }

    private fun TestScope.controller(pairing: FakePairing) =
        PhoneToolsController(PhonePresence(nowMillis = { 1 }), DecisionInbox(), pairing, keyWork = StandardTestDispatcher(testScheduler))

    @Test
    fun `nothing is known about the key until it has been read`() = runTest {
        val c = controller(FakePairing())

        assertNull(c.pairingView.value)
    }

    @Test
    fun `reading shows a missing key with nothing to pair, and a ready one with what to pair`() = runTest {
        val pairing = FakePairing()
        val c = controller(pairing)

        c.refreshPairing()
        assertEquals(PhoneToolsController.PairingView(DeviceKeyStatus.MISSING, null), c.pairingView.value)

        pairing.status = DeviceKeyStatus.READY
        c.refreshPairing()
        assertEquals(PhoneToolsController.PairingView(DeviceKeyStatus.READY, pairing.info), c.pairingView.value)
    }

    @Test
    fun `a lost key and an unsupported phone show no key to pair`() = runTest {
        val pairing = FakePairing()
        val c = controller(pairing)

        for (status in listOf(DeviceKeyStatus.INVALIDATED, DeviceKeyStatus.UNSUPPORTED)) {
            pairing.status = status
            c.refreshPairing()
            assertEquals(PhoneToolsController.PairingView(status, null), c.pairingView.value)
        }
    }

    @Test
    fun `making a key shows the new one and clears an earlier complaint`() = runTest {
        val pairing = FakePairing().apply { onCreate = { throw DeviceKeyException("is a screen lock set?") } }
        val c = controller(pairing)
        c.createKey()
        assertEquals("is a screen lock set?", c.pairingView.value!!.error)

        pairing.onCreate = { pairing.status = DeviceKeyStatus.READY }
        c.createKey()

        assertEquals(PhoneToolsController.PairingView(DeviceKeyStatus.READY, pairing.info, null), c.pairingView.value)
        assertEquals(2, pairing.created)
    }

    @Test
    fun `a phone that cannot make the key says why, in words for the screen`() = runTest {
        val noLock = FakePairing().apply { onCreate = { throw DeviceKeyException("the phone could not make a decision key (KeyStoreException); is a screen lock set?") } }
        val c = controller(noLock)
        c.createKey()
        assertTrue(c.pairingView.value!!.error!!.contains("screen lock"))
        assertEquals(DeviceKeyStatus.MISSING, c.pairingView.value!!.status)

        val old = FakePairing().apply { status = DeviceKeyStatus.UNSUPPORTED; onCreate = { throw IllegalStateException("android 11") } }
        val c2 = controller(old)
        c2.createKey()
        assertEquals(PhoneToolsController.NEEDS_ANDROID_11, c2.pairingView.value!!.error)

        val odd = FakePairing().apply { onCreate = { throw RuntimeException("boom") } }
        val c3 = controller(odd)
        c3.createKey()
        assertEquals(PhoneToolsController.COULD_NOT_MAKE, c3.pairingView.value!!.error)
    }

    @Test
    fun `a cancelled attempt is cancelled, not reported as a failed key`() = runTest {
        val c = controller(FakePairing().apply { onCreate = { throw CancellationException("stop") } })

        assertFailsWith<CancellationException> { c.createKey() }
        assertNull(c.pairingView.value)
    }

    @Test
    fun `presence is set through to the person's statement`() = runTest {
        val c = controller(FakePairing())

        assertTrue(c.setPresence(Presence.AWAY))

        assertEquals(Presence.AWAY, c.presence.reading.value.state)
    }
}
