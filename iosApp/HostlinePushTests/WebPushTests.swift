import CryptoKit
import XCTest
@testable import HostlinePushKit

/// The same vectors as the app's `WebPushCryptoTest` (Kotlin): RFC 8291 Appendix A, and a message sealed as `@ahpd/push` 0.16 seals one.
final class WebPushTests: XCTestCase {
    private func b(_ s: String) -> [UInt8] { Base64URL.decode(s)! }

    private func keys(scalar: String, auth: String) -> WebPush.Keys {
        WebPush.Keys(privateKey: try! P256.KeyAgreement.PrivateKey(rawRepresentation: b(scalar)), auth: b(auth))
    }

    private lazy var rfcKeys = keys(scalar: "q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94", auth: "BTBZMqHH6r4Tts7J_aSIgg")
    private let rfcBody = "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN"

    private lazy var ahpdKeys = keys(scalar: "HSs8TV5vcIGSo7TF1uf4CRorPE1eb3CBkqO0xdbn-Ak", auth: "Dx4tPEtaaXiHlqW0w9Lh8A")
    private let ahpdWp = "ABEiM0RVZneImaq7zN3u_wAAEABBBHcYb-4-KB-dAzpkmU-CP344QVHnODCQw8KVQ0DylRU2AaDpAcIqekkqBMzlwkdophP3fHGzOABDkSlVN57BJyME8iLczpDERglwQBBZwKHKaygYCsO1bKdKSBXNIpsgM8WB1b3Oz1U7f0cx0oi_ZoLWHXIiaFZplAS7dS04pxl7gxgV8pFrzNoQ-czOzPBTSHythkPdk428jsYd9x7MFz5ZDPhqHqLpXDtwKfJojNUP0vHIFc_JsCrevaVwJQgSsCvMcZyxPYONAZwyuNrwDaSAMNQohVraTz7ECWb4qS3nN8t_H6AR2zExTU3GnSrPmDE"
    private let ahpdPlain = #"{"title":"Session: Fix the login bug","body":"Attention needed in hostline.","data":{"uri":"copilot:/2f4c1d9e-1111-4222-8333-944455556666","kind":"needsInput"}}"#

    func testRfc8291AppendixAPublicKeyIsDerivedFromThePrivateKey() {
        XCTAssertEqual(Base64URL.encode(rfcKeys.publicPoint), "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4")
    }

    func testOpensTheRfc8291AppendixAMessage() {
        let plain = WebPush.open(base64: rfcBody, keys: rfcKeys)
        XCTAssertEqual(plain.flatMap { String(bytes: $0, encoding: .utf8) }, "When I grow up, I want to be a watermelon")
    }

    func testOpensAnAhpdSealedMessageAndReadsItAsANotice() throws {
        let plain = try XCTUnwrap(WebPush.open(base64: ahpdWp, keys: ahpdKeys))
        XCTAssertEqual(String(bytes: plain, encoding: .utf8), ahpdPlain)
        let notice = try XCTUnwrap(PushNotice.parse(plain))
        XCTAssertEqual(notice, PushNotice(title: "Session: Fix the login bug", body: "Attention needed in hostline.",
                                          uri: "copilot:/2f4c1d9e-1111-4222-8333-944455556666", needsInput: true))
    }

    func testAnotherInstallsKeysDoNotOpenIt() {
        XCTAssertNil(WebPush.open(base64: ahpdWp, keys: rfcKeys))
        XCTAssertNil(WebPush.open(base64: ahpdWp, keys: WebPush.Keys(privateKey: P256.KeyAgreement.PrivateKey(), auth: Array(repeating: 0, count: 16))))
        XCTAssertNil(WebPush.open(base64: ahpdWp, keys: keys(scalar: "HSs8TV5vcIGSo7TF1uf4CRorPE1eb3CBkqO0xdbn-Ak", auth: "AAAAAAAAAAAAAAAAAAAAAA")))
    }

    func testMalformedHeadersFailClosed() {
        let body = b(ahpdWp)
        XCTAssertNotNil(WebPush.open(body, keys: ahpdKeys))
        func set(_ x: [UInt8], _ changes: [Int: UInt8]) -> [UInt8] { var y = x; for (i, v) in changes { y[i] = v }; return y }
        let cases: [String: [UInt8]] = [
            "empty": [],
            "header only": Array(body.prefix(86)),
            "no ciphertext past the header": Array(body.prefix(86 + 16)),
            "a salt one byte different": set(body, [0: body[0] &+ 1]),
            "record size zero": set(body, [16: 0, 17: 0, 18: 0, 19: 0]),
            "record size 17, under the minimum": set(body, [16: 0, 17: 0, 18: 0, 19: 17]),
            "record size smaller than the record": set(body, [16: 0, 17: 0, 18: 0, 19: 40]),
            "key id length 64": set(body, [20: 64]),
            "key id length 66": set(body, [20: 66]),
            "key id length 0": set(body, [20: 0]),
            "compressed point marker": set(body, [21: 0x02]),
            "point off the curve": set(body, [21 + 64: body[21 + 64] &+ 1]),
            "point coordinate past the field": set(body, Dictionary(uniqueKeysWithValues: (22...53).map { ($0, UInt8(0xff)) })),
            "tag flipped": set(body, [body.count - 1: body[body.count - 1] ^ 1]),
            "ciphertext flipped": set(body, [90: body[90] ^ 0x40]),
            "truncated record": Array(body.dropLast()),
            "trailing garbage": body + [0, 0, 0],
            "far too long": Array(repeating: 0, count: WebPush.maxBodyBytes + 1),
        ]
        for (name, mutated) in cases { XCTAssertNil(WebPush.open(mutated, keys: ahpdKeys), name) }
    }

    func testARecordWithoutTheLastRecordDelimiterIsRefused() {
        XCTAssertNil(WebPush.open(seal(Array("hello".utf8), for: ahpdKeys, delimiter: 0x01), keys: ahpdKeys))
        XCTAssertEqual(WebPush.open(seal(Array("hello".utf8), for: ahpdKeys, delimiter: 0x02, padding: 5), keys: ahpdKeys), Array("hello".utf8))
        XCTAssertNil(WebPush.open(seal([], for: ahpdKeys, delimiter: 0x00, padding: 3), keys: ahpdKeys))
    }

    func testBase64ThatIsNotBase64urlIsRefused() {
        for wp in ["", "!!!!", "%%", "a", ahpdWp + "*", ahpdWp.replacingOccurrences(of: "-", with: "+"), String(repeating: "A", count: 20_000)] {
            XCTAssertNil(WebPush.open(base64: wp, keys: ahpdKeys), String(wp.prefix(40)))
        }
    }

    /// Seals as a Web Push sender would (a fresh sender key, a fixed salt), with any delimiter and padding: for the delimiter cases.
    private func seal(_ plain: [UInt8], for keys: WebPush.Keys, delimiter: UInt8, padding: Int = 0) -> [UInt8] {
        let sender = P256.KeyAgreement.PrivateKey()
        let asPublic = Array(sender.publicKey.x963Representation)
        let shared = try! sender.sharedSecretFromKeyAgreement(with: keys.privateKey.publicKey).withUnsafeBytes { Array($0) }
        let salt = (0..<16).map { UInt8($0) }
        let ikm = WebPush.hkdf(salt: keys.auth, ikm: shared, info: Array("WebPush: info".utf8) + [0] + keys.publicPoint + asPublic, length: 32)
        let cek = WebPush.hkdf(salt: salt, ikm: ikm, info: Array("Content-Encoding: aes128gcm".utf8) + [0], length: 16)
        let nonce = WebPush.hkdf(salt: salt, ikm: ikm, info: Array("Content-Encoding: nonce".utf8) + [0], length: 12)
        let box = try! AES.GCM.seal(plain + [delimiter] + Array(repeating: 0, count: padding), using: SymmetricKey(data: cek), nonce: AES.GCM.Nonce(data: nonce))
        return salt + [0, 0, 0x10, 0] + [65] + asPublic + Array(box.ciphertext) + Array(box.tag)
    }
}
