package dev.ahpclient.push

import kotlin.io.encoding.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * One host's push keys as iOS keeps them: one Keychain item per host in the shared push access group, read by the app (which makes the keys
 * and registers them) and by the Notification Service Extension (which opens messages with them, in Swift with CryptoKit and no Kotlin).
 * This JSON is the contract between the two; `iosApp/HostlinePush/PushKeychain.swift` reads exactly this and its tests pin the same fixture
 * as `PushKeyRecordTest`.
 *
 * `d` is the P-256 private key in ANSI X9.63 form (`04 || X || Y || K`, 97 octets): what `SecKeyCopyExternalRepresentation` gives for a
 * private key and what CryptoKit's `P256.KeyAgreement.PrivateKey(x963Representation:)` takes. Its first 65 octets are the public point, the
 * record's `p256dh`. `a` is the 16-octet auth secret. Both base64url without padding. The binding fields are what the last registration was
 * made with, as on Android.
 */
data class PushKeyRecord(
    val x963: ByteArray,
    val auth: ByteArray,
    val binding: PushBinding? = null,
) {
    /** The uncompressed public point (65 octets). */
    val publicPoint: ByteArray get() = x963.copyOfRange(0, PUBLIC_BYTES)

    val publicKeys: PushPublicKeys get() = PushPublicKeys(p256dh = b64url(publicPoint), auth = b64url(auth))

    fun encode(): String = buildJsonObject {
        put("v", VERSION)
        put("d", b64url(x963))
        put("a", b64url(auth))
        binding?.let {
            put("endpoint", it.endpoint)
            put("token", it.token)
            put("vapid", it.vapidKey)
        }
    }.toString()

    override fun equals(other: Any?): Boolean =
        other is PushKeyRecord && x963.contentEquals(other.x963) && auth.contentEquals(other.auth) && binding == other.binding

    override fun hashCode(): Int = (x963.contentHashCode() * 31 + auth.contentHashCode()) * 31 + (binding?.hashCode() ?: 0)

    companion object {
        const val VERSION = 1
        const val X963_BYTES = 97
        const val PUBLIC_BYTES = 65
        const val AUTH_BYTES = 16

        private val urlSafe = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

        fun b64url(bytes: ByteArray): String = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(bytes)

        /** Makes a record from freshly made keys. @throws IllegalArgumentException when they are not the right shape. */
        fun of(x963: ByteArray, auth: ByteArray): PushKeyRecord {
            require(isX963(x963)) { "not an X9.63 P-256 private key" }
            require(auth.size == AUTH_BYTES) { "auth secret is not 16 octets" }
            return PushKeyRecord(x963.copyOf(), auth.copyOf())
        }

        /** The record [text] holds, or null when it is not one this version reads. Never throws. */
        fun decode(text: String): PushKeyRecord? {
            val obj = try {
                Json.parseToJsonElement(text) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: return null
            if ((obj["v"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull != VERSION) return null
            val x963 = bytes(obj["d"]) ?: return null
            val auth = bytes(obj["a"]) ?: return null
            if (!isX963(x963) || auth.size != AUTH_BYTES) return null
            val endpoint = text(obj["endpoint"])
            val token = text(obj["token"])
            val vapid = text(obj["vapid"])
            val binding = if (endpoint != null && token != null && vapid != null) PushBinding(endpoint, token, vapid) else null
            return PushKeyRecord(x963, auth, binding)
        }

        private fun isX963(bytes: ByteArray): Boolean = bytes.size == X963_BYTES && bytes[0] == 0x04.toByte()

        private fun text(element: kotlinx.serialization.json.JsonElement?): String? =
            (element as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

        private fun bytes(element: kotlinx.serialization.json.JsonElement?): ByteArray? {
            val value = text(element) ?: return null
            if (value.any { !(it.isLetterOrDigit() && it.code < 128) && it != '-' && it != '_' }) return null
            return try {
                urlSafe.decode(value)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
