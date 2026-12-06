#!/usr/bin/env bash
# Android エミュレータ上のアプリ ⇔ e2e/peer.mjs で実際に通話する(GitHub Actions 用)
set -u
cd "$(dirname "$0")/.."
OUT=e2e-out; mkdir -p $OUT

(cd server && nohup npx wrangler dev --port 8799 --ip 0.0.0.0 > ../$OUT/wrangler.log 2>&1 &)
for i in $(seq 1 60); do curl -sf http://127.0.0.1:8799/health && break; sleep 2; done

adb install -r -g android/app/build/outputs/apk/debug/app-debug.apk
adb install -r -g android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -c
adb logcat -v time > $OUT/logcat.txt 2>&1 &
LOGCAT=$!
adb shell input keyevent KEYCODE_WAKEUP; adb shell wm dismiss-keyguard || true

node e2e/peer.mjs --server http://127.0.0.1:8799 --app-server http://10.0.2.2:8799 --role admin \
  --result $OUT/peer-result.json > $OUT/peer.log 2>&1 &
PEER=$!
sleep 3

adb shell am instrument -w -r -e pairUrl http://10.0.2.2:8800 \
  app.p2pcall.client.test/androidx.test.runner.AndroidJUnitRunner | tee $OUT/instrument.txt

wait $PEER; PEER_RC=$?
cat $OUT/peer.log
echo "---- server log"; grep -vE "^\s*$" $OUT/wrangler.log | tail -40
grep -E "P2PCALL_E2E|Call +:|WebRTC|AudioRecord|Signaling" $OUT/logcat.txt | tail -80 > $OUT/logcat-filtered.txt || true
cat $OUT/logcat-filtered.txt

kill $LOGCAT 2>/dev/null; pkill -f "wrangler dev" 2>/dev/null; pkill -f workerd 2>/dev/null
APP_OK=0; grep -q "^OK (1 test)" $OUT/instrument.txt && APP_OK=1
echo "app_test_ok=$APP_OK peer_rc=$PEER_RC"
[ $APP_OK = 1 ] && [ $PEER_RC = 0 ]
