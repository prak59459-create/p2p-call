import SwiftUI

/// 着信・発信中・通話中・終了の画面
struct CallView: View {
    @EnvironmentObject var store: Store
    @EnvironmentObject var calls: CallManager
    @State private var now = Date()
    private let timer = Timer.publish(every: 1, on: .main, in: .common).autoconnect()

    var body: some View {
        VStack(spacing: 20) {
            Spacer()
            Circle().fill(Color.green.opacity(0.15)).frame(width: 120, height: 120)
                .overlay(Text(String(name.prefix(1))).font(.system(size: 56, weight: .bold)))
            Text(name).font(.largeTitle.bold())
            Text(status).font(.title3).foregroundStyle(isReconnecting ? .red : .secondary)
            Spacer()
            controls
        }
        .padding(32)
        .onReceive(timer) { now = $0 }
        .interactiveDismissDisabled()
    }

    private var name: String {
        if case .incoming(_, let n) = calls.state, !n.isEmpty { return n }
        return store.pairing?.peerName ?? ""
    }

    private var isReconnecting: Bool {
        if case .active(_, _, true) = calls.state { return true }
        return false
    }

    private var status: String {
        switch calls.state {
        case .outgoing(_, let ringing): return ringing ? "呼び出し中…" : "発信中…"
        case .incoming: return "着信"
        case .connecting: return "接続中…"
        case .active(_, let start, let rc):
            if rc { return "再接続中…" }
            let s = Int(now.timeIntervalSince(start))
            return String(format: "%d:%02d", s / 60, s % 60)
        case .ended(let r):
            switch r {
            case .normal, .cancelled: return "通話終了"
            case .rejected: return "相手が応答できませんでした"
            case .busy: return "相手は通話中です"
            case .dnd: return "相手はおやすみモードです"
            case .noAnswer: return "応答がありませんでした"
            case .offline: return "サーバーに接続できません"
            case .suspended: return "相手端末は利用停止中です"
            case .failed: return "接続できませんでした"
            }
        case .idle: return ""
        }
    }

    @ViewBuilder private var controls: some View {
        switch calls.state {
        case .incoming:
            HStack(spacing: 60) {
                circleButton("phone.down.fill", .red, "拒否") { calls.reject() }
                circleButton("phone.fill", .green, "応答") { calls.answer() }
            }
        case .outgoing, .connecting, .active:
            HStack(spacing: 40) {
                circleButton(calls.muted ? "mic.slash.fill" : "mic.fill", calls.muted ? .gray : .blue, "マイク") { calls.setMuted(!calls.muted) }
                circleButton("phone.down.fill", .red, "終了") { calls.hangUp() }
                circleButton(calls.speaker ? "speaker.wave.3.fill" : "speaker.fill", calls.speaker ? .blue : .gray, "スピーカー") { calls.setSpeaker(!calls.speaker) }
            }
        default:
            EmptyView()
        }
    }

    private func circleButton(_ icon: String, _ color: Color, _ label: String, _ action: @escaping () -> Void) -> some View {
        VStack {
            Button(action: action) {
                Image(systemName: icon).font(.system(size: 30)).foregroundStyle(.white)
                    .frame(width: 76, height: 76).background(color, in: Circle())
            }
            Text(label).font(.footnote)
        }
    }
}
