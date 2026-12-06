import AVFoundation
import Foundation
import Network
import WebRTC

enum EndReason { case normal, rejected, busy, noAnswer, failed, offline, cancelled, suspended, dnd }

enum CallState: Equatable {
    case idle
    case outgoing(callId: String, ringing: Bool)
    case incoming(callId: String, name: String)
    case connecting(callId: String)
    case active(callId: String, startedAt: Date, reconnecting: Bool)
    case ended(EndReason)

    var callId: String? {
        switch self {
        case .outgoing(let id, _), .incoming(let id, _), .connecting(let id), .active(let id, _, _): return id
        default: return nil
        }
    }

    var isBusy: Bool { callId != nil }
}

/// iPhone 側の音声通話(Android の CallManager.kt と同じ流れ)。非トリクル SDP、発信側が ICE 再起動を行う。
@MainActor
final class CallManager: NSObject, ObservableObject {
    @Published private(set) var state: CallState = .idle
    @Published private(set) var muted = false
    @Published private(set) var speaker = false

    /// 処理の進み具合(自動テストのログ用)
    var trace: ((String) -> Void)?

    /// p2pcall://incoming で開かれた直後は、届いた着信に自動で応答する(通知タップ = 応答の意思)
    var answerNextIncomingUntil: Date?

    private let store: Store
    private let signaling: Signaling
    private static let factory: RTCPeerConnectionFactory = {
        RTCInitializeSSL()
        return RTCPeerConnectionFactory()
    }()
    private var pc: RTCPeerConnection?
    private var track: RTCAudioTrack?
    private var pendingOffer: String?
    private var isCaller = false
    private var timeoutTask: Task<Void, Never>?
    private var restartTask: Task<Void, Never>?
    private var restartTries = 0
    private var gatherWaiters: [CheckedContinuation<Void, Never>] = []
    private let pathMonitor = NWPathMonitor()
    private var lastPath: NWPath.Status?
    private var lastInterface: NWInterface.InterfaceType?

    init(store: Store, signaling: Signaling) {
        self.store = store
        self.signaling = signaling
        super.init()
        let rtcAudio = RTCAudioSession.sharedInstance()
        rtcAudio.useManualAudio = false
        pathMonitor.pathUpdateHandler = { [weak self] path in
            Task { @MainActor in self?.onPath(path) }
        }
        pathMonitor.start(queue: .main)
    }

    private var settings: SettingsDoc { store.settings }

    // MARK: 発信
    func call() {
        guard !state.isBusy, store.pairing != nil else { return }
        let callId = UUID().uuidString
        isCaller = true
        state = .outgoing(callId: callId, ringing: false)
        Task {
            signaling.connect()
            guard await signaling.awaitOnline(10) else { return fail("server_unreachable", "サーバーにつながりません", .offline) }
            do {
                trace?("call: createPeer")
                try await createPeer()
                trace?("call: createOffer")
                let sdp = try await createLocal(offer: true, iceRestart: false)
                trace?("call: send offer (\(sdp.count) bytes)")
                signaling.send("call.offer", ["callId": callId, "sdp": sdp, "name": store.myName], store: true, ttl: 60, push: "call")
                startTimeout(callId, seconds: Double(settings.network.connectTimeoutSec) + 30, reason: .noAnswer)
            } catch {
                fail("webrtc_error", "通話の準備に失敗しました: \(error.localizedDescription)", .failed)
            }
        }
    }

    // MARK: 着信
    func answer() {
        guard case .incoming(let callId, _) = state, let offer = pendingOffer else { return }
        state = .connecting(callId: callId)
        Task {
            do {
                try await createPeer()
                try await setRemote(.offer, offer)
                let sdp = try await createLocal(offer: false, iceRestart: false)
                signaling.send("call.answer", ["callId": callId, "sdp": sdp])
                startTimeout(callId, seconds: Double(settings.network.connectTimeoutSec), reason: .failed)
            } catch {
                fail("webrtc_error", "通話の接続に失敗しました", .failed)
            }
        }
    }

    func reject() {
        guard case .incoming(let callId, _) = state else { return }
        signaling.send("call.reject", ["callId": callId, "reason": "declined"])
        store.addCall("in", "rejected")
        end(.rejected)
    }

    func hangUp() {
        switch state {
        case .outgoing(let id, _):
            signaling.send("call.cancel", ["callId": id], store: true, ttl: 60)
            signaling.sendRaw(["t": "ring.stop"])
            store.addCall("out", "cancelled")
            end(.cancelled)
        case .connecting(let id):
            signaling.send("call.end", ["callId": id])
            end(.normal)
        case .active(let id, let started, _):
            signaling.send("call.end", ["callId": id])
            store.addCall(isCaller ? "out" : "in", "answered", Int(Date().timeIntervalSince(started)))
            end(.normal)
        case .incoming:
            reject()
        default: break
        }
    }

    func setMuted(_ m: Bool) {
        muted = m
        track?.isEnabled = !m
    }

    func setSpeaker(_ on: Bool) {
        speaker = on
        let s = RTCAudioSession.sharedInstance()
        s.lockForConfiguration()
        try? s.overrideOutputAudioPort(on ? .speaker : .none)
        s.unlockForConfiguration()
    }

    /// 送受信した音声パケット数・バイト数(通話品質の確認・自動テスト用)
    func statsSnapshot() async -> [String: Int] {
        guard let pc else { return [:] }
        return await withCheckedContinuation { c in
            pc.statistics { report in
                var out: [String: Int] = [:]
                for s in report.statistics.values where (s.values["kind"] as? String) == "audio" {
                    let keys: [String] = s.type == "inbound-rtp" ? ["packetsReceived", "bytesReceived", "packetsLost"]
                        : s.type == "outbound-rtp" ? ["packetsSent", "bytesSent"] : []
                    for k in keys { out[k, default: 0] += (s.values[k] as? NSNumber)?.intValue ?? 0 }
                }
                c.resume(returning: out)
            }
        }
    }

    // MARK: 受信
    func onPeerMessage(_ m: PeerMessage) {
        let callId = m.data["callId"] as? String
        switch m.type {
        case "call.offer":
            onOffer(m)
        case "call.ringing":
            if case .outgoing(let id, _) = state, id == callId { state = .outgoing(callId: id, ringing: true) }
        case "call.answer":
            guard case .outgoing(let id, _) = state, id == callId, let sdp = m.data["sdp"] as? String else { return }
            state = .connecting(callId: id)
            Task {
                do { try await setRemote(.answer, sdp) } catch { fail("webrtc_error", "相手の応答を処理できません", .failed) }
            }
            startTimeout(id, seconds: Double(settings.network.connectTimeoutSec), reason: .failed)
        case "call.reject":
            guard state.callId == callId else { return }
            store.addCall("out", "rejected")
            switch m.data["reason"] as? String {
            case "busy": end(.busy)
            case "dnd": end(.dnd)
            case "suspended": end(.suspended)
            default: end(.rejected)
            }
        case "call.cancel":
            guard state.callId == callId else { return }
            if case .incoming = state { store.addCall("in", "missed") }
            end(.cancelled)
        case "call.end":
            guard state.callId == callId else { return }
            if case .active(_, let started, _) = state {
                store.addCall(isCaller ? "out" : "in", "answered", Int(Date().timeIntervalSince(started)))
            }
            end(.normal)
        case "call.restart":
            guard state.callId == callId else { return }
            onRestart(m.data)
        default: break
        }
    }

    private func onOffer(_ m: PeerMessage) {
        guard let callId = m.data["callId"] as? String, let sdp = m.data["sdp"] as? String else { return }
        if Int64(Date().timeIntervalSince1970 * 1000) - m.ts > 60_000 {
            store.addCall("in", "missed")
            return
        }
        if state.isBusy {
            signaling.send("call.reject", ["callId": callId, "reason": "busy"])
            return
        }
        isCaller = false
        pendingOffer = sdp
        let name = (m.data["name"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? store.pairing?.peerName ?? ""
        state = .incoming(callId: callId, name: name)
        signaling.send("call.ringing", ["callId": callId])
        startTimeout(callId, seconds: 45, reason: .noAnswer)
        if let until = answerNextIncomingUntil, until > Date() {
            answerNextIncomingUntil = nil
            answer()
        }
    }

    // MARK: WebRTC
    private func createPeer() async throws {
        let s = settings
        let audioSession = RTCAudioSession.sharedInstance()
        audioSession.lockForConfiguration()
        let cfgAudio = RTCAudioSessionConfiguration.webRTC()
        cfgAudio.category = AVAudioSession.Category.playAndRecord.rawValue
        cfgAudio.mode = AVAudioSession.Mode.voiceChat.rawValue
        cfgAudio.categoryOptions = [.allowBluetooth, .duckOthers]
        try? audioSession.setConfiguration(cfgAudio, active: true)
        audioSession.unlockForConfiguration()

        trace?("peer: audio session configured")
        var servers: [RTCIceServer] = []
        if !s.network.stunUrls.isEmpty { servers.append(RTCIceServer(urlStrings: s.network.stunUrls)) }
        if s.network.turnEnabled {
            for o in await signaling.fetchIceServers() {
                let urls = ((o["urls"] as? [String]) ?? [(o["urls"] as? String) ?? ""]).filter { $0.hasPrefix("turn") }
                if !urls.isEmpty {
                    servers.append(RTCIceServer(urlStrings: urls, username: o["username"] as? String, credential: o["credential"] as? String))
                }
            }
        }
        trace?("peer: ice servers \(servers.count)")
        let config = RTCConfiguration()
        config.iceServers = servers
        config.sdpSemantics = .unifiedPlan
        config.iceTransportPolicy = (s.network.forceRelay || !s.network.p2pFirst) ? .relay : .all
        config.continualGatheringPolicy = .gatherOnce
        config.audioJitterBufferMaxPackets = Int32(s.network.jitterBufferMaxPackets)
        config.audioJitterBufferFastAccelerate = true

        let constraints = RTCMediaConstraints(mandatoryConstraints: [
            "googEchoCancellation": s.audio.echoCancellation ? "true" : "false",
            "googNoiseSuppression": s.audio.noiseSuppression ? "true" : "false",
            "googAutoGainControl": s.audio.autoGainControl ? "true" : "false",
        ], optionalConstraints: nil)
        let source = Self.factory.audioSource(with: constraints)
        let t = Self.factory.audioTrack(with: source, trackId: "audio0")
        t.isEnabled = !muted
        track = t
        guard let pc = Self.factory.peerConnection(with: config, constraints: RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil), delegate: self) else {
            throw NSError(domain: "p2pcall", code: 1, userInfo: [NSLocalizedDescriptionKey: "PeerConnection を作れません"])
        }
        self.pc = pc
        if let sender = pc.add(t, streamIds: ["stream0"]) {
            let p = sender.parameters
            for e in p.encodings { e.maxBitrateBps = NSNumber(value: s.effectiveBitrate) }
            sender.parameters = p
        }
        setSpeaker(false) // iPhone は受話口から(スピーカーは画面で切り替え)
    }

    private func createLocal(offer: Bool, iceRestart: Bool) async throws -> String {
        guard let pc else { throw NSError(domain: "p2pcall", code: 2) }
        var mandatory = ["OfferToReceiveAudio": "true"]
        if iceRestart { mandatory["IceRestart"] = "true" }
        let c = RTCMediaConstraints(mandatoryConstraints: mandatory, optionalConstraints: nil)
        let desc: RTCSessionDescription = try await withCheckedThrowingContinuation { cont in
            let done: (RTCSessionDescription?, Error?) -> Void = { d, e in
                if let d { cont.resume(returning: d) } else { cont.resume(throwing: e ?? NSError(domain: "p2pcall", code: 3)) }
            }
            if offer { pc.offer(for: c, completionHandler: done) } else { pc.answer(for: c, completionHandler: done) }
        }
        trace?("local: created \(offer ? "offer" : "answer")")
        let munged = RTCSessionDescription(type: desc.type, sdp: SdpUtil.setOpusBitrate(desc.sdp, settings.effectiveBitrate))
        try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
            pc.setLocalDescription(munged) { e in if let e { cont.resume(throwing: e) } else { cont.resume() } }
        }
        trace?("local: set, gathering=\(pc.iceGatheringState.rawValue)")
        // ICE 収集の完了を最大 3 秒待つ
        if pc.iceGatheringState != .complete {
            await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in
                gatherWaiters.append(c)
                // 収集完了の通知が来なくても 3 秒で先へ進む
                DispatchQueue.main.asyncAfter(deadline: .now() + 3) { [weak self] in self?.flushGatherWaiters() }
                if pc.iceGatheringState == .complete { flushGatherWaiters() }
            }
        }
        return pc.localDescription?.sdp ?? munged.sdp
    }

    private func flushGatherWaiters() {
        let w = gatherWaiters
        gatherWaiters = []
        w.forEach { $0.resume() }
    }

    private func setRemote(_ type: RTCSdpType, _ sdp: String) async throws {
        guard let pc else { throw NSError(domain: "p2pcall", code: 2) }
        try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
            pc.setRemoteDescription(RTCSessionDescription(type: type, sdp: sdp)) { e in
                if let e { cont.resume(throwing: e) } else { cont.resume() }
            }
        }
    }

    fileprivate func onIce(_ s: RTCIceConnectionState) {
        trace?("ice state \(s.rawValue)")
        switch s {
        case .connected, .completed:
            timeoutTask?.cancel()
            restartTask?.cancel()
            restartTries = 0
            switch state {
            case .connecting(let id): state = .active(callId: id, startedAt: Date(), reconnecting: false)
            case .active(let id, let st, true): state = .active(callId: id, startedAt: st, reconnecting: false)
            default: break
            }
        case .disconnected, .failed:
            if case .active(let id, let st, _) = state {
                state = .active(callId: id, startedAt: st, reconnecting: true)
                scheduleRestart(after: s == .failed ? 0 : Double(settings.network.reconnectIntervalSec))
            } else if s == .failed, case .connecting = state {
                fail("ice_failed", "相手と接続できませんでした(通信経路なし)", .failed)
            }
        default: break
        }
    }

    // MARK: 自動再接続
    private func scheduleRestart(after seconds: Double) {
        guard isCaller, restartTask == nil else { return }
        restartTask = Task {
            try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
            defer { restartTask = nil }
            guard !Task.isCancelled, case .active(let id, _, true) = state else { return }
            if restartTries >= settings.network.reconnectMaxTries {
                return fail("reconnect_failed", "通話が切れました(再接続できません)", .failed)
            }
            restartTries += 1
            signaling.connect()
            if await signaling.awaitOnline(10), let sdp = try? await createLocal(offer: true, iceRestart: true) {
                signaling.send("call.restart", ["callId": id, "sdp": sdp, "kind": "offer"])
            }
            restartTask = nil
            scheduleRestart(after: Double(settings.network.reconnectIntervalSec) + 5)
        }
    }

    private func onRestart(_ d: [String: Any]) {
        guard let sdp = d["sdp"] as? String else { return }
        Task {
            if d["kind"] as? String == "offer" {
                try? await setRemote(.offer, sdp)
                if let ans = try? await createLocal(offer: false, iceRestart: false) {
                    signaling.send("call.restart", ["callId": state.callId ?? "", "sdp": ans, "kind": "answer"])
                }
            } else {
                try? await setRemote(.answer, sdp)
            }
        }
    }

    private func onPath(_ path: NWPath) {
        let iface = path.availableInterfaces.first?.type
        defer { lastPath = path.status; lastInterface = iface }
        guard lastPath != nil, path.status == .satisfied, iface != lastInterface else { return }
        // ネットワークが変わった(Wi-Fi ⇔ モバイル)
        signaling.reconnectNow()
        if case .active(let id, let st, _) = state {
            state = .active(callId: id, startedAt: st, reconnecting: true)
            scheduleRestart(after: 0.5)
        }
    }

    // MARK: 終了
    private func startTimeout(_ callId: String, seconds: Double, reason: EndReason) {
        timeoutTask?.cancel()
        timeoutTask = Task {
            try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
            guard !Task.isCancelled, state.callId == callId else { return }
            switch state {
            case .outgoing:
                signaling.send("call.cancel", ["callId": callId], store: true, ttl: 60)
                signaling.sendRaw(["t": "ring.stop"])
                store.addCall("out", "no_answer")
            case .incoming:
                store.addCall("in", "missed")
            case .active:
                return
            default:
                signaling.send("call.end", ["callId": callId])
                store.addError("connect_timeout", "接続がタイムアウトしました")
            }
            end(reason)
        }
    }

    private func fail(_ code: String, _ message: String, _ reason: EndReason) {
        store.addError(code, message)
        if let id = state.callId { signaling.send("call.end", ["callId": id]) }
        if case .active(_, let st, _) = state {
            store.addCall(isCaller ? "out" : "in", "answered", Int(Date().timeIntervalSince(st)))
        } else {
            store.addCall(isCaller ? "out" : "in", "failed")
        }
        end(reason)
    }

    private func end(_ reason: EndReason) {
        timeoutTask?.cancel()
        restartTask?.cancel()
        restartTask = nil
        restartTries = 0
        pendingOffer = nil
        pc?.close()
        pc = nil
        track = nil
        flushGatherWaiters()
        muted = false
        let s = RTCAudioSession.sharedInstance()
        s.lockForConfiguration()
        try? s.setActive(false)
        s.unlockForConfiguration()
        state = .ended(reason)
        Task {
            try? await Task.sleep(nanoseconds: 2_500_000_000)
            if case .ended = state { state = .idle }
        }
    }
}

extension CallManager: RTCPeerConnectionDelegate {
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didChange stateChanged: RTCSignalingState) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didAdd stream: RTCMediaStream) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didRemove stream: RTCMediaStream) {}
    nonisolated func peerConnectionShouldNegotiate(_ peerConnection: RTCPeerConnection) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceConnectionState) {
        Task { @MainActor in self.onIce(newState) }
    }
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceGatheringState) {
        if newState == .complete { Task { @MainActor in self.flushGatherWaiters() } }
    }
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didRemove candidates: [RTCIceCandidate]) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didOpen dataChannel: RTCDataChannel) {}
}

enum SdpUtil {
    /// Opus の fmtp 行に最大平均ビットレートを設定(Android の SdpUtil と同じ)
    static func setOpusBitrate(_ sdp: String, _ bps: Int) -> String {
        var lines = sdp.components(separatedBy: "\r\n")
        guard let rtpmap = lines.first(where: { $0.lowercased().contains(" opus/48000") && $0.hasPrefix("a=rtpmap:") }),
              let pt = rtpmap.dropFirst("a=rtpmap:".count).split(separator: " ").first,
              let i = lines.firstIndex(where: { $0.hasPrefix("a=fmtp:\(pt) ") }) else { return sdp }
        let params = lines[i].split(separator: " ", maxSplits: 1).last?.split(separator: ";")
            .map(String.init).filter { !$0.hasPrefix("maxaveragebitrate=") } ?? []
        lines[i] = "a=fmtp:\(pt) " + (params + ["maxaveragebitrate=\(bps)"]).joined(separator: ";")
        return lines.joined(separator: "\r\n")
    }
}
