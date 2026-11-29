package dev.ahpclient.state

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.AutomationCapabilities
import com.microsoft.agenthostprotocol.generated.RootState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The master switch's three-part hide gate, its connector-based relay rule, and what it shows. */
class MasterSwitchTest {
    private val automations = Ahp.json.decodeFromString(AutomationCapabilities.serializer(), "{}")

    private fun root(config: String?): RootState =
        Ahp.json.decodeFromString(RootState.serializer(), """{"agents":[]${config?.let { ""","config":$it""" }.orEmpty()}}""")

    private fun view(
        automations: AutomationCapabilities? = this.automations,
        root: RootState? = root(rootConfigJson()),
        transport: HostTransport = HostTransport.DIRECT,
        canManage: Boolean = true,
        pending: Boolean = false,
        relay: RelaySignals = RelaySignals(),
        relayWritesProven: Boolean = MasterSwitch.RELAY_WRITES_PROVEN,
    ) = MasterSwitch.view(automations, root, transport, canManage, pending, relay, relayWritesProven)

    @Test
    fun `shown and writable on a direct connection when every gate and local condition holds`() {
        assertEquals(MasterSwitchView.Shown(on = false, writable = true, block = null), view())
    }

    // The three-part hide gate, each leg on its own, on both kinds of connection.

    @Test
    fun `hidden when initialize reported no automations`() {
        HostTransport.entries.forEach { transport ->
            assertEquals(MasterSwitchView.Hidden, view(automations = null, transport = transport), "$transport")
        }
    }

    @Test
    fun `hidden when the root state carries no config, or there is no root state yet`() {
        HostTransport.entries.forEach { transport ->
            assertEquals(MasterSwitchView.Hidden, view(root = root(null), transport = transport), "$transport")
            assertEquals(MasterSwitchView.Hidden, view(root = null, transport = transport), "$transport")
        }
    }

    @Test
    fun `hidden when the schema lacks automationsEnabled, even when the values map has it`() {
        val valueOnly = root(rootConfigJson(withKey = false, extraValues = """"automationsEnabled":true"""))
        HostTransport.entries.forEach { transport ->
            assertEquals(MasterSwitchView.Hidden, view(root = valueOnly, transport = transport), "$transport")
        }
    }

    @Test
    fun `shown when the schema has the key but the value is absent, reading as off`() {
        val fresh = root(rootConfigJson(value = null, extraValues = ""))
        assertEquals(MasterSwitchView.Shown(on = false, writable = true, block = null), view(root = fresh))
    }

    @Test
    fun `an empty automations capability still counts as present`() {
        assertIs<MasterSwitchView.Shown>(view(automations = automations))
    }

    @Test
    fun `shows what the host holds`() {
        assertTrue(assertIs<MasterSwitchView.Shown>(view(root = root(rootConfigJson(value = true)))).on)
        assertFalse(assertIs<MasterSwitchView.Shown>(view(root = root(rootConfigJson(value = false)))).on)
    }

    // Relay: by connector, read-only display, and the authenticated/active inputs gate only the relay branch.

    @Test
    fun `relay writes are not proven in this build`() {
        assertFalse(MasterSwitch.RELAY_WRITES_PROVEN)
    }

    @Test
    fun `a tunnel connection shows the switch disabled with the read-only over relay reason`() {
        val shown = assertIs<MasterSwitchView.Shown>(view(transport = HostTransport.RELAY, root = root(rootConfigJson(value = true))))
        assertTrue(shown.on)
        assertFalse(shown.writable)
        assertEquals(MasterSwitchBlock.RELAY_READ_ONLY, shown.block)
        assertTrue(MasterSwitchMessages.reason(shown.block)!!.contains("Read-only over relay"))
    }

    @Test
    fun `pinned - a direct connection with authenticated false is still writable when the local conditions hold`() {
        val shown = assertIs<MasterSwitchView.Shown>(view(transport = HostTransport.DIRECT, relay = RelaySignals(authenticated = false, active = false)))
        assertTrue(shown.writable)
        assertEquals(null, shown.block)
    }

    @Test
    fun `pinned - a tunnel connection with RELAY_WRITES_PROVEN true but authenticated or active false is still read-only`() {
        listOf(RelaySignals(false, false), RelaySignals(true, false), RelaySignals(false, true)).forEach { signals ->
            val shown = assertIs<MasterSwitchView.Shown>(view(transport = HostTransport.RELAY, relay = signals, relayWritesProven = true))
            assertFalse(shown.writable, "$signals")
            assertEquals(MasterSwitchBlock.RELAY_READ_ONLY, shown.block, "$signals")
        }
    }

    @Test
    fun `flipping the constant alone never enables relay writes, and the signals alone do not either`() {
        assertFalse(assertIs<MasterSwitchView.Shown>(view(transport = HostTransport.RELAY, relayWritesProven = true)).writable)
        assertFalse(assertIs<MasterSwitchView.Shown>(view(transport = HostTransport.RELAY, relay = RelaySignals(true, true), relayWritesProven = false)).writable)
    }

    @Test
    fun `a cleared relay still needs the local conditions`() {
        val cleared = RelaySignals(authenticated = true, active = true)
        assertTrue(assertIs<MasterSwitchView.Shown>(view(transport = HostTransport.RELAY, relay = cleared, relayWritesProven = true)).writable)
        assertFalse(assertIs<MasterSwitchView.Shown>(view(transport = HostTransport.RELAY, relay = cleared, relayWritesProven = true, canManage = false)).writable)
    }

    // Local writeability: MANAGE + allowlisted + not readOnly; and never while a write is pending.

    @Test
    fun `not writable without the manage tier`() {
        val shown = assertIs<MasterSwitchView.Shown>(view(canManage = false))
        assertFalse(shown.writable)
        assertEquals(MasterSwitchBlock.NEEDS_MANAGE, shown.block)
    }

    @Test
    fun `not writable when the host marks the key readOnly`() {
        val shown = assertIs<MasterSwitchView.Shown>(view(root = root(rootConfigJson(value = true, readOnly = true))))
        assertFalse(shown.writable)
        assertEquals(MasterSwitchBlock.HOST_READ_ONLY, shown.block)
        assertTrue(shown.on)
    }

    @Test
    fun `disabled while a write or its recovery is pending`() {
        val shown = assertIs<MasterSwitchView.Shown>(view(pending = true))
        assertFalse(shown.writable)
        assertEquals(MasterSwitchBlock.PENDING, shown.block)
    }

    @Test
    fun `a rejection or a timeout is said, never silent`() {
        val rejected = MasterSwitchMessages.describe(RootWriteResult.Unconfirmed(DispatchOutcome.Rejected("read-only")))!!
        assertTrue(rejected.contains("rejected") && rejected.contains("read-only"), rejected)
        assertTrue(MasterSwitchMessages.describe(RootWriteResult.Unconfirmed(DispatchOutcome.NoReply))!!.contains("timeout"))
        assertTrue(MasterSwitchMessages.describe(RootWriteResult.Unconfirmed(DispatchOutcome.Interrupted))!!.contains("timeout"))
        assertEquals(null, MasterSwitchMessages.describe(RootWriteResult.Done))
    }
}
