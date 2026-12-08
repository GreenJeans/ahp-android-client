import CryptoKit
import Foundation
import Security

/// One host's push keys as the app keeps them: the JSON of `dev.ahpclient.push.PushKeyRecord` (Kotlin), one Keychain item per host. The
/// Kotlin and Swift tests pin the same fixture. Only `v`, `d` (the P-256 private key, X9.63, 97 octets) and `a` (16 octets) are read here;
/// the binding fields are the app's.
enum PushKeyRecord {
    static let version = 1

    /// The keys [json] holds, or nil when it is not a version 1 record of the right shape (or its public half does not match its private key).
    static func decode(_ json: Data) -> WebPush.Keys? {
        guard
            let obj = (try? JSONSerialization.jsonObject(with: json)) as? [String: Any],
            let v = obj["v"] as? NSNumber, CFGetTypeID(v) != CFBooleanGetTypeID(), v.intValue == version, v.doubleValue == Double(version),
            let d = obj["d"] as? String, let x963 = Base64URL.decode(d), x963.count == 97, x963[0] == 0x04,
            let a = obj["a"] as? String, let auth = Base64URL.decode(a), auth.count == WebPush.authBytes,
            let key = try? P256.KeyAgreement.PrivateKey(x963Representation: x963),
            Array(key.publicKey.x963Representation) == Array(x963[0..<65])
        else { return nil }
        return WebPush.Keys(privateKey: key, auth: auth)
    }
}

/// Reads every host's push keys from the shared push access group (service `com.greenjeans.ahpclient.push.v1`, account = host id), as the app's
/// `IosPushKeyring` writes them. Read only: the extension never writes or deletes.
enum PushKeychain {
    static let service = "com.greenjeans.ahpclient.push.v1"
    static let accessGroupPlistKey = "HostlinePushKeychainGroup"

    enum ReadResult {
        /// The hosts' keys, by host id (empty: this phone holds none).
        case keys([String: WebPush.Keys])
        /// The Keychain could not be read (before the first unlock, or no access group): treated as "some keys", never as none.
        case unreadable
    }

    static func readAll(accessGroup: String?) -> ReadResult {
        guard let group = accessGroup, !group.isEmpty, !group.contains("$") else { return .unreadable }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccessGroup as String: group,
            kSecAttrSynchronizable as String: false,
            kSecReturnAttributes as String: true,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitAll,
        ]
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound { return .keys([:]) }
        guard status == errSecSuccess, let items = result as? [[String: Any]] else { return .unreadable }
        var keys: [String: WebPush.Keys] = [:]
        for item in items {
            guard let host = item[kSecAttrAccount as String] as? String, let data = item[kSecValueData as String] as? Data,
                  let parsed = PushKeyRecord.decode(data) else { continue }
            keys[host] = parsed
        }
        return .keys(keys)
    }
}
