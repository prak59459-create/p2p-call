import SwiftUI

/// 初回設定: サーバー URL と名前を入れ、Bluetooth で Android とペアリングする
struct SetupView: View {
    @EnvironmentObject var store: Store
    @EnvironmentObject var signaling: Signaling
    @StateObject private var pairing: BlePairing
    @State private var health: String?

    init(store: Store? = nil) {
        _pairing = StateObject(wrappedValue: BlePairing(store: store ?? AppModelHolder.shared.store))
    }

    var body: some View {
        NavigationStack {
            Form {
                switch pairing.phase {
                case .idle, .error:
                    Section("1. シグナリングサーバー") {
                        TextField("https://p2pcall.xxxx.workers.dev", text: $store.serverUrl)
                            .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                        Button("接続テスト") { Task { await checkServer() } }
                        if let health { Text(health).font(.footnote) }
                    }
                    Section("2. あなたの名前(Android に表示されます)") {
                        TextField("例: あきひろ", text: $store.myName)
                    }
                    Section("3. 端末を追加") {
                        Text("Android で「かぞく電話」を開き「iPhone とつなぐ」を押してから、iPhone を近づけて下のボタンを押してください。")
                            .font(.footnote)
                        Button("端末を追加") { pairing.start(serverUrl: store.serverUrl) }
                            .disabled(store.serverUrl.isEmpty || store.myName.isEmpty)
                        if case .error(let m) = pairing.phase { Text(m).foregroundStyle(.red) }
                    }
                case .scanning:
                    Section { ProgressView("近くの Android を探しています…") }
                case .connecting:
                    Section { ProgressView("接続しています…") }
                case .confirm(let code, let name):
                    Section("Android(\(name))に表示された番号と一致しますか？") {
                        Text(String(code.prefix(3)) + " " + String(code.suffix(3)))
                            .font(.system(size: 56, weight: .bold, design: .monospaced)).frame(maxWidth: .infinity)
                        Button("一致する") { pairing.confirm() }.buttonStyle(.borderedProminent)
                        Button("一致しない", role: .destructive) { pairing.reject() }
                    }
                case .registering:
                    Section { ProgressView("登録しています…") }
                case .waitingPeer:
                    Section { ProgressView("Android 側で「同じ」が押されるのを待っています…") }
                case .done:
                    Section { Text("登録できました") }
                }
            }
            .navigationTitle("はじめての設定")
        }
    }

    private func checkServer() async {
        guard let url = URL(string: store.serverUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/ ")) + "/health") else {
            health = "URL が正しくありません"
            return
        }
        do {
            let (d, _) = try await URLSession.shared.data(from: url)
            health = String(data: d, encoding: .utf8)?.contains("p2pcall") == true ? "OK: サーバーに接続できました" : "応答が想定と違います"
        } catch {
            health = "接続できません: \(error.localizedDescription)"
        }
    }
}

/// SetupView の StateObject 初期化用
@MainActor
enum AppModelHolder {
    static let shared = AppModel()
}
