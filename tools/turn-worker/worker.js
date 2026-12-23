// SafeCircle TURN Worker: checks the app's Firebase sign-in, then hands back short-lived Cloudflare TURN servers.
// Settings > Variables: secrets TURN_KEY_ID, TURN_KEY_API_TOKEN; plain FIREBASE_PROJECT_ID. Optional Rate limiting
// binding RL (10 per minute per uid). Logs nothing.

const JWKS = "https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com";
const TTL = 7200; // 2 h: longer than any SOS stream needs; the app refetches before it runs out
const SKEW = 300; // seconds of clock drift we forgive in iat / auth_time (never in exp: an expired token is refused)

let keys = null; // Map kid -> CryptoKey (a Map: a kid like "__proto__" can't reach anything else)
let keysUntil = 0;

async function googleKeys() {
  if (keys && Date.now() < keysUntil) return keys;
  const r = await fetch(JWKS);
  if (!r.ok) throw new Error("keys");
  const age = /max-age=(\d+)/.exec(r.headers.get("Cache-Control") || "");
  const next = new Map();
  for (const k of (await r.json()).keys) {
    if (k.kty !== "RSA" || k.alg !== "RS256") continue;
    next.set(k.kid, await crypto.subtle.importKey("jwk", k, { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["verify"]));
  }
  keys = next;
  keysUntil = Date.now() + (age ? Number(age[1]) : 3600) * 1000;
  return keys;
}

const b64url = (s) => Uint8Array.from(atob(s.replace(/-/g, "+").replace(/_/g, "/")), (c) => c.charCodeAt(0));
const json = (s) => JSON.parse(new TextDecoder().decode(b64url(s)));

// Returns the uid, or null. Checks exactly what Firebase says to check for an ID token.
export async function verify(token, project, now = Math.floor(Date.now() / 1000), getKeys = googleKeys) {
  const parts = (token || "").split(".");
  if (parts.length !== 3) return null;
  let head, body;
  try { head = json(parts[0]); body = json(parts[1]); } catch { return null; }
  if (head.alg !== "RS256" || typeof head.kid !== "string") return null;
  if (body.aud !== project || body.iss !== `https://securetoken.google.com/${project}`) return null;
  if (typeof body.sub !== "string" || !body.sub || body.sub.length > 128) return null;
  if (!(body.exp > now) || !(body.iat <= now + SKEW) || !(body.auth_time <= now + SKEW)) return null;
  const key = (await getKeys()).get(head.kid);
  if (!key) return null;
  let sig;
  try { sig = b64url(parts[2]); } catch { return null; }
  const ok = await crypto.subtle.verify("RSASSA-PKCS1-v1_5", key, sig, new TextEncoder().encode(parts[0] + "." + parts[1]));
  return ok ? body.sub : null;
}

export default {
  // getKeys: only for the check script (Cloudflare passes a context object there, which is ignored).
  async fetch(request, env, ctx, getKeys = googleKeys) {
    if (request.method !== "POST") return new Response("POST only", { status: 405 });
    const auth = request.headers.get("Authorization") || "";
    const uid = auth.startsWith("Bearer ") ? await verify(auth.slice(7), env.FIREBASE_PROJECT_ID, undefined, getKeys).catch(() => null) : null;
    if (!uid) return new Response("Not signed in", { status: 401 });
    // Per sign-in limit, if the RL binding is set up (README); without it, Cloudflare's own limits and the 2 h TTL.
    if (env.RL && !(await env.RL.limit({ key: uid })).success) return new Response("Slow down", { status: 429 });
    const r = await fetch(`https://rtc.live.cloudflare.com/v1/turn/keys/${env.TURN_KEY_ID}/credentials/generate-ice-servers`, {
      method: "POST",
      headers: { Authorization: `Bearer ${env.TURN_KEY_API_TOKEN}`, "Content-Type": "application/json" },
      body: JSON.stringify({ ttl: TTL }),
    });
    if (!r.ok) return new Response("TURN unavailable", { status: 502 });
    const { iceServers } = await r.json();
    return Response.json({ iceServers, ttl: TTL }, { headers: { "Cache-Control": "no-store" } });
  },
};
