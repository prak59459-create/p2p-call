import CryptoKit
import XCTest

/// Android(CryptoTest.kt)・Node.js と同じ値になることを確認
final class CryptoTests: XCTestCase {
    let t = P2PCrypto.transcript(aSign: Data(repeating: 1, count: 65), aEph: Data(repeating: 2, count: 65),
                                 aNonce: Data(repeating: 3, count: 16), cSign: Data(repeating: 4, count: 65),
                                 cEph: Data(repeating: 5, count: 65), cNonce: Data(repeating: 6, count: 16))

    func testSasAndPairId() {
        XCTAssertEqual(P2PCrypto.sas(t), "557599")
        XCTAssertEqual(P2PCrypto.pairId(t), "12c604c6be539e661eea0f4aedd0ad0c")
    }

    func testSharedKeyAndOpen() throws {
        let k = P2PCrypto.sharedKey(rawSecret: Data(repeating: 9, count: 32), t: t)
        XCTAssertEqual(k.withUnsafeBytes { P2PCrypto.hex(Data($0)) },
                       "4ed7c7f6b6d994b1dd7b46f084a6565e9b912a3496010c062ca8f5a468564142")
        let box = P2PCrypto.unb64u("BwcHBwcHBwcHBwcHJAY7ZerJY1pkSSjaUuJb8_WC6F3pEecobicOsA")!
        let plain = try P2PCrypto.open(k, box, aad: Data("p2pcall-v1:abc".utf8))
        XCTAssertEqual(String(data: plain, encoding: .utf8), "{\"type\":\"x\"}")
    }

    func testEcdhSymmetric() throws {
        let a = P256.KeyAgreement.PrivateKey()
        let b = P256.KeyAgreement.PrivateKey()
        let ab = try a.sharedSecretFromKeyAgreement(with: b.publicKey)
        let ba = try b.sharedSecretFromKeyAgreement(with: a.publicKey)
        XCTAssertEqual(ab.withUnsafeBytes { Data($0) }, ba.withUnsafeBytes { Data($0) })
    }
}
