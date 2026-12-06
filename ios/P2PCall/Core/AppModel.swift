import CryptoKit
import Foundation
import LocalAuthentication
import SwiftUI

/// 画面全体で共有する状態。遠隔設定・状態確認・鍵更新などの管理者操作もここで扱う。
@MainActor
final class AppModel: ObservableObject {
    let store: Store
    let signaling: Signaling
    let calls: CallManager
    @Published var lastResult: ChangeRecord?
    @Published var unlocked = false

    init() {
        let store = Store()
        self.store = store
        signaling = Signaling(store: store)
        calls = CallManager(store: store, signaling: signaling)
        signaling.onMessage = { [weak self] m in self?.onMessage(m) }
        signaling.onEvent = { [weak self] e in self?.onEvent(e) }
        E2ETestMode.runIfRequested(self)
    }

    private func onMessage(_ m: PeerMessage) {
        switch m.type {
        case "settings.result":
            let v = m.data["version"] as? Int ?? 0
            let results = m.data["results"] as? [String: String] ?? [:]
            if let i = store.changes.firstIndex(where: { $0.version == v }) {
                store.changes[i].results = results
                lastResult = store.changes[i]
            }
        case "status.report":
            if let d = try? JSONSerialization.data(withJSONObject: m.data),
               let s = try? JSONDecoder().decode(DeviceStatus.self, from: d) {
                store.lastStatus = s
            }
        case "key.rotated":
            if let k = store.pendingKey {
                store.replaceKey(k)
                store.stagePendingKey(nil)
            }
        default:
            calls.onPeerMessage(m)
        }
    }

    private func onEvent(_ e: [String: Any]) {
        switch e["t"] as? String {
        case "auth.ok":
            signaling.send("status.request", [:], store: true, ttl: 3600)
        case "unpaired":
            store.clearPairing()
        default: break
        }
    }

    // MARK: 遠隔設定(docs/PROTOCOL.md 5章)
    /// 設定を Android に送る。Android がオフラインならサーバーに保存され、次の接続時に届く(+通知で起こす)。
    func pushSettings(_ new: SettingsDoc) {
        var doc = new
        let keys = doc.changedKeys(from: store.settings)
        guard !keys.isEmpty else { return }
        doc.version = store.settings.version + 1
        doc.updatedAt = Int64(Date().timeIntervalSince1970 * 1000)
        store.settings = doc
        store.changes.insert(ChangeRecord(at: Date(), version: doc.version, keys: keys, results: nil), at: 0)
        signaling.send("settings.update", doc.toJSONObject(), store: true, ttl: 7 * 86400, push: "wake")
    }

    func requestStatus() {
        signaling.send("status.request", [:], store: true, ttl: 3600, push: "wake")
    }

    func rotateKey() {
        let newKey = SymmetricKey(size: .bits256)
        store.stagePendingKey(newKey)
        signaling.send("key.rotate", ["newKey": newKey.withUnsafeBytes { P2PCrypto.b64u(Data($0)) }, "id": UUID().uuidString],
                       store: true, ttl: 7 * 86400, push: "wake")
    }

    func unpair() {
        signaling.sendRaw(["t": "unpair"])
        store.clearPairing()
        signaling.disconnect()
    }

    // MARK: 管理者認証(Face ID / パスコード)
    func unlock() {
        guard store.requireAuth else { unlocked = true; return }
        let ctx = LAContext()
        ctx.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: "管理設定を開きます") { ok, _ in
            Task { @MainActor in self.unlocked = ok }
        }
    }

    func handleURL(_ url: URL) {
        guard url.scheme == "p2pcall" else { return }
        if url.host == "incoming" {
            // 通知をタップして開いた = 応答する意思。60 秒以内に届いた着信には自動で応答する
            calls.answerNextIncomingUntil = Date().addingTimeInterval(60)
        }
        signaling.connect()
    }
}
