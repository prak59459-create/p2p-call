import CryptoKit
import Foundation

/// docs/PROTOCOL.md 1・2・4章の暗号処理(Android の Crypto.kt と同じ結果になる)
enum P2PCrypto {
    static func b64u(_ d: Data) -> String {
        d.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    static func unb64u(_ s: String) -> Data? {
        var b = s.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while b.count % 4 != 0 { b += "=" }
        return Data(base64Encoded: b)
    }

    static func hex(_ d: Data) -> String { d.map { String(format: "%02x", $0) }.joined() }

    static func sha256(_ parts: Data...) -> Data {
        var h = SHA256()
        for p in parts { h.update(data: p) }
        return Data(h.finalize())
    }

    static func random(_ n: Int) -> Data {
        var d = Data(count: n)
        _ = d.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, n, $0.baseAddress!) }
        return d
    }

    static func deviceId(_ signPubRaw: Data) -> String { String(hex(sha256(signPubRaw)).prefix(32)) }

    static func transcript(aSign: Data, aEph: Data, aNonce: Data, cSign: Data, cEph: Data, cNonce: Data) -> Data {
        Data("p2pcall-v1".utf8) + aSign + aEph + aNonce + cSign + cEph + cNonce
    }

    static func sas(_ t: Data) -> String {
        let h = sha256(Data("sas".utf8), t)
        let v = h.prefix(4).reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }
        return String(format: "%06d", v % 1_000_000)
    }

    static func pairId(_ t: Data) -> String { String(hex(sha256(Data("pair".utf8), t)).prefix(32)) }

    static func sharedKey(ecdh: SharedSecret, t: Data) -> SymmetricKey {
        ecdh.hkdfDerivedSymmetricKey(using: SHA256.self, salt: sha256(t), sharedInfo: Data("p2pcall-v1-e2e".utf8), outputByteCount: 32)
    }

    /// テスト用: 生の秘密値から鍵を導出
    static func sharedKey(rawSecret: Data, t: Data) -> SymmetricKey {
        HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: rawSecret), salt: sha256(t),
                               info: Data("p2pcall-v1-e2e".utf8), outputByteCount: 32)
    }

    /// iv(12) ‖ 暗号文 ‖ tag(16)
    static func seal(_ key: SymmetricKey, _ plain: Data, aad: Data) throws -> Data {
        let box = try AES.GCM.seal(plain, using: key, authenticating: aad)
        return box.combined!
    }

    static func open(_ key: SymmetricKey, _ box: Data, aad: Data) throws -> Data {
        try AES.GCM.open(AES.GCM.SealedBox(combined: box), using: key, authenticating: aad)
    }
}
