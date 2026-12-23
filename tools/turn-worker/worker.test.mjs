// node tools/turn-worker/worker.test.mjs : the ID-token checks, with a made-up key (no network).
import assert from "node:assert/strict";
import worker, { verify } from "./worker.js";

const P = "demo-project";
const alg = { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256", modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]) };
const pair = await crypto.subtle.generateKey(alg, false, ["sign", "verify"]);
const other = await crypto.subtle.generateKey(alg, false, ["sign", "verify"]);
const keys = async () => new Map([["k1", pair.publicKey]]);
const b64 = (b) => Buffer.from(b).toString("base64url");
const now = 1_800_000_000;
const good = { aud: P, iss: `https://securetoken.google.com/${P}`, sub: "uid1", iat: now - 10, auth_time: now - 10, exp: now + 3000 };

async function token(body, head = { alg: "RS256", kid: "k1" }, key = pair.privateKey) {
  const data = b64(JSON.stringify(head)) + "." + b64(JSON.stringify(body));
  return data + "." + b64(await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(data)));
}
const check = async (t) => verify(t, P, now, keys);

assert.equal(await check(await token(good)), "uid1");
assert.equal(await check(await token(good, { alg: "none", kid: "k1" })), null);
assert.equal(await check(await token(good, { alg: "RS256", kid: "k2" })), null);
assert.equal(await check(await token(good, undefined, other.privateKey)), null);
assert.equal(await check(await token({ ...good, aud: "x" })), null);
assert.equal(await check(await token({ ...good, iss: "https://securetoken.google.com/x" })), null);
assert.equal(await check(await token({ ...good, exp: now - 400 })), null);
assert.equal(await check(await token({ ...good, exp: now })), null); // no grace on expiry
assert.equal(await check(await token(good, { alg: "RS256", kid: "__proto__" })), null);
assert.equal(await check(await token(good, { alg: "RS256", kid: "toString" })), null);
assert.equal(await check(await token({ ...good, iat: now + 400 })), null);
assert.equal(await check(await token({ ...good, auth_time: now + 400 })), null);
assert.equal(await check(await token({ ...good, sub: "" })), null);
const t = await token(good);
const [h, , s] = t.split(".");
assert.equal(await check(h + "." + b64(JSON.stringify({ ...good, sub: "evil" })) + "." + s), null); // tampered body
assert.equal(await check("a.b"), null);
assert.equal(await check(""), null);

// The optional rate limit (RL binding): over the limit = 429, before Cloudflare is asked for anything.
const real = Math.floor(Date.now() / 1000);
const fresh = await token({ ...good, iat: real - 10, auth_time: real - 10, exp: real + 3000 });
const ask = (env) => worker.fetch(new Request("https://w.example", { method: "POST", headers: { Authorization: `Bearer ${fresh}` } }), env, {}, keys);
let limited = null;
assert.equal((await ask({ FIREBASE_PROJECT_ID: P, RL: { limit: async (o) => { limited = o.key; return { success: false }; } } })).status, 429);
assert.equal(limited, "uid1"); // per sign-in
assert.equal((await worker.fetch(new Request("https://w.example", { method: "POST" }), { FIREBASE_PROJECT_ID: P }, {}, keys)).status, 401);
console.log("worker token checks: ok");
