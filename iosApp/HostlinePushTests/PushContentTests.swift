import CryptoKit
import XCTest
@testable import HostlinePushKit

/// Mirrors the app's `PushNoticeTest` / `PushDeliveryTest` (Kotlin) for what the extension shows.
final class PushContentTests: XCTestCase {
    private let ahpdWp = "ABEiM0RVZneImaq7zN3u_wAAEABBBHcYb-4-KB-dAzpkmU-CP344QVHnODCQw8KVQ0DylRU2AaDpAcIqekkqBMzlwkdophP3fHGzOABDkSlVN57BJyME8iLczpDERglwQBBZwKHKaygYCsO1bKdKSBXNIpsgM8WB1b3Oz1U7f0cx0oi_ZoLWHXIiaFZplAS7dS04pxl7gxgV8pFrzNoQ-czOzPBTSHythkPdk428jsYd9x7MFz5ZDPhqHqLpXDtwKfJojNUP0vHIFc_JsCrevaVwJQgSsCvMcZyxPYONAZwyuNrwDaSAMNQohVraTz7ECWb4qS3nN8t_H6AR2zExTU3GnSrPmDE"

    private func notice(_ json: String) -> PushNotice? { PushNotice.parse(Array(json.utf8)) }

    func testTitleAndBodyAreOneLineAndClamped() throws {
        let n = try XCTUnwrap(notice(#"{"title":"  A\n\tb\u0007  c ","body":"x\r\ny"}"#))
        XCTAssertEqual(n.title, "A b c")
        XCTAssertEqual(n.body, "x y")
        XCTAssertFalse(n.needsInput)
        let long = try XCTUnwrap(notice(#"{"title":"\#(String(repeating: "t", count: 500))","body":"\#(String(repeating: "b", count: 500))"}"#))
        XCTAssertEqual(long.title.utf16.count, PushNotice.maxTitle)
        XCTAssertTrue(long.title.hasSuffix("…"))
        XCTAssertEqual(long.body.utf16.count, PushNotice.maxBody)
    }

    func testNoTitleIsNoNotice() {
        for json in ["{}", #"{"title":""}"#, #"{"title":"   "}"#, #"{"title":7}"#, "[]", "nope"] { XCTAssertNil(notice(json), json) }
    }

    func testOnlySessionLikeUrisAreKept() {
        XCTAssertEqual(notice(#"{"title":"t","data":{"uri":"copilot:/abc"}}"#)?.uri, "copilot:/abc")
        for uri in ["https://evil.example", "javascript:alert(1)", "push://vapid", "x-ahpd-push://", "copilot:", "no-scheme", "a b:/c", ":x", "1abc:/x"] {
            XCTAssertNil(notice(#"{"title":"t","data":{"uri":"\#(uri)"}}"#)?.uri, uri)
        }
    }

    func testAMessageAHostsKeyOpensIsShownAsWordedAndNamesThatHost() throws {
        let keys = WebPush.Keys(
            privateKey: try P256.KeyAgreement.PrivateKey(rawRepresentation: Base64URL.decode("HSs8TV5vcIGSo7TF1uf4CRorPE1eb3CBkqO0xdbn-Ak")!),
            auth: Base64URL.decode("Dx4tPEtaaXiHlqW0w9Lh8A")!
        )
        let other = try XCTUnwrap(PushKeyRecord.decode(Data(PushKeychainTests.fixture.utf8)))
        let post = PushPost.decide(wp: ahpdWp, keys: ["direct:a": other, "direct:b": keys])
        XCTAssertEqual(post.hostId, "direct:b")
        XCTAssertEqual(post.title, "Session: Fix the login bug")
        XCTAssertEqual(post.uri, "copilot:/2f4c1d9e-1111-4222-8333-944455556666")
        XCTAssertEqual(post.thread, post.uri)
        XCTAssertTrue(post.needsInput)
    }

    func testAnythingElseIsTheFixedPlaceholderWithNothingOfTheMessage() throws {
        let other = try XCTUnwrap(PushKeyRecord.decode(Data(PushKeychainTests.fixture.utf8)))
        XCTAssertEqual(PushPost.decide(wp: ahpdWp, keys: ["h": other]), .placeholder)
        XCTAssertEqual(PushPost.decide(wp: nil, keys: ["h": other]), .placeholder)
        XCTAssertEqual(PushPost.decide(wp: ahpdWp, keys: [:]), .placeholder)
        XCTAssertEqual(PushPost.placeholder.title, "Hostline: a session needs you")
        XCTAssertNil(PushPost.placeholder.hostId)
    }

    func testTheWpIsReadBesideApsOrUnderData() {
        XCTAssertEqual(PushPost.wp(from: ["aps": ["mutable-content": 1], "wp": "abc"]), "abc")
        XCTAssertEqual(PushPost.wp(from: ["data": ["wp": "def"]]), "def")
        XCTAssertNil(PushPost.wp(from: ["aps": [:]]))
    }
}
