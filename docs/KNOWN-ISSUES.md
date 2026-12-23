# Known issues

Open items only, checked against 0.34.2-dev by reading the code. Fixed ones are in the git history.
This is a development build; please confirm, refute or add to this list. Highest first within each section.
"Unconfirmed" means a reading could not settle whether it still happens.

## Alert delivery and correctness

| Issue | Where | Planned fix |
|---|---|---|
| Pausing one person during or just after an SOS (without "still send my SOS") drops the queued "I'm safe" and blocks a later one, so their phone can show the SOS for good. | `Quiet.start`, `People.gets` | Always let "I'm safe" through to anyone who got the SOS. |
| A sender whose clock is more than 10 minutes ahead or 7 days behind is rejected. The text backup still goes, but is rejected the same way. | `Messages.inWindow`, `Inbox.process` | Allow more skew for SOS and alerts. |
| Urgent retries wait 2 minutes times the number of urgent rows (16 minutes for 8 people). A returning data network triggers a flush, but rows still wait out the delay. | `Outbox.flush`, `Outbox.retryMs` | Retry at once when signal returns. |
| Only one slot holds a person's newest alert, so an older one arriving late, or a second in the same second, raises no notification. | `PartnerAlert.apply` | One slot per alert type. |
| If the clock is set back during an SOS countdown, the SOS can start up to 15 minutes late. | `Sos.fireIfDue` | Time countdowns by uptime. |
| One bad point drops a whole received trail. | `Trail.decode` | Skip the bad point. |
| Some alert flags are saved before the message is queued, so a crash between the two loses that alert. | `LowBattery.check`, `LocationOff.check`, `Watch.due` | Queue first, then commit. |
| A failing timer step can stall the steps after it (unconfirmed). Journey and places are already isolated on a new fix. | `Watch.due`, `SyncService.save` | Isolate each step. |
| The night watch "I'm fine" PIN screen may act on a stale choice of which question it is answering (unconfirmed). | `WatchScreen.kt` | Read the state inside the callback. |

## Security

| Issue | Where | Planned fix |
|---|---|---|
| Remote pairing relies on a 6-digit code with no commitment, so an attacker on the channel carrying the QR picture can search for two key pairs with the same code. In-person scanning is not affected. | `Paired.confirmCode`, `pair` | Commit-then-reveal, or a much longer fingerprint. |
| Pairing keys, PIN hashes and location history are not wrapped by the Android Keystore. A short PIN falls quickly offline. | `Pairing`, `Pins`, `Db` | Keystore-wrapped keys and a PIN pepper. |
| No forward secrecy: one static ECDH secret per pair, never rotated. | `pair` | Key ratchet or fresh DH. |
| Database rules let any anonymous user of the project write to any well-shaped path (cost and denial of service). Keys are not limited to those the app uses, and the developer box `t` is readable. | `docs/database-rules-m13.json` | App Check, restricted API key, tighter keys, drop `t`. |
| Anyone holding the app's public Firebase settings can sign in anonymously and obtain TURN credentials from the Worker. The rate limit is optional. | `tools/turn-worker/worker.js` | App Check. |
| A static TURN username and password set in `local.properties` are compiled into the APK and can be extracted. | `app/build.gradle.kts`, `Turn.fallback` | Use only short-lived Worker credentials. |
| Relay delivery is acknowledged by deletion, which anyone who knows the room can do. First SOS texts, "I'm safe" and alerts also go by SMS regardless. | `Relay.onAck` | Sealed receipt message. |
| Metadata: relay box names reveal state (an SOS, a live view); SMS shows a prefix, fixed length and rhythm. | `Relay` | One box type and size, if the threat model needs it. |
| One spoofed `SC2` SMS from a paired number cannot change state, but raises the "pair again" warning. | `Inbox.process` | Warn only after repeated failures. |

## Test gaps

- No instrumented tests: ringing, receivers, services, DAO SQL, Room migrations and the live call itself are untested.
- `FakePrefs.getStringSet` always returns the default, so ringing again after a phone call cannot be tested.
- Duress parity tests may not compare every queued field (recipient, channel, hold) with the real action (unconfirmed).
- Some functions default to the wall clock, so a fixed-date test can silently use another day.
- Most wanted: whether the helper's phone rings, `Inbox.handle` follow-up, DAO and migration tests.
