import CryptoKit
import Foundation

enum LinkState { case offline, connecting, online }

struct PeerMessage {
    var type: String
    var data: [String: Any]
    var ts: Int64
    var queued: Bool
}

/// シグナリングサーバーとの WebSocket(docs/PROTOCOL.md 3・4章)
@MainActor
final class Signaling: ObservableObject {
    @Published private(set) var state: LinkState = .offline
    @Published private(set) var peerOnline = false

    var onMessage: ((PeerMessage) -> Void)?
    var onEvent: (([String: Any]) -> Void)?

    private let store: Store
    private var task: URLSessionWebSocketTask?
    private var wanted = false
    private var backoff: Double = 1
    private var iceWaiter: CheckedContinuation<[[String: Any]], Never>?
    private var pingTimer: Timer?

    init(store: Store) { self.store = store }

    func connect() {
        wanted = true
        guard task == nil, let p = store.pairing else { return }
        let base = p.serverUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            .replacingOccurrences(of: "https://", with: "wss://").replacingOccurrences(of: "http://", with: "ws://")
        guard let url = URL(string: "\(base)/ws/\(p.pairId)/\(Identity.deviceId)") else { return }
        state = .connecting
        let t = URLSession.shared.webSocketTask(with: url)
        task = t
        t.resume()
        receive(t)
        pingTimer?.invalidate()
        pingTimer = Timer.scheduledTimer(withTimeInterval: 25, repeats: true) { [weak self] _ in
            Task { @MainActor in self?.sendRaw(["t": "ping"]) }
        }
    }

    func disconnect() {
        wanted = false
        pingTimer?.invalidate()
        task?.cancel(with: .normalClosure, reason: nil)
        task = nil
        state = .offline
        peerOnline = false
    }

    func reconnectNow() {
        backoff = 1
        task?.cancel(with: .goingAway, reason: nil)
        task = nil
        if wanted { connect() }
    }

    private func receive(_ t: URLSessionWebSocketTask) {
        t.receive { [weak self] result in
            Task { @MainActor in
                guard let self, t === self.task else { return }
                switch result {
                case .success(.string(let s)):
                    self.handle(s)
                    self.receive(t)
                case .success:
                    self.receive(t)
                case .failure:
                    self.closed()
                }
            }
        }
    }

    private func closed() {
        task = nil
        state = .offline
        peerOnline = false
        guard wanted else { return }
        let wait = backoff
        backoff = min(backoff * 2, 30)
        DispatchQueue.main.asyncAfter(deadline: .now() + wait) { [weak self] in
            guard let self, self.wanted, self.task == nil else { return }
            self.connect()
        }
    }

    private func handle(_ text: String) {
        guard let d = text.data(using: .utf8), let m = try? JSONSerialization.jsonObject(with: d) as? [String: Any],
              let p = store.pairing else { return }
        switch m["t"] as? String {
        case "challenge":
            let sig = Identity.sign("p2pcall-auth:\(p.pairId):\(m["nonce"] as? String ?? "")")
            sendRaw(["t": "auth", "sig": sig])
        case "auth.ok":
            backoff = 1
            state = .online
            peerOnline = m["peerOnline"] as? Bool ?? false
            if let alerts = m["alerts"] as? [[String: Any]], !alerts.isEmpty {
                for a in alerts { store.alerts.insert(Self.describe(a), at: 0) }
            }
            // iPhone 着信通知の宛先(ntfy)を登録
            sendRaw(["t": "push.register", "kind": "ntfy", "server": store.ntfyServer, "topic": store.ntfyTopic])
            onEvent?(m)
        case "peer":
            peerOnline = m["online"] as? Bool ?? false
            onEvent?(m)
        case "relay":
            decrypt(m)
        case "ice":
            iceWaiter?.resume(returning: m["iceServers"] as? [[String: Any]] ?? [])
            iceWaiter = nil
        case "alert":
            store.alerts.insert(Self.describe(m), at: 0)
        case "pong", "relay.ack", "push.ok":
            break
        default:
            onEvent?(m)
        }
    }

    static func describe(_ a: [String: Any]) -> String {
        let code = a["code"] as? String ?? ""
        let label = ["unknown_device": "未登録の端末が接続しようとしました", "bad_signature": "署名が不正な接続がありました",
                     "auth_timeout": "認証されない接続がありました", "push_failed": "通知の送信に失敗しました"][code] ?? code
        let at = (a["at"] as? Double).map { Date(timeIntervalSince1970: $0 / 1000) } ?? Date()
        return "\(at.formatted(date: .abbreviated, time: .shortened))  \(label)"
    }

    private func aad(_ pairId: String) -> Data { Data("p2pcall-v1:\(pairId)".utf8) }

    private func decrypt(_ m: [String: Any]) {
        guard let p = store.pairing, let body = (m["body"] as? String).flatMap(P2PCrypto.unb64u) else { return }
        var plain: Data?
        for k in [store.key, store.pendingKey].compactMap({ $0 }) {
            if let x = try? P2PCrypto.open(k, body, aad: aad(p.pairId)) { plain = x; break }
        }
        guard let plain, let o = try? JSONSerialization.jsonObject(with: plain) as? [String: Any] else {
            store.addError("decrypt_failed", "受信データを復号できませんでした")
            return
        }
        guard store.acceptRecvN(o["n"] as? Int ?? 0) else {
            store.addError("replay", "古いメッセージを破棄しました")
            return
        }
        onMessage?(PeerMessage(type: o["type"] as? String ?? "", data: o["data"] as? [String: Any] ?? [:],
                               ts: (o["ts"] as? NSNumber)?.int64Value ?? 0, queued: m["queued"] as? Bool ?? false))
    }

    @discardableResult
    func send(_ type: String, _ data: [String: Any] = [:], store save: Bool = false, ttl: Int = 86400,
              push: String? = nil, key: SymmetricKey? = nil) -> Bool {
        guard let p = store.pairing, let k = key ?? store.key else { return false }
        let plain: [String: Any] = ["type": type, "n": store.nextSendN(), "ts": Int64(Date().timeIntervalSince1970 * 1000), "data": data]
        guard let pd = try? JSONSerialization.data(withJSONObject: plain),
              let box = try? P2PCrypto.seal(k, pd, aad: aad(p.pairId)) else { return false }
        var msg: [String: Any] = ["t": "relay", "body": P2PCrypto.b64u(box), "store": save, "ttl": ttl]
        if let push { msg["push"] = push }
        return sendRaw(msg)
    }

    @discardableResult
    func sendRaw(_ o: [String: Any]) -> Bool {
        guard let task, let d = try? JSONSerialization.data(withJSONObject: o), let s = String(data: d, encoding: .utf8) else { return false }
        task.send(.string(s)) { _ in }
        return true
    }

    func fetchIceServers() async -> [[String: Any]] {
        guard state == .online else { return [] }
        return await withCheckedContinuation { c in
            iceWaiter = c
            sendRaw(["t": "ice"])
            DispatchQueue.main.asyncAfter(deadline: .now() + 5) { [weak self] in
                if let w = self?.iceWaiter { self?.iceWaiter = nil; w.resume(returning: []) }
            }
        }
    }

    func awaitOnline(_ seconds: Double) async -> Bool {
        let end = Date().addingTimeInterval(seconds)
        while state != .online {
            if Date() > end { return false }
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        return true
    }
}
