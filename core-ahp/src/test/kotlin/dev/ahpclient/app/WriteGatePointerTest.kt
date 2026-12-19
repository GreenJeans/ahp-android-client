package dev.ahpclient.app

import dev.ahpclient.app.WriteGatePointer.Control
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WriteGatePointerTest {
    @Test
    fun `nothing is pointed at while the connection can act, whatever the consent says`() {
        WriteGate.entries.forEach { assertNull(WriteGatePointer.shown(it, canInteract = true)) }
        assertNull(WriteGatePointer.shown(null, canInteract = true))
    }

    @Test
    fun `nothing is pointed at when no gate withholds acting, even on a read connection`() {
        assertNull(WriteGatePointer.shown(null, canInteract = false))
    }

    @Test
    fun `a read connection points at the gate the consent named`() {
        WriteGate.entries.forEach { assertEquals(it, WriteGatePointer.shown(it, canInteract = false)) }
    }

    @Test
    fun `consent off names Act for me and where it is`() {
        assertEquals("Sending is off for this host. Turn on Act for me in Settings › Permissions.", WriteGatePointer.text(WriteGate.CONSENT_OFF, Control.SEND))
        assertEquals("Approve and deny are off for this host. Turn on Act for me in Settings › Permissions.", WriteGatePointer.text(WriteGate.CONSENT_OFF, Control.APPROVE))
        assertEquals("Answering is off for this host. Turn on Act for me in Settings › Permissions.", WriteGatePointer.text(WriteGate.CONSENT_OFF, Control.ANSWER))
    }

    @Test
    fun `Pro locked names Pro and where it unlocks`() {
        assertEquals("Sending needs Pro. Unlock it in Settings.", WriteGatePointer.text(WriteGate.PRO_LOCKED, Control.SEND))
        assertEquals("Approve and deny need Pro. Unlock it in Settings.", WriteGatePointer.text(WriteGate.PRO_LOCKED, Control.APPROVE))
    }

    @Test
    fun `an unsupported phone says it is the phone, not a setting`() {
        Control.entries.forEach { assertTrue(WriteGatePointer.text(WriteGate.UNSUPPORTED, it).contains("on this phone")) }
    }
}
