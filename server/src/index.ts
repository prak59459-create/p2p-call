// シグナリングサーバー(Cloudflare Workers + Durable Object)
// 音声は扱わない。端末間メッセージは E2E 暗号化された不透明な文字列として中継するだけ。
import { deviceIdOf, isValidPub, randomToken, verify } from "./crypto";
import { Env, PushTarget, iceServers, sendPush } from "./push";

export { Env };

type Role = "admin" | "client";
interface Device {
  id: string;
  pub: string;
  peerPub: string;
}
interface Devices {
  admin?: Device;
  client?: Device;
}
interface Queued {
  body: string;
  at: number;
  exp: number;
}
interface Attachment {
  deviceId: string;
  role: Role | null;
  nonce: string;
  authed: boolean;
  deadline: number;
}
interface Ring {
  to: Role;
  until: number;
  next: number;
}
interface Alert {
  at: number;
  code: string;
  detail?: string;
}

const PAIR_RE = /^[0-9a-f]{32}$/;
const QUEUE_MAX = 50;
const RING_INTERVAL_MS = 6000;
const RING_MAX_MS = 45000;
const AUTH_TIMEOUT_MS = 10000;

export default {
  async fetch(req: Request, env: Env): Promise<Response> {
    const url = new URL(req.url);
    if (url.pathname === "/" || url.pathname === "/health") {
      return Response.json({ ok: true, service: "p2pcall", v: 1 });
    }
    if (url.pathname === "/api/register" && req.method === "POST") {
      let body: any;
      try {
        body = await req.json();
      } catch {
        return Response.json({ error: "bad_json" }, { status: 400 });
      }
      if (typeof body?.pairId !== "string" || !PAIR_RE.test(body.pairId)) {
        return Response.json({ error: "bad_pair" }, { status: 400 });
      }
      const stub = env.PAIR.get(env.PAIR.idFromName(body.pairId));
      return stub.fetch("https://do/register", { method: "POST", body: JSON.stringify(body) });
    }
    const m = url.pathname.match(/^\/ws\/([0-9a-f]{32})\/([0-9a-f]{32})$/);
    if (m) {
      if (req.headers.get("Upgrade") !== "websocket") return new Response("expected websocket", { status: 426 });
      const stub = env.PAIR.get(env.PAIR.idFromName(m[1]));
      return stub.fetch(`https://do/ws/${m[1]}/${m[2]}`, req);
    }
    return new Response("not found", { status: 404 });
  },
};

export class PairRoom implements DurableObject {
  constructor(
    private ctx: DurableObjectState,
    private env: Env,
  ) {}

  // ---------- HTTP ----------
  async fetch(req: Request): Promise<Response> {
    const url = new URL(req.url);
    if (url.pathname === "/register") return this.register(await req.json());
    const m = url.pathname.match(/^\/ws\/([0-9a-f]{32})\/([0-9a-f]{32})$/);
    if (!m) return new Response("not found", { status: 404 });
    const [, pairId, deviceId] = m;
    const devices = await this.devices();
    const role = roleOf(devices, deviceId);
    const pair = new WebSocketPair();
    const [client, server] = [pair[0], pair[1]];
    const att: Attachment = {
      deviceId,
      role,
      nonce: randomToken(),
      authed: false,
      deadline: Date.now() + AUTH_TIMEOUT_MS,
    };
    this.ctx.acceptWebSocket(server, [deviceId]);
    server.serializeAttachment(att);
    await this.ctx.storage.put("pairId", pairId);
    server.send(JSON.stringify({ t: "challenge", nonce: att.nonce }));
    await this.scheduleAlarm(att.deadline);
    return new Response(null, { status: 101, webSocket: client });
  }

  private async register(b: any): Promise<Response> {
    const role: Role | null = b?.role === "admin" || b?.role === "client" ? b.role : null;
    if (!role || !isValidPub(b.signPub) || !isValidPub(b.peerSignPub) || typeof b.sig !== "string") {
      return Response.json({ error: "bad_request" }, { status: 400 });
    }
    const msg = `p2pcall-register:${b.pairId}:${role}:${b.peerSignPub}`;
    if (!(await verify(b.signPub, msg, b.sig))) return Response.json({ error: "bad_sig" }, { status: 401 });

    const devices = await this.devices();
    const other: Role = role === "admin" ? "client" : "admin";
    const mine = devices[role];
    if (mine && mine.pub !== b.signPub) return Response.json({ error: "role_taken" }, { status: 409 });
    const peer = devices[other];
    if (peer && (peer.peerPub !== b.signPub || peer.pub !== b.peerSignPub)) {
      return Response.json({ error: "peer_mismatch" }, { status: 409 });
    }
    devices[role] = { id: await deviceIdOf(b.signPub), pub: b.signPub, peerPub: b.peerSignPub };
    await this.ctx.storage.put("devices", devices);
    await this.ctx.storage.put("pairId", b.pairId);
    return Response.json({ ok: true, deviceId: devices[role]!.id, peerRegistered: !!peer });
  }

  // ---------- WebSocket ----------
  async webSocketMessage(ws: WebSocket, raw: string | ArrayBuffer): Promise<void> {
    if (typeof raw !== "string" || raw.length > 64 * 1024) return this.fail(ws, "too_large");
    let msg: any;
    try {
      msg = JSON.parse(raw);
    } catch {
      return this.fail(ws, "bad_json");
    }
    const att = ws.deserializeAttachment() as Attachment;

    if (!att.authed) {
      if (msg.t !== "auth" || Date.now() > att.deadline) return this.authFailed(ws, att, "auth_timeout");
      const devices = await this.devices();
      const role = roleOf(devices, att.deviceId);
      const pairId = (await this.ctx.storage.get<string>("pairId")) ?? "";
      if (!role) return this.authFailed(ws, att, "unknown_device");
      const ok = await verify(devices[role]!.pub, `p2pcall-auth:${pairId}:${att.nonce}`, String(msg.sig ?? ""));
      if (!ok) return this.authFailed(ws, att, "bad_signature");
      // 同じ端末の古い接続は閉じる
      for (const other of this.ctx.getWebSockets(att.deviceId)) {
        if (other !== ws) {
          try {
            other.close(4000, "replaced");
          } catch {}
        }
      }
      att.authed = true;
      att.role = role;
      ws.serializeAttachment(att);
      const peerRole: Role = role === "admin" ? "client" : "admin";
      let alerts: Alert[] = [];
      if (role === "admin") {
        alerts = (await this.ctx.storage.get<Alert[]>("alerts")) ?? [];
        await this.ctx.storage.delete("alerts");
      }
      ws.send(JSON.stringify({ t: "auth.ok", role, peerOnline: !!this.socketOf(peerRole), alerts }));
      this.sendTo(peerRole, { t: "peer", online: true });
      // 着信の繰り返し通知は、相手が接続した時点で止める
      const ring = await this.ctx.storage.get<Ring>("ring");
      if (ring && ring.to === role) await this.ctx.storage.delete("ring");
      await this.flushQueue(role, ws);
      return;
    }

    const role = att.role!;
    const peerRole: Role = role === "admin" ? "client" : "admin";
    switch (msg.t) {
      case "ping":
        ws.send(JSON.stringify({ t: "pong" }));
        return;
      case "relay": {
        if (typeof msg.body !== "string" || msg.body.length > 60 * 1024) return this.fail(ws, "bad_relay");
        const out = { t: "relay", body: msg.body, at: Date.now() };
        const delivered = this.sendTo(peerRole, out);
        if (!delivered && msg.store) {
          const ttl = Math.min(Math.max(Number(msg.ttl) || 86400, 10), 7 * 86400);
          const q = (await this.ctx.storage.get<Queued[]>(`queue:${peerRole}`)) ?? [];
          q.push({ body: msg.body, at: out.at, exp: out.at + ttl * 1000 });
          while (q.length > QUEUE_MAX) q.shift();
          await this.ctx.storage.put(`queue:${peerRole}`, q);
        }
        if (!delivered && (msg.push === "call" || msg.push === "wake")) {
          await this.push(peerRole, msg.push);
        }
        ws.send(JSON.stringify({ t: "relay.ack", delivered }));
        return;
      }
      case "ring.stop":
        await this.ctx.storage.delete("ring");
        return;
      case "push.register": {
        let target: PushTarget | null = null;
        if (msg.kind === "fcm" && typeof msg.token === "string" && msg.token.length < 4096) {
          target = { kind: "fcm", token: msg.token };
        } else if (
          msg.kind === "ntfy" &&
          typeof msg.topic === "string" &&
          /^[A-Za-z0-9_-]{16,64}$/.test(msg.topic) &&
          typeof msg.server === "string" &&
          /^https:\/\/[^\s/]+(\/[^\s]*)?$/.test(msg.server)
        ) {
          target = { kind: "ntfy", server: msg.server, topic: msg.topic };
        }
        if (!target) return this.fail(ws, "bad_push");
        await this.ctx.storage.put(`push:${role}`, target);
        ws.send(JSON.stringify({ t: "push.ok" }));
        return;
      }
      case "ice":
        ws.send(JSON.stringify({ t: "ice", iceServers: await iceServers(this.env) }));
        return;
      case "unpair":
        this.sendTo(peerRole, { t: "unpaired" });
        ws.send(JSON.stringify({ t: "unpaired" }));
        await this.ctx.storage.deleteAll();
        for (const s of this.ctx.getWebSockets()) {
          try {
            s.close(4001, "unpaired");
          } catch {}
        }
        return;
      default:
        return this.fail(ws, "unknown_type");
    }
  }

  async webSocketClose(ws: WebSocket): Promise<void> {
    const att = ws.deserializeAttachment() as Attachment | null;
    if (att?.authed && att.role) {
      const still = this.ctx.getWebSockets(att.deviceId).some((s) => s !== ws && isAuthed(s));
      if (!still) this.sendTo(att.role === "admin" ? "client" : "admin", { t: "peer", online: false });
    }
  }

  async webSocketError(ws: WebSocket): Promise<void> {
    await this.webSocketClose(ws);
  }

  // ---------- Alarm: 認証タイムアウトと ntfy 再送 ----------
  async alarm(): Promise<void> {
    const now = Date.now();
    let next = Infinity;
    for (const s of this.ctx.getWebSockets()) {
      const att = s.deserializeAttachment() as Attachment | null;
      if (att && !att.authed) {
        if (now > att.deadline) {
          await this.authFailed(s, att, "auth_timeout");
        } else next = Math.min(next, att.deadline);
      }
    }
    const ring = await this.ctx.storage.get<Ring>("ring");
    if (ring) {
      if (now >= ring.until || this.socketOf(ring.to)) {
        await this.ctx.storage.delete("ring");
      } else {
        if (now >= ring.next) {
          const target = await this.ctx.storage.get<PushTarget>(`push:${ring.to}`);
          if (target) await sendPush(this.env, target, "call");
          ring.next = now + RING_INTERVAL_MS;
          await this.ctx.storage.put("ring", ring);
        }
        next = Math.min(next, ring.next);
      }
    }
    if (next !== Infinity) await this.ctx.storage.setAlarm(next);
  }

  // ---------- helpers ----------
  private async devices(): Promise<Devices> {
    return (await this.ctx.storage.get<Devices>("devices")) ?? {};
  }

  private socketOf(role: Role): WebSocket | null {
    for (const s of this.ctx.getWebSockets()) {
      const att = s.deserializeAttachment() as Attachment | null;
      if (att?.authed && att.role === role) return s;
    }
    return null;
  }

  private sendTo(role: Role, msg: unknown): boolean {
    const s = this.socketOf(role);
    if (!s) return false;
    try {
      s.send(JSON.stringify(msg));
      return true;
    } catch {
      return false;
    }
  }

  private async flushQueue(role: Role, ws: WebSocket) {
    const key = `queue:${role}`;
    const q = (await this.ctx.storage.get<Queued[]>(key)) ?? [];
    const now = Date.now();
    for (const item of q) {
      if (item.exp > now) ws.send(JSON.stringify({ t: "relay", body: item.body, at: item.at, queued: true }));
    }
    await this.ctx.storage.delete(key);
  }

  private async push(role: Role, kind: "call" | "wake") {
    const target = await this.ctx.storage.get<PushTarget>(`push:${role}`);
    if (!target) return;
    const err = await sendPush(this.env, target, kind);
    if (err) await this.addAlert({ at: Date.now(), code: "push_failed", detail: err });
    // iPhone(ntfy)は着信音が鳴り続けないので、着信時は一定間隔で再送する
    if (kind === "call" && target.kind === "ntfy") {
      const now = Date.now();
      await this.ctx.storage.put("ring", { to: role, until: now + RING_MAX_MS, next: now + RING_INTERVAL_MS });
      await this.scheduleAlarm(now + RING_INTERVAL_MS);
    }
  }

  private async scheduleAlarm(at: number) {
    const cur = await this.ctx.storage.getAlarm();
    if (cur === null || cur > at) await this.ctx.storage.setAlarm(at);
  }

  private async addAlert(a: Alert) {
    const alerts = (await this.ctx.storage.get<Alert[]>("alerts")) ?? [];
    alerts.push(a);
    while (alerts.length > 50) alerts.shift();
    await this.ctx.storage.put("alerts", alerts);
  }

  private async authFailed(ws: WebSocket, att: Attachment, code: string) {
    // 未登録端末・署名不正は不正接続として admin に知らせる
    const devices = await this.devices();
    if (devices.admin || devices.client) {
      await this.addAlert({ at: Date.now(), code, detail: att.deviceId });
      if (code !== "auth_timeout") this.sendTo("admin", { t: "alert", code, detail: att.deviceId });
    }
    try {
      ws.send(JSON.stringify({ t: "error", code }));
      ws.close(4003, code);
    } catch {}
  }

  private fail(ws: WebSocket, code: string) {
    try {
      ws.send(JSON.stringify({ t: "error", code }));
    } catch {}
  }
}

function roleOf(d: Devices, deviceId: string): Role | null {
  if (d.admin?.id === deviceId) return "admin";
  if (d.client?.id === deviceId) return "client";
  return null;
}

function isAuthed(s: WebSocket): boolean {
  const a = s.deserializeAttachment() as Attachment | null;
  return !!a?.authed;
}
