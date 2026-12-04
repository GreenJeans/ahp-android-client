package dev.ahpclient.push

import android.content.Context
import dev.ahpclient.auth.Secret
import dev.ahpclient.security.DirectHostVault
import dev.ahpclient.security.FileBlobStore
import dev.ahpclient.security.KeystoreSecureBox
import java.io.File
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Each host's Web Push keys, sealed at rest: software P-256 keys (AndroidKeyStore ECDH needs API 31, and minSdk is 26) and the auth secret,
 * kept as one record per host in a vault of their own, sealed by [KeystoreSecureBox] with a key that needs no user authentication, so a
 * message can be opened while the phone is locked. The file is in the no-backup directory: keys never leave the phone in a backup.
 *
 * A record that cannot be read back (the Keystore key is gone, or the blob is damaged) reads as no keys: that host makes new ones and
 * registers again at its next connection.
 */
class AndroidPushKeyring(context: Context) : PushKeyring {
    private val vault = DirectHostVault(
        KeystoreSecureBox(KEY_ALIAS),
        FileBlobStore(File(context.applicationContext.noBackupFilesDir, FILE_NAME)),
    )

    private data class Stored(
        /** PKCS#8 private key, base64url. */
        val d: String,
        /** The uncompressed public point, base64url (the record's `p256dh`). */
        val p: String,
        /** The 16-byte auth secret, base64url. */
        val a: String,
        val endpoint: String? = null,
        val token: String? = null,
        val vapid: String? = null,
    )

    private suspend fun read(hostId: String): Stored? = vault.get(hostId)?.let { secret ->
        try {
            val obj = Json.parseToJsonElement(secret.reveal()) as? JsonObject ?: return null
            fun text(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            Stored(d = text("d") ?: return null, p = text("p") ?: return null, a = text("a") ?: return null, endpoint = text("endpoint"), token = text("token"), vapid = text("vapid"))
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun write(hostId: String, stored: Stored) {
        val obj = buildJsonObject {
            put("d", stored.d)
            put("p", stored.p)
            put("a", stored.a)
            stored.endpoint?.let { put("endpoint", it) }
            stored.token?.let { put("token", it) }
            stored.vapid?.let { put("vapid", it) }
        }
        vault.put(hostId, Secret(obj.toString()))
    }

    override suspend fun publicKeys(hostId: String): PushPublicKeys {
        read(hostId)?.let { return PushPublicKeys(it.p, it.a) }
        val keys = WebPushCrypto.generate()
        write(hostId, Stored(d = b64(keys.encodedPrivateKey()), p = keys.p256dh, a = keys.auth))
        return PushPublicKeys(keys.p256dh, keys.auth)
    }

    override suspend fun binding(hostId: String): PushBinding? {
        val stored = read(hostId) ?: return null
        return PushBinding(stored.endpoint ?: return null, stored.token ?: return null, stored.vapid ?: return null)
    }

    override suspend fun setBinding(hostId: String, binding: PushBinding) {
        val stored = read(hostId) ?: return
        write(hostId, stored.copy(endpoint = binding.endpoint, token = binding.token, vapid = binding.vapidKey))
    }

    override suspend fun wipe(hostId: String) = vault.remove(hostId)

    override suspend fun hostIds(): Set<String> = vault.hostIds()

    /** Every host's keys, for trying a message against each: the host whose keys open it is the one it came from. */
    suspend fun allKeys(): Map<String, WebPushKeys> = vault.hostIds().mapNotNull { hostId ->
        val stored = read(hostId) ?: return@mapNotNull null
        val keys = try {
            WebPushCrypto.restore(unb64(stored.d), unb64(stored.p), unb64(stored.a))
        } catch (_: IllegalArgumentException) {
            null
        }
        keys?.let { hostId to it }
    }.toMap()

    private fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun unb64(text: String): ByteArray = Base64.getUrlDecoder().decode(text)

    companion object {
        const val KEY_ALIAS = "ahp-android-client.push-keys.v1"
        const val FILE_NAME = "push_keys.bin"
    }
}
