# smsrelay

An Android app that relays particular SMS messages (like OTPs) to another phone number — on demand, via SMS.

## What it does

smsrelay is a passive SMS relay for personal use. It solves a specific problem: a family member (e.g. your spouse) is using your credit card online, and the OTP lands on *your* phone. Instead of you manually reading and forwarding it, they can request the relay themselves:

1. They send an SMS containing just `OTP` to the phone running smsrelay.
2. A relay window opens for a configurable duration (default 10 minutes).
3. The next OTP-looking SMS that arrives during the window is automatically forwarded — verbatim — to their phone number.
4. The window closes after one relay. Need another OTP? Send `OTP` again.

The app is a silent observer: it never intercepts, deletes, or swallows messages. Every SMS still arrives normally in your regular Messages app. It does not need to be the default SMS app.

Key properties:

- **On-demand pull model** — nothing is relayed unless explicitly requested by a whitelisted number. No blanket forwarding of your private messages.
- **Whitelist-gated** — only pre-configured phone numbers can trigger a relay. Messages from whitelisted numbers are treated as commands, never relayed themselves.
- **Silent** — no confirmation or status SMSes are sent; no SMS balance is wasted.
- **Strict OTP detection** — configurable regex, strict by default to avoid burning the relay window on junk.

For the complete behavioral specification, edge cases, and architecture, see [docs/spec.md](docs/spec.md).

## Installation

> TODO: fill in exact steps once the first APK is built.

Rough outline (personal sideloading — this app is not distributed via Play Store):

1. Build the debug APK (see below) or copy a released APK to the phone.
2. Sideload it (`adb install` or transfer + tap to install; allow "install unknown apps" when prompted).
3. On first launch, grant the requested permissions: SMS (receive/send), notifications.
4. When prompted, exempt the app from battery optimization — required for reliable background operation.
5. Open Settings in the app, add whitelisted numbers, and adjust the window duration if needed.

## Development

### Stack

- Kotlin, native Android, Jetpack Compose UI
- minSdk 31 (Android 12+), target Pixel / stock Android
- Gradle (Kotlin DSL)

### Build

> TODO: verify commands once the project is scaffolded.

```bash
./gradlew assembleDebug     # builds app/build/outputs/apk/debug/app-debug.apk
./gradlew test              # unit tests (relay state machine, OTP detection)
./gradlew installDebug      # install directly to a connected device via adb
```

### Notes for developers

- The relay logic is implemented as a pure, testable state machine, independent of Android framework classes. See `docs/spec.md` for the state machine definition before modifying relay behavior.
- OTP detection is a configurable regex stored in settings; the strict default is `(?i)(?=.*\botp\b)(?=.*\b\d{4,8}\b).*`. Tune it against real samples before loosening.
- Reliability depends on a foreground service + boot receiver. Do not remove the persistent notification — without it, Android will eventually kill or hibernate the app and relays will silently stop.
