package dev.ahpclient.push

import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The sender's side of RFC 8291, for tests only: seals [plain] for [keys] as `@ahpd/push` does, with a chosen delimiter and padding. */
object TestSealer {
    fun seal(plain: ByteArray, keys: WebPushKeys, delimiter: Byte = 0x02, padding: Int = 0): ByteArray {
        val generator = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val sender = generator.generateKeyPair()
        val senderPublic = sender.public as ECPublicKey
        val asPublic = byteArrayOf(4) + fixed(senderPublic.w.affineX.toByteArray()) + fixed(senderPublic.w.affineY.toByteArray())
        val point = WebPushCrypto.pointOf(keys.publicPoint)!!
        val uaKey = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, senderPublic.params))
        val shared = KeyAgreement.getInstance("ECDH").apply { init(sender.private); doPhase(uaKey, true) }.generateSecret()
        val salt = ByteArray(16) { it.toByte() }
        val ikm = hkdf(keys.authSecret, shared, "WebPush: info".toByteArray() + byteArrayOf(0) + keys.publicPoint + asPublic, 32)
        val cek = hkdf(salt, ikm, "Content-Encoding: aes128gcm".toByteArray() + byteArrayOf(0), 16)
        val nonce = hkdf(salt, ikm, "Content-Encoding: nonce".toByteArray() + byteArrayOf(0), 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce)) }
        val sealed = cipher.doFinal(plain + byteArrayOf(delimiter) + ByteArray(padding))
        val header = ByteBuffer.allocate(16 + 4 + 1 + 65).put(salt).putInt(4096).put(65.toByte()).put(asPublic).array()
        return header + sealed
    }

    private fun fixed(raw: ByteArray): ByteArray = when {
        raw.size == 32 -> raw
        raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
        else -> ByteArray(32 - raw.size) + raw
    }

    private fun hkdf(salt: ByteArray, ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(salt, "HmacSHA256")) }.doFinal(ikm)
        return Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(prk, "HmacSHA256")) }.run { update(info); update(1); doFinal() }.copyOf(length)
    }
}
