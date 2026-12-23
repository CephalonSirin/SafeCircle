# Architecture and security model

For reviewers. Describes 0.34.2-dev. Where this and the code differ, the code wins.
Open problems are in [KNOWN-ISSUES.md](KNOWN-ISSUES.md).

## 1. Shape

One Android module, package `app.safecircle`, Kotlin and Compose, minSdk 26, targetSdk 37, arm64 only. No DI or
navigation library and no ViewModels. Safety rules are mostly Android-free functions over `SharedPreferences` and
DAO interfaces, unit-tested on the JVM; receivers, services and screens are a thin layer that calls them.

- **`SyncService`** (foreground, type `location`) takes location fixes, drives the SOS countdown and repeats, watches
  shake, battery, location on/off and shutdown, and keeps the relay connection open. It restarts after boot, app
  update and app open.
- **Alarms** drive the hourly check-in, the watch rules (one exact alarm for the next due moment), the SOS backstop
  and the outbox retry.
- **Outbox** (Room) is the send queue. `Sms.flush` pushes to the relay and then SMS, under one mutex. Inbound messages
  are handled one at a time (`Inbox`). SOS steps run under one lock (`Sos.step`).
- **Row label versus sealed type:** each queued message has an outbox label that decides recipients and retry rules,
  and it can differ from the type inside the encryption. This is how a hidden duress update takes the place of a
  normal check-in.

## 2. Threat model

**Protect:** location, route and status; that an SOS arrives and cannot be forged; the existence and behaviour of the
duress PIN; who can hear or see the phone.

**Adversaries considered:** a passive network, carrier or database operator; an attacker injecting SMS or relay
messages; an attacker in the middle of remote pairing; someone holding the unlocked phone (coercion); someone with the
file system (root or forensics); a partner misusing the app as stalkerware.

**What third parties see:** Firebase (ciphertext, timing, IPs, room ids), the carrier (message volume and timing),
OpenFreeMap (map areas viewed or routed, IP), STUN/TURN providers (IPs and encrypted media), Google Play services
(location requests, where present), Google Maps (only when you tap Directions).

## 3. Pairing and keys (`Pairing`, `Crypto`)

- A fresh P-256 key pair per person. QR text: `SCP1|<public key>|<phone>|<name>`, nothing secret.
- Public keys are checked to be on the curve; a phone refuses its own key; names with control or format characters
  are rejected.
- `salt = SHA-256(both QR texts, sorted)`, `prk = HMAC-SHA256(salt, ECDH)`, so swapping a number or name changes
  every key.
- Message key per direction: `HMAC(prk, "SC2 enc " || SHA-256(senderPublicKey) || 0x01)`. A reflected message does
  not open.
- A 6-digit confirm code comes from `prk`. Nobody is trusted until "Codes match" is tapped.
- At a distance, the QR is sent as a picture and the code is compared by phone call.
- Relay room id: 16 bytes of `HMAC(prk, "SC3 relay room")`. No group keys; every pair is separate.

## 4. Wire protocol (`Messages`)

```
wire      = "SC2 " + base64url(nonce[12] || AES-256-GCM(plaintext) || tag[16])
plaintext = "<type> <id> <time> <body>", space-padded to a fixed size
```

Messages that may go by SMS are padded to 88 bytes (159 characters on the wire), so all look alike. Larger,
relay-only formats have their own fixed sizes, and the size is part of the authenticated data.

The receiver checks authentication, canonical base64, strict field patterns, a time window (7 days old at most,
10 minutes ahead at most) and the id (deduplicated for 8 days).

| Type | Meaning | Channel |
|---|---|---|
| C | Check-in (battery, last fix) | SMS, relay |
| S / E | SOS update / "I'm safe" | SMS, relay |
| T | Practice alert | SMS, relay |
| P | Pause or resume | SMS, relay |
| N / R | Night watch / journey alert | SMS, relay |
| L / B / Z | Location off / battery low / phone still | SMS, relay |
| X | Phone switched off or back on | SMS, relay |
| U | Set up again or unpaired | SMS, relay |
| K | What I share with you changed | SMS, relay |
| A | Arrived at or left a place | SMS, relay |
| G | Quick message (five fixed phrases) | relay, SMS if text backup is on |
| D | Live audio and video switches | SMS, relay |
| W / V | "My map is open" / live fix | relay (W also as a hidden SMS nudge) |
| O | "I opened your SOS" (not for a duress SOS) | relay |
| Y | Route trail (1024 bytes) | relay |
| I | Emergency info card (512 bytes) | relay |
| Q | Profile picture (6 KB) | relay |
| F | Audio and video call signalling (3072 bytes) | relay |

### SMS (`Sms`, `Outbox`, `Inbox`)

- By default a message goes first as a **data SMS** to port 7101, which does not appear in the Messages app. SOS and
  alerts fall back to a normal text after 90 s without a delivery receipt. Others wait 2 minutes until a hidden text
  has reached that person once, then assume the phone is off. After 3 misses before any success, hidden texts stop for
  that person.
- Retry: non-urgent 2, 4, 8, then every 15 minutes; urgent every 2 minutes times the number of urgent rows. Rows are
  removed once sent or picked up; unsent rows expire after 7 days.
- Budget: after 60 texts in a day check-ins stop using SMS, after 80 SOS repeats stop too, and at most 28 texts go in
  30 minutes. First SOS texts, "I'm safe" and alerts keep the reserve.
- Receiving: the sender is whoever's key opens the message. The phone number is only used to word a "can't verify"
  warning. The effect is saved before the id is marked seen, so a killed process applies it again instead of losing it.

## 5. Internet relay (`Relay`)

A mailbox for the same sealed messages, with anonymous sign-in. There is no push service; the foreground service holds
the connection, probes it when quiet and reconnects when the network changes.

```
r/<room>/<box>/<dir>/<key> = { t: <server time>, d: <payload> }
dir   = 8 bytes of SHA-256(sender public key)
boxes = m messages, w map open, v live fix, h trail, e emergency card, p picture, c call signalling, t dev test
```

Rules ([database-rules-m13.json](database-rules-m13.json)): reading needs sign-in and works only at the direction level
for known boxes, so rooms cannot be listed and the 128-bit room id is the access secret. Writes need sign-in, the right
path shape, server time and an exact payload length. Not enforced: write volume, ownership, App Check.

Delivery:

- SOS and alerts go both ways at once. Check-ins and SOS repeats hold their SMS (2 minutes and 90 s) only when the
  relay is connected and that person has picked something up before.
- The receiver deletes a message it accepted, which the sender reads as delivered. Rejected messages (bad seal or
  outside the time window) stay. A pickup never cancels the SMS copy of a first SOS text, "I'm safe" or an alert, so a
  faked delete cannot silence them. The sender removes its own unread messages after 24 hours.
- Live view: the viewer refreshes W every 30 s, the sharer writes V about every 2 s and stops 90 s after the last W.
  Live fixes never go by SMS.

## 6. Live SOS audio and video (`LiveAudio`, `Turn`)

- Only while this phone's SOS runs (shown or hidden), only to people whose circle gets the SOS, and only if both sides
  switched it on. Video needs a second switch on both sides.
- WebRTC, DTLS-SRTP between the two phones. The app records nothing. The sender has an ongoing notification, and
  History notes when a call starts and ends (not while a duress SOS is hidden).
- The listener offers. Offer and answer travel sealed in box `c`, each with exactly one SHA-256 DTLS fingerprint, so
  the relay cannot swap certificates without breaking the seal.
- Android only lets a visible app start the microphone, so a background SOS opens the SOS screen (optional "Display
  over other apps") or asks for one tap.
- A video request lasts 10 minutes and must be renewed. The camera stops below 20 % battery (unless charging) or when
  the phone is very hot; audio carries on.
- Relay servers: the [TURN Worker](../tools/turn-worker/README.md) verifies the Firebase sign-in and returns 2-hour
  Cloudflare TURN credentials. A static TURN server from `local.properties` is the fallback, then STUN only.

## 7. PINs and duress (`Pins`, `Covert`)

- 4 to 8 digits, stored as two salted PBKDF2-HMAC-SHA256 hashes (100,000 rounds). Both are always computed and
  compared in constant time.
- 5 free tries, then 30 s doubling up to 15 minutes, timed by uptime so a clock change does not skip it (after a
  reboot the wall clock decides).
- **The duress rule:** the real PIN turns a thing off. The duress PIN only makes it look off on this phone; it keeps
  running and the circle is told. Screens read the "cover" state, and hidden updates use the same recipients, text
  length and retry rhythm as the real action.
- A PIN is needed to give less or remove protection (stop sharing, switch a safety feature off, remove a person),
  not to add more.

## 8. Safety rules

- **SOS** (`Sos`): 5 to 10 s countdown from button, widget, tile or shake; a countdown interrupted by a reboot starts
  again. Updates every 2 minutes for 10 minutes, every 10 minutes to 3 hours, then every 30. Ends only with the PIN and
  names the SOS it ends. The helper gets a full-screen alert that rings through Mute and Do Not Disturb.
- **Work mode:** for a chosen time, someone else's SOS only buzzes on this phone.
- **Night watch** (default 23:00 to 06:00): two fixes, 2 minutes apart, more than 150 m beyond accuracy from where the
  night started ask "Are you OK?"; no answer in 2 minutes sends an SOS.
- **Missed check-in** (on the receiver): 75 minutes by day, 3 hours at night.
- **Pause:** up to "until morning" (26 hours at most); the receiver caps it too. A journey or SOS still works.
- **Journeys and places** (`Journey`): late, stopped 10 minutes or moving away asks first, then tells the circle
  5 minutes later. Up to 10 places, matched on the phone.
- **Shutdown protection** (`Shutdown`): on a clean switch-off the phone sends X at once by relay and SMS; after the
  next unlock it says it is back and whether it went off without warning. Best effort.
- **Other alerts:** battery at 10 %, location turned off, phone still for hours (off by default).

## 9. Sharing and location

- Circles choose check-ins, SOS, alerts, live view, route and places. Defaults: Partner gets all but route and places,
  Family check-ins, SOS and alerts, Friends SOS only.
- Precision per circle: exact, a fixed area of about 2 km (sticky at edges), or only when something is wrong. SOS,
  alerts, live view and routes are always exact.
- Location is high accuracy: every 10 s around an SOS, 30 s when sharing a route or on a journey, otherwise every
  5 minutes (Google fused location where present, else Android's own).
- **Routes on streets** (`Roads`, `RoadTiles`): map matching runs on the phone against OpenFreeMap vector tiles. The
  server is asked for rectangles around a route, never its points. Tiles are cached for 30 days.

## 10. Storage and attack surface

| Where | What | Kept |
|---|---|---|
| Preferences | pairing keys, PIN hashes, settings, per-person state | until reset |
| Room `fixes`, `events` | own locations, History lines (no coordinates) | 30 days |
| Room `trail` | other people's routes | 7 days |
| Room `outbox`, `seen` | queued messages, replay ids | 7 and 8 days |
| Files and cache | pictures, road and map tiles | until reset |

App-private, `allowBackup=false`, device transfer excluded, Firebase logging off, not Keystore-encrypted. Reset
(behind the PIN) wipes it and signs out of Firebase.

- **Exported:** `MainActivity` and its two launcher aliases, the boot receiver, two SMS receivers (guarded by
  `BROADCAST_SMS`), quick-settings tiles (guarded by `BIND_QUICK_SETTINGS_TILE`) and the widget. Everything else is not.
- **PendingIntents** are immutable except the explicit SMS delivery receipt.
- **FileProvider** shares only the pairing QR picture.
- **Discreet mode** changes the launcher name and icon to "Jotter"; Android's own settings still show the real name.
- **Developer tools** (`Dev*`, Settings > Testing) are listed only in debuggable builds, and will be removed before a
  public release.

## 11. Testing and build

`./gradlew testDebugUnitTest` runs the rules against real cryptography with in-memory fakes (`TestFakes.kt`):
sealing and pairing, delivery and fallbacks, SOS, duress, watch rules, routes, live call signalling. There are no
instrumented tests; gaps are listed in [KNOWN-ISSUES.md](KNOWN-ISSUES.md). The TURN Worker has its own check,
`node tools/turn-worker/worker.test.mjs`.

Build: Gradle 9.8.0, AGP 9.4.1, Kotlin 2.4.20, Room 2.8.5, CameraX 1.6.2, ZXing 3.5.4, Firebase BoM 34.19.0, MapLibre
13.6.1, WebRTC (`io.github.webrtc-sdk`), Play services location 21.4.0. See `app/build.gradle.kts`.
