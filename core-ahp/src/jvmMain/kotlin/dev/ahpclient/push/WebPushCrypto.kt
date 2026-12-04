package dev.ahpclient.push

import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * One install's Web Push keys for one host: a P-256 key pair and a 16-byte auth secret (RFC 8291 §2). [publicPoint] is the uncompressed point,
 * 65 octets starting `0x04`, which is the record's `p256dh`.
 */
class WebPushKeys(val privateKey: PrivateKey, val publicPoint: ByteArray, val authSecret: ByteArray) {
    val p256dh: String get() = WebPushCrypto.b64url(publicPoint)
    val auth: String get() = WebPushCrypto.b64url(authSecret)

    /** The private key as PKCS#8, for sealing at rest. */
    fun encodedPrivateKey(): ByteArray = privateKey.encoded
}

/**
 * Opens a Web Push message sealed for this install (RFC 8291 over RFC 8188 `aes128gcm`), with JCA alone: the reverse of what `@ahpd/push`'s
 * `encrypt` does, and what ahpd's `scripts/dev-relay.mjs` `opened()` does. Anything that is not exactly one well-formed record for these keys is
 * refused with null, never an exception: a malformed or hostile message must not take the push service down.
 *
 * The header is held to strict bounds: salt 16 octets, a record size of at least 18, a key id of exactly 65 octets that is an uncompressed P-256
 * point on the curve, one record no longer than the record size, a GCM tag that verifies, and a last-record delimiter (`0x02`) after the content
 * with only zero padding behind it.
 */
object WebPushCrypto {
    private const val SALT_BYTES = 16
    private const val RS_BYTES = 4
    private const val KEY_ID_BYTES = 65
    private const val HEADER_BYTES = SALT_BYTES + RS_BYTES + 1 + KEY_ID_BYTES
    private const val TAG_BYTES = 16
    private const val AUTH_BYTES = 16
    private const val MIN_RECORD_SIZE = 18

    /** Larger than any message FCM carries (4 KB of data, base64 in it): anything bigger is refused before any work. */
    const val MAX_BODY_BYTES = 8_192

    private val random = SecureRandom()

    private val P256: ECParameterSpec by lazy {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        (generator.generateKeyPair().public as ECPublicKey).params
    }

    /** A fresh key pair and auth secret for one host. */
    fun generate(): WebPushKeys {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), random)
        val pair = generator.generateKeyPair()
        val auth = ByteArray(AUTH_BYTES).also(random::nextBytes)
        return WebPushKeys(pair.private, uncompressed(pair.public as ECPublicKey), auth)
    }

    /** Keys read back from storage: the PKCS#8 private key, the public point and the auth secret. @return null when they do not fit together. */
    fun restore(pkcs8: ByteArray, publicPoint: ByteArray, authSecret: ByteArray): WebPushKeys? = try {
        val private = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        if (private !is ECPrivateKey || authSecret.size != AUTH_BYTES || pointOf(publicPoint) == null) null else WebPushKeys(private, publicPoint, authSecret)
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** Keys from a raw private scalar (32 octets), for tests and vectors. */
    fun fromScalar(scalar: ByteArray, authSecret: ByteArray): WebPushKeys {
        val s = BigInteger(1, scalar)
        val private = KeyFactory.getInstance("EC").generatePrivate(java.security.spec.ECPrivateKeySpec(s, P256))
        val point = multiply(P256.generator, s)
        return WebPushKeys(private, encode(point), authSecret)
    }

    /** The content of [body], opened with [keys], or null when it is not a message for them. Never throws. */
    fun open(body: ByteArray, keys: WebPushKeys): ByteArray? = try {
        openOrThrow(body, keys)
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: RuntimeException) {
        // ProviderException, IllegalArgumentException, IllegalStateException and the like, from any JCA provider: refused, never thrown.
        null
    }

    /** [wp], the base64url `data.wp` of an FCM message, opened with [keys]; null for anything that is not one. Never throws. */
    fun openBase64(wp: String, keys: WebPushKeys): ByteArray? {
        if (wp.length > MAX_BODY_BYTES * 4 / 3 + 4) return null
        val body = try {
            Base64.getUrlDecoder().decode(wp.trim().trimEnd('='))
        } catch (_: IllegalArgumentException) {
            return null
        }
        return open(body, keys)
    }

    private fun openOrThrow(body: ByteArray, keys: WebPushKeys): ByteArray? {
        if (body.size > MAX_BODY_BYTES || body.size < HEADER_BYTES + TAG_BYTES + 1) return null
        if (keys.authSecret.size != AUTH_BYTES || keys.publicPoint.size != KEY_ID_BYTES) return null
        val salt = body.copyOfRange(0, SALT_BYTES)
        val rs = ((body[16].toLong() and 0xff) shl 24) or ((body[17].toLong() and 0xff) shl 16) or ((body[18].toLong() and 0xff) shl 8) or (body[19].toLong() and 0xff)
        if (rs < MIN_RECORD_SIZE) return null
        val idLength = body[20].toInt() and 0xff
        if (idLength != KEY_ID_BYTES) return null
        val asPublic = body.copyOfRange(21, 21 + KEY_ID_BYTES)
        if (asPublic[0] != 0x04.toByte()) return null
        val asPoint = pointOf(asPublic) ?: return null
        val record = body.copyOfRange(HEADER_BYTES, body.size)
        // One record only: a sender that needed more than one is not one this app takes (ahpd sends one, a few hundred bytes).
        if (record.size > rs || record.size < TAG_BYTES + 1) return null

        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(keys.privateKey)
        agreement.doPhase(KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(asPoint, P256)), true)
        val shared = agreement.generateSecret()

        val keyInfo = "WebPush: info".toByteArray(Charsets.US_ASCII) + byteArrayOf(0) + keys.publicPoint + asPublic
        val ikm = hkdf(salt = keys.authSecret, ikm = shared, info = keyInfo, length = 32)
        val cek = hkdf(salt = salt, ikm = ikm, info = "Content-Encoding: aes128gcm".toByteArray(Charsets.US_ASCII) + byteArrayOf(0), length = 16)
        val nonce = hkdf(salt = salt, ikm = ikm, info = "Content-Encoding: nonce".toByteArray(Charsets.US_ASCII) + byteArrayOf(0), length = 12)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
        val padded = cipher.doFinal(record)
        // The last record ends with the delimiter 2, then any padding of zeros (RFC 8188 §2).
        var end = padded.size - 1
        while (end >= 0 && padded[end] == 0.toByte()) end--
        if (end < 0 || padded[end] != 0x02.toByte()) return null
        return padded.copyOfRange(0, end)
    }

    /** RFC 5869 HKDF-SHA-256, for at most one block of output (all RFC 8291 needs). */
    private fun hkdf(salt: ByteArray, ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length <= 32)
        val extract = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(salt, "HmacSHA256")) }.doFinal(ikm)
        val expand = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(extract, "HmacSHA256")) }
        expand.update(info)
        expand.update(1)
        return expand.doFinal().copyOf(length)
    }

    /** The point [bytes] encodes, uncompressed, if it is on P-256; null otherwise (an invalid point is never handed to ECDH). */
    internal fun pointOf(bytes: ByteArray): ECPoint? {
        if (bytes.size != KEY_ID_BYTES || bytes[0] != 0x04.toByte()) return null
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        val curve = P256.curve
        val p = (curve.field as java.security.spec.ECFieldFp).p
        if (x >= p || y >= p) return null
        val left = y.multiply(y).mod(p)
        val right = x.multiply(x).multiply(x).add(curve.a.multiply(x)).add(curve.b).mod(p)
        return if (left == right) ECPoint(x, y) else null
    }

    private fun uncompressed(key: ECPublicKey): ByteArray = encode(key.w)

    private fun encode(point: ECPoint): ByteArray = byteArrayOf(0x04) + fixed(point.affineX) + fixed(point.affineY)

    private fun fixed(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32 - raw.size) + raw
        }
    }

    /** Double-and-add on P-256, only for [fromScalar] (tests): not constant time, never used on a secret at runtime. */
    private fun multiply(g: ECPoint, k: BigInteger): ECPoint {
        var result: ECPoint = ECPoint.POINT_INFINITY
        var addend = g
        var n = k
        while (n.signum() > 0) {
            if (n.testBit(0)) result = add(result, addend)
            addend = add(addend, addend)
            n = n.shiftRight(1)
        }
        return result
    }

    private fun add(a: ECPoint, b: ECPoint): ECPoint {
        if (a == ECPoint.POINT_INFINITY) return b
        if (b == ECPoint.POINT_INFINITY) return a
        val p = (P256.curve.field as java.security.spec.ECFieldFp).p
        val lambda = if (a.affineX == b.affineX) {
            if (a.affineY != b.affineY || a.affineY.signum() == 0) return ECPoint.POINT_INFINITY
            a.affineX.pow(2).multiply(BigInteger.valueOf(3)).add(P256.curve.a).multiply(a.affineY.shiftLeft(1).modInverse(p)).mod(p)
        } else {
            b.affineY.subtract(a.affineY).multiply(b.affineX.subtract(a.affineX).modInverse(p)).mod(p)
        }
        val x = lambda.pow(2).subtract(a.affineX).subtract(b.affineX).mod(p)
        val y = lambda.multiply(a.affineX.subtract(x)).subtract(a.affineY).mod(p)
        return ECPoint(x, y)
    }

    internal fun b64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}
