// 着信通知の送信: Android は FCM HTTP v1、iPhone は ntfy
import { b64uEncode } from "./crypto";

export interface Env {
  PAIR: DurableObjectNamespace;
  TURN_KEY_ID?: string;
  TURN_KEY_API_TOKEN?: string;
  FCM_SERVICE_ACCOUNT?: string;
}

export type PushTarget =
  | { kind: "fcm"; token: string }
  | { kind: "ntfy"; server: string; topic: string };

let cachedToken: { token: string; exp: number } | null = null;

function pemToPkcs8(pem: string): ArrayBuffer {
  const body = pem.replace(/-----[^-]+-----/g, "").replace(/\s+/g, "");
  const bin = atob(body);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out.buffer;
}

async function googleAccessToken(sa: { client_email: string; private_key: string }): Promise<string> {
  const now = Math.floor(Date.now() / 1000);
  if (cachedToken && cachedToken.exp - 60 > now) return cachedToken.token;
  const enc = (o: unknown) => b64uEncode(new TextEncoder().encode(JSON.stringify(o)));
  const header = enc({ alg: "RS256", typ: "JWT" });
  const claim = enc({
    iss: sa.client_email,
    scope: "https://www.googleapis.com/auth/firebase.messaging",
    aud: "https://oauth2.googleapis.com/token",
    iat: now,
    exp: now + 3600,
  });
  const key = await crypto.subtle.importKey(
    "pkcs8",
    pemToPkcs8(sa.private_key),
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const sig = new Uint8Array(
    await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(`${header}.${claim}`)),
  );
  const jwt = `${header}.${claim}.${b64uEncode(sig)}`;
  const res = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: `grant_type=${encodeURIComponent("urn:ietf:params:oauth:grant-type:jwt-bearer")}&assertion=${jwt}`,
  });
  if (!res.ok) throw new Error(`oauth ${res.status}`);
  const j = (await res.json()) as { access_token: string; expires_in: number };
  cachedToken = { token: j.access_token, exp: now + j.expires_in };
  return j.access_token;
}

/** 通知本文には秘密情報を入れない(PROTOCOL.md 4章) */
export async function sendPush(env: Env, target: PushTarget, kind: "call" | "wake"): Promise<string | null> {
  try {
    if (target.kind === "fcm") {
      if (!env.FCM_SERVICE_ACCOUNT) return "fcm_not_configured";
      const sa = JSON.parse(env.FCM_SERVICE_ACCOUNT);
      const token = await googleAccessToken(sa);
      const res = await fetch(`https://fcm.googleapis.com/v1/projects/${sa.project_id}/messages:send`, {
        method: "POST",
        headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
        body: JSON.stringify({
          message: {
            token: target.token,
            data: { type: kind },
            android: { priority: "high", ttl: kind === "call" ? "60s" : "300s" },
          },
        }),
      });
      return res.ok ? null : `fcm_${res.status}`;
    }
    const url = `${target.server.replace(/\/$/, "")}/${encodeURIComponent(target.topic)}`;
    const headers: Record<string, string> =
      kind === "call"
        ? { Title: "着信", Priority: "urgent", Tags: "telephone_receiver", Click: "p2pcall://incoming" }
        : { Title: "お知らせ", Priority: "default", Click: "p2pcall://open" };
    const res = await fetch(url, {
      method: "POST",
      headers,
      body: kind === "call" ? "着信があります。タップして応答" : "アプリを開いてください",
    });
    return res.ok ? null : `ntfy_${res.status}`;
  } catch (e) {
    return `push_error`;
  }
}

export async function iceServers(env: Env): Promise<unknown[]> {
  const fallback = [{ urls: ["stun:stun.cloudflare.com:3478", "stun:stun.l.google.com:19302"] }];
  if (!env.TURN_KEY_ID || !env.TURN_KEY_API_TOKEN) return fallback;
  try {
    const res = await fetch(
      `https://rtc.live.cloudflare.com/v1/turn/keys/${env.TURN_KEY_ID}/credentials/generate-ice-servers`,
      {
        method: "POST",
        headers: { Authorization: `Bearer ${env.TURN_KEY_API_TOKEN}`, "Content-Type": "application/json" },
        body: JSON.stringify({ ttl: 86400 }),
      },
    );
    if (!res.ok) return fallback;
    const j = (await res.json()) as { iceServers: unknown[] };
    return j.iceServers;
  } catch {
    return fallback;
  }
}
