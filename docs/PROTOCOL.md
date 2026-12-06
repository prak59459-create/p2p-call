# 通信プロトコル v1

iPhone(管理側 = `admin`)と Pixel 4(通話側 = `client`)、シグナリングサーバー(Cloudflare Workers + Durable Object)の間の取り決め。3つの実装(server / android / ios)はこの文書に従う。

## 1. 鍵と識別子

| 名前 | 内容 |
|---|---|
| 署名鍵 | 端末ごとの ECDSA P-256 長期鍵。サーバー認証に使う。Android は Keystore、iOS は Keychain に保存 |
| `signPub` | 署名鍵の公開鍵。非圧縮形式 65 byte(`04‖X‖Y`)の base64url(パディングなし) |
| `deviceId` | `hex(SHA-256(signPub raw))` の先頭 32 文字 |
| 署名形式 | ECDSA P-256 / SHA-256、`r‖s` 各 32 byte の raw 64 byte を base64url |
| 共有鍵 `K` | ペアリング時の ECDH から導出する 32 byte の AES-256-GCM 鍵。端末間メッセージの暗号化と認証に使う。サーバーは知らない |
| `pairId` | ペアリング記録から導出する 32 文字 hex。サーバー上の部屋 ID |

## 2. Bluetooth LE ペアリング

- client(Pixel)が GATT サーバー兼アドバタイザー、admin(iPhone)がセントラル。
- サービス UUID `6b3f0001-8f2a-4c1e-9a77-2f0c5e1a0001`
- キャラクタリスティック
  - `...0002` client→admin(Read): client の Hello JSON
  - `...0003` admin→client(Write): admin の Hello JSON(長いので Prepared Write になる)
- Hello JSON: `{"v":1,"role":"admin|client","name":"表示名","signPub":"..","ephPub":"..","nonce":"<16byte b64url>"}`
  - admin の Hello には `"server":"https://..."`(シグナリングサーバーの URL)も入れる。Pixel 側で URL を入力しなくて済むようにするため。
  - `ephPub` はこのペアリング専用の使い捨て ECDH P-256 公開鍵(非圧縮 65 byte)。
- 記録 `T = "p2pcall-v1" ‖ A.signPub ‖ A.ephPub ‖ A.nonce ‖ C.signPub ‖ C.ephPub ‖ C.nonce`(A=admin, C=client、各値はデコードした生バイト)
- 確認コード: `uint32_be(SHA-256("sas" ‖ T)[0..4]) mod 1000000` を 6 桁ゼロ詰めで両端末に表示。両方でユーザーが「一致」を押した場合だけ登録に進む。BLE で見つかっただけでは信頼しない。
- `K = HKDF-SHA256(ikm = ECDH(eph), salt = SHA-256(T), info = "p2pcall-v1-e2e", L = 32)`
- `pairId = hex(SHA-256("pair" ‖ T))[0..32]`
- 使い捨て ECDH 鍵はペアリング後に破棄する。
- 各端末は自分の利用者が「一致」を押した後で 3.1 の登録を行う。相手側の登録が済んだかは登録 API の `peerRegistered`、または WebSocket 接続後の `peer` 通知で分かる。

## 3. サーバー API

ベース URL は各アプリの設定項目(例 `https://p2pcall.<account>.workers.dev`)。

### 3.1 登録 `POST /api/register`

```json
{"pairId":"..","role":"admin","signPub":"..","peerSignPub":"..","sig":".."}
```
`sig` = 自分の署名鍵で `"p2pcall-register:" + pairId + ":" + role + ":" + peerSignPub` を署名。

サーバーの規則:
- 1 つの pairId に admin と client を 1 台ずつ。
- 先に登録した側の `peerSignPub` と、後から登録する側の `signPub` は一致しなければならない(逆も同じ)。
- 同じ役割に別の鍵が来たら 409。同じ鍵の再登録は 200。

### 3.2 WebSocket `GET /ws/{pairId}/{deviceId}`

1. サーバー → `{"t":"challenge","nonce":".."}`
2. 端末 → `{"t":"auth","sig":".."}`(`"p2pcall-auth:" + pairId + ":" + nonce` を署名)
3. サーバー → `{"t":"auth.ok","peerOnline":true|false,"alerts":[..]}` の後、保存されていたメッセージを順に配送。
4. 10 秒以内に認証しない、または署名が不正なら切断し、失敗を記録する(admin に `alerts` で通知)。

端末 → サーバー:

| t | 内容 |
|---|---|
| `relay` | `{"t":"relay","body":"..","store":true|false,"ttl":秒,"push":"call"|"wake"|null}` 相手に転送。相手がオフラインで `store` なら保存(最大 50 件、`ttl` 経過で破棄)。`push` 指定時は相手に通知を送る |
| `ring.stop` | 繰り返し通知(ntfy)を止める |
| `push.register` | `{"kind":"fcm","token":".."}` または `{"kind":"ntfy","server":"https://ntfy.sh","topic":".."}` |
| `ice` | TURN/STUN 情報を要求 → `{"t":"ice","iceServers":[..]}` |
| `unpair` | ペア情報をサーバーから全削除し、両方の接続を閉じる |
| `ping` | → `{"t":"pong"}` |

サーバー → 端末: `relay`(`{"t":"relay","body":"..","at":ms}`)、`peer`(`{"t":"peer","online":bool}`)、`ice`、`pong`、`error`(`{"t":"error","code":".."}`)、`unpaired`。

## 4. 端末間メッセージ(E2E)

`relay.body` = base64url(`iv(12 byte) ‖ AES-256-GCM(K, iv, plaintext, aad = "p2pcall-v1:" + pairId)`)

plaintext は JSON:
```json
{"type":"call.offer","n":42,"ts":1765000000000,"data":{..}}
```
- `n` は送信側ごとに単調増加するカウンタ(端末に保存)。受信側は最後に受け取った `n` 以下を破棄する(リプレイ対策)。
- 復号失敗は破棄し、エラー記録に残す。

| type | 方向 | data |
|---|---|---|
| `call.offer` | 双方 | `{"callId","sdp","name"}` 完全な SDP(ICE 収集後、最大 3 秒待つ) |
| `call.ringing` | 双方 | `{"callId"}` |
| `call.answer` | 双方 | `{"callId","sdp"}` |
| `call.reject` | 双方 | `{"callId","reason":"declined|busy|dnd|suspended"}` |
| `call.cancel` | 双方 | `{"callId"}` 発信側が応答前に切った |
| `call.end` | 双方 | `{"callId"}` |
| `call.restart` | 双方 | `{"callId","sdp","kind":"offer|answer"}` ICE 再起動 |
| `settings.update` | admin→client | 設定ドキュメント全体(5章) |
| `settings.result` | client→admin | `{"version","results":{"key":"applied|next_call|unsupported|denied"}}` |
| `status.request` | admin→client | `{}` |
| `status.report` | client→admin | 端末状態(6章) |
| `key.rotate` | admin→client | `{"newKey":"<32byte b64url>","id"}` 受信側は保存後 `key.rotated` を新しい鍵で返す |
| `key.rotated` | client→admin | `{"id"}` |

着信の流れ: 発信側は `relay(call.offer, store=true, ttl=60, push="call")`。サーバーは相手がオフラインなら保存し通知する。
- 相手が Android: FCM の高優先度データメッセージ `{"type":"call"}` を送る。
- 相手が iPhone: ntfy に `着信があります` を `Click: p2pcall://incoming` 付きで送り、`ring.stop` または相手接続、最大 45 秒まで 6 秒ごとに再送する。
通知本文には名前・SDP など秘密情報を入れない。

## 5. 設定ドキュメント

```json
{
  "version": 7,
  "updatedAt": 1765000000000,
  "audio":   {"preset":"clear","opusMaxBitrate":32000,"noiseSuppression":true,"echoCancellation":true,"autoGainControl":true,"micSensitivity":"normal","speakerVolume":80,"earpieceVolume":80},
  "incoming":{"ringtone":"default","ringVolume":80,"vibrate":true,"autoAnswer":false,"autoAnswerDelaySec":10,"autoSpeaker":true,"missedCallNotify":true,"rejectAll":false,"dndEnabled":false,"dndStart":"22:00","dndEnd":"07:00","confirmBeforeCall":false,"afterCallAction":"home"},
  "network": {"p2pFirst":true,"stunUrls":["stun:stun.cloudflare.com:3478"],"turnEnabled":true,"forceRelay":false,"jitterBufferMaxPackets":50,"connectTimeoutSec":30,"reconnectIntervalSec":3,"reconnectMaxTries":5,"dataSaver":false},
  "device":  {"screenOnIncoming":true,"keepScreenOnInCall":true,"speakerPreferred":true,"wifiLossAction":"switch"},
  "security":{"remoteManagementAllowed":true,"suspended":false}
}
```
- client は `version` が今持っている版以下なら無視(古い設定で上書きしない)。
- 反映区分: 音量・スピーカー・マイク関係は通話中も即時反映(`applied`)、コーデック/ビットレート/通信設定は次回通話から(`next_call`)。OS 権限が必要な物や未対応の物は `unsupported` を返し、iPhone 側に「変更不可」と出す。
- `security.remoteManagementAllowed=false` の間は Android 側で設定変更を拒否(`denied`)する。これは Android 本体の画面からのみ戻せる。

## 6. 状態レポート

```json
{"at":ms,"battery":{"level":82,"charging":false},"batteryOptimizationIgnored":true,"network":"wifi|cellular|none","bluetoothOn":true,
 "permissions":{"microphone":true,"notifications":true,"fullScreenIntent":true},"appVersion":"1.0.0","osVersion":"13","settingsVersion":7,
 "audit":[{"at":ms,"version":7,"keys":["audio.speakerVolume"]}],"errors":[{"at":ms,"code":"ice_failed","message":".."}],
 "calls":[{"at":ms,"dir":"in|out","result":"answered|missed|rejected|failed","durationSec":120}]}
```
