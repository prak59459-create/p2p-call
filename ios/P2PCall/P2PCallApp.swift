import SwiftUI

@main
struct P2PCallApp: App {
    @StateObject private var model = AppModelHolder.shared
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(model)
                .environmentObject(model.store)
                .environmentObject(model.signaling)
                .environmentObject(model.calls)
                .onOpenURL { model.handleURL($0) }
                .onChange(of: phase) { _, p in
                    switch p {
                    case .active:
                        if model.store.pairing != nil { model.signaling.connect() }
                    case .background:
                        // 通話中以外はバックグラウンドで切断する(着信は ntfy の通知で受ける)
                        if !model.calls.state.isBusy { model.signaling.disconnect() }
                        model.unlocked = false
                    default: break
                    }
                }
        }
    }
}
