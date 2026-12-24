# SafeCircle

An Android safety app for people you trust: check-ins, SOS and alerts between paired phones, end-to-end encrypted.
"SafeCircle" is a placeholder name. Native Kotlin and Jetpack Compose.

**Status:** experimental development build 0.34.2-dev; not released and not production-ready. This repository is public for open-source review and contributions. SafeCircle is a work in progress; features and security properties may change.

## What it does

- Pair up to 8 people by QR code and group them into circles that decide what each person receives.
- Hourly check-ins with battery and last location.
- SOS with a cancel countdown, and a second "duress" PIN that looks like a cancel but keeps the SOS going.
- Live audio and video during an SOS, only for people both sides agreed on.
- Alerts for night movement, missed check-ins, journeys going wrong, phone switched off, low battery and location off.
- Live map, shared routes drawn along the streets, saved places, work mode, fake call.

## How it works

- **Pairing:** P-256 ECDH from two QR codes, with a 6-digit code to compare. One AES-256-GCM key per direction.
- **Delivery:** small sealed messages by SMS and through a Firebase Realtime Database mailbox. SOS and alerts use
  both. The server sees ciphertext, timing and IP addresses.
- **On the phone:** locations and history stay in app-private storage (own data 30 days, received routes 7 days),
  with backups off. Keys are not yet wrapped by the Android Keystore.

Details: [Architecture and security model](docs/ARCHITECTURE.md) · [Known issues](docs/KNOWN-ISSUES.md).
Review reports on anything that could stop an alert arriving, or leak data, are very welcome.

> [!WARNING]
> **Do not rely on SafeCircle for real emergencies.** This is an experimental, unreleased safety app. Alert delivery can fail, and the current implementation has unresolved security issues documented in [Known issues](docs/KNOWN-ISSUES.md). Do not use it as a substitute for emergency services or a proven safety plan. Review the [architecture and security model](docs/ARCHITECTURE.md) before testing.

## Install

[Download the APK](apk/SafeCircle-0.34.2-dev.apk) (Android 8+, arm64, debug-signed).

This is a **debug-signed development build that works by SMS only**: check-ins, SOS and alerts. It is provided for testing and code review, not production use. Live map, shared routes, live audio and
video, pictures and the emergency info card need the internet relay. The repository does not include a configured Firebase project; use your own Firebase project (below) for testing. Do not put service credentials, TURN secrets, signing keys, or personal data into commits. The example configuration contains placeholders only.

## Build

JDK 17 and the Android SDK. Android Studio creates `local.properties` with `sdk.dir` when you open the project.

```
./gradlew testDebugUnitTest assembleDebug
```

Unit tests run on the JVM, no phone needed. The APK lands in `app/build/outputs/apk/debug/`. Only `arm64-v8a` is
built, so use a real phone or an arm64 emulator.

## Firebase setup (for the internet relay)

1. Create a Firebase project with Realtime Database and Anonymous Authentication.
2. Copy `app/google-services.json.example` to `app/google-services.json` (git-ignored) and fill it in.
3. Publish the rules from [`docs/database-rules-m13.json`](docs/database-rules-m13.json).

Live audio and video work over STUN alone on many networks. For a TURN relay, deploy the
[TURN Worker](tools/turn-worker/README.md) or set `TURN_URLS`, `TURN_USER` and `TURN_PASS` in `local.properties`.

## Code map

All under `app/src/main/java/app/safecircle/`; tests in `app/src/test/java/app/safecircle/`.

| Area | Files |
|---|---|
| Crypto, pairing, message format, PINs | `Crypto`, `Pairing`, `Messages`, `Pins` |
| SMS, queue, internet relay | `Sms`, `Relay` |
| SOS and duress | `Sos`, `SosScreen`, `Covert` |
| Watch rules | `Watch`, `Journey`, `Shutdown`, `WorkMode` |
| Live audio and video | `LiveAudio`, `LiveAudioScreen`, `Turn` |
| Location, maps, routes | `Locate`, `SyncService`, `LiveScreen`, `Route`, `Roads`, `RoadTiles` |
| Storage | `Db` (schemas in `app/schemas/`) |
| Developer-only test tools | `Dev*` (Settings > Testing, debug builds) |
