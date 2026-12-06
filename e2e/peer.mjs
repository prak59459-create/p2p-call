// 実機の代わりに CI で通話相手になるテスト用端末(docs/PROTOCOL.md に従う Node.js 実装)。
//
// 1. :PAIR_PORT で HTTP を待ち受け、テスト対象アプリから POST /pair {pub, role} を受ける
//    (実機の Bluetooth ペアリングの代わり。BLE はエミュレータ・シミュレータでは試せない)。
// 2. 相手役としてサーバーに登録し、ペア情報(pairId・共有鍵・自分の公開鍵)を返す。
// 3. シナリオ
//    A: アプリから発信 → 自動応答 → 音声 RTP を送受信 → HOLD_SEC 秒後にこちらから終話
//    B: こちらから発信 → アプリが応答 → 同上
// 4. 結果を RESULT_FILE(JSON)に書き、両方で接続でき、アプリから音声 RTP が届いていれば終了コード 0。
//
// 使い方: node peer.mjs --server http://127.0.0.1:8799 --app-server http://10.0.2.2:8799 --role admin
import http from "node:http";
import { webcrypto as crypto } from "node:crypto";
import fs from "node:fs";
import WebSocket from "ws";
import { RTCPeerConnection, MediaStreamTrack, RtpPacket, RtpHeader } from "werift";

const args = Object.fromEntries(
  process.argv.slice(2).reduce((a, v, i, arr) => (v.startsWith("--") ? [...a, [v.slice(2), arr[i + 1]]] : a), []),
);
const SERVER = args.server ?? "http://127.0.0.1:8799";
const APP_SERVER = args["app-server"] ?? SERVER; // アプリから見たサーバー URL(エミュレータは 10.0.2.2)
const ROLE = args.role ?? "admin"; // 相手役の役割(Android を試す時は admin、iPhone を試す時は client)
const PAIR_PORT = Number(args["pair-port"] ?? 8800);
const HOLD_SEC = Number(args["hold-sec"] ?? 10);
const RESULT_FILE = args.result ?? "peer-result.json";
const TIMEOUT_SEC = Number(args.timeout ?? 600);

const log = (...a) => console.log(new Date().toISOString(), "[peer]", ...a);
const b64u = (b) => Buffer.from(b).toString("base64url");
const enc = new TextEncoder();

const kp = await crypto.subtle.generateKey({ name: "ECDSA", namedCurve: "P-256" }, true, ["sign", "verify"]);
const myPub = b64u(new Uint8Array(await crypto.subtle.exportKey("raw", kp.publicKey)));
const myId = Buffer.from(await crypto.subtle.digest("SHA-256", Buffer.from(myPub, "base64url"))).toString("hex").slice(0, 32);
const sign = async (m) =>
  b64u(new Uint8Array(await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, kp.privateKey, enc.encode(m))));

const pairId = Buffer.from(crypto.getRandomValues(new Uint8Array(16))).toString("hex");
const keyRaw = crypto.getRandomValues(new Uint8Array(32));
const aesKey = await crypto.subtle.importKey("raw", keyRaw, "AES-GCM", false, ["encrypt", "decrypt"]);
const aad = enc.encode(`p2pcall-v1:${pairId}`);
let sendN = 0;
let recvN = 0;

const result = { pairedAppPub: null, scenarios: {}, errors: [] };
const saveResult = () => fs.writeFileSync(RESULT_FILE, JSON.stringify(result, null, 2));

// ---------------------------------------------------------------- 1. ペアリングの代わり
const appPub = await new Promise((resolve) => {
  const srv = http.createServer((req, res) => {
    if (req.method !== "POST" || req.url !== "/pair") {
      res.writeHead(404).end();
      return;
    }
    let body = "";
    req.on("data", (c) => (body += c));
    req.on("end", async () => {
      try {
        const { pub } = JSON.parse(body);
        const reg = await register(pub);
        log("registered as", ROLE, reg);
        res.writeHead(200, { "content-type": "application/json" }).end(
          JSON.stringify({
            pairId,
            key: b64u(keyRaw),
            peerSignPub: myPub,
            peerName: "テスト相手",
            server: APP_SERVER,
          }),
        );
        srv.close();
        resolve(pub);
      } catch (e) {
        res.writeHead(500).end(String(e));
      }
    });
  });
  srv.listen(PAIR_PORT, "0.0.0.0", () => log(`waiting POST /pair on :${PAIR_PORT}`));
});
result.pairedAppPub = appPub;

async function register(peerPub) {
  const r = await fetch(`${SERVER}/api/register`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({
      pairId, role: ROLE, signPub: myPub, peerSignPub: peerPub,
      sig: await sign(`p2pcall-register:${pairId}:${ROLE}:${peerPub}`),
    }),
  });
  if (!r.ok) throw new Error(`register ${r.status} ${await r.text()}`);
  return r.json();
}

// ---------------------------------------------------------------- 2. シグナリング
const ws = new WebSocket(`${SERVER.replace(/^http/, "ws")}/ws/${pairId}/${myId}`);
const handlers = [];
let iceServers = [];
ws.on("message", async (data) => {
  const m = JSON.parse(String(data));
  if (m.t === "challenge") return ws.send(JSON.stringify({ t: "auth", sig: await sign(`p2pcall-auth:${pairId}:${m.nonce}`) }));
  if (m.t === "auth.ok") return log("signaling online, peerOnline =", m.peerOnline);
  if (m.t === "peer") return log("app online =", m.online);
  if (m.t === "ice") iceServers = m.iceServers;
  if (m.t !== "relay") return;
  const box = Buffer.from(m.body, "base64url");
  let plain;
  try {
    plain = JSON.parse(
      Buffer.from(await crypto.subtle.decrypt({ name: "AES-GCM", iv: box.subarray(0, 12), additionalData: aad }, aesKey, box.subarray(12))).toString(),
    );
  } catch {
    result.errors.push("decrypt failed");
    return;
  }
  if (plain.n <= recvN) return result.errors.push("replay");
  recvN = plain.n;
  if (!plain.type.startsWith("call.")) {
    log("recv", plain.type);
    return;
  }
  log("recv", plain.type, plain.data?.callId ?? "");
  handlers.splice(0).forEach((h) => h(plain));
  for (const h of persistent) h(plain);
});
const persistent = [];

async function send(type, data = {}, extra = {}) {
  const plain = enc.encode(JSON.stringify({ type, n: ++sendN, ts: Date.now(), data }));
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const ct = new Uint8Array(await crypto.subtle.encrypt({ name: "AES-GCM", iv, additionalData: aad }, aesKey, plain));
  ws.send(JSON.stringify({ t: "relay", body: b64u(Buffer.concat([iv, ct])), ...extra }));
}

function waitFor(type, ms) {
  return new Promise((resolve, reject) => {
    const t = setTimeout(() => reject(new Error(`timeout waiting ${type}`)), ms);
    const h = (m) => {
      if (m.type === type) {
        clearTimeout(t);
        const i = persistent.indexOf(h);
        if (i >= 0) persistent.splice(i, 1);
        resolve(m);
      }
    };
    persistent.push(h);
  });
}

// ---------------------------------------------------------------- 3. WebRTC(werift)
async function makePeer(label) {
  const stat = { label, iceConnected: false, rtpFromApp: 0, rtpBytesFromApp: 0, rtpSent: 0, connectMs: null };
  const pc = new RTCPeerConnection({
    iceServers: (iceServers || []).filter((s) => JSON.stringify(s.urls).includes("stun:")).slice(0, 1),
  });
  const track = new MediaStreamTrack({ kind: "audio" });
  const tr = pc.addTransceiver(track, { direction: "sendrecv" });
  tr.onTrack.subscribe((t) =>
    t.onReceiveRtp.subscribe((rtp) => {
      stat.rtpFromApp++;
      stat.rtpBytesFromApp += rtp.payload.length;
    }),
  );
  const t0 = Date.now();
  let timer;
  pc.iceConnectionStateChange.subscribe((s) => {
    log(label, "ice", s);
    if ((s === "connected" || s === "completed") && !stat.iceConnected) {
      stat.iceConnected = true;
      stat.connectMs = Date.now() - t0;
      // Opus の無音フレーム(0xF8 0xFF 0xFE)を 20ms ごとに送る
      let seq = 1, ts = 0;
      timer = setInterval(() => {
        track.writeRtp(new RtpPacket(new RtpHeader({ payloadType: 111, sequenceNumber: seq++ & 0xffff, timestamp: (ts += 960) >>> 0, marker: false }), Buffer.from([0xf8, 0xff, 0xfe])));
        stat.rtpSent++;
      }, 20);
    }
  });
  const gathered = () =>
    new Promise((r) => {
      if (pc.iceGatheringState === "complete") return r();
      pc.iceGatheringStateChange.subscribe((s) => s === "complete" && r());
      setTimeout(r, 3000);
    });
  const close = async () => {
    clearInterval(timer);
    await pc.close();
  };
  return { pc, stat, gathered, close };
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function scenarioIncoming() {
  // A: アプリ → 相手役
  log("scenario A: waiting call from app");
  const offer = await waitFor("call.offer", 240_000);
  const callId = offer.data.callId;
  await send("call.ringing", { callId });
  const p = await makePeer("A");
  await p.pc.setRemoteDescription({ type: "offer", sdp: offer.data.sdp });
  await p.pc.setLocalDescription(await p.pc.createAnswer());
  await p.gathered();
  await send("call.answer", { callId, sdp: p.pc.localDescription.sdp });
  await holdAndEnd(p, callId);
  result.scenarios.A_app_calls = p.stat;
}

async function scenarioOutgoing() {
  // B: 相手役 → アプリ
  log("scenario B: calling app");
  ws.send(JSON.stringify({ t: "ice" }));
  await sleep(1000);
  const callId = crypto.randomUUID();
  const p = await makePeer("B");
  await p.pc.setLocalDescription(await p.pc.createOffer());
  await p.gathered();
  await send("call.offer", { callId, sdp: p.pc.localDescription.sdp, name: "テスト相手" }, { store: true, ttl: 60 });
  const ans = await waitFor("call.answer", 90_000);
  await p.pc.setRemoteDescription({ type: "answer", sdp: ans.data.sdp });
  await holdAndEnd(p, callId);
  result.scenarios.B_peer_calls = p.stat;
}

async function holdAndEnd(p, callId) {
  const end = Date.now() + 30_000;
  while (!p.stat.iceConnected && Date.now() < end) await sleep(200);
  if (p.stat.iceConnected) await sleep(HOLD_SEC * 1000);
  log(p.stat.label, "stats", JSON.stringify(p.stat));
  await send("call.end", { callId });
  await p.close();
  saveResult();
  await sleep(4000); // アプリ側が待受状態に戻るのを待つ
}

const deadline = setTimeout(() => {
  result.errors.push("overall timeout");
  saveResult();
  process.exit(2);
}, TIMEOUT_SEC * 1000);

try {
  await new Promise((r) => ws.once("open", r));
  await scenarioIncoming();
  await scenarioOutgoing();
} catch (e) {
  result.errors.push(String(e?.message ?? e));
  log("error", e);
}
clearTimeout(deadline);
saveResult();
const ok = ["A_app_calls", "B_peer_calls"].every((k) => result.scenarios[k]?.iceConnected && result.scenarios[k]?.rtpFromApp > 20);
log(ok ? "PASS" : "FAIL", JSON.stringify(result));
ws.close();
process.exit(ok ? 0 : 1);
