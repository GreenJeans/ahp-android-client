@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.ahpclient.push

import dev.ahpclient.platform.IOException
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.CoreFoundation.CFDataRef
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRetain
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.CFTypeRefVar
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecItemUpdate
import platform.Security.SecKeyCopyExternalRepresentation
import platform.Security.SecKeyCreateRandomKey
import platform.Security.SecRandomCopyBytes
import platform.Security.errSecDuplicateItem
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessGroup
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrKeySizeInBits
import platform.Security.kSecAttrKeyType
import platform.Security.kSecAttrKeyTypeECSECPrimeRandom
import platform.Security.kSecAttrService
import platform.Security.kSecAttrSynchronizable
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitAll
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecRandomDefault
import platform.Security.kSecReturnAttributes
import platform.Security.kSecReturnData
import platform.Security.kSecValueData
import platform.posix.memcpy

/**
 * Each host's Web Push keys on iOS: one Keychain item per host (service [SERVICE], account = host id) in the shared push access group
 * [accessGroup], `AfterFirstUnlockThisDeviceOnly` (readable while the phone is locked after its first unlock, never backed up or synced), so the
 * Notification Service Extension can read it to open a message. The item holds a [PushKeyRecord]. The app's other Keychain items (the vaults'
 * master keys) are not touched: they stay in the app's own default group.
 *
 * The keys are made by Security (`SecKeyCreateRandomKey`, P-256) and kept as their X9.63 export, which the extension reads with CryptoKit.
 * An item that cannot be read back reads as no keys: that host makes new ones and registers again at its next connection.
 */
class IosPushKeyring(
    /** The full access group, team prefix included (`<TEAMID>.com.greenjeans.ahpclient.push`), as the app's Info.plist names it. */
    private val accessGroup: String,
) : PushKeyring {
    private val lock = Mutex()

    override suspend fun publicKeys(hostId: String): PushPublicKeys = lock.withLock {
        read(hostId)?.let { return@withLock it.publicKeys }
        val made = PushKeyRecord.of(newPrivateKey(), randomBytes(PushKeyRecord.AUTH_BYTES))
        write(hostId, made)
        made.publicKeys
    }

    override suspend fun binding(hostId: String): PushBinding? = lock.withLock { read(hostId)?.binding }

    override suspend fun setBinding(hostId: String, binding: PushBinding) = lock.withLock {
        val stored = read(hostId) ?: return@withLock
        write(hostId, stored.copy(binding = binding))
    }

    override suspend fun wipe(hostId: String) = lock.withLock {
        val status = withDictionary(baseQuery(hostId)) { SecItemDelete(it) }
        if (status != errSecSuccess && status != errSecItemNotFound) throw IOException("Keychain delete failed ($status)")
    }

    override suspend fun hostIds(): Set<String> = lock.withLock {
        val query = baseQuery(null) + mapOf(cf(kSecReturnAttributes) to true, cf(kSecMatchLimit) to cf(kSecMatchLimitAll))
        val found = copyMatching(query) ?: return@withLock emptySet()
        val account = cf(kSecAttrAccount)
        (found as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.get(account) as? String }.toSet()
    }

    private fun read(hostId: String): PushKeyRecord? {
        val query = baseQuery(hostId) + mapOf(cf(kSecReturnData) to true, cf(kSecMatchLimit) to cf(kSecMatchLimitOne))
        val data = copyMatching(query) as? NSData ?: return null
        return PushKeyRecord.decode(data.toByteArray().decodeToString())
    }

    private fun write(hostId: String, record: PushKeyRecord) {
        val value = utf8(record.encode())
        val update = mapOf<Any?, Any?>(cf(kSecValueData) to value, cf(kSecAttrAccessible) to cf(kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly))
        val updated = update(baseQuery(hostId), update)
        if (updated == errSecSuccess) return
        if (updated != errSecItemNotFound) throw IOException("Keychain update failed ($updated)")
        val added = withDictionary(baseQuery(hostId) + update) { SecItemAdd(it, null) }
        if (added == errSecDuplicateItem) {
            // Made by another caller between the two: update it instead.
            val again = update(baseQuery(hostId), update)
            if (again != errSecSuccess) throw IOException("Keychain update failed ($again)")
        } else if (added != errSecSuccess) {
            throw IOException("Keychain add failed ($added)")
        }
    }

    private fun update(query: Map<Any?, Any?>, changes: Map<Any?, Any?>): Int =
        withDictionary(query) { q -> withDictionary(changes) { c -> SecItemUpdate(q, c) } }

    private fun baseQuery(hostId: String?): Map<Any?, Any?> = buildMap {
        put(cf(kSecClass), cf(kSecClassGenericPassword))
        put(cf(kSecAttrService), SERVICE)
        put(cf(kSecAttrAccessGroup), accessGroup)
        put(cf(kSecAttrSynchronizable), false)
        if (hostId != null) put(cf(kSecAttrAccount), hostId)
    }

    private fun copyMatching(query: Map<Any?, Any?>): Any? = memScoped {
        val result = alloc<CFTypeRefVar>()
        val status = withDictionary(query) { SecItemCopyMatching(it, result.ptr) }
        if (status == errSecItemNotFound) return null
        if (status != errSecSuccess) throw IOException("Keychain read failed ($status)")
        CFBridgingRelease(result.value)
    }

    /** A fresh P-256 private key, as its X9.63 export (97 octets). Made in memory only: it is kept in the record, not as a Keychain key. */
    private fun newPrivateKey(): ByteArray {
        val params = mapOf<Any?, Any?>(cf(kSecAttrKeyType) to cf(kSecAttrKeyTypeECSECPrimeRandom), cf(kSecAttrKeySizeInBits) to 256)
        val key = withDictionary(params) { SecKeyCreateRandomKey(it, null) } ?: throw IOException("Could not make a push key")
        try {
            val exported: CFDataRef = SecKeyCopyExternalRepresentation(key, null) ?: throw IOException("Could not export the push key")
            val data = CFBridgingRelease(exported) as? NSData ?: throw IOException("Could not export the push key")
            return data.toByteArray()
        } finally {
            CFRelease(key)
        }
    }

    private fun randomBytes(size: Int): ByteArray {
        val out = ByteArray(size)
        out.usePinned { pinned ->
            if (SecRandomCopyBytes(kSecRandomDefault, size.toULong(), pinned.addressOf(0)) != errSecSuccess) throw IOException("No random bytes")
        }
        return out
    }

    companion object {
        /** The Keychain service of every host's push item. `PushKeychain.swift` reads the same. */
        const val SERVICE = "com.greenjeans.ahpclient.push.v1"

        /** The Info.plist key holding the shared access group, expanded at build time. */
        const val ACCESS_GROUP_PLIST_KEY = "HostlinePushKeychainGroup"

        /** A Security constant as the string (or object) it stands for, so it can be a key or value of a bridged dictionary. */
        private fun cf(ref: CFTypeRef?): Any = CFBridgingRelease(CFRetain(ref)) ?: error("null Security constant")

        /** [map] as a CFDictionary for the length of [block] only: retained before, released after. */
        private inline fun <T> withDictionary(map: Map<Any?, Any?>, block: (CFDictionaryRef?) -> T): T {
            val retained = CFBridgingRetain(map)
            try {
                return block(retained?.reinterpret())
            } finally {
                if (retained != null) CFRelease(retained)
            }
        }

        private fun utf8(text: String): NSData =
            NSString.create(string = text).dataUsingEncoding(NSUTF8StringEncoding) ?: error("not UTF-8")

        private fun NSData.toByteArray(): ByteArray {
            val len = length.toInt()
            if (len == 0) return ByteArray(0)
            val out = ByteArray(len)
            val src = bytes ?: return ByteArray(0)
            out.usePinned { memcpy(it.addressOf(0), src, len.toULong()) }
            return out
        }
    }
}
