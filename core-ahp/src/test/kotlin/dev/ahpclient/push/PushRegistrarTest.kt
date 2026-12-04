package dev.ahpclient.push

import dev.ahpclient.ahp.AhpConnection
import dev.ahpclient.ahp.CapabilityPolicy
import dev.ahpclient.ahp.FakeSocket
import dev.ahpclient.ahp.PushGrant
import dev.ahpclient.ahp.PushProtocol
import dev.ahpclient.ahp.error
import dev.ahpclient.ahp.result
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A host running `@ahpd/push` 0.16, as far as this app talks to it: the devices channel, `push://vapid`, put and remove. */
internal class FakePushHost(
    val devices: MutableSet<String> = mutableSetOf(),
    var vapid: String = "BHostVapidKey0123456789-_",
    /** What the next put answers instead of `{}`: a JSON-RPC error code and message. */
    var putRefusal: Pair<Int, String>? = null,
    var subscribeAtTop: Boolean = false,
) {
    val puts = mutableListOf<JsonObject>()
    val removes = mutableListOf<String>()

    fun reply(method: String, id: Long?, params: JsonObject): String? = when (method) {
        "subscribe" -> {
            val records = devices.joinToString(",") { """{"id":"$it","record":{"platform":"android","transport":"webpush","audience":"person"}}""" }
            if (subscribeAtTop) result(id, """{"records":[$records]}""")
            else result(id, """{"snapshot":{"resource":"x-ahpd-push://","fromSeq":1,"state":{"records":[$records]}}}""")
        }
        "resourceRead" -> result(id, """{"data":"{\"publicKey\":\"$vapid\"}","encoding":"utf-8","contentType":"application/json"}""")
        PushProtocol.PUT -> putRefusal?.let { (code, message) -> error(id, code, message) } ?: run {
            puts += params
            devices += params["id"]!!.jsonPrimitive.content
            result(id, "{}")
        }
        PushProtocol.REMOVE -> {
            val gone = params["id"]!!.jsonPrimitive.content
            removes += gone
            if (devices.remove(gone)) result(id, "{}") else error(id, -32008, "push://devices/$gone is not there")
        }
        else -> null
    }
}

internal class MemoryKeyring : PushKeyring {
    val keys = HashMap<String, PushPublicKeys>()
    val bindings = HashMap<String, PushBinding>()
    var made = 0

    override suspend fun publicKeys(hostId: String): PushPublicKeys = keys.getOrPut(hostId) {
        made++
        val generated = WebPushCrypto.generate()
        PushPublicKeys(generated.p256dh, generated.auth)
    }

    override suspend fun binding(hostId: String): PushBinding? = bindings[hostId]

    override suspend fun setBinding(hostId: String, binding: PushBinding) {
        bindings[hostId] = binding
    }

    override suspend fun wipe(hostId: String) {
        keys.remove(hostId)
        bindings.remove(hostId)
    }

    override suspend fun hostIds(): Set<String> = keys.keys
}

internal class FakeRelay : PushRelay {
    val calls = mutableListOf<Triple<String, String, String>>()
    var fail: String? = null

    /** When set, a subscribe waits for it: a registration held in flight. */
    var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override suspend fun subscribe(platform: String, token: String, hostVapidPublicKey: String): String {
        gate?.await()
        fail?.let { throw PushRelayException(it) }
        calls += Triple(platform, token, hostVapidPublicKey)
        return "${PushProtocol.RELAY_ORIGIN}/e/endpoint-${calls.size}"
    }
}

/** The push calls over a real [AhpConnection] to [FakePushHost]: every call passes the connection's policy, as in the app. */
internal class ConnectionLink(private val connection: AhpConnection, override val offersWebPush: Boolean) : PushHostLink {
    override val grant: PushGrant? get() = connection.pushGrant
    override suspend fun vapidKey(): String = connection.readPushVapidKey()
    override suspend fun devices(): Set<String> = connection.subscribePushDevices()
    override suspend fun put(id: String, record: JsonObject) = connection.pushPut(id, record)
    override suspend fun remove(id: String) = connection.pushRemove(id)
}

@OptIn(ExperimentalCoroutinesApi::class)
class PushRegistrarTest {
    private val ownId = "11111111-2222-4333-8444-555555555555"
    private val grant = PushGrant(ownId, "android")
    private val keyring = MemoryKeyring()
    private val relay = FakeRelay()
    private var token: String? = "fcm-token-1"
    private val registrar = PushRegistrar(keyring, relay, { token }, lang = { "pt-BR" })

    private fun TestScope.link(host: FakePushHost, offers: Boolean = true, policy: CapabilityPolicy = CapabilityPolicy.READ.withPush(grant)): Pair<ConnectionLink, FakeSocket> {
        val socket = FakeSocket(host::reply)
        return ConnectionLink(AhpConnection(socket, backgroundScope, policy, clientId = "c1"), offers) to socket
    }

    @Test
    fun `a host without the transport manifest is told apart, and nothing is sent to it`() = runTest {
        val host = FakePushHost()
        val (link, socket) = link(host, offers = false)
        assertEquals(PushStatus.HostTooOld, registrar.ensure("h1", link))
        assertTrue(socket.sent.isEmpty())
        assertTrue(relay.calls.isEmpty())
    }

    @Test
    fun `a connection made without the consent registers nothing`() = runTest {
        val host = FakePushHost()
        val (link, socket) = link(host, policy = CapabilityPolicy.MANAGE)
        assertEquals(PushStatus.Off, registrar.ensure("h1", link))
        assertTrue(socket.sent.isEmpty())
    }

    @Test
    fun `first registration reads the host key, asks the relay and puts this install's record`() = runTest {
        val host = FakePushHost()
        val (link, socket) = link(host)
        assertEquals(PushStatus.Registered, registrar.ensure("h1", link))
        assertEquals(listOf("subscribe", "resourceRead", PushProtocol.PUT), socket.sentMethods)
        assertEquals(listOf(Triple("android", "fcm-token-1", host.vapid)), relay.calls)
        val put = host.puts.single()
        assertEquals(setOf("channel", "id", "record"), put.keys)
        assertEquals(ownId, put["id"]!!.jsonPrimitive.content)
        val record = put["record"]!!.jsonObject
        assertEquals("webpush", record["transport"]!!.jsonPrimitive.content)
        assertEquals("android", record["platform"]!!.jsonPrimitive.content)
        assertEquals("${PushProtocol.RELAY_ORIGIN}/e/endpoint-1", record["endpoint"]!!.jsonPrimitive.content)
        assertEquals("person", record["audience"]!!.jsonPrimitive.content)
        assertEquals("pt-BR", record["lang"]!!.jsonPrimitive.content)
        assertEquals(keyring.keys["h1"]!!.p256dh, record["keys"]!!.jsonObject["p256dh"]!!.jsonPrimitive.content)
        // No ifMatch: the put is unconditional and idempotent.
        assertNull(put["ifMatch"])
    }

    @Test
    fun `on the next connection a host that still lists this install is left alone`() = runTest {
        val host = FakePushHost()
        registrar.ensure("h1", link(host).first)
        val (again, socket) = link(host)
        assertEquals(PushStatus.Registered, registrar.ensure("h1", again))
        assertEquals(listOf("subscribe", "resourceRead"), socket.sentMethods)
        assertEquals(1, relay.calls.size)
        assertEquals(1, host.puts.size)
    }

    @Test
    fun `a host that no longer lists this install gets it put again, with the same endpoint`() = runTest {
        val host = FakePushHost()
        registrar.ensure("h1", link(host).first)
        host.devices.clear()
        val (again, socket) = link(host)
        assertEquals(PushStatus.Registered, registrar.ensure("h1", again))
        assertEquals(listOf("subscribe", "resourceRead", PushProtocol.PUT), socket.sentMethods)
        assertEquals(1, relay.calls.size)
        assertEquals(host.puts[0]["record"], host.puts[1]["record"])
    }

    @Test
    fun `the records may come at the top of the subscribe reply`() = runTest {
        val host = FakePushHost(devices = mutableSetOf(ownId), subscribeAtTop = true)
        keyring.bindings["h1"] = PushBinding("${PushProtocol.RELAY_ORIGIN}/e/kept", "fcm-token-1", host.vapid)
        val (link, socket) = link(host)
        assertEquals(PushStatus.Registered, registrar.ensure("h1", link))
        assertEquals(listOf("subscribe", "resourceRead"), socket.sentMethods)
    }

    @Test
    fun `a new push token or a new host key gets a new endpoint, put again even while listed`() = runTest {
        val host = FakePushHost()
        registrar.ensure("h1", link(host).first)
        token = "fcm-token-2"
        assertEquals(PushStatus.Registered, registrar.ensure("h1", link(host).first))
        host.vapid = "BAnotherHostKey"
        assertEquals(PushStatus.Registered, registrar.ensure("h1", link(host).first))
        assertEquals(listOf("fcm-token-1", "fcm-token-2", "fcm-token-2"), relay.calls.map { it.second })
        assertEquals(3, host.puts.size)
        assertEquals("${PushProtocol.RELAY_ORIGIN}/e/endpoint-3", host.puts.last()["record"]!!.jsonObject["endpoint"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a put that fails once after a new endpoint is put again next time, even while the host still lists this install`() = runTest {
        val host = FakePushHost()
        registrar.ensure("h1", link(host).first)
        assertEquals(setOf(ownId), host.devices)
        // The token rotates; the relay gives a new endpoint, but the put of it fails once (a transient host error).
        token = "fcm-token-2"
        host.putRefusal = -32603 to "Internal error"
        assertIs<PushStatus.Failed>(registrar.ensure("h1", link(host).first))
        // The failed attempt committed nothing: the kept binding is still the one the host has.
        assertEquals("fcm-token-1", keyring.bindings["h1"]?.token)
        host.putRefusal = null
        val (again, socket) = link(host)
        assertEquals(PushStatus.Registered, registrar.ensure("h1", again))
        assertTrue(PushProtocol.PUT in socket.sentMethods, "the new endpoint must be put, not skipped as already registered")
        assertEquals(host.puts.last()["record"]!!.jsonObject["endpoint"]!!.jsonPrimitive.content, keyring.bindings["h1"]?.endpoint)
        assertEquals("fcm-token-2", keyring.bindings["h1"]?.token)
    }

    @Test
    fun `a host whose roles refuse this person (-32009) is not an error`() = runTest {
        val host = FakePushHost(putRefusal = -32009 to "Permission denied")
        assertEquals(PushStatus.NotAllowedByHost, registrar.ensure("h1", link(host).first))
    }

    @Test
    fun `a host that does not allow the relay (-32602) asks for relayHosts`() = runTest {
        val host = FakePushHost(putRefusal = -32602 to "push://devices/$ownId has an endpoint at ${PushProtocol.RELAY_HOST}, which is not a push service this host allows")
        assertEquals(PushStatus.RelayNotAllowed, registrar.ensure("h1", link(host).first))
        assertEquals("\"relayHosts\": [\"hostline-push-relay.greenjeans.workers.dev\"]", PushProtocol.RELAY_HOSTS_SNIPPET)
    }

    @Test
    fun `another invalid-params refusal is a plain failure`() = runTest {
        val host = FakePushHost(putRefusal = -32602 to "push://devices/x has a lang that is not a language")
        assertIs<PushStatus.Failed>(registrar.ensure("h1", link(host).first))
    }

    @Test
    fun `a phone with no push service is told to use background monitoring, and nothing is sent`() = runTest {
        token = null
        val (link, socket) = link(FakePushHost())
        assertEquals(PushStatus.NoPushService, registrar.ensure("h1", link))
        assertTrue(socket.sent.isEmpty())
    }

    @Test
    fun `a relay that fails leaves nothing put`() = runTest {
        relay.fail = "The push relay did not answer."
        val host = FakePushHost()
        assertEquals(PushStatus.Failed("The push relay did not answer."), registrar.ensure("h1", link(host).first))
        assertTrue(host.puts.isEmpty())
        assertNull(keyring.bindings["h1"])
    }

    @Test
    fun `unregister removes this install's own id and wipes the keys, even when the host already dropped it`() = runTest {
        val host = FakePushHost()
        registrar.ensure("h1", link(host).first)
        registrar.unregister("h1", link(host).first)
        assertEquals(listOf(ownId), host.removes)
        assertTrue(keyring.keys.isEmpty() && keyring.bindings.isEmpty())
        // Again: the host answers -32008 now, and nothing throws.
        registrar.unregister("h1", link(host).first)
        assertEquals(listOf(ownId, ownId), host.removes)
    }

    @Test
    fun `unregister without a granted connection sends nothing but still wipes`() = runTest {
        keyring.keys["h1"] = PushPublicKeys("p", "a")
        val host = FakePushHost()
        val (link, socket) = link(host, policy = CapabilityPolicy.READ)
        registrar.unregister("h1", link)
        registrar.unregister("h1", null)
        assertTrue(socket.sent.isEmpty())
        assertTrue(keyring.keys.isEmpty())
    }
}
