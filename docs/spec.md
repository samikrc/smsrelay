# smsrelay — Specification

Version 1.0 — frozen 2026-12-16. Changes to behavior should be made here first.

## 1. Purpose

smsrelay is a personal-use Android app that relays specific incoming SMS messages (typically OTPs) to another phone number, on demand. The canonical use case: a family member is making an online purchase with the owner's credit card; the OTP arrives on the owner's phone; the family member triggers the relay by SMS and receives the OTP seconds later, without any manual action by the owner.

Distribution is personal sideloading only. The app is not intended for the Play Store, and Google Play's SMS-permission policies are explicitly out of scope.

## 2. Core concepts

### 2.1 Pull model, not push

The app does **not** continuously forward messages. Relaying happens only when explicitly requested by a whitelisted number via an SMS trigger. This is a security-critical design decision: the owner's incoming SMS stream is private by default, and exposure is limited to a single OTP message within a bounded time window.

### 2.2 Passive observer

The app listens to incoming SMS via the `SMS_RECEIVED` broadcast. It never intercepts, blocks, modifies, or deletes messages. All SMS continue to arrive normally in the user's chosen SMS app (e.g. Google Messages). The app is never the default SMS handler and requires no SMS-inbox read access.

**Only real SMS produce this broadcast.** Two message classes are structurally invisible to the app:

- **RCS chat messages** (Google Messages "chat features") never generate `SMS_RECEIVED`, and Android exposes no public API for third-party apps to observe RCS content (as of Android 16, Google's issue tracker requests for such an API remain open). A trigger sent as RCS simply never arrives.
- **MMS** never generates `SMS_RECEIVED` either (it arrives as a WAP push consumed by the default SMS app).

Consequence: **triggers must arrive as plain SMS.** The canonical setup is that **whoever installs the app switches the relay phone itself to non-RCS mode** (Google Messages → Settings → RCS chats → off) — senders then fall back to SMS automatically with no action or cooperation needed on their side, which is what makes the app self-serve for family members. (Fallback alternatives, when the relay phone's owner insists on keeping RCS: each sender disables RCS on their own phone, or sends triggers from a non-RCS SMS app.) This limitation does not affect the relay payload itself: bank OTPs always arrive as plain SMS from carrier gateways.

Detection is impossible: the framework IMS APIs report carrier-IMS RCS state, not Google Messages' over-the-top RCS (and are privileged-permission-locked regardless), so the app cannot know whether RCS is enabled. The settings screen therefore shows the warning unconditionally until the user explicitly acknowledges having switched to non-RCS mode; a misconfigured setup simply produces silence on triggers, which is why the ack of §3.4 is the practical confirmation signal.

### 2.3 Relay window

The central abstraction. A window is opened by a valid trigger and has:

- **owner**: the phone number that triggered it (normalized form)
- **expiry**: open time + configured duration (default 10 minutes)
- **state**: open, or closed (by successful relay, expiry, or replacement)

Only **one global window** exists at a time. A new valid trigger:

- opens a window if none is open
- **replaces** any currently open window: the new sender becomes the owner and the timer resets to the full duration

A trigger that arrives while an OTP is **already in flight** (the relay has
started sending) is handled differently, because the OTP has already been
captured and discarding the pending relay would silently lose it:

- from the **same owner**: the retry deadline is extended to `now + duration`.
  The requester gets the "keep trying" semantics of a re-trigger without
  losing the message already captured.
- from a **different** whitelisted number: ignored. The in-flight relay owns
  the window until it resolves (success or expiry); the other requester can
  trigger again afterwards.

### 2.4 One trigger, one relay

A window closes permanently after exactly one successful relay. If the requester needs another OTP, they must send a fresh trigger. This bounds exposure per trigger to a single message.

## 3. Detailed behavior

### 3.1 Incoming SMS classification

Every incoming SMS is evaluated in this exact order:

1. **Is the sender whitelisted?**
   - **Yes**, and the body (whitespace-trimmed, case-insensitive) exactly equals the trigger keyword (default `OTP`) → **trigger**:
     - if no relay is in flight → open/replace the relay window owned by this sender;
     - if a relay is in flight and this sender owns it → extend the retry deadline (§2.3);
     - if a relay is in flight and another number owns it → ignore.

     The message is consumed as a command either way. No further processing.
   - **Yes**, but any other content → **ignore entirely**. Messages from whitelisted numbers are never relayed under any circumstances (they are humans/commands, not OTP sources). This prevents the self-relay trap: e.g. the requester texting "call me at 5" during their own window must not consume it.
   - **No** → continue to step 2.
2. **Is a window currently open (not expired)?**
   - **No** → ignore. No logging-worthy event, though it may be counted for diagnostics.
   - **Yes** → continue to step 3.
3. **Does the message match any configured OTP detection pattern (§4.3)?**
   - **No** → ignore; window stays open. Non-OTP messages never consume the window.
   - **Yes** → **relay**: forward the message body **verbatim** via SMS to the window owner's number, then close the window.

   An empty pattern list matches nothing — windows still open and acks are still sent (with the warning variant of §3.4), but no SMS is ever relayed until a pattern is configured.

### 3.2 Forwarded message format

- Verbatim body only. Nothing added, nothing removed — no sender prefix, no extracted code, no annotations.
- Long messages are sent as multipart SMS (standard 160/70-char segmentation) so nothing is truncated.
- Sent using the phone's **system default SMS SIM/subscription** (the relay phone is dual-SIM; no per-app SIM selection).

### 3.3 Send failure handling

If the forward SMS fails to send (no signal, no SMS balance, airplane mode):

- Retry approximately once per minute for the remainder of the window.
- If the window expires without a successful send, drop silently and record the failure in the in-app log.
- The window does **not** close on a failed attempt — it closes only on success or expiry.

### 3.4 Ack toward the requester

When a trigger is accepted, the app sends one acknowledgment SMS back to the requester, confirming that the window is open and the OTP will be forwarded. The text is picked at random from four variations and addressed to the requester's **first name** taken from their whitelist entry's contact name (the full name when it is a single word; the name is omitted gracefully when the entry has none):

1. `Hi {name}, OTP relay is active. I'll forward the next OTP SMS to you.`
2. `Ack — {name}, your OTP window is open. The next OTP SMS comes straight to you.`
3. `Got it, {name}. The next OTP SMS will be forwarded to you automatically.`
4. `Noted, {name}. I'll pass along the next OTP SMS the moment it arrives.`

Without a name each variant drops the name (e.g. `Got it. The next OTP SMS will be forwarded to you automatically.`).

**Warning variant:** if no OTP detection patterns are configured at the time the trigger is accepted (§4.3 — the strict empty list), the ack instead reads the fixed text `Ack: however no SMS would be sent - no matching rule` (no name, no variation — clarity beats variety for an error condition), so the requester is not left waiting for a relay that can never happen.

The ack is best-effort (single attempt, no retry) — its failure never affects the relay itself. No other status SMSes (timeout notices, relay confirmations) are sent; the forwarded OTP is the only other message the requester receives.

### 3.5 Phone number normalization

Numbers are normalized before comparison so that whitelisted entries match regardless of format variations: country code prefixes (`+91...` vs `0...` vs bare 10-digit), spaces, dashes. Comparison uses trailing significant digits (last 10 digits for typical numbers). Whitelist entries are stored in normalized form.

### 3.6 Edge cases summary

| Scenario | Behavior |
|---|---|
| OTP arrives with no window open | Ignored |
| Non-OTP SMS arrives during open window | Ignored; window stays open |
| Whitelisted sender sends non-trigger text | Ignored always, even during window |
| Same person re-triggers during their own window | Timer resets to full duration |
| Same person re-triggers while their OTP is in flight | Retry deadline extended; the captured OTP is not discarded |
| Different whitelisted person triggers while an OTP is in flight | Ignored; the in-flight relay owns the window until it resolves |
| Different whitelisted person triggers during open window | Window retargets to the new owner, timer resets |
| Service disabled while a window is open or a relay is pending | Window closed, pending relay dropped and logged; no further send attempts |
| Multiple OTP-ish SMS arrive in one window | First one is relayed; window closes; rest ignored |
| Trigger keyword with extra whitespace / different case (`" otp "`, `"Otp"`) | Valid trigger (trimmed, case-insensitive) + ack SMS to requester |
| Trigger accepted while no OTP patterns are configured | Window opens normally + warning ack (`no SMS would be sent - no matching rule`); nothing can match until a pattern is added |
| Trigger keyword embedded in a longer message (`"send otp pls"`) | **Not** a trigger — exact match only |
| Phone reboots | Service auto-restarts via boot receiver; any open window is restored if unexpired, or discarded if past expiry |
| Forward send fails | Retry ~1/min until window expiry, then drop + log |
| Trigger sent as RCS chat message or MMS | Never reaches the app at all (§2.2) — indistinguishable from silence. Triggers must be plain SMS |

## 4. OTP detection

### 4.1 Default regex

```
(?i)(?=.*\botp\b)(?=.*\b\d{4,8}\b).*
```

Semantics: the message must contain the standalone word "OTP" (any case) **and** at least one standalone 4–8 digit number, in any order.

### 4.2 Rationale

Validated against real HDFC Bank card OTP samples:

```
OTP is 049518 for txn of INR 212.00 at Swiggy Inst on HDFC Bank card ending 8089. Valid till 06:45. ...
```

Such messages contain multiple digit groups — amount digits, the 4-digit card fragment, time digits — so naive digit-count heuristics are unreliable for *extraction*. However, since forwarding is verbatim, extraction is never needed; detection is classification only.

The strict bias is deliberate:

- **False negative** (real OTP not detected): costs the requester one re-trigger. Cheap.
- **False positive** (junk detected as OTP): consumes the window and forwards a useless or private message. Expensive and potentially privacy-leaking.

Known limitation: services that use phrases like "verification code" without the literal word "OTP" will not match the default. The regex is user-editable in settings for exactly this reason; a wider variant is `(?i)(?=.*\b(otp|verification|passcode)\b)(?=.*\b\d{4,8}\b).*`.

### 4.3 Configurability: a list of labeled patterns

Detection uses a user-managed **list of patterns**, one per bank/service typically. A message is OTP-looking when it matches **any** entry (logical OR). Each entry has a regex plus an **optional label** (e.g. "HDFC") shown in the list so entries can be told apart.

- **Add/edit** happen only through an explicit dialog (the list rows themselves are read-only with an edit action) — the regex is the safety-critical knob of the whole app, so accidental edits must be impossible.
- **Validation on input:** invalid regex input is rejected with feedback and never saved; blank or whitespace-only patterns are treated as invalid — `Regex("")` compiles and matches everything, which would relay arbitrary traffic. Entries can be removed freely.
- **Empty list is strict:** with zero entries, nothing ever matches (§3.1). The requester is warned via the ack variant of §3.4; the settings screen shows a warning that no OTP can be detected.
- Changing the list requires no rebuild.

### 4.4 Deriving a pattern from samples (self-serve wizard)

Users should not need to know regex syntax. The Pattern tab offers a **generate-from-samples** flow: paste a few real OTP SMSes (one per line) and optionally non-OTP messages that must not match, and the app derives a candidate pattern.

**Algorithm (deterministic, no ML):**

1. **Signal extraction** per sample: word tokens; digit runs, excluding amounts (`INR 212.00`), times (`06:45`), and short runs — leaving 4–8 digit candidates; common keywords appearing in every positive sample (from a curated list: otp, verification, code, passcode, pin, password, one-time, plus any other alphabetic word present in all positives).
2. **Candidate generation, strictest first:**
   - *Literal-anchor regex*: the longest contiguous word sequence (≥ 3 tokens) common to all positives, digit tokens generalized to `\d{n}`, gaps as `[\s\S]*`. Catches exactly that service's wording — useful when the message lacks the word "OTP".
   - *Keyword + exact code length*: `(?i)(?=.*\b(k1|k2)\b)(?=.*\b\d{L}\b).*` where L is the code length common to all positives.
   - *Keyword + code-length range*.
   - *Digits only* — always flagged with a warning; never auto-selected silently.
3. **Validation**: a candidate is acceptable only if it matches **100% of positives** and **0 negatives**. The strictest acceptable candidate is selected. If none passes, the wizard reports which candidate failed on which samples instead of silently loosening.

**UI behavior:** the generated pattern lands in an editable field; a live test table shows every pasted sample with match/no-match against the current pattern; an explicit "Add to OTP patterns" action prompts for an optional label and appends it to the pattern list of §4.3 — it never silently replaces existing entries. Users can always edit or reject the result before adding — the wizard is a starting point, not a lock-in.

**Known limits (accepted):** heterogeneous samples may yield only the keyword+digits fallback; samples containing no 4–8 digit run yield no pattern; the literal-anchor candidate is format-specific by construction and will not catch a bank that rewords its messages.

A **blank** pattern is treated as invalid, not as a valid empty regex: an empty
pattern matches every message, which would silently invert the strict-detection
bias of §4.2 (any message arriving during a window would be relayed).

## 5. Settings (in-app, single screen)

| Setting | Default | Notes |
|---|---|---|
| Whitelisted numbers | empty | Entries are added **only via the system contact picker** — never typed manually — so a mistyped digit cannot silently break triggering or, worse, send an OTP to a wrong number. The contact's display name is captured at pick time (via the picker's temporary read grant; no READ_CONTACTS permission) and shown in the list. Numbers are normalized on save. Removal is free-form. Empty whitelist = app relays nothing, ever. |
| Trigger keyword | `OTP` | Exact-match, case-insensitive, trimmed. |
| Window duration | 10 minutes | |
| OTP detection patterns | one entry: the default regex of §4.1 | Labeled pattern list per §4.3 — read-only rows with explicit edit/add/remove actions; new entries can be derived from pasted samples via the Pattern tab (§4.4) |
| Service enabled | on | Master toggle for the relay service. Turning it off stops the foreground service and closes any open window, dropping a pending relay (logged; no further send attempts). |

The screen also shows current status at a glance: whether the service is running and whether a window is currently open (and when it expires). Until acknowledged, a prominent warning instructs the installer to switch the phone to non-RCS mode (§2.2).

**Trigger verification (per whitelist entry):** since RCS state cannot be detected programmatically (§2.2), each whitelisted entry offers a "Verify" action that tests the property that actually matters — whether triggers from that phone arrive as SMS. The flow instructs the installer to send the trigger keyword from that phone and listens for up to 2 minutes: if a window opens (or an in-flight relay is extended) owned by that number, the entry is verified — green confirmation; on timeout, a red warning points at RCS as the likely cause with a retry option. The explicit flow uses the real pipeline: the test trigger opens a genuine window and sends the §3.4 ack, doubling as end-to-end confirmation for both installer and requester.

Verification is **implicit and persistent**, not ceremony-dependent: the app permanently records every number whose trigger has actually been observed (any accepted or extending trigger, whether sent during the verification flow or in ordinary use), and the "Verify" action is only offered for numbers not yet proven. Once a trigger from a number has worked even once, the button disappears — proof is proof, however it was obtained.

## 6. Architecture & tech choices

### 6.1 Stack

- **Language: Kotlin.** Scala-on-Android was considered and rejected: the tooling (sbt-android, Gradle integration) is effectively unmaintained, and for a small utility app the build pain vastly outweighs any benefit.
- **UI: Jetpack Compose** — single settings screen, no complex navigation.
- **minSdk 31 (Android 12)**, targeting Pixel / stock Android. Chinese-OEM-specific reliability workarounds (autostart permission etc.) are out of scope.
- **Persistence:** Room or DataStore for settings; simple persistence of the active window so it survives process death and reboots.
- **Build:** Gradle Kotlin DSL. Personal debug-APK sideloading; no signing infrastructure beyond the default debug key for now.

### 6.2 Components

1. **SMSReceiver** (manifest-registered `BroadcastReceiver` for `SMS_RECEIVED`): extracts sender + body, hands off to the relay engine. `SMS_RECEIVED` is on Android's implicit-broadcast exemption list, so this fires even when the app process is cold.
2. **RelayEngine** (pure Kotlin, no Android dependencies): the state machine implementing §3.1 and window lifecycle. Unit-testable in isolation — this is where all behavioral tests live.
3. **RelayService** (foreground service): owns the persistent low-importance notification ("SMS Relay active"), keeps the process alive, schedules retries for failed sends and window expirations.
4. **BootReceiver** (`BOOT_COMPLETED`): restarts the foreground service after reboot.
5. **SMSSender**: wraps `SmsManager`, uses the system default SMS subscription, handles multipart, reports success/failure callbacks to the engine.
6. **Settings UI** (Compose): the single screen from §5.
7. **Relay log** (in-app only): minimal diagnostic record of events (window opened/closed, relay success/failure) for troubleshooting "why didn't it forward". Never leaves the device.
8. **RegexGenerator** (pure Kotlin, no Android dependencies): derives candidate detection patterns from pasted samples per §4.4; unit-tested like the engine.
9. **Relay history** (in-app only, user-facing): record of recently relayed SMS — timestamp, recipient, original sender, verbatim body, and final outcome (**sent** or **dropped**; intermediate send failures live in the diagnostic log, since a relay can be retried many times before it resolves). Displayed in a History tab with a button that clears all entries older than 7 days. Never leaves the device. Entries are stored as JSON-lines in internal storage; volume is trivially low for personal use. Privacy note: bodies include live-at-the-time OTP codes, accepted because OTPs expire in minutes, storage is on-device only, and the app has no network access.

### 6.3 Reliability model

The foreground service with persistent notification is the backbone. Without it, Android 12+ will eventually kill the process or hibernate the app (revoking permissions after months of disuse), and relays would silently stop. The persistent notification is a deliberate, accepted cost.

Additionally, on first launch the app prompts for:

- `RECEIVE_SMS` — receive incoming SMS broadcasts
- `SEND_SMS` — send forwarded messages
- `POST_NOTIFICATIONS` — foreground service notification
- Battery optimization exemption (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` intent)

Notably **not required**: `READ_SMS` — the app never reads the SMS inbox, only live broadcasts.

### 6.4 Security & privacy posture

- Threat model: an attacker would need to (a) know a whitelisted number, (b) spoof SMS sender as that number, and (c) time it within a window containing an OTP. SMS sender spoofing is non-trivial on modern carrier networks; risk accepted for personal use.
- No network access. The app requires **no INTERNET permission** — SMS in, SMS out, nothing else. This is a deliberate hardening property: relayed OTPs cannot leak to any server.
- No analytics, no crash reporting services, no third-party SDKs beyond AndroidX/Kotlin essentials.

## 7. Explicitly out of scope

- Relaying via Telegram/webhook/email or any data channel
- Multiple simultaneous windows or per-sender windows
- Play Store distribution and its SMS-permission policy compliance
- SIM selection UI (system default SMS SIM is always used)
- Encryption (SMS is plaintext by nature)
- Status SMSes beyond the trigger ack — no timeout notices, no relay-success confirmations (the in-app history is the record of what happened)
- Cloud sync or export of the relay history — it is on-device only, pruned manually via the clear-old-entries button
- iOS / cross-platform

## 8. Testing strategy

- **Unit tests** for `RegexGenerator`: candidate strictness ordering, full-positive/zero-negative validation, heterogeneous-sample fallback, and negative rejection.
- **Unit tests** for `RelayEngine`: the full classification matrix of §3.1/§3.6, window replacement, expiry, one-shot close, retry-until-expiry, trigger-while-relaying (§2.3) and service-disable teardown. Also regex detection tests against real (redacted) OTP samples and near-miss negatives, and settings tests for the blank/invalid regex rejection of §4.3.
- **Manual verification** on the target device: end-to-end trigger → OTP → relay, reboot survival, battery-optimization behavior.
