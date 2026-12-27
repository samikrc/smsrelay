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
- **Whitelist-gated** — only pre-configured phone numbers can trigger a relay; entries are added from your contacts (never typed, so no mistyped numbers). Messages from whitelisted numbers are treated as commands, never relayed themselves.
- **Ack on trigger** — the requester gets one confirmation SMS when their trigger is accepted (varied wording, addressed to their first name from your contacts); nothing else is sent. If no OTP patterns are configured, the ack warns that nothing can be relayed.
- **Strict OTP detection** — a list of labeled regex patterns (one per bank, typically); a message matching any entry counts. Strict by default to avoid burning the relay window on junk, with a sample-driven pattern generator in the Pattern tab.
- **No internet permission** — SMS in, SMS out, nothing else. OTPs physically cannot leak to any server.

For the complete behavioral specification, edge cases, and architecture, see [docs/spec.md](docs/spec.md).

## Installation

The app is sideloaded (personal use only, not distributed via Play Store).

### Install via USB (wired ADB)

1. On the phone: enable **Developer options** (Settings → About phone → tap Build number 7 times), then enable **USB debugging** inside Developer options.
2. Connect the phone to the computer with a USB cable and accept the **Allow USB debugging?** prompt on the phone (tick "always allow" to skip it in future).
3. Verify the device is visible, then install:

```bash
export PATH="$HOME/Android/Sdk/platform-tools:$PATH"
adb devices                                                 # your phone should be listed as "device"
adb install app/build/outputs/apk/debug/smsrelay-debug.apk
```

### Install via wireless ADB

Phone and computer must be on the same network. No cable required.

1. On the phone: enable **Developer options**, then enable **Wireless debugging** inside Developer options.
2. Click on  **Wireless debugging**, then tap **Pair device with pairing code** — note the IP:port and 6-digit code.
3. Pair and connect from the computer:

```bash
export PATH="$HOME/Android/Sdk/platform-tools:$PATH"
adb pair <phone-ip>:<pair-port>     # enter the pairing code when asked
adb connect <phone-ip>:<connect-port>   # NOTE: the connect port differs from the pair port;
                                        # it is shown on the main Wireless debugging screen
adb install app/build/outputs/apk/debug/smsrelay-debug.apk
```

### Install manually (no ADB)

Copy `app/build/outputs/apk/debug/smsrelay-debug.apk` to the phone (Drive, email, whatever works), tap it, and allow "install unknown apps" when prompted.

### First-launch setup

0. **You, the person installing the app, must switch this phone to non-RCS mode** (Google Messages → Settings → RCS chats → off). This is critical and non-optional: triggers must arrive as plain SMS, and Android gives apps no way to even detect RCS state — a trigger sent over RCS is silently invisible. Doing it on the relay phone is the one-step solution: every sender then falls back to SMS automatically, no cooperation needed from family members. (Bank OTPs are always plain SMS, so the relay itself is unaffected either way.)
1. Grant the requested permissions: SMS (receive/send) and notifications.
2. When prompted, exempt the app from battery optimization — required for reliable background operation; without it Android will eventually kill relays silently.
3. In the **Settings** tab: pick whitelisted numbers from contacts (the numbers family members will trigger from), adjust trigger keyword / window duration if needed, and review the OTP detection patterns — add bank-specific ones via the **Pattern** tab.
4. Test: send `OTP` from a whitelisted phone — you should receive the ack SMS within a few seconds and the status line should show the open window; then have any OTP SMS arrive within the window. **No ack = the trigger never arrived as SMS** — check the RCS step.

## Development

### Stack

- Kotlin, native Android, Jetpack Compose UI
- minSdk 31 (Android 12+), target Pixel / stock Android
- Gradle (Kotlin DSL) with the Gradle wrapper — nothing to install globally

### Toolchain setup

- **JDK 21**: a full JDK is required (a JRE is not enough — Gradle needs `javac`). Point Gradle at it via `org.gradle.java.home` in `~/.gradle/gradle.properties` (user-level, deliberately not committed). Newer major JDK versions may not yet be supported by the Android toolchain; stick to 21.
- **Android SDK** with `platform-tools`, `platforms;android-35`, `build-tools;35.0.0` (installed via the SDK command-line tools). The SDK location goes in `local.properties` (gitignored — each machine creates its own), e.g. `sdk.dir=$HOME/Android/Sdk`.

### Build and test

```bash
./gradlew test              # unit tests — relay state machine, OTP detection, settings validation
./gradlew assembleDebug     # builds app/build/outputs/apk/debug/smsrelay-debug.apk
```

With ADB connected (wired or wireless — see Installation), you can also:

```bash
adb install -r app/build/outputs/apk/debug/smsrelay-debug.apk   # install/reinstall
adb logcat | grep -i smsrelay                              # watch logs during testing
```

### Notes for developers

- The relay logic is implemented as a pure, testable state machine (`core/RelayEngine.kt`), independent of Android framework classes. See `docs/spec.md` §3 for the state machine definition before modifying relay behavior.
- OTP detection uses a list of regex patterns stored in settings; a match by any entry suffices and an empty list matches nothing (strict — acks warn the requester). The seeded default is `(?i)(?=.*\botp\b)(?=.*\b\d{4,8}\b).*`. Test additions against real samples in the Pattern tab before trusting them.
- Reliability depends on the foreground service + boot receiver. Do not remove the persistent notification — without it, Android will eventually kill or hibernate the app and relays will silently stop.
- For Maven people: Gradle is the only viable build system for Android (the Compose compiler is a Gradle-only plugin). Rough mapping — `dependencies {}` ≈ `<dependencies>`, `./gradlew test` ≈ `mvn test`, `./gradlew assembleDebug` ≈ `mvn package`, `gradle.properties` ≈ `settings.xml`/`-D` properties.
