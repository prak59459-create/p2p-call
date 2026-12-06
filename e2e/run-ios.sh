#!/usr/bin/env bash
# iOS シミュレータ上のアプリ ⇔ e2e/peer.mjs で実際に通話する(GitHub Actions 用)
set -u
cd "$(dirname "$0")/.."
OUT=e2e-out; mkdir -p $OUT

(cd server && nohup npx wrangler dev --port 8799 --ip 127.0.0.1 > ../$OUT/wrangler.log 2>&1 &)
for i in $(seq 1 60); do curl -sf http://127.0.0.1:8799/health && break; sleep 2; done

UDID=$(xcrun simctl list devices available -j | python3 -c "import json,sys; d=json.load(sys.stdin)['devices']; print(next(x['udid'] for k,v in sorted(d.items(), reverse=True) if 'iOS' in k for x in v if x['name'].startswith('iPhone')))")
echo "simulator $UDID"
xcrun simctl boot "$UDID" || true
xcrun simctl bootstatus "$UDID" -b
xcrun simctl install "$UDID" ios/build/Build/Products/Debug-iphonesimulator/P2PCall.app
xcrun simctl privacy "$UDID" grant microphone app.p2pcall.admin || true

node e2e/peer.mjs --server http://127.0.0.1:8799 --role client --result $OUT/peer-result.json > $OUT/peer.log 2>&1 &
PEER=$!
sleep 3

SIMCTL_CHILD_P2PCALL_TEST_PAIR_URL=http://127.0.0.1:8800 \
  xcrun simctl launch --console-pty "$UDID" app.p2pcall.admin > $OUT/app.log 2>&1 &
APP=$!

wait $PEER; PEER_RC=$?
for i in $(seq 1 30); do grep -q "P2PCALL_E2E DONE" $OUT/app.log && break; sleep 1; done
kill $APP 2>/dev/null || true
xcrun simctl spawn "$UDID" log show --last 10m --predicate 'process == "P2PCall"' --style compact > $OUT/oslog.txt 2>&1 || true

cat $OUT/peer.log
echo "---- server log"; grep -vE "^\s*$" $OUT/wrangler.log | tail -40
grep -E "P2PCALL_E2E" $OUT/app.log || tail -50 $OUT/app.log
grep -iE "audio|webrtc|error" $OUT/oslog.txt | tail -60 || true

pkill -f "wrangler dev" 2>/dev/null; pkill -f workerd 2>/dev/null
APP_OK=0; grep -q "P2PCALL_E2E DONE ok=true" $OUT/app.log && APP_OK=1
echo "app_test_ok=$APP_OK peer_rc=$PEER_RC"
[ $APP_OK = 1 ] && [ $PEER_RC = 0 ]
