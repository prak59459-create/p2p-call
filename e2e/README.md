# 通話の自動テスト(エミュレータ / シミュレータ)

`.github/workflows/e2e-call.yml` で実行する。

- `peer.mjs`: テスト用の通話相手(Node.js + werift)。プロトコル(docs/PROTOCOL.md)どおりに暗号化メッセージをやり取りし、WebRTC で Opus の無音フレームを送受信する。
- `run-android.sh`: Android 13 エミュレータ上の本物のアプリ(debug ビルド)と `peer.mjs` で、アプリから発信・アプリへ着信の 2 通りの通話を行う。
- `run-ios.sh`: iOS シミュレータ上の本物のアプリと同様に通話する。
- `fake-app.mjs`: `peer.mjs` 自体の確認用。

## このテストで確かめられないこと

- Bluetooth LE ペアリング(エミュレータ・シミュレータに BLE が無いため、`/pair` で代用)
- FCM・ntfy の着信通知(アプリは起動したまま待受)
- 実際のマイク・スピーカーの音(CI に音声デバイスが無い。パケットが流れたかだけを確認)
- Android ⇔ iPhone の直接通話(別々のマシンで動くため。両方とも同じプロトコルの相手役と通話する)
- モバイル回線・NAT 越え・回線切り替え
