package dev.ahpclient.ahp

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AhpConnectionPushTest {
    private val grant = PushGrant("own-id", "android")

    private fun TestScope.connection(socket: FakeSocket, policy: CapabilityPolicy) =
        AhpConnection(socket, backgroundScope, policy, clientId = "client-1")

    private fun record(endpoint: String = "${PushProtocol.RELAY_ORIGIN}/e/1"): JsonObject = buildJsonObject {
        put("transport", "webpush")
        put("platform", "android")
        put("endpoint", endpoint)
        put("keys", buildJsonObject {
            put("p256dh", "B" + "A".repeat(86))
            put("auth", "A".repeat(22))
        })
    }

    @Test
    fun `a push put outside the grant is refused before any bytes leave the device`() = runTest {
        val socket = FakeSocket { _, id, _ -> result(id, "{}") }
        val withPush = connection(socket, CapabilityPolicy.READ.withPush(grant))
        assertFailsWith<CapabilityDeniedException> { withPush.pushPut("someone-else", record()) }
        assertFailsWith<CapabilityDeniedException> { withPush.pushPut("own-id", record(endpoint = "https://evil.example/e/1")) }
        assertFailsWith<CapabilityDeniedException> { withPush.pushRemove("someone-else") }
        val without = connection(socket, CapabilityPolicy.MANAGE)
        assertFailsWith<CapabilityDeniedException> { without.pushPut("own-id", record()) }
        assertFailsWith<CapabilityDeniedException> { without.pushRemove("own-id") }
        assertFailsWith<CapabilityDeniedException> { without.readPushVapidKey() }
        assertFailsWith<CapabilityDeniedException> { without.subscribePushDevices() }
        assertTrue(socket.sent.isEmpty())
    }

    @Test
    fun `put and remove go out on the root channel with exactly the admitted params`() = runTest {
        val socket = FakeSocket { _, id, _ -> result(id, "{}") }
        val connection = connection(socket, CapabilityPolicy.READ.withPush(grant))
        connection.pushPut("own-id", record())
        connection.pushRemove("own-id")
        assertEquals(listOf(PushProtocol.PUT, PushProtocol.REMOVE), socket.sentMethods)
        val put = socket.sent[0]["params"]!!.jsonObject
        assertEquals(setOf("channel", "id", "record"), put.keys)
        assertEquals("\"ahp-root://\"", put["channel"].toString())
        assertEquals(setOf("channel", "id"), socket.sent[1]["params"]!!.jsonObject.keys)
    }

    @Test
    fun `a resourceRead of a push address other than the VAPID key is refused, and other reads are not`() = runTest {
        val socket = FakeSocket { _, id, _ -> result(id, """{"data":"x","encoding":"utf-8"}""") }
        val connection = connection(socket, CapabilityPolicy.READ.withPush(grant))
        assertFailsWith<CapabilityDeniedException> { connection.resourceRead("push://devices/own-id") }
        assertTrue(socket.sent.isEmpty())
        connection.resourceRead("file:///work/a.kt")
        assertEquals(1, socket.sent.size)
    }

    @Test
    fun `the VAPID key is read from its record, and a record without one is a protocol error`() = runTest {
        var body = """{"data":"{\"publicKey\":\"BKey_-1\"}","encoding":"utf-8"}"""
        val socket = FakeSocket { _, id, _ -> result(id, body) }
        val connection = connection(socket, CapabilityPolicy.READ.withPush(grant))
        assertEquals("BKey_-1", connection.readPushVapidKey())
        body = """{"data":"eyJwdWJsaWNLZXkiOiJCS2V5In0=","encoding":"base64"}"""
        assertEquals("BKey", connection.readPushVapidKey())
        body = """{"data":"{\"publicKey\":\"\"}","encoding":"utf-8"}"""
        assertFailsWith<AhpException.Protocol> { connection.readPushVapidKey() }
        body = """{"data":"not json","encoding":"utf-8"}"""
        assertFailsWith<AhpException.Protocol> { connection.readPushVapidKey() }
        body = """{"data":"{\"publicKey\":\"has space\"}","encoding":"utf-8"}"""
        assertFailsWith<AhpException.Protocol> { connection.readPushVapidKey() }
    }

    @Test
    fun `the push devices channel's actions arrive as push device changes, not undecodable frames, and move the resume point`() = runTest {
        val socket = FakeSocket()
        val connection = connection(socket, CapabilityPolicy.READ.withPush(grant))
        fun pushAction(type: String, extra: String, seq: Long) =
            """{"jsonrpc":"2.0","method":"action","params":{"channel":"x-ahpd-push://","action":{"type":"x-ahpd-push/$type"$extra},"serverSeq":$seq}}"""
        socket.serverSends(pushAction("added", ""","id":"a","record":{"platform":"android"}""", 5))
        socket.serverSends(pushAction("changed", ""","id":"b","record":{}""", 6))
        socket.serverSends(pushAction("removed", ""","id":"own-id"""", 7))
        // Not one of the three, and one without an id: dropped, not undecodable.
        socket.serverSends(pushAction("reset", "", 8))
        socket.serverSends(pushAction("removed", "", 9))
        socket.serverSends("""{"jsonrpc":"2.0","method":"root/sessionRemoved","params":{"channel":"ahp-root://","session":"s"}}""")
        val notes = connection.notifications.take(4).toList()
        assertEquals(
            listOf(
                ServerNotification.PushDevice(PushDeviceChange.ADDED, "a"),
                ServerNotification.PushDevice(PushDeviceChange.CHANGED, "b"),
                ServerNotification.PushDevice(PushDeviceChange.REMOVED, "own-id"),
            ),
            notes.take(3),
        )
        assertIs<ServerNotification.Named>(notes[3])
        assertEquals(9, connection.lastServerSeq)
    }

    @Test
    fun `subscribing to the devices answers their ids`() = runTest {
        val socket = FakeSocket { _, id, _ -> result(id, """{"snapshot":{"resource":"x-ahpd-push://","fromSeq":3,"state":{"records":[{"id":"a","record":{}},{"id":"own-id","record":{}},{"record":{}}]}}}""") }
        val connection = connection(socket, CapabilityPolicy.READ.withPush(grant))
        assertEquals(setOf("a", "own-id"), connection.subscribePushDevices())
        assertEquals("""{"channel":"x-ahpd-push://"}""", socket.sent.single()["params"].toString())
    }

    @Test
    fun `a devices reply without records is a protocol error`() = runTest {
        val socket = FakeSocket { _, id, _ -> result(id, """{"snapshot":{"resource":"x-ahpd-push://","fromSeq":3,"state":{}}}""") }
        assertFailsWith<AhpException.Protocol> { connection(socket, CapabilityPolicy.READ.withPush(grant)).subscribePushDevices() }
    }

    @Test
    fun `the manifest gate reads ahpd's flat key and a nested one, and needs transport`() {
        fun meta(text: String) = Json.parseToJsonElement(text).jsonObject
        val manifest = """{"title":"Push","manifest":{"oneOf":[{"properties":{"transport":{"enum":["expo"]}}},{"properties":{"transport":{"enum":["webpush"]}}}]},"root":"push://"}"""
        assertTrue(PushProtocol.hostOffersWebPush(meta("""{"ahpd.resourceProviders":{"push":$manifest}}""")))
        assertTrue(PushProtocol.hostOffersWebPush(meta("""{"ahpd":{"resourceProviders":{"push":$manifest}}}""")))
        // 0.15: a push provider whose manifest does not name transport.
        assertEquals(false, PushProtocol.hostOffersWebPush(meta("""{"ahpd.resourceProviders":{"push":{"manifest":{"properties":{"token":{}}}}}}""")))
        assertEquals(false, PushProtocol.hostOffersWebPush(meta("""{"ahpd.resourceProviders":{"computer":$manifest}}""")))
        assertEquals(false, PushProtocol.hostOffersWebPush(meta("""{"ahpd.resourceProviders":"push"}""")))
        assertEquals(false, PushProtocol.hostOffersWebPush(meta("{}")))
        assertEquals(false, PushProtocol.hostOffersWebPush(null))
    }
}
