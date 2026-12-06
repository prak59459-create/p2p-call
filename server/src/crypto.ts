// base64url と ECDSA P-256 検証(docs/PROTOCOL.md 1章)

export function b64uDecode(s: string): Uint8Array {
  const b64 = s.replace(/-/g, "+").replace(/_/g, "/") + "===".slice((s.length + 3) % 4);
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

export function b64uEncode(bytes: Uint8Array): string {
  let bin = "";
  for (const b of bytes) bin += String.fromCharCode(b);
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

export function hex(bytes: Uint8Array): string {
  return [...bytes].map((b) => b.toString(16).padStart(2, "0")).join("");
}

export async function deviceIdOf(signPub: string): Promise<string> {
  const raw = b64uDecode(signPub);
  const h = new Uint8Array(await crypto.subtle.digest("SHA-256", raw));
  return hex(h).slice(0, 32);
}

export function isValidPub(signPub: unknown): signPub is string {
  if (typeof signPub !== "string" || signPub.length > 200) return false;
  try {
    const raw = b64uDecode(signPub);
    return raw.length === 65 && raw[0] === 4;
  } catch {
    return false;
  }
}

export async function verify(signPub: string, message: string, sig: string): Promise<boolean> {
  try {
    const key = await crypto.subtle.importKey(
      "raw",
      b64uDecode(signPub),
      { name: "ECDSA", namedCurve: "P-256" },
      false,
      ["verify"],
    );
    const sigBytes = b64uDecode(sig);
    if (sigBytes.length !== 64) return false;
    return await crypto.subtle.verify(
      { name: "ECDSA", hash: "SHA-256" },
      key,
      sigBytes,
      new TextEncoder().encode(message),
    );
  } catch {
    return false;
  }
}

export function randomToken(n = 16): string {
  return b64uEncode(crypto.getRandomValues(new Uint8Array(n)));
}
