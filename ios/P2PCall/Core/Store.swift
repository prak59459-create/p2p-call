import CryptoKit
import Foundation
import Security

/// Keychain の小さなラッパー
enum Keychain {
    @discardableResult
    static func set(_ key: String, _ data: Data) -> Bool {
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrAccount as String: key,
                                kSecAttrService as String: "app.p2pcall"]
        SecItemDelete(q as CFDictionary)
        var add = q
        add[kSecValueData as String] = data
        add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        return SecItemAdd(add as CFDictionary, nil) == errSecSuccess
    }

    static func get(_ key: String) -> Data? {
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrAccount as String: key,
                                kSecAttrService as String: "app.p2pcall", kSecReturnData as String: true]
        var out: AnyObject?
        return SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess ? out as? Data : nil
    }

    static func delete(_ key: String) {
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrAccount as String: key,
                                kSecAttrService as String: "app.p2pcall"]
        SecItemDelete(q as CFDictionary)
    }
}

/// 端末の署名鍵(ECDSA P-256)。Keychain に保存する。
enum Identity {
    private static var cached: P256.Signing.PrivateKey?

    static var key: P256.Signing.PrivateKey {
        if let k = cached { return k }
        if let raw = Keychain.get("sign"), let k = try? P256.Signing.PrivateKey(rawRepresentation: raw) {
            cached = k
            return k
        }
        let k = P256.Signing.PrivateKey()
        Keychain.set("sign", k.rawRepresentation)
        cached = k
        return k
    }

    static var signPubRaw: Data { key.publicKey.x963Representation }
    static var signPub: String { P2PCrypto.b64u(signPubRaw) }
    static var deviceId: String { P2PCrypto.deviceId(signPubRaw) }

    static func sign(_ message: String) -> String {
        P2PCrypto.b64u((try! key.signature(for: Data(message.utf8))).rawRepresentation)
    }

    static func reset() {
        Keychain.delete("sign")
        cached = nil
    }
}

struct Pairing: Codable, Equatable {
    var pairId: String
    var serverUrl: String
    var peerName: String
    var peerSignPub: String
}

struct CallRecord: Codable, Identifiable {
    var id = UUID()
    var at: Date
    var dir: String // in / out
    var result: String // answered / missed / rejected / failed / cancelled / no_answer
    var durationSec: Int
}

struct ChangeRecord: Codable, Identifiable {
    var id = UUID()
    var at: Date
    var version: Int
    var keys: [String]
    var results: [String: String]? // Android から返った結果
}

struct ErrorRecord: Codable, Identifiable {
    var id = UUID()
    var at: Date
    var code: String
    var message: String
}

/// アプリ内の保存領域(共有鍵と署名鍵は Keychain、それ以外は UserDefaults)
@MainActor
final class Store: ObservableObject {
    private let ud = UserDefaults.standard

    @Published private(set) var pairing: Pairing?
    @Published var settings: SettingsDoc { didSet { save("settings", settings) } }
    @Published var presets: [Preset] { didSet { save("presets", presets) } }
    @Published var calls: [CallRecord] { didSet { save("calls", calls) } }
    @Published var changes: [ChangeRecord] { didSet { save("changes", changes) } }
    @Published var errors: [ErrorRecord] { didSet { save("errors", errors) } }
    @Published var lastStatus: DeviceStatus? { didSet { save("status", lastStatus) } }
    @Published var alerts: [String] { didSet { save("alerts", alerts) } }
    @Published var serverUrl: String { didSet { ud.set(serverUrl, forKey: "serverUrl") } }
    @Published var myName: String { didSet { ud.set(myName, forKey: "myName") } }
    @Published var ntfyServer: String { didSet { ud.set(ntfyServer, forKey: "ntfyServer") } }
    @Published var ntfyTopic: String { didSet { ud.set(ntfyTopic, forKey: "ntfyTopic") } }
    @Published var requireAuth: Bool { didSet { ud.set(requireAuth, forKey: "requireAuth") } }

    init() {
        func load<T: Decodable>(_ k: String, _ t: T.Type) -> T? {
            guard let d = UserDefaults.standard.data(forKey: k) else { return nil }
            return try? JSONDecoder().decode(t, from: d)
        }
        pairing = load("pairing", Pairing.self)
        settings = load("settings", SettingsDoc.self) ?? SettingsDoc()
        presets = load("presets", [Preset].self) ?? Preset.builtIn
        calls = load("calls", [CallRecord].self) ?? []
        changes = load("changes", [ChangeRecord].self) ?? []
        errors = load("errors", [ErrorRecord].self) ?? []
        lastStatus = load("status", DeviceStatus.self)
        alerts = load("alerts", [String].self) ?? []
        serverUrl = ud.string(forKey: "serverUrl") ?? ""
        myName = ud.string(forKey: "myName") ?? ""
        ntfyServer = ud.string(forKey: "ntfyServer") ?? "https://ntfy.sh"
        // 推測されにくい長いトピック名(通知本文には秘密情報を入れない)
        ntfyTopic = ud.string(forKey: "ntfyTopic") ?? "p2pcall_" + P2PCrypto.b64u(P2PCrypto.random(18))
        requireAuth = ud.object(forKey: "requireAuth") as? Bool ?? true
        ud.set(ntfyTopic, forKey: "ntfyTopic")
    }

    private func save<T: Encodable>(_ k: String, _ v: T) {
        ud.set(try? JSONEncoder().encode(v), forKey: k)
    }

    /// Keychain が使えない場合(署名なしビルドなど)でも起動中は動くよう、メモリにも持つ
    private var memKey: SymmetricKey?
    var key: SymmetricKey? { memKey ?? Keychain.get("e2e").map { SymmetricKey(data: $0) } }

    func savePairing(_ p: Pairing, key: SymmetricKey) {
        memKey = key
        if !Keychain.set("e2e", key.withUnsafeBytes { Data($0) }) { addError("keychain", "鍵を Keychain に保存できませんでした") }
        ud.set(0, forKey: "sendN")
        ud.set(0, forKey: "recvN")
        pairing = p
        save("pairing", p)
    }

    func replaceKey(_ key: SymmetricKey) {
        memKey = key
        Keychain.set("e2e", key.withUnsafeBytes { Data($0) })
    }

    /// 新しい鍵を一時保存(相手の key.rotated を待つ間)
    func stagePendingKey(_ key: SymmetricKey?) {
        if let key { Keychain.set("e2e.pending", key.withUnsafeBytes { Data($0) }) } else { Keychain.delete("e2e.pending") }
    }

    var pendingKey: SymmetricKey? { Keychain.get("e2e.pending").map { SymmetricKey(data: $0) } }

    func clearPairing() {
        memKey = nil
        Keychain.delete("e2e")
        Keychain.delete("e2e.pending")
        Identity.reset()
        pairing = nil
        ud.removeObject(forKey: "pairing")
        lastStatus = nil
        settings = SettingsDoc()
    }

    func nextSendN() -> Int {
        let n = ud.integer(forKey: "sendN") + 1
        ud.set(n, forKey: "sendN")
        return n
    }

    func acceptRecvN(_ n: Int) -> Bool {
        guard n > ud.integer(forKey: "recvN") else { return false }
        ud.set(n, forKey: "recvN")
        return true
    }

    func addCall(_ dir: String, _ result: String, _ sec: Int = 0) {
        calls.insert(CallRecord(at: Date(), dir: dir, result: result, durationSec: sec), at: 0)
        if calls.count > 200 { calls.removeLast() }
    }

    func addError(_ code: String, _ message: String) {
        errors.insert(ErrorRecord(at: Date(), code: code, message: message), at: 0)
        if errors.count > 100 { errors.removeLast() }
    }
}
