import SwiftUI

/// Android の遠隔管理(計画書 3-1・5章)
struct DashboardView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var store: Store

    var body: some View {
        NavigationStack {
            List {
                StatusSection()
                Section("設定(Android へ送信)") {
                    NavigationLink("A. オーディオ") { SettingsEditor(title: "オーディオ") { AudioForm(doc: $0) } }
                    NavigationLink("B. 着信・発信") { SettingsEditor(title: "着信・発信") { IncomingForm(doc: $0) } }
                    NavigationLink("C. 通信") { SettingsEditor(title: "通信") { NetworkForm(doc: $0) } }
                    NavigationLink("D. Android 動作") { SettingsEditor(title: "Android 動作") { DeviceForm(doc: $0) } }
                    NavigationLink("E. セキュリティ") { SecurityView() }
                    NavigationLink("F. プリセット") { PresetsView() }
                }
                Section("記録") {
                    NavigationLink("設定変更履歴") { ChangeLogView() }
                    NavigationLink("エラー・障害") { ErrorsView() }
                }
            }
            .navigationTitle("Android 管理")
            .refreshable { model.requestStatus() }
        }
    }
}

struct StatusSection: View {
    @EnvironmentObject var store: Store
    @EnvironmentObject var signaling: Signaling

    var body: some View {
        Section("接続状態・端末状態") {
            row("サーバー", signaling.state == .online ? "接続中" : "未接続")
            row("Android アプリ", signaling.peerOnline ? "開いている" : "待受(閉じている)")
            if let s = store.lastStatus {
                row("最終報告", Date(timeIntervalSince1970: Double(s.at) / 1000).formatted(date: .abbreviated, time: .shortened))
                row("バッテリー", "\(s.battery.level)%" + (s.battery.charging ? "(充電中)" : ""))
                row("通信", Labels.network[s.network] ?? s.network)
                row("Bluetooth", s.bluetoothOn ? "オン" : "オフ")
                row("バッテリー最適化", s.batteryOptimizationIgnored ? "除外済み(良好)" : "対象(着信が遅れる恐れ)", warn: !s.batteryOptimizationIgnored)
                row("マイク権限", s.permissions.microphone ? "許可" : "未許可", warn: !s.permissions.microphone)
                row("通知権限", s.permissions.notifications ? "許可" : "未許可", warn: !s.permissions.notifications)
                row("全画面着信", s.permissions.fullScreenIntent ? "許可" : "未許可", warn: !s.permissions.fullScreenIntent)
                row("着信通知(FCM)", s.pushConfigured == true ? "設定済み" : "未設定(アプリを開いている時のみ着信)", warn: s.pushConfigured != true)
                row("アプリ / Android", "\(s.appVersion) / Android \(s.osVersion)")
                row("設定バージョン", "\(s.settingsVersion)(iPhone 側 \(store.settings.version))", warn: s.settingsVersion != store.settings.version)
                if !s.permissions.microphone || !s.batteryOptimizationIgnored || !s.permissions.notifications {
                    Text("OS の権限は iPhone から変更できません。Android 側でアプリを開くと案内が表示されます。").font(.footnote)
                }
            } else {
                Text("まだ状態の報告がありません。下に引いて更新してください。").font(.footnote)
            }
        }
    }

    private func row(_ k: String, _ v: String, warn: Bool = false) -> some View {
        HStack { Text(k); Spacer(); Text(v).foregroundStyle(warn ? .red : .secondary) }
    }
}

/// 下書きを編集して「送信」で Android へ反映する共通の枠
struct SettingsEditor<Form: View>: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var store: Store
    let title: String
    @ViewBuilder var form: (Binding<SettingsDoc>) -> Form
    @State private var draft = SettingsDoc()
    @State private var loaded = false

    var body: some View {
        SwiftUI.Form {
            form($draft)
            Section {
                Button("Android に送信") { model.pushSettings(draft) }
                    .disabled(draft.changedKeys(from: store.settings).isEmpty)
                if let r = model.lastResult { ResultView(record: r) }
            } footer: {
                Text("音量・スピーカー関係は通話中も即時反映、音質・通信設定は次の通話から反映されます。Android がオフラインの場合は次に接続した時に届きます。")
            }
        }
        .navigationTitle(title)
        .onAppear { if !loaded { draft = store.settings; loaded = true } }
    }
}

struct ResultView: View {
    let record: ChangeRecord
    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text("v\(record.version) の結果").font(.headline)
            if let r = record.results {
                ForEach(r.keys.sorted(), id: \.self) { k in
                    HStack {
                        Text(SettingNames.label(k)).font(.footnote)
                        Spacer()
                        Text(Labels.result[r[k] ?? ""] ?? r[k] ?? "").font(.footnote)
                            .foregroundStyle(r[k] == "unsupported" || r[k] == "denied" ? .red : .secondary)
                    }
                }
            } else {
                Text("Android からの応答待ち").font(.footnote).foregroundStyle(.secondary)
            }
        }
    }
}

// MARK: - A〜D の入力フォーム

struct AudioForm: View {
    @Binding var doc: SettingsDoc
    var body: some View {
        Section("音質") {
            Picker("音声コーデック", selection: $doc.audio.codec) { Text("Opus").tag("opus") }
            Stepper("Opus ビットレート \(doc.audio.opusMaxBitrate / 1000) kbps", value: $doc.audio.opusMaxBitrate, in: 8000...64000, step: 4000)
            Toggle("ノイズ抑制", isOn: $doc.audio.noiseSuppression)
            Toggle("エコーキャンセル", isOn: $doc.audio.echoCancellation)
            Toggle("自動音量調整", isOn: $doc.audio.autoGainControl)
            Picker("マイク感度", selection: $doc.audio.micSensitivity) {
                Text("低").tag("low"); Text("標準").tag("normal"); Text("高").tag("high")
            }
        }
        Section("音量") {
            Stepper("スピーカー音量 \(doc.audio.speakerVolume)%", value: $doc.audio.speakerVolume, in: 10...100, step: 10)
            Stepper("受話音量 \(doc.audio.earpieceVolume)%", value: $doc.audio.earpieceVolume, in: 10...100, step: 10)
        }
    }
}

struct IncomingForm: View {
    @Binding var doc: SettingsDoc
    var body: some View {
        Section("着信") {
            Picker("着信音", selection: $doc.incoming.ringtone) { Text("端末の標準").tag("default") }
            Stepper("着信音量 \(doc.incoming.ringVolume)%", value: $doc.incoming.ringVolume, in: 10...100, step: 10)
            Toggle("振動", isOn: $doc.incoming.vibrate)
            Toggle("自動応答", isOn: $doc.incoming.autoAnswer)
            if doc.incoming.autoAnswer {
                Stepper("自動応答まで \(doc.incoming.autoAnswerDelaySec) 秒", value: $doc.incoming.autoAnswerDelaySec, in: 3...60)
            }
            Toggle("応答時に自動でスピーカー", isOn: $doc.incoming.autoSpeaker)
            Toggle("不在着信を通知", isOn: $doc.incoming.missedCallNotify)
            Toggle("すべての着信を拒否", isOn: $doc.incoming.rejectAll)
        }
        Section("おやすみモード") {
            Toggle("おやすみモード", isOn: $doc.incoming.dndEnabled)
            if doc.incoming.dndEnabled {
                TextField("開始 (HH:MM)", text: $doc.incoming.dndStart)
                TextField("終了 (HH:MM)", text: $doc.incoming.dndEnd)
            }
        }
        Section("発信") {
            Toggle("発信前に確認画面を出す", isOn: $doc.incoming.confirmBeforeCall)
            Picker("通話終了後", selection: $doc.incoming.afterCallAction) {
                Text("アプリのホームへ").tag("home"); Text("アプリを閉じる").tag("close")
            }
        }
    }
}

struct NetworkForm: View {
    @Binding var doc: SettingsDoc
    @State private var stun = ""
    var body: some View {
        Section("経路") {
            Toggle("P2P 優先", isOn: $doc.network.p2pFirst)
            Toggle("TURN(中継)を使う", isOn: $doc.network.turnEnabled)
            Toggle("常に中継する(IP アドレスを相手に見せない)", isOn: $doc.network.forceRelay)
            TextField("STUN サーバー(カンマ区切り)", text: Binding(
                get: { doc.network.stunUrls.joined(separator: ",") },
                set: { doc.network.stunUrls = $0.split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty } }))
                .textInputAutocapitalization(.never).autocorrectionDisabled()
        }
        Section("品質・安定性") {
            Stepper("ジッターバッファ最大 \(doc.network.jitterBufferMaxPackets) パケット", value: $doc.network.jitterBufferMaxPackets, in: 10...200, step: 10)
            Stepper("接続タイムアウト \(doc.network.connectTimeoutSec) 秒", value: $doc.network.connectTimeoutSec, in: 10...120, step: 5)
            Stepper("再接続間隔 \(doc.network.reconnectIntervalSec) 秒", value: $doc.network.reconnectIntervalSec, in: 1...30)
            Stepper("再接続の最大回数 \(doc.network.reconnectMaxTries)", value: $doc.network.reconnectMaxTries, in: 1...20)
            Toggle("通信量を抑える(12kbps 以下)", isOn: $doc.network.dataSaver)
        }
    }
}

struct DeviceForm: View {
    @Binding var doc: SettingsDoc
    var body: some View {
        Section("画面") {
            Toggle("着信時に画面を点灯", isOn: $doc.device.screenOnIncoming)
            Toggle("通話中は画面を消さない", isOn: $doc.device.keepScreenOnInCall)
        }
        Section("音声・通信") {
            Toggle("スピーカーを優先", isOn: $doc.device.speakerPreferred)
            Picker("通話中に Wi-Fi が切れたら", selection: $doc.device.wifiLossAction) {
                Text("モバイル通信に切り替えて続ける").tag("switch"); Text("通話を終了する").tag("end")
            }
        }
        Section {
            Text("バックグラウンド動作・バッテリー最適化・通知などの OS 権限は、iPhone から変更できません(状態は管理画面で確認できます)。").font(.footnote)
        }
    }
}

enum SettingNames {
    static let names: [String: String] = [
        "audio.preset": "プリセット", "audio.codec": "コーデック", "audio.opusMaxBitrate": "Opus ビットレート", "audio.noiseSuppression": "ノイズ抑制",
        "audio.echoCancellation": "エコーキャンセル", "audio.autoGainControl": "自動音量調整", "audio.micSensitivity": "マイク感度",
        "audio.speakerVolume": "スピーカー音量", "audio.earpieceVolume": "受話音量", "incoming.ringtone": "着信音", "incoming.ringVolume": "着信音量",
        "incoming.vibrate": "振動", "incoming.autoAnswer": "自動応答", "incoming.autoAnswerDelaySec": "自動応答までの時間",
        "incoming.autoSpeaker": "自動スピーカー", "incoming.missedCallNotify": "不在着信通知", "incoming.rejectAll": "着信拒否",
        "incoming.dndEnabled": "おやすみモード", "incoming.dndStart": "おやすみ開始", "incoming.dndEnd": "おやすみ終了",
        "incoming.confirmBeforeCall": "発信確認", "incoming.afterCallAction": "通話終了時の動作", "network.p2pFirst": "P2P 優先",
        "network.stunUrls": "STUN", "network.turnEnabled": "TURN", "network.forceRelay": "常に中継", "network.jitterBufferMaxPackets": "ジッターバッファ",
        "network.connectTimeoutSec": "接続タイムアウト", "network.reconnectIntervalSec": "再接続間隔", "network.reconnectMaxTries": "再接続回数",
        "network.dataSaver": "通信量制限", "device.screenOnIncoming": "画面点灯", "device.keepScreenOnInCall": "画面消灯防止",
        "device.speakerPreferred": "スピーカー優先", "device.wifiLossAction": "Wi-Fi 切断時", "security.remoteManagementAllowed": "遠隔管理の許可",
        "security.suspended": "利用停止",
    ]
    static func label(_ k: String) -> String { names[k] ?? k }
}
