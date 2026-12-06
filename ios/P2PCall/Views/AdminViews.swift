import SwiftUI

/// E. セキュリティ
struct SecurityView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var store: Store
    @State private var confirmUnpair = false
    @State private var rotated = false

    var body: some View {
        Form {
            Section("登録端末") {
                if let p = store.pairing {
                    LabeledContent("相手", value: p.peerName)
                    LabeledContent("ペア ID", value: String(p.pairId.prefix(12)) + "…")
                    LabeledContent("この iPhone の ID", value: String(Identity.deviceId.prefix(12)) + "…")
                    if let s = store.lastStatus { LabeledContent("Android 最終報告", value: Date(timeIntervalSince1970: Double(s.at) / 1000).formatted()) }
                }
            }
            Section("遠隔管理・利用停止") {
                Toggle("Android を利用停止にする", isOn: Binding(
                    get: { store.settings.security.suspended },
                    set: { var d = store.settings; d.security.suspended = $0; model.pushSettings(d) }))
                Toggle("遠隔管理を許可", isOn: Binding(
                    get: { store.settings.security.remoteManagementAllowed },
                    set: { var d = store.settings; d.security.remoteManagementAllowed = $0; model.pushSettings(d) }))
                Text("遠隔管理をオフにすると、以後の設定変更は Android 側で拒否されます。戻すには Android で再ペアリングが必要です。").font(.footnote)
            }
            Section("不正接続の検知") {
                if store.alerts.isEmpty { Text("記録はありません").foregroundStyle(.secondary) }
                ForEach(store.alerts, id: \.self) { Text($0).font(.footnote) }
                if !store.alerts.isEmpty { Button("記録を消す") { store.alerts = [] } }
            }
            Section("暗号鍵") {
                Button("暗号鍵を再生成") { model.rotateKey(); rotated = true }
                if rotated { Text(store.pendingKey == nil ? "新しい鍵に切り替わりました" : "Android の受信待ち(次の接続時に切り替わります)").font(.footnote) }
            }
            Section("管理者認証") {
                Toggle("管理画面を開く時に Face ID / パスコード", isOn: $store.requireAuth)
            }
            Section {
                Button("ペアリングを解除", role: .destructive) { confirmUnpair = true }
            } footer: {
                Text("サーバー上の登録と両端末の鍵が削除され、再度 Bluetooth でのペアリングが必要になります。")
            }
        }
        .navigationTitle("セキュリティ")
        .confirmationDialog("ペアリングを解除しますか？", isPresented: $confirmUnpair, titleVisibility: .visible) {
            Button("解除する", role: .destructive) { model.unpair() }
        }
    }
}

/// F. プリセット(複製・編集・保存・適用)
struct PresetsView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var store: Store

    var body: some View {
        List {
            ForEach($store.presets) { $p in
                NavigationLink { PresetEditor(preset: $p) } label: {
                    VStack(alignment: .leading) {
                        Text(p.name)
                        Text("\(p.audio.opusMaxBitrate / 1000)kbps・ジッター\(p.network.jitterBufferMaxPackets)\(p.network.forceRelay ? "・常に中継" : "")")
                            .font(.caption).foregroundStyle(.secondary)
                    }
                }
                .swipeActions {
                    Button("適用") { apply(p) }.tint(.green)
                    Button("複製") { duplicate(p) }.tint(.blue)
                    if !p.builtIn { Button("削除", role: .destructive) { store.presets.removeAll { $0.id == p.id } } }
                }
            }
            Section {
                Button("現在の設定から新しいプリセット(カスタム)") {
                    store.presets.append(Preset(name: "カスタム \(store.presets.filter { !$0.builtIn }.count + 1)", builtIn: false,
                                                audio: store.settings.audio, network: store.settings.network))
                }
                if let r = model.lastResult { ResultView(record: r) }
            } footer: { Text("左にスワイプで「適用(Android へ送信)」「複製」") }
        }
        .navigationTitle("プリセット")
    }

    private func apply(_ p: Preset) {
        var d = store.settings
        d.audio = p.audio
        d.network = p.network
        model.pushSettings(d)
    }

    private func duplicate(_ p: Preset) {
        var c = p
        c.id = UUID()
        c.builtIn = false
        c.name = p.name + " のコピー"
        c.audio.preset = "custom"
        store.presets.append(c)
    }
}

struct PresetEditor: View {
    @Binding var preset: Preset
    var body: some View {
        Form {
            if preset.builtIn {
                Section { Text("標準プリセットは編集できません。複製してから編集してください。").font(.footnote) }
            } else {
                Section("名前") { TextField("名前", text: $preset.name) }
            }
            let doc = Binding<SettingsDoc>(
                get: { var d = SettingsDoc(); d.audio = preset.audio; d.network = preset.network; return d },
                set: { if !preset.builtIn { preset.audio = $0.audio; preset.network = $0.network } })
            AudioForm(doc: doc)
            NetworkForm(doc: doc)
        }
        .disabled(preset.builtIn)
        .navigationTitle(preset.name)
    }
}

struct ChangeLogView: View {
    @EnvironmentObject var store: Store
    var body: some View {
        List {
            Section("iPhone から送った変更") {
                if store.changes.isEmpty { Text("記録はありません").foregroundStyle(.secondary) }
                ForEach(store.changes) { c in
                    VStack(alignment: .leading, spacing: 4) {
                        Text("v\(c.version)  \(c.at.formatted(date: .abbreviated, time: .shortened))").font(.headline)
                        Text(c.keys.map(SettingNames.label).joined(separator: "、")).font(.footnote)
                        ResultView(record: c)
                    }
                }
            }
            if let audit = store.lastStatus?.audit, !audit.isEmpty {
                Section("Android 側の適用記録(監査ログ)") {
                    ForEach(audit.reversed(), id: \.at) { a in
                        Text("v\(a.version)  \(Date(timeIntervalSince1970: Double(a.at) / 1000).formatted(date: .abbreviated, time: .shortened))  \(a.keys.map(SettingNames.label).joined(separator: "、"))")
                            .font(.footnote)
                    }
                }
            }
        }
        .navigationTitle("設定変更履歴")
    }
}

struct ErrorsView: View {
    @EnvironmentObject var store: Store
    var body: some View {
        List {
            Section("Android") {
                let errs = store.lastStatus?.errors ?? []
                if errs.isEmpty { Text("記録はありません").foregroundStyle(.secondary) }
                ForEach(errs.reversed(), id: \.at) { e in
                    Text("\(Date(timeIntervalSince1970: Double(e.at) / 1000).formatted(date: .abbreviated, time: .shortened))  \(e.message)").font(.footnote)
                }
            }
            Section("iPhone") {
                if store.errors.isEmpty { Text("記録はありません").foregroundStyle(.secondary) }
                ForEach(store.errors) { e in
                    Text("\(e.at.formatted(date: .abbreviated, time: .shortened))  \(e.message)").font(.footnote)
                }
            }
        }
        .navigationTitle("エラー・障害")
    }
}

struct HistoryView: View {
    @EnvironmentObject var store: Store
    var body: some View {
        NavigationStack {
            List {
                if store.calls.isEmpty { Text("通話履歴はありません").foregroundStyle(.secondary) }
                ForEach(store.calls) { c in
                    HStack {
                        Image(systemName: c.dir == "in" ? "phone.arrow.down.left" : "phone.arrow.up.right")
                            .foregroundStyle(c.result == "answered" ? .green : .red)
                        VStack(alignment: .leading) {
                            Text(Labels.callResult[c.result] ?? c.result)
                            Text(c.at.formatted(date: .abbreviated, time: .shortened)).font(.caption).foregroundStyle(.secondary)
                        }
                        Spacer()
                        if c.durationSec > 0 { Text(String(format: "%d:%02d", c.durationSec / 60, c.durationSec % 60)).monospacedDigit() }
                    }
                }
            }
            .navigationTitle("通話履歴")
        }
    }
}

/// この iPhone 側の設定(着信通知 ntfy など)
struct AppSettingsView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var store: Store
    @EnvironmentObject var signaling: Signaling

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    LabeledContent("サーバー", value: store.pairing?.serverUrl ?? "")
                    TextField("表示名", text: $store.myName)
                }
                Section {
                    LabeledContent("ntfy サーバー", value: store.ntfyServer)
                    HStack {
                        Text(store.ntfyTopic).font(.footnote.monospaced()).textSelection(.enabled)
                        Spacer()
                        Button("コピー") { UIPasteboard.general.string = store.ntfyTopic }
                    }
                    Link("ntfy アプリ(App Store)", destination: URL(string: "https://apps.apple.com/app/ntfy/id1625396347")!)
                    Button("通知の宛先をサーバーに再登録") {
                        signaling.sendRaw(["t": "push.register", "kind": "ntfy", "server": store.ntfyServer, "topic": store.ntfyTopic])
                    }
                } header: {
                    Text("着信通知(ntfy)")
                } footer: {
                    Text("ntfy アプリで「+」→ 上のトピック名を購読してください。Android から発信されると ntfy に通知が届き、タップするとこのアプリが開いて自動で応答します。トピック名は他人に教えないでください。")
                }
            }
            .navigationTitle("この iPhone")
        }
    }
}
