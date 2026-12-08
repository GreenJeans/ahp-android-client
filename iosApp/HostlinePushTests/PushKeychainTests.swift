import XCTest
@testable import HostlinePushKit

/// The Keychain item's JSON, as the app (Kotlin `PushKeyRecord`) writes it: `PushKeyRecordTest.FIXTURE` is the same text.
final class PushKeychainTests: XCTestCase {
    static let fixture = #"{"v":1,"d":"BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw6rV1enDdSlPlU6a79x_-_qKHTsB6azeePEj4laAtwz3g","a":"BTBZMqHH6r4Tts7J_aSIgg"}"#
    private let rfcBody = "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN"

    func testTheKotlinFixtureReadsAsKeysThatOpenTheRfcMessage() throws {
        let keys = try XCTUnwrap(PushKeyRecord.decode(Data(Self.fixture.utf8)))
        XCTAssertEqual(Base64URL.encode(keys.publicPoint), "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4")
        XCTAssertEqual(WebPush.open(base64: rfcBody, keys: keys).flatMap { String(bytes: $0, encoding: .utf8) }, "When I grow up, I want to be a watermelon")
    }

    func testARecordWithABindingStillReads() {
        let bound = Self.fixture.dropLast() + #","endpoint":"https://relay.example/e/1","token":"tok","vapid":"BVapid"}"#
        XCTAssertNotNil(PushKeyRecord.decode(Data(bound.utf8)))
    }

    func testAnythingNotAVersion1RecordOfTheRightShapeReadsAsNone() {
        let f = Self.fixture
        let bad = [
            "", "not json", "[]",
            f.replacingOccurrences(of: #""v":1"#, with: #""v":2"#),
            f.replacingOccurrences(of: #""v":1"#, with: #""v":"1""#),
            f.replacingOccurrences(of: #""v":1"#, with: #""v":true"#),
            f.replacingOccurrences(of: #""v":1"#, with: #""v":1.5"#),
            f.replacingOccurrences(of: "BTBZMqHH6r4Tts7J_aSIgg", with: "BTBZMqHH6r4Tts7J_aSI"),
            f.replacingOccurrences(of: #""d":"BCV"#, with: #""d":"AiV"#),
            f.replacingOccurrences(of: #""d":""#, with: #""d":"AA"#),
            f.replacingOccurrences(of: "BTBZMqHH6r4Tts7J_aSIgg", with: "BTBZMqHH6r4Tts7J/aSIgg"),
            // The public half not matching the private key.
            f.replacingOccurrences(of: "BCVxsr7N", with: "BCVxsr7M"),
            #"{"v":1,"a":"BTBZMqHH6r4Tts7J_aSIgg"}"#,
        ]
        for text in bad { XCTAssertNil(PushKeyRecord.decode(Data(text.utf8)), text) }
    }

    func testAMissingOrUnexpandedAccessGroupIsUnreadableNotEmpty() {
        for group in [nil, "", "$(DEVELOPMENT_TEAM).com.greenjeans.ahpclient.push"] {
            guard case .unreadable = PushKeychain.readAll(accessGroup: group) else { return XCTFail("\(String(describing: group))") }
        }
    }
}
