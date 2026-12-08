@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.ahpclient.push

import dev.ahpclient.platform.IOException
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.CoreFoundation.CFDataRef
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRetain
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanFalse
import platform.CoreFoundation.kCFBooleanTrue
import platform.Foundation.NSNumber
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
        val status = withQuery(hostId) { SecItemDelete(it) }
        if (status != errSecSuccess && status != errSecItemNotFound) throw IOException("Keychain delete failed ($status)")
    }

    override suspend fun hostIds(): Set<String> = lock.withLock {
        val found = copyMatching(null) { q ->
            CFDictionaryAddValue(q, kSecReturnAttributes, kCFBooleanTrue)
            CFDictionaryAddValue(q, kSecMatchLimit, kSecMatchLimitAll)
        } ?: return@withLock emptySet()
        val account = CFBridgingRelease(CFRetain(kSecAttrAccount))
        (found as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.get(account) as? String }.toSet()
    }

    private fun read(hostId: String): PushKeyRecord? {
        val data = copyMatching(hostId) { q ->
            CFDictionaryAddValue(q, kSecReturnData, kCFBooleanTrue)
            CFDictionaryAddValue(q, kSecMatchLimit, kSecMatchLimitOne)
        } as? NSData ?: return null
        return PushKeyRecord.decode(data.toByteArray().decodeToString())
    }

    private fun write(hostId: String, record: PushKeyRecord) {
        val value = utf8(record.encode())
        val updated = update(hostId, value)
        if (updated == errSecSuccess) return
        if (updated != errSecItemNotFound) throw IOException("Keychain update failed ($updated)")
        val added = withQuery(hostId) { q ->
            putObject(q, kSecValueData, value)
            CFDictionaryAddValue(q, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
            SecItemAdd(q, null)
        }
        if (added == errSecDuplicateItem) {
            // Made by another caller between the two: update it instead.
            val again = update(hostId, value)
            if (again != errSecSuccess) throw IOException("Keychain update failed ($again)")
        } else if (added != errSecSuccess) {
            throw IOException("Keychain add failed ($added)")
        }
    }

    private fun update(hostId: String, value: NSData): Int = withQuery(hostId) { q ->
        val changes = CFDictionaryCreateMutable(null, 2, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        try {
            putObject(changes, kSecValueData, value)
            CFDictionaryAddValue(changes, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
            SecItemUpdate(q, changes)
        } finally {
            CFRelease(changes)
        }
    }

    /**
     * Runs [block] with this keyring's query (class, service, access group, not synchronizable, and the host when given) as a CFDictionary
     * built with CF values throughout, as `KeychainSecureBox` does: Kotlin's `true` and numbers bridge to Kotlin's own NSNumber subclasses,
     * which Security refuses (`errSecParam`).
     */
    private inline fun <T> withQuery(hostId: String?, block: (CFMutableDictionaryRef?) -> T): T {
        val query = CFDictionaryCreateMutable(null, 8, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        try {
            CFDictionaryAddValue(query, kSecClass, kSecClassGenericPassword)
            putObject(query, kSecAttrService, SERVICE)
            putObject(query, kSecAttrAccessGroup, accessGroup)
            CFDictionaryAddValue(query, kSecAttrSynchronizable, kCFBooleanFalse)
            if (hostId != null) putObject(query, kSecAttrAccount, hostId)
            return block(query)
        } finally {
            CFRelease(query)
        }
    }

    private fun copyMatching(hostId: String?, extra: (CFMutableDictionaryRef?) -> Unit): Any? = memScoped {
        val result = alloc<CFTypeRefVar>()
        val status = withQuery(hostId) { q ->
            extra(q)
            SecItemCopyMatching(q, result.ptr)
        }
        if (status == errSecItemNotFound) return null
        if (status != errSecSuccess) throw IOException("Keychain read failed ($status)")
        CFBridgingRelease(result.value)
    }

    /** A fresh P-256 private key, as its X9.63 export (97 octets). Made in memory only: it is kept in the record, not as a Keychain key. */
    private fun newPrivateKey(): ByteArray {
        val params = CFDictionaryCreateMutable(null, 2, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        val key = try {
            CFDictionaryAddValue(params, kSecAttrKeyType, kSecAttrKeyTypeECSECPrimeRandom)
            putObject(params, kSecAttrKeySizeInBits, NSNumber(int = 256))
            SecKeyCreateRandomKey(params, null)
        } finally {
            CFRelease(params)
        } ?: throw IOException("Could not make a push key")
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

        /** Adds [value] (a Kotlin/Objective-C object: a String, NSData, NSNumber) to [dict] under the CF key [key]. */
        private fun putObject(dict: CFMutableDictionaryRef?, key: CFTypeRef?, value: Any) {
            val ref = CFBridgingRetain(value)
            try {
                CFDictionaryAddValue(dict, key, ref)
            } finally {
                if (ref != null) CFRelease(ref)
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
