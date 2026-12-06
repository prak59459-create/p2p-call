import CryptoKit
import Foundation

/// CI の通話テスト用(環境変数 P2PCALL_TEST_PAIR_URL がある時だけ動く。通常の起動では何もしない)。
/// Bluetooth の代わりに e2e/peer.mjs の /pair でペア情報を受け取り、
/// A: こちらから発信 → B: 相手からの着信に応答 を行い、送受信パケット数を標準エラーに出す。
@MainActor
enum E2ETestMode {
    static func runIfRequested(_ model: AppModel) {
        guard let pairURL = ProcessInfo.processInfo.environment["P2PCALL_TEST_PAIR_URL"] else { return }
        Task { await run(model, pairURL) }
    }

    private static func out(_ s: String) {
        FileHandle.standardError.write(Data("P2PCALL_E2E \(s)\n".utf8))
    }

    private static func post(_ url: String, _ body: [String: Any]) async throws -> [String: Any] {
        var req = URLRequest(url: URL(string: url)!)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try JSONSerialization.data(withJSONObject: body)
        let (d, res) = try await URLSession.shared.data(for: req)
        guard (res as? HTTPURLResponse)?.statusCode == 200 else { throw URLError(.badServerResponse) }
        return try JSONSerialization.jsonObject(with: d) as? [String: Any] ?? [:]
    }

    private static func until(_ what: String, _ seconds: Double, _ cond: () -> Bool) async -> Bool {
        let end = Date().addingTimeInterval(seconds)
        while !cond() {
            if Date() > end { out("TIMEOUT \(what)"); return false }
            try? await Task.sleep(nanoseconds: 200_000_000)
        }
        out("OK \(what)")
        return true
    }

    private static func isActive(_ s: CallState) -> Bool { if case .active = s { return true }; return false }
    private static func isIncoming(_ s: CallState) -> Bool { if case .incoming = s { return true }; return false }

    static func run(_ model: AppModel, _ pairURL: String) async {
        out("start")
        model.calls.trace = { out("trace \($0)") }
        do {
            let p = try await post("\(pairURL)/pair", ["pub": Identity.signPub, "role": "admin"])
            let pairId = p["pairId"] as! String, server = p["server"] as! String, peerPub = p["peerSignPub"] as! String
            _ = try await post("\(server)/api/register", [
                "pairId": pairId, "role": "admin", "signPub": Identity.signPub, "peerSignPub": peerPub,
                "sig": Identity.sign("p2pcall-register:\(pairId):admin:\(peerPub)"),
            ])
            model.store.myName = "シミュレータ"
            model.store.serverUrl = server
            model.store.savePairing(Pairing(pairId: pairId, serverUrl: server, peerName: p["peerName"] as? String ?? "", peerSignPub: peerPub),
                                    key: SymmetricKey(data: P2PCrypto.unb64u(p["key"] as! String)!))
        } catch {
            out("pair failed \(error)")
            return
        }
        model.signaling.connect()
        guard await until("signaling online", 30, { model.signaling.state == .online }) else { return }
        try? await Task.sleep(nanoseconds: 2_000_000_000)

        // A: こちらから発信
        model.calls.call()
        var ok = await until("A active", 60) { isActive(model.calls.state) }
        try? await Task.sleep(nanoseconds: 6_000_000_000)
        let a = await model.calls.statsSnapshot()
        out("STATS A \(a)")
        _ = await until("A ended", 30) { !isActive(model.calls.state) }
        _ = await until("A idle", 15) { model.calls.state == .idle }

        // B: 相手からの着信に応答
        _ = await until("B incoming", 90) { isIncoming(model.calls.state) }
        model.calls.answer()
        ok = await until("B active", 60) { isActive(model.calls.state) } && ok
        try? await Task.sleep(nanoseconds: 6_000_000_000)
        let b = await model.calls.statsSnapshot()
        out("STATS B \(b)")
        _ = await until("B ended", 30) { !isActive(model.calls.state) }

        let pass = ok && [a, b].allSatisfy { ($0["packetsReceived"] ?? 0) > 50 && ($0["packetsSent"] ?? 0) > 50 }
        out("DONE ok=\(pass)")
        for e in model.store.errors.prefix(10) { out("app-error \(e.code) \(e.message)") }
    }
}
