# p2p-call(かぞく電話)

iPhone(管理・設定)と Pixel 4(高齢者向けの大きな通話画面)を WebRTC で結ぶ、電話番号を使わない無料の音声通話アプリ。

| ディレクトリ | 内容 |
|---|---|
| `server/` | シグナリングサーバー(Cloudflare Workers + Durable Objects)。音声は通らない |
| `android/` | Pixel 4 用アプリ(Kotlin / Jetpack Compose) |
| `ios/` | iPhone 用アプリ(Swift / SwiftUI、XcodeGen) |
| `docs/` | 調査結果・プロトコル・セットアップ・実機確認手順 |

- [Phase 0 調査結果と OS 制約](docs/PHASE0.md)
- [通信プロトコル](docs/PROTOCOL.md)
- [セットアップ手順](docs/SETUP.md)
- [実機確認手順(Phase 1〜5)](docs/TEST-PLAN.md)

## しくみ

- 初回だけ Bluetooth LE で近接ペアリング(両端末に同じ 6 桁を表示して確認)し、鍵を交換する。
- 通話は WebRTC(Opus、DTLS-SRTP)で P2P 優先。つながらない時は TURN 中継(任意)。
- 端末間のメッセージ(SDP・設定・状態)はペアリングで作った鍵で暗号化され、サーバーは中身を読めない。
- 着信通知: Android は FCM、iPhone は ntfy(無料 Apple ID の AltStore 配布では APNs が使えないため)。
