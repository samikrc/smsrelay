# AGENTS.md — project conventions for smsrelay

## Source of truth

`docs/spec.md` defines the intended behavior. Update the spec first (and this
file if conventions change) before changing relay behavior, then make the code
match. README covers user-facing install/build instructions.

## Naming conventions

- **Abbreviations at the start of a class/interface/object/enum name are ALL
  CAPS**: `SMSSender`, `SMSReceiver`, `OTPDetectionTest`. Applies to type names
  only — variable, property, function, parameter, and constant names keep
  normal style (`otpRegex`, `DEFAULT_OTP_REGEX`, `smsBody`).
- File names match the type they contain (`SMSSender.kt`).
- Android framework types keep their own spelling (`SmsManager`, `SmsMessage`).

## Code documentation

- Every class, interface, object, enum, and function definition carries KDoc,
  including `@param` and `@return` where applicable.
- Comments explain *why*, not *what*; keep them short.
- Test method names are written as sentences and serve as the executable spec
  of each rule; test classes carry a class-level KDoc referencing the relevant
  spec section.

## Committing

- **Never commit new code without the user's explicit review and go-ahead.**
  Make the changes, verify (build + tests green), report what changed, and
  wait. The user reviews the diff before any commit.

## Build & verify

Requires JDK 21 (a full JDK, not a JRE) — the machine-local pin lives in
`~/.gradle/gradle.properties` (`org.gradle.java.home`), not in the repo. The
Android SDK lives at `~/Android/Sdk` via gitignored `local.properties`.

```bash
./gradlew test              # unit tests — must be green before any commit
./gradlew assembleDebug     # debug APK at app/build/outputs/apk/debug/smsrelay-debug.apk
```

## Device testing

Install/test via wired ADB, wireless ADB (`adb pair` / `adb connect` — phone
and computer on the same network), or by copying the APK to the phone. Keep
README's Installation section in sync when either flow changes.

## Architecture guardrails

- Relay logic stays in the pure, Android-free `core/RelayEngine.kt` state
  machine; keep it unit-testable and never let framework types leak into it.
- Never add the `INTERNET` permission — no network access is a hardening
  property (spec §6.4).
- Keep the foreground service and its persistent notification — reliability
  depends on them (spec §6.3).
- Do not log message bodies or OTPs in `RelayLog`; only event metadata.
