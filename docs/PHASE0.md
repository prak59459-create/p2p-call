# Phase 0 事前調査・技術検証(2026-12-06)

結論: 計画書の機能は、下の「OS 制約」を受け入れれば無料枠で実現できる見込み。ただし実機での確認はまだ一つも行っていない(5章の手順で確認する)。

## 1. 端末

| 項目 | 調査結果 | 設計への反映 |
|---|---|---|
| iPhone 18 Pro | 2026年9月発表。搭載 iOS の正確な版は実機で確認が必要 | アプリの対応 OS を iOS 17 以上に設定(余裕を持たせる) |
| 配布方法 | 有料 Apple Developer Program なし → AltStore Classic(無料 Apple ID)。7日ごとに再署名、同時に3アプリまで | Push(APNs)・PushKit・CallKit の VoIP 着信は使えない → 着信通知は ntfy |
| Pixel 4 | 最終 OS は Android 13(API 33)。保証付き更新は終了済み | minSdk 29 / targetSdk 35。Android 13 の挙動(全画面通知は既定で許可、マイク前面サービスの制限)に合わせる |

## 2. ライブラリ(実在・無料)

| 用途 | ライブラリ | 版 |
|---|---|---|
| Android WebRTC | `io.getstream:stream-webrtc-android`(Maven Central、Google 公式ビルドの再配布) | 1.3.10 |
| iOS WebRTC | `stasel/WebRTC`(SwiftPM、公式ビルドのバイナリ) | 158.0.0 |
| Android UI | Jetpack Compose(BOM 2024.12.01) | |
| Android 通知 | Firebase Cloud Messaging(無料) | BOM 33.7.0 |
| iOS 暗号 | CryptoKit(標準) | |
| Android 暗号 | Android Keystore + JCA(標準) | |

## 3. サーバー(すべて無料枠で開始)

| 役割 | サービス | 無料枠・費用 |
|---|---|---|
| シグナリング(WebSocket) | Cloudflare Workers + Durable Objects(SQLite) | 無料プランで 1日 10万リクエスト。WebSocket の受信メッセージは 20通で1リクエスト換算。本用途では十分 |
| STUN | stun.cloudflare.com / stun.l.google.com | 無料 |
| TURN(中継、任意) | Cloudflare Realtime TURN | **毎月 1,000GB まで無料、超過分は $0.05/GB**。音声のみ(約 30〜60kbps)なら通常は無料枠内。設定しなければ使われない |
| Android 着信通知 | FCM | 無料(Firebase プロジェクトが必要) |
| iPhone 着信通知 | ntfy.sh + ntfy 公式 iOS アプリ | 無料 |

有料になる可能性があるのは TURN の 1,000GB/月超過のみ。TURN を有効にする前に利用者の了承を取る(SETUP.md 参照)。

## 4. OS 制約と対応

| 制約 | 内容 | 対応 |
|---|---|---|
| iOS 着信 | 無料署名では APNs/PushKit 不可。ntfy iOS アプリは即時配信に未対応(ntfy.sh 経由の APNs で届く)、通知タップでの URL 起動は対応(「直接タップのみ」) | Android が発信するとサーバーが ntfy に通知し、45秒間 6秒ごとに再送。タップで `p2pcall://incoming` が開き、アプリが自動で応答する。**電話のように鳴り続けることはできない** |
| iOS バックグラウンド | アプリを閉じている間は WebSocket を保てない | 待受は ntfy に任せる。通話中は Audio バックグラウンドモードで継続 |
| iOS 再署名 | AltStore の署名は7日で切れる | AltServer/AltStore の自動更新を使う(期限切れでアプリが起動しなくなる) |
| Android バックグラウンド着信 | アプリ終了・画面消灯中は FCM 高優先度メッセージで起こす。バッテリー最適化の対象だと遅れる可能性 | アプリ画面に「最適化から除外」の案内。状態は iPhone で確認できる |
| Android マイク | Android 11 以降、画面が前に無い時はマイク付き前面サービスを開始できない | 応答は必ず着信画面(ロック画面上でも表示)から行う。自動応答も着信画面が表示されている時だけ有効 |
| Android ウィジェット | ウィジェットのタップでアクティビティを開いてから発信(マイク制限のため) | 1タップで発信画面まで進む。「発信確認」設定が ON の時だけ確認画面を挟む |
| マイク感度 | Android/iOS の WebRTC にマイク感度を直接変える API は無い | 設定項目は残すが、Android は「変更不可(未対応)」を返す |
| OS 設定 | バッテリー最適化・通知許可などは他アプリから変更できない | iPhone には状態だけ表示し、変更は Android 側で案内(計画書 5-D どおり) |
| P2P 不成立 | 対称 NAT 等では直接つながらない | TURN を設定すれば中継で接続。設定なしでは接続できない環境がある |

## 5. 未検証(実機で確認が必要)

- Pixel 4 で BLE の発信(アドバタイズ)と GATT サーバーが動くか
- iPhone 18 Pro と Pixel 4 の間で音声が双方向に届くか(同じ Wi-Fi / 別ネットワーク)
- ntfy 通知タップで `p2pcall://` が開くか、通知の遅延がどの程度か
- Pixel 4 の画面消灯・アプリ終了状態から FCM で着信画面が出るか
- ウィジェットから1タップで発信できるか
- Wi-Fi ⇔ モバイル切り替え時に通話が戻るか

確認手順は [TEST-PLAN.md](TEST-PLAN.md)。
