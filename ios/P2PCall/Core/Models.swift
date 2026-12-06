import Foundation

/// 設定ドキュメント(docs/PROTOCOL.md 5章)。Android 側の Settings.kt と同じ JSON になる。
struct SettingsDoc: Codable, Equatable {
    struct Audio: Codable, Equatable {
        var preset = "clear"
        var codec = "opus"
        var opusMaxBitrate = 32000
        var noiseSuppression = true
        var echoCancellation = true
        var autoGainControl = true
        var micSensitivity = "normal"
        var speakerVolume = 80
        var earpieceVolume = 80
    }

    struct Incoming: Codable, Equatable {
        var ringtone = "default"
        var ringVolume = 80
        var vibrate = true
        var autoAnswer = false // 初期状態は OFF(計画書 5-B)
        var autoAnswerDelaySec = 10
        var autoSpeaker = true
        var missedCallNotify = true
        var rejectAll = false
        var dndEnabled = false
        var dndStart = "22:00"
        var dndEnd = "07:00"
        var confirmBeforeCall = false
        var afterCallAction = "home"
    }

    struct Network: Codable, Equatable {
        var p2pFirst = true
        var stunUrls = ["stun:stun.cloudflare.com:3478"]
        var turnEnabled = true
        var forceRelay = false
        var jitterBufferMaxPackets = 50
        var connectTimeoutSec = 30
        var reconnectIntervalSec = 3
        var reconnectMaxTries = 5
        var dataSaver = false
    }

    struct Device: Codable, Equatable {
        var screenOnIncoming = true
        var keepScreenOnInCall = true
        var speakerPreferred = true
        var wifiLossAction = "switch"
    }

    struct Security: Codable, Equatable {
        var remoteManagementAllowed = true
        var suspended = false
    }

    var version = 0
    var updatedAt: Int64 = 0
    var audio = Audio()
    var incoming = Incoming()
    var network = Network()
    var device = Device()
    var security = Security()

    /// 実際に使う音声ビットレート
    var effectiveBitrate: Int { network.dataSaver ? min(audio.opusMaxBitrate, 12000) : audio.opusMaxBitrate }

    func toJSONObject() -> [String: Any] {
        let d = try! JSONEncoder().encode(self)
        return try! JSONSerialization.jsonObject(with: d) as! [String: Any]
    }

    /// 変わったキー("section.key")
    func changedKeys(from old: SettingsDoc) -> [String] {
        let a = old.toJSONObject(), b = toJSONObject()
        var out: [String] = []
        for section in ["audio", "incoming", "network", "device", "security"] {
            let o = a[section] as? [String: Any] ?? [:], n = b[section] as? [String: Any] ?? [:]
            for (k, v) in n where "\(o[k] ?? "")" != "\(v)" { out.append("\(section).\(k)") }
        }
        return out.sorted()
    }
}

/// 設定プリセット(計画書 5-F)。音声・通信の項目だけを持つ。
struct Preset: Codable, Identifiable, Equatable {
    var id = UUID()
    var name: String
    var builtIn: Bool
    var audio: SettingsDoc.Audio
    var network: SettingsDoc.Network

    static let builtIn: [Preset] = {
        func make(_ name: String, _ key: String, _ f: (inout SettingsDoc.Audio, inout SettingsDoc.Network) -> Void) -> Preset {
            var a = SettingsDoc.Audio(), n = SettingsDoc.Network()
            a.preset = key
            f(&a, &n)
            return Preset(name: name, builtIn: true, audio: a, network: n)
        }
        return [
            make("聞き取り重視", "clear") { a, _ in a.opusMaxBitrate = 32000; a.noiseSuppression = true; a.autoGainControl = true; a.speakerVolume = 100; a.earpieceVolume = 100 },
            make("高音質", "hq") { a, n in a.opusMaxBitrate = 64000; a.noiseSuppression = false; n.jitterBufferMaxPackets = 60 },
            make("低遅延", "lowlatency") { a, n in a.opusMaxBitrate = 24000; n.jitterBufferMaxPackets = 20 },
            make("低通信量", "datasaver") { a, n in a.opusMaxBitrate = 12000; n.dataSaver = true },
            make("通信安定性重視", "stable") { a, n in a.opusMaxBitrate = 20000; n.jitterBufferMaxPackets = 100; n.reconnectMaxTries = 10; n.turnEnabled = true },
            make("セキュリティ重視", "secure") { _, n in n.forceRelay = true; n.turnEnabled = true },
        ]
    }()
}

/// Android からの状態レポート(docs/PROTOCOL.md 6章)
struct DeviceStatus: Codable, Equatable {
    struct Battery: Codable, Equatable { var level: Int; var charging: Bool }
    struct Permissions: Codable, Equatable { var microphone: Bool; var notifications: Bool; var fullScreenIntent: Bool }
    struct Audit: Codable, Equatable { var at: Int64; var version: Int; var keys: [String] }
    struct Err: Codable, Equatable { var at: Int64; var code: String; var message: String }
    struct Call: Codable, Equatable { var at: Int64; var dir: String; var result: String; var durationSec: Int }

    var at: Int64
    var battery: Battery
    var batteryOptimizationIgnored: Bool
    var network: String
    var bluetoothOn: Bool
    var permissions: Permissions
    var pushConfigured: Bool?
    var appVersion: String
    var osVersion: String
    var settingsVersion: Int
    var audit: [Audit]?
    var errors: [Err]?
    var calls: [Call]?
}

enum Labels {
    static let result: [String: String] = [
        "applied": "反映済み", "next_call": "次の通話から反映", "unsupported": "変更不可(端末が未対応)", "denied": "拒否(遠隔管理オフ)",
    ]
    static let callResult: [String: String] = [
        "answered": "通話", "missed": "不在", "rejected": "拒否", "failed": "失敗", "cancelled": "取消", "no_answer": "応答なし",
    ]
    static let network: [String: String] = ["wifi": "Wi-Fi", "cellular": "モバイル通信", "none": "接続なし", "other": "その他"]
}
