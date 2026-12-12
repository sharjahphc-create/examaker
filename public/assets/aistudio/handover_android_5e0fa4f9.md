# ExamMaker — Android Handover

**Document type:** Platform handover (Android)\
**Project:** ExamMaker\
**Companion to:** `handover.md` (Revision 2), which remains the source of
truth for shared architecture, security, and API behavior\
**Status:** In progress — Part A aligned to `api/openapi.yaml` (`0.2.0-draft`) with consumed-sequence/per-event ack/`FORBIDDEN` handling, explicit Room v1→v4 migrations with fail-closed recovery, BouncyCastle lightweight Ed25519 verification, and CI OpenAPI drift check (47/47 JVM + Robolectric tests passing locally; CI workflow prepared awaiting a green GitHub run; not yet tested against live host or physical hardware)\
**Delivery order:** Student client alongside the Windows host; Android
host after the Windows host passes its tests (main handover, Phases 3
and 4)\
**Roles:** (A) Android student client, (B) Android server host

------------------------------------------------------------------------

## 1. Purpose and scope

This document tells the next developer or AI coding agent what to build,
check, and test for the **Android** side of ExamMaker. It has two
distinct parts:

-   **Part A — Android student client:** the app students use to join
    and take the exam. Needed early, because it is the main student
    path and the tool for testing any host.
-   **Part B — Android server host:** a teacher's Android device
    running the shared server engine. Built after the Windows host, and
    certified per device model.

Out of scope here: the Windows host (see `handover_windows.md`) and
shared engine rules (see `handover.md`).

**Important:** this is a design handover, not evidence that anything is
built or tested. Do not claim 200-student support on an Android host
until the Section 14 tests pass on that device model and a real Wi-Fi
network.

## 2. Dependencies on the shared engine

The Android apps must not contain exam rules. They follow
`handover.md` for:

-   Answer events, idempotency, acknowledgement, and submission
    receipts (6.3, 6.4).
-   Server-authoritative timing (6.5).
-   Roster identification and PIN login (6.6, 9.3).
-   TLS and certificate pinning from the QR code (9.2).
-   Screen-capture protection (9.7).
-   Student-visible save states, practice mode, notices, and
    accessibility (Section 10).
-   API version negotiation (4.4).

If Android needs a rule that differs from Windows, raise it as a
decision in `handover.md`; do not fork behavior.

------------------------------------------------------------------------

# Part A — Android student client

## 3. Joining the exam

-   **Scan the QR code** from the teacher screen. The QR carries the
    server address and port, the exam or join code, and the certificate
    fingerprint.
-   **Typed address fallback:** the student enters the address and join
    code; the app verifies the server identity with a short verification
    code shown on both screens (9.2).
-   The app pins the certificate fingerprint. On mismatch it refuses to
    continue and shows: "This is not the expected exam server. Ask your
    teacher."
-   Camera permission is requested only when the scanner opens, with a
    plain explanation. Provide the typed fallback if the student denies
    it.
-   The student enters `student_id` and PIN. The server returns the
    roster name, and the app asks "Hi Sara Ahmed, is this you?" with a
    "Not me" option that alerts the teacher (6.6).
-   Check version compatibility at connection; if too old or too new,
    show "Please update ExamMaker before joining" (4.4).
-   Show the information notice (what is stored and monitored, how long
    data is kept) before the first exam (10.5).

## 4. Answers, storage, and sync

-   Save every answer to **app-private local storage** before showing
    it as saved. Queue an answer event with the fields in 6.3 (event ID,
    exam and session IDs, question ID, payload, monotonic sequence,
    timestamp, schema version).
-   Show the save states from 10.1: saved on device, syncing, saved on
    server, not connected, submitting, submission pending, submitted
    with receipt.
-   Retry unacknowledged events after reconnect; retries must not create
    duplicates. Handle offline answer changes with the ordering rules
    agreed in the shared engine.
-   Reconnect with exponential backoff and re-sync state from the
    server. Send heartbeats at the agreed interval.
-   The countdown uses the server time offset; the client never decides
    when time is up (6.5). Pause and extensions arrive from the server.
-   Final submission follows 6.4. Never show "Submitted" until the
    server's signed receipt arrives. Let the student view or save the
    receipt.
-   Encrypt the exam payload and queue where practical, using keys held
    in the Android Keystore. Delete exam content and queue after
    confirmed submission, or when the teacher ends the session.
-   Never request or store answer keys before authorized release (6.2).

## 5. Screen protection and exam behavior

-   Apply `FLAG_SECURE` to every sensitive exam window **before** any
    exam content is rendered, and keep it for the whole exam, including
    dialogs, reviews, and the submission screen (9.7).
-   Ensure recent-apps previews, casting, and alternate activities do
    not expose content.
-   If protection cannot be enabled, show a clear warning and apply the
    exam policy (block join or require teacher approval). Never fail
    silently.
-   Report app-exit or background events as **observable events** for
    teacher review, not as proof of misconduct. Process death, a call,
    or a notification can look similar (7 in main handover).
-   Optional high-security mode: investigate Android screen pinning or
    a managed-device kiosk mode. These depend on Android version and
    device management, are not available on every student device, and
    must not be claimed as universal.
-   Test that TalkBack, font scaling, and other assistive technology
    work while `FLAG_SECURE` is on (10.6).

## 6. Student client UX and device care

-   Plain-language, translated messages with next steps; keep a short
    code for support (10.6).
-   Warn about low battery and low storage before and during the exam.
-   Handle interruptions: phone calls, rotation, split screen, and app
    restart must not lose answers or break protection.
-   Support light and dark themes and large text.
-   After submission, show the receipt and clear confirmation; follow
    the teacher's review policy for scores and answers (10.7).

------------------------------------------------------------------------

# Part B — Android server host

## 7. Role and limits

An Android host lets a teacher run the exam server from a phone or
tablet. It is a portable option, not the default for 200 students.

-   It runs the **same shared engine and API** as Windows.
-   Capacity is **device-specific**. Claim only what has been validated
    on that model, with that network (main handover Section 12).
-   Do not make a phone hotspot the standard deployment for a large
    class. The recommended topology is a router, switch, and
    access points on a wired backhaul (main handover Section 5).
-   Warn the teacher about limits before the exam: battery, heat, power
    saving, Wi-Fi, and storage.

## 8. Foreground service and lifecycle

-   The server starts **only through a visible teacher action**, never
    silently in the background.
-   Run the server in a **foreground service** with a persistent
    notification showing server status and a Stop action. Request the
    notification permission on versions that require it.
-   Choose and declare the correct **foreground service type** and
    justify it. Verify against current Android policy: requirements and
    runtime limits for foreground service types have changed across
    recent Android versions, and some types can be time-limited. Test
    long sessions (several hours) on the oldest and newest supported
    versions.
-   Android may restart or kill a service. Do not depend on it staying
    alive; persist enough state to recover (exam state, sessions,
    pending commits) and rely on database recovery, not on restart
    flags.
-   Handle process death and cold start: detect the unclean stop, run
    integrity checks, and show what was recovered.
-   Graceful stop: stop accepting connections, finish commits,
    checkpoint the database, flush the audit log.
-   Keep the CPU and Wi-Fi awake during an exam using the appropriate
    wake lock and Wi-Fi lock, and release them afterwards. Avoid
    holding locks when no exam is active.

## 9. Battery, heat, and power

-   Strongly recommend keeping the device **plugged in** and ideally on
    a cool, ventilated surface.
-   Detect battery level, charging state, and battery-saver mode; show
    these in the readiness check and block or warn on unsafe states.
-   Guide the teacher to exclude ExamMaker from aggressive battery
    optimization. Verify what is permitted by the distribution channel's
    policy and device-specific "protected apps" settings; manufacturers
    differ, so document per device model.
-   Monitor thermal state where the platform provides it, warn on
    overheating, and decide the behavior (warn, throttle, or advise
    stopping) based on testing.
-   Document known problem brands or models found in testing.

## 10. Network behavior on Android

-   Bind the server to the active Wi-Fi or Ethernet interface and show
    the address, port, QR code (with fingerprint), and short address.
-   Detect network changes (Wi-Fi switching, address change, losing the
    network), warn the teacher, and refresh the QR code (scenario 15).
-   TLS is required. Plain HTTP is restricted by default on modern
    Android, which supports the TLS decision (9.2).
-   Store the server private key in the Android Keystore where
    practical.
-   If the device is both hosting and running a hotspot, expect
    unpredictable addresses and lower capacity; treat this as
    small-group use only and test it separately.
-   The teacher interface should not be reachable by student
    credentials (9.4). Decide whether the teacher UI is in the same app
    (local only) or a separate paired client, and document it.
-   Do not use mDNS or discovery as the only joining path; QR and typed
    address remain primary.

## 11. Data, storage, and backup on Android

-   Keep the database and secrets in **app-private storage**.
-   Use WAL, foreign keys, explicit transactions, a controlled write
    queue, and integrity checks as in main handover Section 8. Test the
    chosen settings on real flash storage; write latency varies widely
    between devices.
-   Check free storage before and during the exam.
-   Automatic backups during the exam to a **second location** using
    the platform's file-access mechanism (for example a user-chosen
    folder or removable storage) and a final backup after the exam
    (8.1). Warn if no second location is available.
-   **Export everything now**: encrypted export of answers,
    submissions, and audit events.
-   Encrypt backups and exports with the teacher's passphrase (9.5).
-   Device-level encryption is a baseline; state this in setup help.
-   Exports of results and sections follow 10.7.

## 12. Teacher interface on Android host

-   Provide the readiness check, roster import, sections, practice
    mode, live dashboard, pause and extensions, results, regrade,
    export, and make-up exam (main handover Sections 6, 7, 10).
-   Screens must be usable on a phone-sized display without clutter;
    prioritize the status line and the "Needs review" list.
-   Admin password at first run and timeout after inactivity.
-   Show clear warnings that an Android host may not support large
    classes, with the validated capacity for the current device if one
    is recorded.
-   Importing CSV and exporting results use the platform's file picker;
    test with common file apps and cloud-backed locations.

## 13. Implementation tasks

Ordered, small, reviewable. Mark each as planned, implemented, or
tested in the session report.

**A0 — Discovery**

-   [implemented] Inspect the repository, existing Android client and server code,
    minimum SDK (`minSdk 24`, `compileSdk 36`, `targetSdk 36`, Kotlin `2.4.21`), build tooling, and language versions.
-   [implemented] Record branch, commit, build status, and baseline test results (`STATUS.md`).
-   [implemented] List existing behavior that must not regress.

**A1 — Student client (Part A)**

-   [implemented for simulator + HTTPS/WSS client; not yet live-host tested] Canonical `exammaker://join?v=1...` QR join with version rejection, real `SpkiCertificatePinVerifier` (TLS 1.2+ X.509 SPKI SHA-256), and Q3 SHA-256 Base32 typed-address verification code (`CZPR-PZS3` vector verified).
-   [implemented; JVM unit-tested] Roster login (`POST /v1/login`), conflict/rate-limit/version/401 handling, name confirmation (`/v1/session/confirm`), `"Not me"` student ID lock (`/v1/session/not-me`) + neutral teacher-help message.
-   [implemented; fail-closed Keystore; SQLite-tested via Room Robolectric (CI) + `FakeExamDao` (31/31 JVM)] Local encrypted storage (Room v3), `POST /v1/answers` 50-event batching, canonical JSON (`Q9` `cleared`), 5,000-char / 8 KB limits, `SEQUENCE_GAP` reconciliation, `acceptedAnswers` server-state hydration, and `highestSequenceAcked` resync.
-   [implemented; JVM unit-tested] Save states, countdown from server time (`NOT_STARTED`/`ACTIVE`/`PAUSED`/`ENDED`), 10s heartbeat + WSS `/v1/live` header-auth with ±20% jittered backoff (`Q8`), `LiveServerEvent.Reconnected` resync, structured `409`/`413`/`422`/`429` (`Retry-After`) handling, asset image prefetch (`/v1/assets/{assetId}`), and offline-queued observable lifecycle batching with `durationMs` (`/v1/lifecycle-events`).
-   [implemented; JVM vector-tested; not yet live-host tested] Idempotent submission (`/v1/submission` `GET`-first drop-recovery polling + `POST`), auto-finalized `ENDED` exams (`Q10`), QR `pk` vs `/v1/login` `receiptPublicKey` verification, pure Kotlin RFC 8032 Ed25519 receipt verification (`Q11` + `CanonicalAnswerHash` vectors verified), immediate exam wipe (including lifecycle queue) + 7-day encrypted receipt-only list (`Q12`).
-   [implemented; not yet device-tested] `FLAG_SECURE` enforced from Login onward and re-verified on resume (`Q13`), information notice, Q4 integer API version check (`/v1/hello`).
-   [partial — practice mode flag and base English accessibility/strings implemented; TalkBack device pass and Q15 translations planned] Practice mode support, accessibility, and translations.

**A2 — Host skeleton (Part B — planned)**

-   [planned] Foreground service running the shared engine, started by a visible
    action, with notification and Stop.
-   [planned] Status screen and health endpoint.
-   [planned] Process death recovery.

**A3 — Network and security (planned)**

-   [planned] Interface binding, address-change detection, certificate and QR.
-   [planned] Admin password, route separation, Keystore-protected secrets.

**A4 — Power, heat, and readiness (planned)**

-   [planned] Wake and Wi-Fi locks, battery and thermal checks, storage checks.
-   [planned] Readiness check and clear teacher warnings.

**A5 — Persistence, backup, recovery (planned)**

-   [planned] Database settings, integrity checks, backup to a second location.
-   [planned] Export everything now; restore onto a clean install.

**A6 — Teacher features (planned)**

-   [planned] Roster, sections, dashboard, results, regrade, export, make-up
    exam, adapted to phone screens.

**A7 — Device certification (planned)**

-   [planned] Run tiered tests per device model (Section 14), starting small.
-   [planned] Record a device and capacity table; update warnings in the app.

## 14. Android test plan

Run the shared scenarios in main handover Section 14, plus the
following.

**Student client**

1.  `FLAG_SECURE` blocks screenshots and built-in screen recording on
    supported devices; recent-apps preview hides content (9.7 tests).
2.  Protection survives rotation, dialogs, reconnect, and activity
    recreation, and is active before content renders.
3.  Wrong certificate fingerprint is refused with the plain warning.
4.  Airplane mode on and off during answering: no answer lost and no
    duplicates (scenarios 4–8).
5.  Kill the app during an exam and reopen: answers and state recover.
6.  Phone call, notification, split screen, and low battery do not lose
    answers or break protection.
7.  Submission with the network lost: shows pending, then confirms and
    shows the receipt only after server confirmation.
8.  TalkBack, large text, and a non-default language work for the full
    flow with protection on (scenario 35).
9.  Old client version is told to update (scenario 36).
10. Exam data is removed from the device after confirmed submission.

**Android host**

11. Host runs an exam for several hours on the oldest and newest
    supported Android versions without the service being stopped.
12. Swipe the app from recents, lock the screen, and enable battery
    saver: server behavior is recorded and warnings appear where needed.
13. Force-stop the app during answer traffic; restart and confirm
    recovery and audit chain integrity (scenarios 11, 12, 26).
14. Switch Wi-Fi networks or change the device address: teacher is
    warned and QR refreshes (scenario 15).
15. Overheating test with a full class load and charger connected;
    thermal warnings behave as designed.
16. Low battery and low storage before and during an exam.
17. Backup to removable or chosen storage and restore on a clean
    device (scenario 18).
18. Login burst, answer bursts, and simultaneous submissions at tiers
    10, 30, 60, 100, 200 with representative student devices on real
    Wi-Fi. Record each device model's highest validated tier.
19. Hotspot mode tested separately and labeled small-group only.

Record, per test: device model, Android version, battery and charging
state, network topology, client count, duration, CPU and memory,
database write latency, p50/p95/p99 latency, disconnects, reconnect
time, failures, answer acknowledgements, and submissions verified.

## 15. Device and capacity register

Maintain a table in this file (or a linked one) updated after testing:

  -----------------------------------------------------------------------
  Device model   Android   Role       Network    Validated   Notes
                 version              setup      capacity
  -------------- --------- ---------- ---------- ----------- ------------
  (not tested)   —         —          —          —           —
  -----------------------------------------------------------------------

Only list a capacity that passed the acceptance tests on that device.

## 16. Open decisions (Android)

  -----------------------------------------------------------------------
  Decision                            Notes
  ----------------------------------- -----------------------------------
  Minimum supported Android version   Currently configured at `minSdk 24`
                                      in `app/build.gradle.kts`; affects
                                      `FLAG_SECURE`, service rules, TLS,
                                      storage APIs

  Foreground service type and         Must match platform policy and be
  justification                       tested for long sessions

  Teacher UI in the host app or a     Route separation and pairing (9.4)
  separate paired client?

  Backup storage method               User-chosen folder, removable
                                      storage, or another device

  Battery optimization guidance       Policy and per-manufacturer
                                      differences

  Kiosk or screen pinning for         Availability depends on devices
  high-security exams?                and management

  Which device models are supported   Needed for the capacity register
  as hosts?

  Distribution channel                Affects permitted permissions and
                                      policy review
  -----------------------------------------------------------------------

## 17. Cautions

-   Do not claim 200-student capacity on a phone from simulated tests.
-   Do not use a phone hotspot as the standard large-class setup.
-   Do not start the server without a visible teacher action.
-   Do not rely on the service staying alive; design for process death.
-   Do not treat app-exit events as proof of misconduct.
-   Do not claim `FLAG_SECURE` stops photographs of the screen,
    rooted-device bypasses, or all capture methods.
-   Do not place exam rules in the Android apps; use the shared engine.
-   Do not log PINs, tokens, private keys, or credentials.
-   Do not run migrations or updates during an active exam.
-   Do not replace working existing features without a migration and
    regression plan.

## 18. Session reporting format

At the end of each session, update this file (and the main handover if
shared behavior changed) with:

-   **Completed:** verified changes and behavior.
-   **Not completed:** remaining work.
-   **Files changed:** exact paths.
-   **Tests run:** commands and results.
-   **Known issues:** reproducible defects and risks.
-   **Security notes:** new, changed, weakened, or deferred behavior.
-   **Decisions made:** changes and rationale.
-   **Next steps:** small, ordered tasks.
-   **Build status:** student client and host build and test status.
-   **Device and capacity evidence:** device models, Android versions,
    client counts, network, duration, metrics, and failures.

Clearly distinguish implemented, tested, and merely planned work.

------------------------------------------------------------------------

## Session Report — 2026-12-12 (Milestone 1: Part A Student Client, A1 Partial)

Note: `handover.md` (the shared engine handover) was not attached in this workspace; unresolved shared protocol and policy questions are logged in `QUESTIONS.md` rather than guessed.

-   **Completed (Implemented):**
    -   Configured `ExamMaker Student` identity (`com.aistudio.exammakerstudent.qrzxkm`, adaptive icon, local fonts, Material 3 light/dark theme, disabled cloud backup).
    -   Join flow (`JoinScreen`, `QrScannerDialog` with CameraX + ZXing and `CAMERA` runtime permission rationale, `QrPayloadParser`, typed-address fallback with short verification code dialog, API version check, and first-exam privacy notice via DataStore).
    -   Login & identity confirmation (`LoginScreen` with `student_id` + `PIN`, `ConfirmIdentityScreen` with `"Hi <name>, is this you?"` and `"Not me"` teacher alert).
    -   Exam flow (`ExamScreen` supporting single-choice, multiple-select, true/false, short-answer; monotonic `ServerClock` anchored to server time with pause/extension/end handling; low-battery/low-storage banners; observable lifecycle events).
    -   Local-first encrypted Room persistence (`ExamDatabase`, `ExamDao`, `KeystoreCryptoManager`) and `ExamRepository` sync engine (unique event IDs, monotonic sequence numbers, schema version, ascending flush, idempotent retries, exponential backoff, heartbeat, reconnect resync, process-kill recovery).
    -   Visible save states (`Saved on device`, `Syncing`, `Saved on server`, `Not connected`, `Submitting`, `Submission pending`, `Submitted`) and idempotent submission state machine (`ReceiptScreen` with zero-permission `CreateDocument` export and immediate local Room wipe upon confirmed receipt).
    -   `FakeExamServer` and in-app `SimulatorControlsDialog` for testing disconnects, submission drops, duplicate acks, certificate mismatch, version mismatch, `FLAG_SECURE` failure, pause/extend/end, and practice mode.
-   **Completed (Tested — JVM Unit Tests Only):**
    -   Verified debug compilation (`compile_applet`).
    -   Verified 11 pure JVM unit tests (`AnswerQueueAndSyncTest`, `SubmissionStateMachineTest`, `SaveStateTransitionsTest`, `QrAndClockUnitTest`, `ExampleUnitTest`) using `FakeExamDao` and `FakeExamServer`.
-   **Not completed (Merely Planned / Deferred):**
    -   Real TLS X.509 certificate pinning (`CertificatePinVerifier` is currently `TodoStubCertificatePinVerifier`).
    -   Real LAN HTTP/WebSocket transport client replacing `FakeExamServer`.
    -   Asymmetric server signature verification on `SubmissionReceipt`.
    -   Non-English translations (`values-*/strings.xml`), Compose UI tests, and physical-device/emulator execution of Section 14 scenarios 1–10.
    -   Part B (Android server host, Tasks A2–A7).
-   **Files changed:** See `STATUS.md` Section 4 for the complete exact path list (`metadata.json`, `settings.gradle.kts`, `gradle/libs.versions.toml`, `app/build.gradle.kts`, `app/src/main/AndroidManifest.xml`, `app/src/main/res/**`, `app/src/main/java/com/example/**`, `app/src/test/java/com/example/**`, `STATUS.md`, `QUESTIONS.md`, `public/assets/aistudio/handover_android_5e0fa4f9.md`).
-   **Tests run:**
    -   `compile_applet` → **PASSED**
    -   `./gradlew :app:testDebugUnitTest --tests "com.example.ExampleUnitTest" --tests "com.example.QrAndClockUnitTest" --tests "com.example.AnswerQueueAndSyncTest" --tests "com.example.SubmissionStateMachineTest" --tests "com.example.SaveStateTransitionsTest"` → **PASSED** (11/11 tests)
    -   `./gradlew :app:testDebugUnitTest` (full suite) → **FAILED** on `ExampleRobolectricTest` only (`MavenArtifactFetcher.java:129` `IOException` in offline container; all 11 JVM unit tests passed).
-   **Known issues:**
    -   Robolectric tests cannot fetch `android-all` artifacts in this offline build container.
    -   Real Room SQLite persistence, Android Keystore hardware crypto, CameraX QR scanning, `FLAG_SECURE` OS blocking, and TalkBack traversal have NOT been tested on an Android device or emulator yet.
-   **Security notes:**
    -   `FLAG_SECURE` is applied in `MainActivity` before sensitive screens render and in `ApplySecureDialogFlag` / `SecureAlertDialog` for exam dialogs; if disabled/unsupported, question content is blocked with a warning. (Still subject to Section 17 caveats: does not prevent external cameras or rooted bypasses.)
    -   PINs and session tokens are never logged (`SafeLogger` redacts secrets) and never placed in URLs. No answer keys or grading logic exist on the client.
    -   Certificate pinning and receipt signature verification are **stubbed** for Milestone 1 and MUST be replaced before production LAN use.
    -   `SessionStateEntity` stores an encrypted `sessionToken` in Room until submission to allow process-kill recovery without re-entering a PIN (pending confirmation in `QUESTIONS.md`).
-   **Decisions made:**
    -   Used `SystemClock.elapsedRealtime()` anchored to server timestamps in `ServerClock` to resist manual device clock changes.
    -   Wiped exam answers, queue, and session rows immediately upon receiving `SubmissionReceipt`, keeping the receipt only in memory on `ReceiptScreen` until dismissed.
    -   Built JVM unit tests against `FakeExamDao` so sync ordering, retry idempotency, and submission transitions execute reliably offline.
-   **Next steps:**
    1.  Resolve open protocol/policy items in `QUESTIONS.md` with the missing `handover.md` specification.
    2.  Run full `./gradlew :app:testDebugUnitTest` in an online CI environment (GitHub Actions) and add real Room/Compose UI tests.
    3.  Implement Milestone 2 real TLS `CertificatePinVerifier` and LAN `ExamServerApi` client.
    4.  Execute Section 14 student-client verification (items 1–10) on physical Android hardware.
-   **Build status:**
    -   Student client (Part A): Debug APK builds cleanly; 11/11 JVM unit tests pass; Robolectric blocked offline; no device/UI tests run yet.
    -   Android host (Part B): Not started (planned after Windows host validation).
-   **Device and capacity evidence:** None yet — no physical Android device or streaming emulator tests executed in Milestone 1 (`(not tested)` in Section 15).

## Session Report — 2026-12-12 (Pre-Milestone 2 `DECISIONS.md` Updates & Hardening)

-   **Completed (Implemented):**
    -   **Template cleanup & CI (`DECISIONS.md` §6.1, §6.6, §6.7):** Removed unused Google Services / Secrets plugins, Firebase/Gemini entries in `gradle/libs.versions.toml` and Gradle build files, and `.env.example` Gemini key notice. Preserved zero `INTERNET` / `ACCESS_NETWORK_STATE` permissions until Milestone 2. Added `.github/workflows/build.yml` (JDK 21, `:app:testDebugUnitTest`, `:app:assembleDebug`, APK upload).
    -   **Security hardening (`DECISIONS.md` §6.2, §6.3, §6.5, Q13):** Updated `KeystoreCryptoManager` to fail closed (`CryptoUnavailableException`, no in-memory production fallback), renamed `isKeystoreReady()`, and added `isKeyInsideSecureHardware()` (`KeyInfo`). Moved test crypto strictly into `app/src/test/java/com/example/TestPayloadCrypto.kt`. Removed fake-server token pattern from `SafeLogger`. Extended `FLAG_SECURE` enforcement from `LOGIN` onward (`Login`, `ConfirmIdentity`, `Exam`, `Receipt`) and hard-blocked UI when screen protection cannot be confirmed.
    -   **Protocol & UX updates (`DECISIONS.md` Q1–Q13):** Canonical `exammaker://join?v=1...&fp=<64 hex>&pk=<base64url>` QR parsing + unknown version rejection; Q3 SHA-256 Base32 verification code (`VerificationCodeGenerator`) with typed-address security disclaimer; Q4 integer API compatibility bounds; Q5 `"Not me"` student ID lock + neutral teacher-help message; Q8 10s default heartbeat and ±20% jittered backoff (`800ms..36s`); Q9 explicit `clearAnswerLocally` (`isCleared = true`); Q10 automatic `serverFinalized` submission on `ExamStatus.ENDED`; Q11 canonical receipt metadata + prominent `"Unverified (simulator)"` badge; Q12 7-day encrypted receipt-only Room table (`SavedReceiptEntity`, v2) and `"My receipts"` viewer on `JoinScreen` while wiping answers/queue/session immediately.
-   **Completed (Tested):**
    -   `compile_applet` — **PASSED**.
    -   Full `./gradlew :app:testDebugUnitTest` — **PASSED (20/20 tests across 7 suites: 0 failures, 0 errors, 0 skipped)**, including `ExamDatabaseRobolectricTest` (real Room/SQLite transactions, queue ordering, wipe, receipt retention/pruning), `ExampleRobolectricTest`, and 18 pure JVM tests (`AnswerQueueAndSyncTest`, `QrAndClockUnitTest`, `SubmissionStateMachineTest`, `SaveStateTransitionsTest`, `ExampleUnitTest`).
-   **Not completed (Merely Planned / Deferred to Milestone 2+):**
    -   Real TLS X.509 SPKI pinning (`CertificatePinVerifier` remains `TodoStubCertificatePinVerifier`), real HTTPS/WSS transport replacing `FakeExamServer`, and Ed25519 receipt signature verification (`Q2`, `Q11`).
    -   Adding `INTERNET` permission (`DECISIONS.md` §6.7 — Milestone 2 only).
    -   Reconciling provisional `AnswerPayload` JSON keys against `api/openapi.yaml`, attaching `handover.md` & `handover_android_server.md`, confirming Q15 translation languages, and running Section 14 scenarios 1–10 on physical Android hardware.
    -   Part B (Android server host, Tasks A2–A7).
-   **Files changed:** See `STATUS.md` Section 5 for the complete exact path list (including new `.github/workflows/build.yml`, `VerificationCodeGenerator.kt`, `TestPayloadCrypto.kt`, `ExamDatabaseRobolectricTest.kt`, plus updated `QUESTIONS.md` and `STATUS.md`).
-   **Tests run:**
    -   `compile_applet` → **PASSED**
    -   `./gradlew :app:testDebugUnitTest` → **PASSED** (20/20 tests across 7 suites)
-   **Known issues:**
    -   Certificate pinning and simulator receipt verification remain clearly labeled stubs (`TodoStubCertificatePinVerifier` / `ReceiptVerificationStatus.UNVERIFIED_SIMULATOR`) until Milestone 2.
    -   Hardware `AndroidKeyStore`, CameraX QR scanning, OS-level `FLAG_SECURE`, and TalkBack/RTL/font-scaling remain untested on physical devices/emulators.
-   **Security notes:**
    -   Production Keystore failure now fails closed without writing unencrypted data.
    -   PINs and session tokens are never logged or placed in URLs; `FLAG_SECURE` covers `LOGIN` through `RECEIPT` and re-checks on resume.
-   **Decisions made:**
    -   Followed `DECISIONS.md` Q1–Q13 and Section 6 strictly; moved answered questions out of `QUESTIONS.md` and added a real SQLite Room Robolectric test for CI.
-   **Next steps:**
    1.  Attach `handover.md`, `handover_android_server.md`, and `api/openapi.yaml`, and confirm `QUESTIONS.md` Q15 language list.
    2.  Run GitHub Actions CI (`build.yml`) on push and begin Milestone 2 real TLS/HTTPS/WSS client + Ed25519 verification.
    3.  Execute Section 14 physical-device checklist items 1–10.
-   **Build status:**
    -   Student client (Part A): Compiles cleanly; 20/20 unit + Room Robolectric tests pass; no device/UI tests executed yet.
    -   Android host (Part B): Not started.
-   **Device and capacity evidence:** `(not tested)` in Section 15.

## Session Report — 2026-12-12 (Milestone 2: OpenAPI `0.1.0-draft` Server Connectivity, TLS Pinning & Ed25519)

-   **Completed (Implemented):**
    -   Added `OkHttp 4.10.0` (`libs.okhttp`) and `android.permission.INTERNET` (`DECISIONS.md` §6.7 Milestone 2).
    -   Implemented `SpkiCertificatePinVerifier` (TLS 1.2+ leaf X.509 SPKI SHA-256 pinning, `CertificatePinMismatchException` fail-closed handling, pinned LAN `HostnameVerifier`), preserving `TodoStubCertificatePinVerifier` strictly for `FakeExamServer`.
    -   Implemented `HttpExamServerApi` and `RoutingExamServerApi` supporting Classroom Server (HTTPS/WSS) vs Offline Simulator mode switching: `GET /v1/hello`, `POST /v1/login` (`401`/`403`/`409`/`426`/`429`), `/v1/session/{confirm,not-me,state}`, `GET /v1/exam`, `GET /v1/assets/{assetId}`, `POST /v1/answers` 50-event batching + `SEQUENCE_GAP` reconciliation (fixed `flushMutex` deadlock by adding `resyncAfterReconnect(flushPendingAfter = false)`), `POST /v1/heartbeat`, `WSS GET /v1/live` header-bearer live events (`exam.status`, `time.sync`, `session.revoked`), `POST`/`GET /v1/submission`, and `POST /v1/lifecycle-events` (`LOW_BATTERY`, `LOW_STORAGE`).
    -   Implemented pure Kotlin `CanonicalAnswerHash` and `Ed25519Verifier` / `ReceiptSignatureVerifier` (`minSdk 24`+) reproducing the OpenAPI `x-test-vectors`, and added `ExamStatus.NOT_STARTED` waiting UI, `exam.instructions` card, and asset image rendering in `ExamScreen`.
-   **Completed (Implemented — Follow-Up OpenAPI Alignment Pass):**
    -   Hydrated `GET /v1/session/state` `acceptedAnswers` into Room on login and reconnect without overwriting newer unacknowledged local edits, and advanced `nextSequenceNumber` past `lastAcceptedSequence`.
    -   Emitted `LiveServerEvent.Reconnected` from OkHttp WSS `onOpen` reconnects to trigger immediate `resyncAfterReconnect()` and lifecycle event flush.
    -   Added structured `ApiHttpException` (`409`/`413`/`422`/`429`) handling on `/v1/exam` and `/v1/answers`, honoring `Retry-After` / `retryAfterMs` in Join/Login messages and sync backoff.
    -   Enforced `5,000`-char short-answer limit (with counter) and `8 KB` UTF-8 canonical payload limit, rendered optional `Question.points`, and honored server-sent `TRUE_FALSE` option labels.
    -   Added offline Room queueing for `/v1/lifecycle-events` (`QueuedLifecycleEventEntity`, Room v3) with 50-event batching, monotonic background-to-foreground `durationMs`, and atomic post-submission wipe.
    -   Verified QR `pk` against `/v1/login` `receiptPublicKey` (`StudentLoginResult.KeyMismatch`), and polled `GET /v1/submission` first when retrying a `SUBMISSION_PENDING` exam before re-posting.
-   **Completed (Tested):**
    -   `compile_applet` — **PASSED**.
    -   Pure JVM unit tests: `./gradlew :app:testDebugUnitTest --tests ...` (**31/31 tests across 6 suites — PASSED**), including `OpenApiContractAndCryptoTest` (all 3 `openapi.yaml` `x-test-vectors` + SPKI pinning), `AnswerQueueAndSyncTest` (15 tests), and `SubmissionStateMachineTest` (5 tests).
-   **Not completed (Merely Planned / Blocked Offline / Untested on Live Host):**
    -   Live integration testing against a running Windows or Android exam server host.
    -   `ExamDatabaseRobolectricTest` (updated for Room v3 `QueuedLifecycleEventEntity`) and `ExampleRobolectricTest` failed in this offline sandbox (`MavenArtifactFetcher.java:129` `IOException` downloading `android-all`); scheduled to run in online CI (`build.yml`).
    -   Hardware `AndroidKeyStore`, CameraX QR scanning, OS-level `FLAG_SECURE`, TalkBack/RTL/`2.0x` font scaling, `values-*/strings.xml` translations, and Part B (Android host).
-   **Files changed:** See `STATUS.md` Section 5.
-   **Tests run:**
    -   `compile_applet` → **PASSED**
    -   Pure JVM unit tests (6 suites) → **PASSED (31/31)**
-   **Known issues:**
    -   OpenAPI `0.1.0-draft` vs `DECISIONS.md` discrepancies (`ExamStatus.NOT_STARTED`, missing `isPracticeMode`, `401`/`403` `ACCOUNT_LOCKED`, LAN IP SANs, and `x-open-questions`) are documented in `QUESTIONS.md` rather than guessed.
-   **Security notes:**
    -   Session tokens and PINs are never logged or placed in URLs/query strings (`Authorization: Bearer` header on HTTPS and WSS). QR `pk` mismatches reject login (`ERR-PK-MISMATCH`). Invalid Ed25519 receipts keep state at `SUBMISSION_PENDING` without deleting Room answers. `401` expiration clears only the token while preserving local answers.
-   **Decisions made:**
    -   Implemented pure Kotlin RFC 8032 Ed25519 + Base64url decoding so receipt verification works identically across API 24–36 and JVM unit tests without additional cryptographic dependencies.
    -   Defaulted `JoinScreen` to live classroom HTTPS mode with an explicit offline simulator chip for testing `FakeExamServer`.
-   **Next steps:**
    1.  Verify online CI (`build.yml`) passes all 33 unit + Robolectric tests and builds the debug APK.
    2.  Run end-to-end tests against the Windows exam server host and resolve `QUESTIONS.md` items.
    3.  Execute Section 14 hardware verification scenarios 1–10.
-   **Build status:**
    -   Student client (Part A): Compiles cleanly; 31/31 pure JVM unit tests pass; Robolectric requires online CI; live server & physical-device tests not yet run.
    -   Android host (Part B): Not started.
-   **Device and capacity evidence:** `(not tested)` in Section 15.

## Session Report — 2026-12-12 (Alignment & Hardening: Contract `0.2.0-draft`, Room Migrations, BouncyCastle Ed25519 & CI Drift Check)

-   **Completed (Implemented):**
    -   Replaced root `openapi.yaml` (`0.1.0-draft`) with the server's `0.2.0-draft` contract at `api/openapi.yaml` (verified `0` diff against `Examaker-Server/main/api/openapi.yaml`).
    -   Implemented `0.2.0-draft` consumed-sequence pruning (`sequenceNumber <= lastAcceptedSequence`), per-event terminal ack handling (`ACCEPTED`/`REJECTED`/`LATE_REJECTED`/`DUPLICATE` with `originalStatus`), `SEQUENCE_GAP` resend from `expectedSequence`, honest per-question rejection UI (never showing `REJECTED`/`LATE_REJECTED` as saved), and HTTP `403 FORBIDDEN` session handling preserving local answers. Extended `FakeExamServer` to reproduce all `0.2.0-draft` behaviors.
    -   Removed `fallbackToDestructiveMigration(dropAllTables = true)` from `ExamDatabase`, enabled `exportSchema = true`, committed Room schema JSONs `1.json`–`4.json`, wrote explicit `MIGRATION_1_2`, `MIGRATION_2_3`, and `MIGRATION_3_4`, and added fail-closed `DatabaseRecoveryScreen` with an explicit two-step data-erase confirmation.
    -   Replaced hand-written production Ed25519 verification with `org.bouncycastle:bcprov-jdk18on:1.78.1` lightweight API (`Ed25519PublicKeyParameters`, `Ed25519Signer`, no JCA provider registration); moved the old verifier to test-only `ReferenceEd25519Verifier.kt`. Measured debug APK delta (`minSdk 24`): `+3,248,810` bytes (`+3.10 MB`, `22,741,913` -> `25,990,723` bytes; `25,997,685` bytes with debug-only schema assets).
    -   Updated `.github/workflows/build.yml` with an OpenAPI parity diff check against `Examaker-Server/main/api/openapi.yaml` (fails on drift; emits `::warning::` and skips if unreachable/private).
-   **Completed (Tested):**
    -   `./gradlew :app:testDebugUnitTest :app:assembleDebug` — **PASSED (47/47 tests across 9 suites, 0 failures, 0 errors, 0 skipped)**, including `ExamDatabaseMigrationTest` (`1->2`, `2->3`, `3->4`, `1->4`, and unknown-version fail-closed), `AnswerQueueAndSyncTest` (22 tests), and `OpenApiContractAndCryptoTest` (all 3 `x-test-vectors` + 4 RFC 8032 Section 7.1 vectors + malformed/tampered inputs + no JCA provider registration).
-   **Not completed:**
    -   GitHub Actions CI: workflow prepared, awaiting a green GitHub run.
    -   Live server E2E testing, physical-device Section 14 scenarios 1–10, open `QUESTIONS.md` items (`isPracticeMode`, `Q15` languages), and Part B (Android host).

------------------------------------------------------------------------

**End of Android handover.**
