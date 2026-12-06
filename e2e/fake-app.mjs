// peer.mjs 自体の動作確認用(アプリの代わりに werift で応答する)。CI の本番テストでは使わない。
import { webcrypto as crypto } from "node:crypto";
import WebSocket from "ws";
import { RTCPeerConnection, MediaStreamTrack, RtpPacket, RtpHeader } from "werift";

const SERVER = process.argv[2] ?? "http://127.0.0.1:8799";
const PAIR = process.argv[3] ?? "http://127.0.0.1:8800";
const ROLE = "client";
const b64u = (b) => Buffer.from(b).toString("base64url");
const enc = new TextEncoder();
const kp = await crypto.subtle.generateKey({ name: "ECDSA", namedCurve: "P-256" }, true, ["sign", "verify"]);
const pub = b64u(new Uint8Array(await crypto.subtle.exportKey("raw", kp.publicKey)));
const id = Buffer.from(await crypto.subtle.digest("SHA-256", Buffer.from(pub, "base64url"))).toString("hex").slice(0, 32);
const sign = async (m) => b64u(new Uint8Array(await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, kp.privateKey, enc.encode(m))));

const pairing = await (await fetch(`${PAIR}/pair`, { method: "POST", body: JSON.stringify({ pub, role: ROLE }) })).json();
const r = await fetch(`${SERVER}/api/register`, {
  method: "POST",
  body: JSON.stringify({ pairId: pairing.pairId, role: ROLE, signPub: pub, peerSignPub: pairing.peerSignPub,
    sig: await sign(`p2pcall-register:${pairing.pairId}:${ROLE}:${pairing.peerSignPub}`) }),
});
console.log("register", r.status, await r.text());
const key = await crypto.subtle.importKey("raw", Buffer.from(pairing.key, "base64url"), "AES-GCM", false, ["encrypt", "decrypt"]);
const aad = enc.encode(`p2pcall-v1:${pairing.pairId}`);
let n = 0;
const ws = new WebSocket(`${SERVER.replace(/^http/, "ws")}/ws/${pairing.pairId}/${id}`);
const send = async (type, data) => {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const ct = new Uint8Array(await crypto.subtle.encrypt({ name: "AES-GCM", iv, additionalData: aad }, key, enc.encode(JSON.stringify({ type, n: ++n, ts: Date.now(), data }))));
  ws.send(JSON.stringify({ t: "relay", body: b64u(Buffer.concat([iv, ct])) }));
};
let rx = 0;
function peer() {
  const pc = new RTCPeerConnection({});
  const track = new MediaStreamTrack({ kind: "audio" });
  const tr = pc.addTransceiver(track, { direction: "sendrecv" });
  tr.onTrack.subscribe((t) => t.onReceiveRtp.subscribe(() => rx++));
  let timer, seq = 1;
  pc.iceConnectionStateChange.subscribe((s) => {
    console.log("fake-app ice", s);
    if (s === "connected") timer = setInterval(() => track.writeRtp(new RtpPacket(new RtpHeader({ payloadType: 111, sequenceNumber: seq++, timestamp: seq * 960 }), Buffer.from([0xf8, 0xff, 0xfe]))), 20);
  });
  pc.connectionStateChange.subscribe((s) => s === "closed" && clearInterval(timer));
  return { pc, stop: () => { clearInterval(timer); pc.close(); } };
}
let cur;
ws.on("message", async (d) => {
  const m = JSON.parse(String(d));
  if (m.t === "challenge") return ws.send(JSON.stringify({ t: "auth", sig: await sign(`p2pcall-auth:${pairing.pairId}:${m.nonce}`) }));
  if (m.t === "auth.ok") {
    cur = peer();
    await cur.pc.setLocalDescription(await cur.pc.createOffer());
    await new Promise((r) => setTimeout(r, 1500));
    await send("call.offer", { callId: "A", sdp: cur.pc.localDescription.sdp });
    return;
  }
  if (m.t !== "relay") return;
  const box = Buffer.from(m.body, "base64url");
  const p = JSON.parse(Buffer.from(await crypto.subtle.decrypt({ name: "AES-GCM", iv: box.subarray(0, 12), additionalData: aad }, key, box.subarray(12))).toString());
  console.log("fake-app recv", p.type);
  if (p.type === "call.answer") await cur.pc.setRemoteDescription({ type: "answer", sdp: p.data.sdp });
  if (p.type === "call.end") { cur.stop(); console.log("fake-app rx", rx); }
  if (p.type === "call.offer") {
    cur = peer();
    await cur.pc.setRemoteDescription({ type: "offer", sdp: p.data.sdp });
    await cur.pc.setLocalDescription(await cur.pc.createAnswer());
    await new Promise((r) => setTimeout(r, 1500));
    await send("call.answer", { callId: p.data.callId, sdp: cur.pc.localDescription.sdp });
  }
});
setTimeout(() => process.exit(0), 90_000);
