# TURN Worker

A small Cloudflare Worker. When live SOS audio or video cannot connect phone to phone, it relays through Cloudflare
TURN. It gives credentials only to a valid sign-in to your Firebase project, each valid for 2 hours. If it fails, the
app falls back to the TURN server from `local.properties` (if any), then STUN.

The app signs in anonymously, so anyone with its public Firebase settings can get credentials. The check stops random
web traffic, not a determined person. The rate limit below caps each sign-in; App Check would be the next step.

## Set up (Cloudflare dashboard, button names may shift)

1. Under **Realtime > TURN Server**, create a TURN key. Keep its key ID and API token (the token is shown once).
2. Under **Workers & Pages**, create a Worker named `safecircle-turn`, replace its code with [`worker.js`](worker.js)
   and deploy.
3. In the Worker's **Settings > Variables and Secrets**, add and deploy:

   | Name | Type | Value |
   |---|---|---|
   | `TURN_KEY_ID` | Secret | the key ID |
   | `TURN_KEY_API_TOKEN` | Secret | the API token |
   | `FIREBASE_PROJECT_ID` | Text | your Firebase project ID |

4. Optional, recommended: add a **Rate limiting** binding named `RL`, 10 requests per 60 seconds. With a `wrangler`
   config: `ratelimits = [{ name = "RL", namespace_id = "1001", simple = { limit = 10, period = 60 } }]`.
5. Add the Worker's address to `local.properties`:

       TURN_WORKER_URL=https://safecircle-turn.<your-name>.workers.dev

## Check

- Opening the address in a browser shows "POST only".
- In the app, Settings > Testing > My SOS > **Relay check** says "Cloudflare".
- `node tools/turn-worker/worker.test.mjs` runs the sign-in checks with a made-up key.
