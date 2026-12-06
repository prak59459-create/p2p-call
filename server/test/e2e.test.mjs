// wrangler dev を起動し、admin/client の 2 台を模擬して登録・認証・中継・保存配送・不正接続検知を確認する。
// 実行: npm test   (BASE_URL を指定すると既存サーバーに対して実行)
import { test, before, after } from "node:test";
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { webcrypto as crypto } from "node:crypto";
import WebSocket from "ws";

const PORT = 8799;
let BASE = process.env.BASE_URL;
let proc;

const b64u = (b) => Buffer.from(b).toString("base64url");
async function newDevice() {
  const kp = await crypto.subtle.generateKey({ name: "ECDSA", namedCurve: "P-256" }, true, ["sign", "verify"]);
  const pub = b64u(new Uint8Array(await crypto.subtle.exportKey("raw", kp.publicKey)));
  const id = Buffer.from(await crypto.subtle.digest("SHA-256", Buffer.from(pub, "base64url"))).toString("hex").slice(0, 32);
  const sign = async (m) =>
    b64u(new Uint8Array(await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, kp.privateKey, new TextEncoder().encode(m))));
  return { pub, id, sign };
}

function connect(pairId, dev) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(`${BASE.replace("http", "ws")}/ws/${pairId}/${dev.id}`);
    const inbox = [];
    const waiters = [];
    ws.on("message", async (data) => {
      const m = JSON.parse(String(data));
      if (m.t === "challenge") {
        ws.send(JSON.stringify({ t: "auth", sig: await dev.sign(`p2pcall-auth:${pairId}:${m.nonce}`) }));
        return;
      }
      if (m.t === "auth.ok") resolve(api);
      if (m.t === "error" && !api.ready) reject(new Error(m.code));
      inbox.push(m);
      waiters.splice(0).forEach((w) => w());
    });
    ws.on("error", reject);
    ws.on("close", () => reject(new Error("closed")));
    const api = {
      ws,
      inbox,
      send: (o) => ws.send(JSON.stringify(o)),
      async next(pred, ms = 5000) {
        const end = Date.now() + ms;
        for (;;) {
          const i = inbox.findIndex(pred);
          if (i >= 0) return inbox.splice(i, 1)[0];
          if (Date.now() > end) throw new Error("timeout waiting message");
          await new Promise((r) => {
            waiters.push(r);
            setTimeout(r, 200);
          });
        }
      },
      close: () => new Promise((r) => { ws.once("close", r); ws.close(); }),
    };
  });
}

async function register(pairId, role, me, peer) {
  const res = await fetch(`${BASE}/api/register`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({
      pairId, role, signPub: me.pub, peerSignPub: peer.pub,
      sig: await me.sign(`p2pcall-register:${pairId}:${role}:${peer.pub}`),
    }),
  });
  return { status: res.status, body: await res.json() };
}

before(async () => {
  if (BASE) return;
  BASE = `http://127.0.0.1:${PORT}`;
  proc = spawn("npx", ["wrangler", "dev", "--port", String(PORT), "--ip", "127.0.0.1"], {
    cwd: new URL("..", import.meta.url).pathname,
    stdio: "ignore",
    detached: true,
    env: { ...process.env, WRANGLER_SEND_METRICS: "false" },
  });
  for (let i = 0; i < 120; i++) {
    try {
      const r = await fetch(`${BASE}/health`);
      if (r.ok) return;
    } catch {}
    await new Promise((r) => setTimeout(r, 500));
  }
  throw new Error("wrangler dev did not start");
});

after(() => {
  if (proc) process.kill(-proc.pid, "SIGTERM");
});

test("ペア登録・認証・中継・オフライン保存・不正接続", async () => {
  const pairId = Buffer.from(crypto.getRandomValues(new Uint8Array(16))).toString("hex");
  const admin = await newDevice();
  const client = await newDevice();
  const evil = await newDevice();

  assert.equal((await register(pairId, "admin", admin, client)).status, 200);
  // 相手の公開鍵が合わない登録は拒否
  assert.equal((await register(pairId, "client", evil, admin)).status, 409);
  assert.equal((await register(pairId, "client", client, admin)).status, 200);
  // 署名不正
  const bad = await fetch(`${BASE}/api/register`, {
    method: "POST",
    body: JSON.stringify({ pairId, role: "admin", signPub: admin.pub, peerSignPub: client.pub, sig: "AAAA" }),
  });
  assert.equal(bad.status, 401);

  const a = await connect(pairId, admin);
  // client がオフラインの間に送った物は保存され、接続時に届く
  a.send({ t: "relay", body: "queued-1", store: true, ttl: 60 });
  assert.equal((await a.next((m) => m.t === "relay.ack")).delivered, false);

  const c = await connect(pairId, client);
  const q = await c.next((m) => m.t === "relay");
  assert.equal(q.body, "queued-1");
  assert.equal(q.queued, true);
  await a.next((m) => m.t === "peer" && m.online === true);

  // オンライン同士の中継
  c.send({ t: "relay", body: "hello-admin" });
  assert.equal((await a.next((m) => m.t === "relay")).body, "hello-admin");

  // ICE 情報(TURN 未設定なら STUN のみ)
  a.send({ t: "ice" });
  const ice = await a.next((m) => m.t === "ice");
  assert.ok(Array.isArray(ice.iceServers) && ice.iceServers.length > 0);

  // 不正端末は拒否され、admin に通知される
  await assert.rejects(connect(pairId, evil));
  const alert = await a.next((m) => m.t === "alert");
  assert.equal(alert.code, "unknown_device");

  // 切断通知
  await c.close();
  await a.next((m) => m.t === "peer" && m.online === false);

  // ペアリング解除で全て消える
  a.send({ t: "unpair" });
  await a.next((m) => m.t === "unpaired");
  await assert.rejects(connect(pairId, admin));
});
