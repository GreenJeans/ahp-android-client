package dev.ahpclient.ahp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class CapabilityPolicyPushTest {
    private val ownId = "6f1c2b3a-0000-4000-8000-000000000001"
    private val grant = PushGrant(installId = ownId, platform = "android")
    private val p256dh = "B" + "A".repeat(86)
    private val auth = "A".repeat(22)
    private val endpoint = "${PushProtocol.RELAY_ORIGIN}/e/opaque-endpoint-id"

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun put(
        id: String = ownId,
        transport: String = "\"webpush\"",
        platform: String = "\"android\"",
        endpoint: String = "\"${this.endpoint}\"",
        keys: String = """{"p256dh":"$p256dh","auth":"$auth"}""",
        extraRecord: String = "",
        extraTop: String = "",
        channel: String? = "\"ahp-root://\"",
    ): JsonObject = json(
        """{${channel?.let { "\"channel\":$it," }.orEmpty()}"id":"$id","record":{"transport":$transport,"platform":$platform,"endpoint":$endpoint,"keys":$keys$extraRecord}$extraTop}""",
    )

    private val admitted: Map<String, Pair<String, JsonObject>> = mapOf(
        "put, the record this app writes" to (PushProtocol.PUT to put(extraRecord = ""","audience":"person","lang":"pt-BR"""")),
        "put without channel" to (PushProtocol.PUT to put(channel = null)),
        "put with createOnly" to (PushProtocol.PUT to put(extraTop = ""","createOnly":true""")),
        "put with audience device" to (PushProtocol.PUT to put(extraRecord = ""","audience":"device"""")),
        "remove own id" to (PushProtocol.REMOVE to json("""{"channel":"ahp-root://","id":"$ownId"}""")),
        "remove own id without channel" to (PushProtocol.REMOVE to json("""{"id":"$ownId"}""")),
        "read the VAPID key" to ("resourceRead" to json("""{"channel":"ahp-root://","uri":"push://vapid","encoding":"utf-8"}""")),
        "subscribe to own devices" to ("subscribe" to json("""{"channel":"x-ahpd-push://"}""")),
        "read a changeset's content" to ("resourceRead" to json("""{"channel":"ahp-root://","uri":"file:///work/a.kt"}""")),
    )

    private val refused: Map<String, Pair<String, JsonObject>> = mapOf(
        "put another install's id" to (PushProtocol.PUT to put(id = "someone-else")),
        "put an empty id" to (PushProtocol.PUT to put(id = "")),
        "put an endpoint at another origin" to (PushProtocol.PUT to put(endpoint = "\"https://evil.example/e/1\"")),
        "put an endpoint whose host extends the relay's" to (PushProtocol.PUT to put(endpoint = "\"https://hostline-push-relay.greenjeans.workers.dev.evil.example/e/1\"")),
        "put an endpoint with user info" to (PushProtocol.PUT to put(endpoint = "\"https://hostline-push-relay.greenjeans.workers.dev@evil.example/e/1\"")),
        "put an endpoint on another port" to (PushProtocol.PUT to put(endpoint = "\"https://hostline-push-relay.greenjeans.workers.dev:8443/e/1\"")),
        "put an endpoint over http" to (PushProtocol.PUT to put(endpoint = "\"http://hostline-push-relay.greenjeans.workers.dev/e/1\"")),
        "put the bare origin" to (PushProtocol.PUT to put(endpoint = "\"${PushProtocol.RELAY_ORIGIN}\"")),
        "put an endpoint with a backslash" to (PushProtocol.PUT to put(endpoint = "\"${PushProtocol.RELAY_ORIGIN}/\\\\evil\"")),
        "put an endpoint that is not a string" to (PushProtocol.PUT to put(endpoint = "42")),
        "put transport expo" to (PushProtocol.PUT to put(transport = "\"expo\"")),
        "put platform ios from android" to (PushProtocol.PUT to put(platform = "\"ios\"")),
        "put platform web" to (PushProtocol.PUT to put(platform = "\"web\"")),
        "put a token in the record" to (PushProtocol.PUT to put(extraRecord = ""","token":"ExponentPushToken[x]"""")),
        "put an unknown record key" to (PushProtocol.PUT to put(extraRecord = ""","owner":"user:alice"""")),
        "put an extra top-level key" to (PushProtocol.PUT to put(extraTop = ""","ifMatch":"etag"""")),
        "put createOnly as a string" to (PushProtocol.PUT to put(extraTop = ""","createOnly":"true"""")),
        "put on another channel" to (PushProtocol.PUT to put(channel = "\"ahp-session:/x\"")),
        "put keys with an extra member" to (PushProtocol.PUT to put(keys = """{"p256dh":"$p256dh","auth":"$auth","x":"y"}""")),
        "put keys missing auth" to (PushProtocol.PUT to put(keys = """{"p256dh":"$p256dh"}""")),
        "put a short p256dh" to (PushProtocol.PUT to put(keys = """{"p256dh":"BAAA","auth":"$auth"}""")),
        "put an auth that is not base64url" to (PushProtocol.PUT to put(keys = """{"p256dh":"$p256dh","auth":"${"+".repeat(22)}"}""")),
        "put an audience that is neither" to (PushProtocol.PUT to put(extraRecord = ""","audience":"everyone"""")),
        "put a lang that is not a tag" to (PushProtocol.PUT to put(extraRecord = ""","lang":"en; DROP"""")),
        "put without a record" to (PushProtocol.PUT to json("""{"id":"$ownId"}""")),
        "remove another install's id" to (PushProtocol.REMOVE to json("""{"id":"someone-else"}""")),
        "remove with an extra key" to (PushProtocol.REMOVE to json("""{"id":"$ownId","all":true}""")),
        "remove without an id" to (PushProtocol.REMOVE to json("""{"channel":"ahp-root://"}""")),
        "read a device record" to ("resourceRead" to json("""{"channel":"ahp-root://","uri":"push://devices/$ownId"}""")),
        "read the push root" to ("resourceRead" to json("""{"channel":"ahp-root://","uri":"push://"}""")),
        "read push: in capitals" to ("resourceRead" to json("""{"channel":"ahp-root://","uri":"PUSH://vapid/../devices"}""")),
        "subscribe to a filtered push channel" to ("subscribe" to json("""{"channel":"x-ahpd-push://?owner=user:bob"}""")),
    )

    private val withPush = CapabilityPolicy.READ.withPush(grant)

    @Test
    fun `the push methods and params this app sends are admitted with the consent`() {
        admitted.forEach { (name, call) ->
            withPush.check(call.first)
            withPush.checkParams(call.first, call.second)
            assertEquals(Unit, Unit, name)
        }
    }

    @Test
    fun `anything else is refused with the consent on`() {
        refused.forEach { (name, call) ->
            assertFailsWith<CapabilityDeniedException>(name) {
                withPush.check(call.first)
                withPush.checkParams(call.first, call.second)
            }
        }
    }

    @Test
    fun `without the consent no push method, push read or push channel is admitted, on any tier`() {
        listOf(CapabilityPolicy.READ, CapabilityPolicy.INTERACT, CapabilityPolicy.MANAGE).forEach { tier ->
            assertNull(tier.push)
            assertFailsWith<CapabilityDeniedException> { tier.check(PushProtocol.PUT) }
            assertFailsWith<CapabilityDeniedException> { tier.check(PushProtocol.REMOVE) }
            // The params check refuses too, should a caller reach it some other way.
            assertFailsWith<CapabilityDeniedException> { tier.checkParams(PushProtocol.PUT, put()) }
            assertFailsWith<CapabilityDeniedException> { tier.checkParams(PushProtocol.REMOVE, json("""{"id":"$ownId"}""")) }
            assertFailsWith<CapabilityDeniedException> { tier.checkParams("resourceRead", json("""{"uri":"push://vapid"}""")) }
            assertFailsWith<CapabilityDeniedException> { tier.checkParams("subscribe", json("""{"channel":"x-ahpd-push://"}""")) }
            // Leading whitespace does not get it past the check, as it does not for a push: read.
            assertFailsWith<CapabilityDeniedException> { tier.checkParams("subscribe", json("""{"channel":"  x-ahpd-push://"}""")) }
            // What READ always read still reads.
            tier.checkParams("resourceRead", json("""{"uri":"file:///work/a.kt"}"""))
            tier.checkParams("subscribe", json("""{"channel":"ahp-session:/s1"}"""))
        }
    }

    @Test
    fun `a null grant leaves the tier exactly as it was`() {
        assertSame(CapabilityPolicy.INTERACT, CapabilityPolicy.INTERACT.withPush(null))
    }

    @Test
    fun `the push grant adds only the two push methods and keeps the tier's own`() {
        val managed = CapabilityPolicy.MANAGE.withPush(grant)
        assertEquals("MANAGE", managed.name)
        assertEquals(true, managed.canManage)
        managed.check("dispatchAction", "session/isReadChanged")
        val read = CapabilityPolicy.READ.withPush(grant)
        assertEquals(false, read.canDispatch)
        assertFailsWith<CapabilityDeniedException> { read.check("resourceWrite") }
        assertFailsWith<CapabilityDeniedException> { read.check("resourceDelete") }
        assertFailsWith<CapabilityDeniedException> { read.check("x-ahpd/push/list") }
    }

    @Test
    fun `an iOS grant admits only ios`() {
        val ios = CapabilityPolicy.READ.withPush(PushGrant(ownId, "ios"))
        ios.checkParams(PushProtocol.PUT, put(platform = "\"ios\""))
        assertFailsWith<CapabilityDeniedException> { ios.checkParams(PushProtocol.PUT, put()) }
    }
}
