# セットアップ手順

所要時間の目安: 1時間。費用: 0円(TURN の超過分のみ有料になる可能性。PHASE0.md 3章)。

## 1. シグナリングサーバー(Cloudflare Workers、無料)

1. https://dash.cloudflare.com で無料アカウントを作る。
2. どちらかの方法でデプロイする。
   - **GitHub から(PC 不要)**: Cloudflare の「My Profile → API Tokens → Create Token → Edit Cloudflare Workers」でトークンを作り、GitHub のリポジトリ Settings → Secrets and variables → Actions に `CLOUDFLARE_API_TOKEN` と `CLOUDFLARE_ACCOUNT_ID`(ダッシュボード右側に表示)を登録。Actions タブ → 「Deploy server」→ Run workflow。
   - **PC から**: `cd server && npm ci && npx wrangler login && npx wrangler deploy`
3. 表示された URL(例 `https://p2pcall.<名前>.workers.dev`)をブラウザで開き、`{"ok":true,"service":"p2pcall"...}` が出れば成功。

## 2. Android の着信通知(Firebase Cloud Messaging、無料)

アプリを閉じている時・画面消灯中に着信させるために必要。設定しない場合、Android はアプリを開いている間だけ着信する。

1. https://console.firebase.google.com でプロジェクトを作成(Google アナリティクスは不要)。
2. 「Android アプリを追加」→ パッケージ名 `app.p2pcall.client` → `google-services.json` をダウンロード。
3. GitHub の Secrets に `GOOGLE_SERVICES_JSON` として**ファイルの中身**を貼り付ける。
4. Firebase の「プロジェクトの設定 → サービス アカウント → 新しい秘密鍵を生成」で JSON をダウンロード。
5. サーバーに登録: GitHub Secrets に `FCM_SERVICE_ACCOUNT`(JSON の中身)を登録して「Deploy server」を再実行、または PC で `npx wrangler secret put FCM_SERVICE_ACCOUNT` に貼り付け。

## 3. TURN(任意。外出先でつながらない時だけ)

Cloudflare ダッシュボード → Realtime → TURN Server → Create で `Turn Token ID` と `API Token` を取得し、Secrets に `TURN_KEY_ID` / `TURN_KEY_API_TOKEN` を登録して「Deploy server」を再実行(PC なら `wrangler secret put`)。毎月 1,000GB まで無料、超過は $0.05/GB。

## 4. Android の署名鍵(推奨)

GitHub Actions は毎回新しい debug 鍵で署名するため、そのままでは APK を上書き更新できない(毎回アンインストールが必要で、ペアリングもやり直し)。同じ鍵で署名するには一度だけ鍵を作り Secrets に登録する。

```sh
keytool -genkeypair -v -keystore release.jks -alias p2pcall -keyalg RSA -keysize 2048 -validity 36500
base64 -w0 release.jks   # 出力を ANDROID_KEYSTORE_BASE64 に
```
Secrets: `ANDROID_KEYSTORE_BASE64` / `ANDROID_KEYSTORE_PASSWORD` / `ANDROID_KEY_ALIAS`(= p2pcall)/ `ANDROID_KEY_PASSWORD`。`release.jks` は安全な場所に保管し、リポジトリには入れない。

## 5. アプリのビルドと入手

GitHub の Actions タブ → 「Android」「iOS」の最新の成功した実行 → Artifacts から
- `p2pcall-android-apk`(zip の中に APK)
- `p2pcall-ios-ipa`(zip の中に `P2PCall.ipa`、未署名)

をダウンロードする。手順 2・4 の Secrets を登録した後は、Actions で「Run workflow」を押して作り直す。

## 6. インストール

- **Pixel 4**: APK を端末に送り、ファイルアプリから開いてインストール(「提供元不明のアプリ」を許可)。
- **iPhone**: AltStore Classic の「My Apps → +」で `P2PCall.ipa` を選ぶ。無料 Apple ID の署名は 7日で切れるので、AltServer を動かす PC と同じ Wi-Fi で定期的に更新する。

## 7. iPhone の着信通知(ntfy)

1. App Store で「ntfy」をインストール。
2. 自作アプリ(かぞく電話)の「このiPhone」タブに表示されるトピック名をコピー。
3. ntfy アプリで「+」→ トピック名を貼り付けて購読(サーバーは ntfy.sh のまま)。
4. 設定アプリ → 通知 → ntfy で通知を許可(「即時通知」「重要な通知」が選べる場合は ON)。

## 8. ペアリング

1. Pixel で「かぞく電話」を開き、名前を入れて「iPhone とつなぐ」(Bluetooth・マイク・通知を許可)。
2. iPhone で「かぞく電話」を開き、サーバー URL と名前を入れて「接続テスト」→「端末を追加」。
3. 両方に同じ 6 桁が出たら、両方で「同じ / 一致する」を押す。
4. Pixel のホーム画面に表示される「着信を確実に受けるため…」を押して、バッテリー最適化から除外する。
5. Pixel のホーム画面を長押し → ウィジェット → 「かぞく電話」を配置。
