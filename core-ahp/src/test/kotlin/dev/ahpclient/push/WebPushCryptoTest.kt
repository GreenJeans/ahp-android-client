package dev.ahpclient.push

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebPushCryptoTest {
    private fun b(s: String): ByteArray = Base64.getUrlDecoder().decode(s)

    // RFC 8291 Appendix A: the user agent's keys and auth secret, and the message the application server sent them.
    private val rfcKeys = WebPushCrypto.fromScalar(b("q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94"), b("BTBZMqHH6r4Tts7J_aSIgg"))
    private val rfcBody = "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN"

    // Sealed with the logic of @ahpd/push 0.16.0 src/webpush.ts `encrypt` (fixed test keys and salt), and checked to open with ahpd
    // scripts/dev-relay.mjs `opened()` before being copied here (see the PR's TESTOUTPUT for the generator).
    private val ahpdKeys = WebPushCrypto.fromScalar(b("HSs8TV5vcIGSo7TF1uf4CRorPE1eb3CBkqO0xdbn-Ak"), b("Dx4tPEtaaXiHlqW0w9Lh8A"))
    private val ahpdWp = "ABEiM0RVZneImaq7zN3u_wAAEABBBHcYb-4-KB-dAzpkmU-CP344QVHnODCQw8KVQ0DylRU2AaDpAcIqekkqBMzlwkdophP3fHGzOABDkSlVN57BJyME8iLczpDERglwQBBZwKHKaygYCsO1bKdKSBXNIpsgM8WB1b3Oz1U7f0cx0oi_ZoLWHXIiaFZplAS7dS04pxl7gxgV8pFrzNoQ-czOzPBTSHythkPdk428jsYd9x7MFz5ZDPhqHqLpXDtwKfJojNUP0vHIFc_JsCrevaVwJQgSsCvMcZyxPYONAZwyuNrwDaSAMNQohVraTz7ECWb4qS3nN8t_H6AR2zExTU3GnSrPmDE"
    private val ahpdPlain = """{"title":"Session: Fix the login bug","body":"Attention needed in hostline.","data":{"uri":"copilot:/2f4c1d9e-1111-4222-8333-944455556666","kind":"needsInput"}}"""

    @Test
    fun `the RFC 8291 Appendix A user agent public key is derived from its private key`() {
        assertEquals("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4", rfcKeys.p256dh)
    }

    @Test
    fun `opens the RFC 8291 Appendix A message`() {
        val plain = assertNotNull(WebPushCrypto.openBase64(rfcBody, rfcKeys))
        assertEquals("When I grow up, I want to be a watermelon", plain.decodeToString())
    }

    @Test
    fun `opens a message sealed as ahpd's push plugin seals one, and reads it as a notice`() {
        val plain = assertNotNull(WebPushCrypto.openBase64(ahpdWp, ahpdKeys))
        assertEquals(ahpdPlain, plain.decodeToString())
        val notice = assertNotNull(PushNotice.parse(plain))
        assertEquals("Session: Fix the login bug", notice.title)
        assertEquals("Attention needed in hostline.", notice.body)
        assertEquals("copilot:/2f4c1d9e-1111-4222-8333-944455556666", notice.uri)
        assertEquals(dev.ahpclient.state.NotificationClass.NEEDS_YOU, notice.cls)
    }

    @Test
    fun `another install's keys do not open it`() {
        assertNull(WebPushCrypto.openBase64(ahpdWp, rfcKeys))
        assertNull(WebPushCrypto.openBase64(ahpdWp, WebPushCrypto.generate()))
        // The right private key with the wrong auth secret.
        assertNull(WebPushCrypto.openBase64(ahpdWp, WebPushCrypto.fromScalar(b("HSs8TV5vcIGSo7TF1uf4CRorPE1eb3CBkqO0xdbn-Ak"), ByteArray(16))))
    }

    @Test
    fun `generated keys survive being stored and restored`() {
        val keys = WebPushCrypto.generate()
        assertEquals(65, keys.publicPoint.size)
        assertEquals(4, keys.publicPoint[0].toInt())
        assertEquals(87, keys.p256dh.length)
        assertEquals(22, keys.auth.length)
        val restored = assertNotNull(WebPushCrypto.restore(keys.encodedPrivateKey(), keys.publicPoint, keys.authSecret))
        assertContentEquals(keys.publicPoint, restored.publicPoint)
        assertNull(WebPushCrypto.restore(keys.encodedPrivateKey(), keys.publicPoint, ByteArray(15)))
        assertNull(WebPushCrypto.restore(byteArrayOf(1, 2, 3), keys.publicPoint, keys.authSecret))
    }

    private fun body(): ByteArray = b(ahpdWp)

    private fun mutated(change: (ByteArray) -> ByteArray): ByteArray? = WebPushCrypto.open(change(body()), ahpdKeys)

    @Test
    fun `malformed headers fail closed, never throwing`() {
        // Untouched, it opens: each case below breaks exactly one thing.
        assertNotNull(WebPushCrypto.open(body(), ahpdKeys))
        val cases: Map<String, (ByteArray) -> ByteArray> = mapOf(
            "empty" to { _ -> ByteArray(0) },
            "header only" to { it.copyOf(86) },
            "no ciphertext past the header" to { it.copyOf(86 + 16) },
            "a salt one byte different" to { it.also { x -> x[0] = (x[0] + 1).toByte() } },
            "record size zero" to { it.also { x -> x[16] = 0; x[17] = 0; x[18] = 0; x[19] = 0 } },
            "record size 17, under the minimum" to { it.also { x -> x[16] = 0; x[17] = 0; x[18] = 0; x[19] = 17 } },
            "record size smaller than the record" to { it.also { x -> x[16] = 0; x[17] = 0; x[18] = 0; x[19] = 40 } },
            "key id length 64" to { it.also { x -> x[20] = 64 } },
            "key id length 66" to { it.also { x -> x[20] = 66 } },
            "key id length 0" to { it.also { x -> x[20] = 0 } },
            "compressed point marker" to { it.also { x -> x[21] = 0x02 } },
            "point off the curve" to { it.also { x -> x[21 + 64] = (x[21 + 64] + 1).toByte() } },
            "point coordinate past the field" to { it.also { x -> for (i in 22..53) x[i] = 0xff.toByte() } },
            "tag flipped" to { it.also { x -> x[x.size - 1] = (x[x.size - 1].toInt() xor 1).toByte() } },
            "ciphertext flipped" to { it.also { x -> x[90] = (x[90].toInt() xor 0x40).toByte() } },
            "truncated record" to { it.copyOf(it.size - 1) },
            "trailing garbage" to { it + byteArrayOf(0, 0, 0) },
            "far too long" to { ByteArray(WebPushCrypto.MAX_BODY_BYTES + 1) },
        )
        cases.forEach { (name, change) -> assertNull(mutated(change), name) }
    }

    @Test
    fun `a record without the last-record delimiter is refused`() {
        // Sealed by the test with the delimiter 1 (not the last record) instead of 2: the tag verifies, the delimiter does not.
        val sealed = TestSealer.seal("hello".toByteArray(), ahpdKeys, delimiter = 0x01)
        assertNull(WebPushCrypto.open(sealed, ahpdKeys))
        val good = TestSealer.seal("hello".toByteArray(), ahpdKeys, delimiter = 0x02, padding = 5)
        assertEquals("hello", WebPushCrypto.open(good, ahpdKeys)?.decodeToString())
        // Nothing but padding: no delimiter at all.
        assertNull(WebPushCrypto.open(TestSealer.seal(ByteArray(0), ahpdKeys, delimiter = 0x00, padding = 3), ahpdKeys))
    }

    @Test
    fun `base64 that is not base64 is refused`() {
        listOf("", "!!!!", "%%", "a", ahpdWp + "*", ahpdWp.replace('-', '+')).forEach { assertNull(WebPushCrypto.openBase64(it, ahpdKeys), it) }
        assertNull(WebPushCrypto.openBase64("A".repeat(20_000), ahpdKeys))
    }
}
