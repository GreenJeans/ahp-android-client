package dev.ahpclient.push

import com.microsoft.agenthostprotocol.generated.Implementation
import dev.ahpclient.ahp.CapabilityPolicy
import dev.ahpclient.app.ConnectedHost
import dev.ahpclient.app.HostRef
import dev.ahpclient.app.PushArrivals
import dev.ahpclient.direct.DirectHost
import dev.ahpclient.platform.IOException
import dev.ahpclient.platform.Instant
import dev.ahpclient.platform.instantOfEpochMilli
import dev.ahpclient.state.Backoff
import dev.ahpclient.state.ConnState
import dev.ahpclient.state.HostScript
import dev.ahpclient.state.HostSession
import dev.ahpclient.state.ScriptedConnector
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class MemoryArrivals : PushArrivalStore {
    override val last = MutableStateFlow<Map<String, Instant>>(emptyMap())
    var broken = false

    override suspend fun record(hostId: String, at: Instant) {
        last.value += hostId to at
    }

    override suspend fun forget(hostId: String) {
        if (broken) throw IOException("full")
        last.value -= hostId
    }
}

/** Push registration across a real [HostSession]'s connections: the consent folded into each connection's policy, and what follows. */
@OptIn(ExperimentalCoroutinesApi::class)
class PushCoordinatorTest {
    private val info = Implementation(name = "ahp-android-client-test", version = "0.0.1")
    private val hostId = "direct:h1"
    private val manifest = """{"ahpd.resourceProviders":{"push":{"manifest":{"oneOf":[{"properties":{"transport":{"enum":["webpush"]}}}]}}}}"""
    private val host = FakePushHost()
    private val keyring = MemoryKeyring()
    private val relay = FakeRelay()
    private val installs = InMemoryPushInstallStore()
    private var pro = true
    private var lastOffCalls = 0
    private val arrivals = MemoryArrivals()
    private val forgotten = mutableListOf<String>()

    /** The phone's push token; deleting it (as FCM does) makes the next read a fresh one. */
    private var fcmToken = "fcm-token"

    private class Rig(val connector: ScriptedConnector, val session: HostSession, val coordinator: PushCoordinator) {
        fun pushFrames(): List<String> = connector.sockets.flatMap { socket ->
            socket.sent.mapNotNull { frame ->
                val method = frame["method"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val params = frame["params"]?.toString().orEmpty()
                method.takeIf { it.startsWith("x-ahpd/push") || "push:" in params || "x-ahpd-push" in params }
            }
        }
    }

    private fun script(meta: String? = manifest) = HostScript(
        initializeMeta = meta,
        onOther = { method, id, params -> host.reply(method, id, params) },
        onResourceRead = { id, params -> host.reply("resourceRead", id, params) },
    )

    private fun TestScope.rig(vararg scripts: HostScript): Rig {
        lateinit var coordinator: PushCoordinator
        val connector = ScriptedConnector(*scripts, policyFor = { CapabilityPolicy.READ.withPush(coordinator.grantFor(hostId)) })
        val session = HostSession(connector, backgroundScope, info, Backoff(), "client-1")
        coordinator = PushCoordinator(installs, PushRegistrar(keyring, relay, { fcmToken }), "android", { pro }, backgroundScope, isDirect = { it.startsWith("direct:") }, onLastOff = { lastOffCalls++; fcmToken = "fcm-token-$lastOffCalls" }, arrivalStore = arrivals, onForgotten = { forgotten += it })
        coordinator.attach(MutableStateFlow(listOf(ConnectedHost(HostRef.Direct(DirectHost(hostId, "Desk", "ws://desk:9187")), session))))
        return Rig(connector, session, coordinator)
    }

    private suspend fun Rig.online(connection: Int) = withTimeout(60_000) {
        session.connection.first { it == ConnState.Online && connector.sockets.size == connection }
    }

    private fun TestScope.settle() {
        repeat(5) {
            advanceTimeBy(50)
            runCurrent()
        }
    }

    @Test
    fun `with Notifications off nothing push-related is ever sent`() = runTest {
        val rig = rig(script())
        rig.session.start()
        rig.online(1)
        settle()
        assertTrue(rig.pushFrames().isEmpty())
        assertNull(rig.coordinator.grantFor(hostId))
        assertTrue(host.puts.isEmpty())
        rig.session.stop()
    }

    @Test
    fun `turning it on reconnects and registers, and turning it off takes the device back on the granted connection and reconnects without`() = runTest {
        val rig = rig(script(), script(), script())
        rig.session.start()
        rig.online(1)
        assertTrue(rig.coordinator.setEnabled(hostId, true, rig.session))
        rig.online(2)
        withTimeout(60_000) { rig.coordinator.status.first { it[hostId] == PushStatus.Registered } }
        val ownId = assertNotNull(installs.load()[hostId])
        assertEquals(listOf(ownId), host.puts.map { it["id"]!!.jsonPrimitive.content })
        assertNotNull(keyring.keys[hostId])

        assertTrue(rig.coordinator.setEnabled(hostId, false, rig.session))
        assertEquals(listOf(ownId), host.removes)
        assertTrue(keyring.keys.isEmpty())
        assertFalse(installs.load().containsKey(hostId))
        rig.online(3)
        settle()
        // The third connection was made without the grant, and sent nothing push-related.
        assertTrue(rig.connector.sockets[2].sent.none { "push" in it.toString() })
        assertEquals(PushStatus.Off, rig.coordinator.status.value[hostId])
        rig.session.stop()
    }

    @Test
    fun `a host that dropped this install gets it put again at the next connection`() = runTest {
        val rig = rig(script(), script())
        installs.save(hostId, "kept-install-id")
        rig.coordinator.load()
        rig.session.start()
        rig.online(1)
        withTimeout(60_000) { rig.coordinator.status.first { it[hostId] == PushStatus.Registered } }
        host.devices.clear()
        rig.session.restart()
        rig.online(2)
        withTimeout(60_000) { rig.coordinator.status.first { it[hostId] == PushStatus.Registered } }
        settle()
        assertEquals(listOf("kept-install-id", "kept-install-id"), host.puts.map { it["id"]!!.jsonPrimitive.content })
        assertEquals(1, relay.calls.size)
        rig.session.stop()
    }

    @Test
    fun `a host without the push manifest is told apart and sent nothing`() = runTest {
        val rig = rig(script(meta = null))
        installs.save(hostId, "kept-install-id")
        rig.coordinator.load()
        rig.session.start()
        rig.online(1)
        withTimeout(60_000) { rig.coordinator.status.first { it[hostId] == PushStatus.HostTooOld } }
        assertTrue(rig.pushFrames().isEmpty())
        rig.session.stop()
    }

    @Test
    fun `Pro lapsing takes the device back and reconnects without the grant, keeping the consent`() = runTest {
        val rig = rig(script(), script())
        installs.save(hostId, "kept-install-id")
        rig.coordinator.load()
        rig.session.start()
        rig.online(1)
        withTimeout(60_000) { rig.coordinator.status.first { it[hostId] == PushStatus.Registered } }
        val live = listOf(ConnectedHost(HostRef.Direct(DirectHost(hostId, "Desk", "ws://desk:9187")), rig.session))
        // As the controller calls it: removed while Pro still holds, reconnected only once it is off.
        rig.coordinator.proLapsed(live)
        assertEquals(listOf("kept-install-id"), host.removes)
        assertEquals(1, rig.connector.sockets.size)
        pro = false
        rig.coordinator.afterProLapsed(live)
        assertNull(rig.coordinator.grantFor(hostId))
        assertTrue(rig.coordinator.isOn(hostId))
        rig.online(2)
        settle()
        assertTrue(rig.connector.sockets[1].sent.none { "push" in it.toString() })
        // Turning it on again is refused without Pro.
        assertFalse(rig.coordinator.setEnabled("direct:other", true, null))
        rig.session.stop()
    }

    @Test
    fun `removing a host takes the device back and forgets its consent and keys, and sign-out forgets only tunnel hosts`() = runTest {
        val rig = rig(script())
        installs.save(hostId, "kept-install-id")
        installs.save("tunnel-1", "tunnel-install")
        rig.coordinator.load()
        rig.session.start()
        rig.online(1)
        withTimeout(60_000) { rig.coordinator.status.first { it[hostId] == PushStatus.Registered } }
        rig.coordinator.signedOut(emptyList())
        assertEquals(setOf(hostId), installs.load().keys)
        rig.coordinator.hostRemoved(hostId, rig.session)
        assertEquals(listOf("kept-install-id"), host.removes)
        assertTrue(installs.load().isEmpty())
        assertTrue(keyring.keys.isEmpty())
        rig.session.stop()
    }

    @Test
    fun `the push token is deleted when Pro lapses with a host on, and when the last host's Notifications go off, not before`() = runTest {
        val rig = rig(script(), script(), script())
        installs.save(hostId, "kept-install-id")
        installs.save("direct:h2", "second-install")
        installs.save("tunnel-1", "tunnel-install")
        rig.coordinator.load()
        rig.session.start()
        rig.online(1)
        withTimeout(60_000) { rig.coordinator.status.first { it[hostId] == PushStatus.Registered } }
        val live = listOf(ConnectedHost(HostRef.Direct(DirectHost(hostId, "Desk", "ws://desk:9187")), rig.session))
        rig.coordinator.proLapsed(live)
        pro = false
        rig.coordinator.afterProLapsed(live)
        assertEquals(1, lastOffCalls, "Pro lapsing keeps the consents but stops delivery at the token")
        assertTrue(rig.coordinator.isOn(hostId))
        pro = true
        rig.coordinator.setEnabled("direct:h2", false, null)
        assertEquals(1, lastOffCalls, "another host still has Notifications on")
        rig.coordinator.signedOut(emptyList())
        assertEquals(1, lastOffCalls, "a direct host still has Notifications on")
        rig.coordinator.hostRemoved(hostId, null)
        assertEquals(2, lastOffCalls)
        // Nothing left on: a further turn-off of a host that was not on does not delete again, nor does Pro lapsing with none on.
        rig.coordinator.setEnabled(hostId, false, null)
        rig.coordinator.signedOut(emptyList())
        rig.coordinator.afterProLapsed(emptyList())
        assertEquals(2, lastOffCalls)
        rig.session.stop()
    }

    @Test
    fun `turning the last host off by its switch deletes the push token`() = runTest {
        val rig = rig(script(), script())
        installs.save(hostId, "kept-install-id")
        rig.coordinator.load()
        rig.session.start()
        rig.online(1)
        withTimeout(60_000) { rig.coordinator.status.first { it[hostId] == PushStatus.Registered } }
        rig.coordinator.setEnabled(hostId, false, rig.session)
        assertEquals(1, lastOffCalls)
        rig.session.stop()
    }

    @Test
    fun `a registration still in flight when Pro lapses does not report itself registered`() = runTest {
        val rig = rig(script())
        installs.save(hostId, "kept-install-id")
        rig.coordinator.load()
        relay.gate = kotlinx.coroutines.CompletableDeferred()
        rig.session.start()
        rig.online(1)
        withTimeout(60_000) { rig.coordinator.status.first { it[hostId] == PushStatus.Working } }
        settle()
        pro = false
        relay.gate!!.complete(Unit)
        settle()
        assertEquals(PushStatus.Working, rig.coordinator.status.value[hostId])
        rig.session.stop()
    }

    @Test
    fun `after a lapse deleted the token, Pro returning puts a fresh token's endpoint on the host`() = runTest {
        val rig = rig(script(), script(), script())
        installs.save(hostId, "kept-install-id")
        rig.coordinator.load()
        rig.session.start()
        rig.online(1)
        withTimeout(60_000) { rig.coordinator.status.first { it[hostId] == PushStatus.Registered } }
        val live = listOf(ConnectedHost(HostRef.Direct(DirectHost(hostId, "Desk", "ws://desk:9187")), rig.session))
        rig.coordinator.proLapsed(live)
        pro = false
        rig.coordinator.afterProLapsed(live)
        assertEquals(1, lastOffCalls)
        assertEquals(listOf("kept-install-id"), host.removes)
        rig.online(2)
        settle()
        pro = true
        rig.coordinator.proRestored(live)
        rig.online(3)
        withTimeout(60_000) { rig.coordinator.status.first { it[hostId] == PushStatus.Registered } }
        settle()
        // The relay was asked again with the fresh token, and the host was put that new endpoint.
        assertEquals(listOf("fcm-token", "fcm-token-1"), relay.calls.map { it.second })
        assertEquals(2, host.puts.size)
        assertEquals("${dev.ahpclient.ahp.PushProtocol.RELAY_ORIGIN}/e/endpoint-2", host.puts.last()["record"]!!.jsonObject["endpoint"]!!.jsonPrimitive.content)
        assertEquals("kept-install-id", host.puts.last()["id"]!!.jsonPrimitive.content)
        rig.session.stop()
    }

    @Test
    fun `when a push last arrived is kept while Notifications are on and dropped when they go off or the host goes`() = runTest {
        val rig = rig(script(), script(), script())
        val at = instantOfEpochMilli(1_700_000_000_000)
        rig.session.start()
        rig.online(1)
        assertTrue(rig.coordinator.setEnabled(hostId, true, rig.session))
        rig.online(2)
        arrivals.record(hostId, at)
        assertEquals(PushArrivals.Recorded(mapOf(hostId to at)), rig.coordinator.arrivals.first())

        rig.coordinator.setEnabled(hostId, false, rig.session)
        assertEquals(PushArrivals.Recorded(), rig.coordinator.arrivals.first())
        assertTrue(forgotten.isEmpty(), "turning push off is not leaving the host")

        arrivals.record(hostId, at)
        rig.coordinator.hostRemoved(hostId, null)
        assertEquals(PushArrivals.Recorded(), rig.coordinator.arrivals.first())
        assertEquals(listOf(hostId), forgotten)
    }

    @Test
    fun `an arrival that cannot be dropped does not stop the switch going off`() = runTest {
        val rig = rig(script(), script(), script())
        rig.session.start()
        rig.online(1)
        rig.coordinator.setEnabled(hostId, true, rig.session)
        rig.online(2)
        arrivals.broken = true

        assertTrue(rig.coordinator.setEnabled(hostId, false, rig.session))
        assertFalse(rig.coordinator.isOn(hostId))
    }

    @Test
    fun `a platform that cannot record arrivals says so rather than that none came`() = runTest {
        val coordinator = PushCoordinator(installs, PushRegistrar(keyring, relay, { fcmToken }), "ios", { pro }, backgroundScope)

        assertEquals(PushArrivals.NotRecorded, coordinator.arrivals.first())
    }
}
