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
- **No internet permission** — SMS in, SMS out, nothing else. OTPs physically cannot leak to any server.

For the complete behavioral specification, edge cases, and architecture, see [docs/spec.md](docs/spec.md).

## Installation

The app is sideloaded (personal use only, not distributed via Play Store).

### Install via wireless ADB (recommended)

This laptop's USB ports are power-only, so installation happens over WiFi. Phone and laptop must be on the same network.

1. On the phone: enable **Developer options** (Settings → About phone → tap Build number 7 times), then enable **Wireless debugging** inside Developer options.
2. On the phone: tap **Pair device with pairing code** — note the IP:port and 6-digit code.
3. Pair and connect from the laptop:

```bash
export PATH="$HOME/Android/Sdk/platform-tools:$PATH"
adb pair <phone-ip>:<pair-port>     # enter the pairing code when asked
adb connect <phone-ip>:<connect-port>   # NOTE: the connect port differs from the pair port;
                                        # it is shown on the main Wireless debugging screen
adb install app/build/outputs/apk/debug/app-debug.apk
```

### Install manually

Copy `app/build/outputs/apk/debug/app-debug.apk` to the phone (Drive, email, whatever works), tap it, and allow "install unknown apps" when prompted.

### First-launch setup

1. Grant the requested permissions: SMS (receive/send) and notifications.
2. When prompted, exempt the app from battery optimization — required for reliable background operation; without it Android will eventually kill relays silently.
3. In the **Settings** tab: add whitelisted numbers (the numbers family members will trigger from), adjust trigger keyword / window duration / OTP regex if needed.
4. Test: send `OTP` from a whitelisted phone, watch the status line show the open window, then have any OTP SMS arrive within the window.

## Development

### Stack

- Kotlin, native Android, Jetpack Compose UI
- minSdk 31 (Android 12+), target Pixel / stock Android
- Gradle (Kotlin DSL) with the Gradle wrapper — nothing to install globally

### Toolchain setup (already done on this machine)

For reproduction on a fresh machine:

- **JDK 21**: full JDK required (a JRE is not enough — Gradle needs `javac`). This machine uses a user-space Temurin JDK at `~/tools/jdk-21.0.13.1+2`, referenced from `org.gradle.java.home` in `~/.gradle/gradle.properties` (machine-local, deliberately not committed). Do not use the system JDK 25 — too new for the Android toolchain.
- **Android SDK** at `~/Android/Sdk` with `platform-tools`, `platforms;android-35`, `build-tools;35.0.0`. The SDK path lives in `local.properties` (gitignored — each machine creates its own).

### Build and test

```bash
./gradlew test              # unit tests — relay state machine, OTP detection, settings validation
./gradlew assembleDebug     # builds app/build/outputs/apk/debug/app-debug.apk
```

With wireless ADB connected (see above), you can also:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk   # install/reinstall
adb logcat | grep -i smsrelay                              # watch logs during testing
```

### Notes for developers

- The relay logic is implemented as a pure, testable state machine (`core/RelayEngine.kt`), independent of Android framework classes. See `docs/spec.md` §3 for the state machine definition before modifying relay behavior.
- OTP detection is a configurable regex stored in settings; the strict default is `(?i)(?=.*\botp\b)(?=.*\b\d{4,8}\b).*`. Tune it against real samples before loosening.
- Reliability depends on the foreground service + boot receiver. Do not remove the persistent notification — without it, Android will eventually kill or hibernate the app and relays will silently stop.
- For Maven people: Gradle is the only viable build system for Android (the Compose compiler is a Gradle-only plugin). Rough mapping — `dependencies {}` ≈ `<dependencies>`, `./gradlew test` ≈ `mvn test`, `./gradlew assembleDebug` ≈ `mvn package`, `gradle.properties` ≈ `settings.xml`/`-D` properties.
