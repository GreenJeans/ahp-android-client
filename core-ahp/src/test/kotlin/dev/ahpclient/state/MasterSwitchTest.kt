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
        connection: ConnState = ConnState.Online,
        canManage: Boolean = true,
        pending: Boolean = false,
        relay: RelaySignals = RelaySignals(),
        relayWritesProven: Boolean = MasterSwitch.RELAY_WRITES_PROVEN,
    ) = MasterSwitch.view(automations, root, transport, connection, canManage, pending, relay, relayWritesProven)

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
        // The manage tier is the separate "Look after sessions" consent, not "Act for me": the reason names the switch that unlocks it.
        val reason = MasterSwitchMessages.reason(shown.block)!!
        assertTrue(reason.contains("Look after sessions"), reason)
        assertFalse(reason.contains("Act for me"), reason)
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

    // Fix list item 2: a key the host types as anything but boolean is never writable, and never prompts.

    private fun typed(type: String) = root("""{"schema":{"type":"object","properties":{"automationsEnabled":{"type":"$type","title":"Automations"}}},"values":{"automationsEnabled":true}}""")

    @Test
    fun `a non-boolean schema for the key gives no writable switch and no confirm prompt`() {
        listOf("string", "number", "integer", "object", "array").forEach { type ->
            val view = view(root = typed(type))
            val shown = assertIs<MasterSwitchView.Shown>(view, type)
            assertFalse(shown.writable, type)
            assertEquals(MasterSwitchBlock.UNSUPPORTED_TYPE, shown.block, type)
            assertEquals(null, MasterSwitch.prompt(view, "direct:h", "Laptop", true), type)
            assertEquals(null, MasterSwitch.prompt(view, "direct:h", "Laptop", false), type)
        }
    }

    // Fix list item 3: a connection that is down says so, never "Turn on Act for me".

    @Test
    fun `reconnecting, waiting for a network, or stopped shows connection-unavailable, never NEEDS_MANAGE`() {
        listOf(ConnState.Reconnecting(1, null), ConnState.Connecting, ConnState.WaitingForNetwork, ConnState.Stopped, ConnState.Failed(Exception("x"))).forEach { state ->
            // The tier reads as none while offline, which is exactly when the wrong reason used to show.
            val shown = assertIs<MasterSwitchView.Shown>(view(connection = state, canManage = false), "$state")
            assertEquals(MasterSwitchBlock.CONNECTION_UNAVAILABLE, shown.block, "$state")
            assertFalse(shown.writable)
            assertTrue(MasterSwitchMessages.reason(shown.block)!!.contains("Not connected"))
            assertEquals(null, MasterSwitch.prompt(view(connection = state, canManage = false), "direct:h", "Laptop", true))
        }
    }

    // Fix list item 5: the host-wide confirm is the only way to a write.

    @Test
    fun `a writable switch prompts a confirm naming the host, saying running runs finish, and yields a confirmation for that host`() {
        val off = MasterSwitch.prompt(view(root = root(rootConfigJson(value = true))), "direct:h", "Laptop", false)!!
        assertEquals("Turn off automations on Laptop?", off.title)
        assertTrue(off.body.contains("Runs already going will finish"), off.body)
        assertTrue(off.body.contains("whole host"), off.body)
        val confirmation = off.confirm()
        assertEquals("direct:h", confirmation.hostId)
        assertEquals(false, confirmation.enabled)

        val on = MasterSwitch.prompt(view(), "direct:h", "Laptop", true)!!
        assertEquals("Turn on automations on Laptop?", on.title)
        assertEquals(true, on.confirm().enabled)
    }

    @Test
    fun `no prompt when hidden, not writable, or already showing the value asked for`() {
        assertEquals(null, MasterSwitch.prompt(MasterSwitchView.Hidden, "direct:h", "Laptop", true))
        assertEquals(null, MasterSwitch.prompt(view(transport = HostTransport.RELAY), "t", "Tunnel", true))
        assertEquals(null, MasterSwitch.prompt(view(canManage = false), "direct:h", "Laptop", true))
        assertEquals(null, MasterSwitch.prompt(view(pending = true), "direct:h", "Laptop", true))
        assertEquals(null, MasterSwitch.prompt(view(root = root(rootConfigJson(value = true, readOnly = true))), "direct:h", "Laptop", false))
        assertEquals(null, MasterSwitch.prompt(view(root = root(rootConfigJson(value = true))), "direct:h", "Laptop", true))
    }
}
