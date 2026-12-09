import CryptoKit
import Foundation

/// Opens a Web Push message sealed for this install (RFC 8291 over RFC 8188 `aes128gcm`) with CryptoKit: the Swift twin of the app's
/// `WebPushCrypto` (Android). Anything that is not exactly one well-formed record for these keys is refused with nil, never a throw.
///
/// The header is held to strict bounds: salt 16 octets, a record size of at least 18, a key id of exactly 65 octets that is an uncompressed
/// P-256 point on the curve, one record no longer than the record size, a GCM tag that verifies, and a last-record delimiter (`0x02`) after the
/// content with only zero padding behind it.
enum WebPush {
    static let saltBytes = 16
    static let rsBytes = 4
    static let keyIdBytes = 65
    static let headerBytes = saltBytes + rsBytes + 1 + keyIdBytes
    static let tagBytes = 16
    static let authBytes = 16
    static let minRecordSize = 18

    /// Larger than any message APNs carries (4 KB of payload, base64 in it): anything bigger is refused before any work.
    static let maxBodyBytes = 8_192

    /// One host's keys: the P-256 private key and the 16-octet auth secret.
    struct Keys {
        let privateKey: P256.KeyAgreement.PrivateKey
        let auth: [UInt8]

        /// The uncompressed public point (65 octets): the registration's `p256dh`.
        var publicPoint: [UInt8] { Array(privateKey.publicKey.x963Representation) }
    }

    /// [wp], the base64url Web Push message the relay forwards, opened with [keys]; nil for anything that is not one.
    static func open(base64 wp: String, keys: Keys) -> [UInt8]? {
        if wp.utf8.count > maxBodyBytes * 4 / 3 + 4 { return nil }
        guard let body = Base64URL.decode(wp.trimmingCharacters(in: .whitespacesAndNewlines), allowTrailingPadding: true) else { return nil }
        return open(body, keys: keys)
    }

    static func open(_ body: [UInt8], keys: Keys) -> [UInt8]? {
        if body.count > maxBodyBytes || body.count < headerBytes + tagBytes + 1 { return nil }
        if keys.auth.count != authBytes { return nil }
        let salt = Array(body[0..<saltBytes])
        let rs = (UInt32(body[16]) << 24) | (UInt32(body[17]) << 16) | (UInt32(body[18]) << 8) | UInt32(body[19])
        if rs < minRecordSize { return nil }
        if Int(body[20]) != keyIdBytes { return nil }
        let asPublic = Array(body[21..<(21 + keyIdBytes)])
        if asPublic[0] != 0x04 { return nil }
        // CryptoKit refuses a point that is not on the curve: it is never handed to ECDH.
        guard let senderKey = try? P256.KeyAgreement.PublicKey(x963Representation: asPublic) else { return nil }
        let record = Array(body[headerBytes...])
        // One record only: ahpd sends one, a few hundred bytes.
        if record.count > Int(rs) || record.count < tagBytes + 1 { return nil }

        guard let shared = try? keys.privateKey.sharedSecretFromKeyAgreement(with: senderKey) else { return nil }
        let ecdh = shared.withUnsafeBytes { Array($0) }
        let keyInfo = Array("WebPush: info".utf8) + [0] + keys.publicPoint + asPublic
        let ikm = hkdf(salt: keys.auth, ikm: ecdh, info: keyInfo, length: 32)
        let cek = hkdf(salt: salt, ikm: ikm, info: Array("Content-Encoding: aes128gcm".utf8) + [0], length: 16)
        let nonce = hkdf(salt: salt, ikm: ikm, info: Array("Content-Encoding: nonce".utf8) + [0], length: 12)

        guard
            let gcmNonce = try? AES.GCM.Nonce(data: nonce),
            let box = try? AES.GCM.SealedBox(nonce: gcmNonce, ciphertext: record.dropLast(tagBytes), tag: record.suffix(tagBytes)),
            let opened = try? AES.GCM.open(box, using: SymmetricKey(data: cek))
        else { return nil }
        let padded = Array(opened)
        // The last record ends with the delimiter 2, then any padding of zeros (RFC 8188 §2).
        var end = padded.count - 1
        while end >= 0 && padded[end] == 0 { end -= 1 }
        if end < 0 || padded[end] != 0x02 { return nil }
        return Array(padded[0..<end])
    }

    /// RFC 5869 HKDF-SHA-256, for at most one block of output (all RFC 8291 needs).
    static func hkdf(salt: [UInt8], ikm: [UInt8], info: [UInt8], length: Int) -> [UInt8] {
        precondition(length <= 32)
        let prk = HMAC<SHA256>.authenticationCode(for: ikm, using: SymmetricKey(data: salt))
        let okm = HMAC<SHA256>.authenticationCode(for: info + [1], using: SymmetricKey(data: Array(prk)))
        return Array(Array(okm).prefix(length))
    }
}

/// Base64url without padding, strictly: only `A–Z a–z 0–9 - _` (a `+` or `/` is refused).
enum Base64URL {
    static func decode(_ text: String, allowTrailingPadding: Bool = false) -> [UInt8]? {
        var s = Substring(text)
        if allowTrailingPadding { while s.hasSuffix("=") { s = s.dropLast() } }
        if s.isEmpty || s.count % 4 == 1 { return nil }
        for c in s.unicodeScalars {
            let ok = (c >= "A" && c <= "Z") || (c >= "a" && c <= "z") || (c >= "0" && c <= "9") || c == "-" || c == "_"
            if !ok { return nil }
        }
        var standard = s.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while standard.count % 4 != 0 { standard += "=" }
        guard let data = Data(base64Encoded: standard) else { return nil }
        return Array(data)
    }

    static func encode(_ bytes: [UInt8]) -> String {
        Data(bytes).base64EncodedString()
            .replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }
}
