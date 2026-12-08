package dev.ahpclient.push

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The iOS Keychain item's JSON. `iosApp/HostlinePushTests/PushKeychainTests.swift` reads [FIXTURE] too: the app writes it here (Kotlin) and the
 * Notification Service Extension reads it there (Swift), so both pin the same text. The keys are RFC 8291 Appendix A's user agent keys.
 */
class PushKeyRecordTest {
    private fun b(s: String): ByteArray = Base64.getUrlDecoder().decode(s)

    private val publicKey = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"
    private val scalar = "q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94"
    private val auth = "BTBZMqHH6r4Tts7J_aSIgg"

    @Test
    fun `the fixture reads as the RFC keys, its p256dh the first 65 octets`() {
        val record = assertNotNull(PushKeyRecord.decode(FIXTURE))
        assertContentEquals(b(publicKey) + b(scalar), record.x963)
        assertEquals(PushPublicKeys(publicKey, auth), record.publicKeys)
        assertNull(record.binding)
    }

    @Test
    fun `encode then decode keeps keys and binding`() {
        val record = PushKeyRecord.of(b(publicKey) + b(scalar), b(auth))
        assertEquals(FIXTURE, record.encode())
        val bound = record.copy(binding = PushBinding("https://relay.example/e/1", "tok", "BVapid"))
        assertEquals(bound, PushKeyRecord.decode(bound.encode()))
    }

    @Test
    fun `anything not a version 1 record of the right shape reads as none`() {
        listOf(
            "",
            "not json",
            "[]",
            FIXTURE.replace("\"v\":1", "\"v\":2"),
            FIXTURE.replace("\"v\":1", "\"v\":\"1\""),
            FIXTURE.replace(auth, auth.dropLast(2)),
            FIXTURE.replace("\"d\":\"BCV", "\"d\":\"AiV"),
            FIXTURE.replace("\"d\":\"", "\"d\":\"AA"),
            FIXTURE.replace(auth, "BTBZMqHH6r4Tts7J/aSIgg"),
            """{"v":1,"a":"$auth"}""",
        ).forEach { assertNull(PushKeyRecord.decode(it), it) }
    }

    @Test
    fun `a record with only part of a binding has none`() {
        val partial = FIXTURE.dropLast(1) + ""","endpoint":"https://relay.example/e/1","token":"tok"}"""
        assertNull(assertNotNull(PushKeyRecord.decode(partial)).binding)
    }

    companion object {
        const val FIXTURE =
            """{"v":1,"d":"BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw6rV1enDdSlPlU6a79x_-_qKHTsB6azeePEj4laAtwz3g","a":"BTBZMqHH6r4Tts7J_aSIgg"}"""
    }
}
