import SwiftUI

struct RootView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var store: Store
    @EnvironmentObject var calls: CallManager

    var body: some View {
        Group {
            if store.pairing == nil {
                SetupView()
            } else {
                TabView {
                    HomeView().tabItem { Label("ホーム", systemImage: "phone.fill") }
                    AdminGate { DashboardView() }.tabItem { Label("管理", systemImage: "slider.horizontal.3") }
                    HistoryView().tabItem { Label("履歴", systemImage: "clock") }
                    AppSettingsView().tabItem { Label("このiPhone", systemImage: "iphone") }
                }
            }
        }
        .fullScreenCover(isPresented: .constant(calls.state != .idle)) { CallView() }
    }
}

/// 管理画面の前に Face ID / パスコードで本人確認する(計画書 5-E 管理者認証)
struct AdminGate<Content: View>: View {
    @EnvironmentObject var model: AppModel
    @ViewBuilder var content: () -> Content

    var body: some View {
        if model.unlocked {
            content()
        } else {
            VStack(spacing: 20) {
                Image(systemName: "lock.fill").font(.system(size: 48))
                Text("管理機能はロックされています")
                Button("ロックを解除") { model.unlock() }.buttonStyle(.borderedProminent)
            }
            .onAppear { model.unlock() }
        }
    }
}

struct HomeView: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var store: Store
    @EnvironmentObject var signaling: Signaling
    @EnvironmentObject var calls: CallManager

    var body: some View {
        NavigationStack {
            VStack(spacing: 24) {
                Spacer()
                Circle().fill(Color.green.opacity(0.15)).frame(width: 140, height: 140)
                    .overlay(Text(String(store.pairing?.peerName.prefix(1) ?? "?")).font(.system(size: 64, weight: .bold)))
                Text(store.pairing?.peerName ?? "").font(.largeTitle.bold())
                connection
                if let s = store.lastStatus {
                    HStack(spacing: 16) {
                        Label("\(s.battery.level)%\(s.battery.charging ? " 充電中" : "")", systemImage: "battery.75")
                        Label(Labels.network[s.network] ?? s.network, systemImage: "antenna.radiowaves.left.and.right")
                    }.font(.callout).foregroundStyle(.secondary)
                    Text("最終確認 \(Date(timeIntervalSince1970: Double(s.at) / 1000).formatted(date: .omitted, time: .shortened))")
                        .font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                Button { calls.call() } label: {
                    Label("発信", systemImage: "phone.fill").font(.title.bold()).frame(maxWidth: .infinity, minHeight: 72)
                }
                .buttonStyle(.borderedProminent).tint(.green).padding(.horizontal)
                .disabled(store.settings.security.suspended)
                if store.settings.security.suspended { Text("Android は利用停止中です").foregroundStyle(.red) }
            }
            .padding(.bottom, 24)
            .navigationTitle("通話")
            .toolbar { Button("状態を更新") { model.requestStatus() } }
        }
    }

    private var connection: some View {
        let (text, color): (String, Color) = switch signaling.state {
        case .online: signaling.peerOnline ? ("相手はアプリを開いています", .green) : ("サーバー接続中(相手は待受)", .green)
        case .connecting: ("接続しています…", .orange)
        case .offline: ("サーバーに接続していません", .red)
        }
        return Label(text, systemImage: "circle.fill").foregroundStyle(color).font(.callout)
    }
}
