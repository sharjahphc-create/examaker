# ExamMaker Student — Milestone 1 + Pre-Milestone 2 Status

**Last Updated:** 2026-12-12
**Scope:** Part A (Student Client), Tasks A1 (partial — against in-app `FakeExamServer`, no real LAN server yet) plus all `DECISIONS.md` Section 6 pre-Milestone 2 prep items. Part B (Android Host) is planned and not started.

---

## 1. Build Status
- **Student client (Part A):** Debug build compiles cleanly (`compile_applet` passed). Full unit and Robolectric suite `./gradlew :app:testDebugUnitTest` passed **20/20 tests across 7 test suites** (18 pure JVM unit tests + `ExampleRobolectricTest` + real Room/SQLite `ExamDatabaseRobolectricTest`). No physical-device or streaming-emulator tests have been executed yet.
- **Android host (Part B):** Not started (planned after Windows host passes its acceptance tests).

---

## 2. Completed (Implemented)

### Pre-Milestone 2 Cleanup & CI (`DECISIONS.md` §6)
- Removed unused AI Studio template plugins and dependencies (`google-services`, `secrets`, Firebase BOM/Credentials/GoogleID entries in `gradle/libs.versions.toml`, `build.gradle.kts`, `app/build.gradle.kts`, `gradle.properties`, and Gemini key template text in `.env.example`) while keeping `metadata.json` platform fields intact.
- Kept app 100% offline-capable with NO `INTERNET` or `ACCESS_NETWORK_STATE` permissions (`DECISIONS.md` §6.7).
- Added `.github/workflows/build.yml` GitHub Actions CI workflow (JDK 21, `./gradlew :app:testDebugUnitTest`, `./gradlew :app:assembleDebug`, APK artifact upload).

### Security Hardening (`KeystoreCryptoManager`, `SafeLogger`, `FLAG_SECURE`)
- Hardened `KeystoreCryptoManager` to **fail closed**: removed the in-memory ephemeral key fallback from production and moved test-only crypto into `app/src/test/java/com/example/TestPayloadCrypto.kt`. Keystore or encryption failures throw `CryptoUnavailableException`, surface a clear blocking error, and store zero unencrypted exam data. Renamed capability check to `isKeystoreReady()` and added `isKeyInsideSecureHardware()` via `KeyInfo`.
- Removed fake-server token regex from `SafeLogger`, keeping it strictly as a generic safety-net redactor while ensuring neither PINs nor session tokens are ever passed to loggers or URLs.
- Extended `FLAG_SECURE` window protection in `MainActivity` to activate from `LOGIN` onward (`LOGIN`, `CONFIRM_IDENTITY`, `EXAM`, `RECEIPT`), re-verified in `onResume` (`Q13`), plus `ApplySecureDialogFlag` / `SecureAlertDialog` for sensitive dialogs. `LoginScreen`, `ConfirmIdentityScreen`, and `ExamScreen` hard-block if `FLAG_SECURE` cannot be confirmed.

### Protocol, Verification, Sync, and Receipts (`DECISIONS.md` Q1–Q13)
- **Q1–Q3 (QR, SPKI, Verification Code):** Updated `QrPayloadParser` for canonical `exammaker://join?v=1&host=...&port=...&code=...&fp=<64 hex>&pk=<base64url>` (keeping JSON test support), rejecting unknown `v` values (`QrParseResult.UnsupportedVersion`), and normalizing 64-char hex SPKI fingerprints case-insensitively. Implemented `VerificationCodeGenerator` (`SHA-256("exammaker-verify-v1" || joinCode || fp)` first 40 bits -> `XXXX-XXXX` Base32) and added explicit weaker-security warning on typed-address verification. Kept `TodoStubCertificatePinVerifier` clearly marked `TODO` for Milestone 2 real TLS pinning.
- **Q4–Q5 (Version Check & "Not Me"):** Enforced integer compatibility bounds (`CLIENT_API_VERSION >= minClientApiVersion && serverApiVersion >= MIN_SERVER_API_VERSION`). Updated `"Not me"` flow so `FakeExamServer` invalidates the session, records an alert, and locks login for that `student_id` (`StudentLoginResult.AccountLocked`) while returning to Login with `"Please ask your teacher for help."`.
- **Q8–Q10 (Heartbeat, Clear Answer, Exam End):** Updated default heartbeat interval to **10 seconds** (retaining 5s option strictly behind simulator config) and added **±20% random jitter** (`800ms..36,000ms` around 1s–30s exponential backoff). Added explicit `clearAnswerLocally` (`isCleared = true`) action in `ExamRepository` and `"Clear answer"` button in `ExamScreen`. When the server reports `ExamStatus.ENDED`, `ExamViewModel` locks question editing immediately and auto-finalizes submission (`serverFinalized = true`), never leaving students stuck tapping Submit.
- **Q11–Q12 (Receipts & 7-Day Encrypted Retention):** Updated `SubmissionReceipt` with canonical fields (`submissionId`, `answersSha256Hex`, `serverFinalized`, `ReceiptVerificationStatus.UNVERIFIED_SIMULATOR`) and prominently labeled simulator receipts `"Unverified (simulator)"` in `ReceiptScreen`. Added Room `SavedReceiptEntity` (`ExamDatabase` v2) storing **only** encrypted receipts (zero questions/answers/tokens) for up to 7 days (`My receipts` dialog on `JoinScreen`, with `Mark saved` on export and manual delete), while wiping all answers, queued events, and session tokens immediately upon confirmed submission.

---

## 3. Tested vs. Not Tested

### Tested (Verified)
- **Compilation:** `compile_applet` — **PASSED**.
- **Full Unit + Robolectric Test Suite:**
  - Command: `./gradlew :app:testDebugUnitTest`
  - Result: **PASSED (`BUILD SUCCESSFUL`) — 20/20 tests across 7 suites (0 failures, 0 errors, 0 skipped)**:
    - `ExampleUnitTest` (1 test): baseline assertion.
    - `QrAndClockUnitTest` (5 tests): Q1 URI (`v=1`, 64-hex `fp`, `pk`) and JSON test parsing, unknown `v` & invalid hex rejection, Q3 `VerificationCodeGenerator` (`XXXX-XXXX` Base32 sensitivity to cert change), stub SPKI verification & mismatch refusal, `ServerClock` monotonic countdown immunity to wall-clock tampering, pause, and server end.
    - `AnswerQueueAndSyncTest` (8 tests, `FakeExamDao` + `FakeExamServer`): offline local-first persistence, ascending sequence ordering, Q9 explicit `clearAnswerLocally` (`isCleared = true`), duplicate ack retry idempotency, app kill/restart recovery without sequence collision, Q4 integer version compatibility bounds, Q5 `"Not me"` student ID lock, Q8 10s heartbeat default + ±20% jittered backoff bounds, and **fail-closed `CryptoUnavailableException`** (verifying zero Room rows stored when Keystore fails).
    - `SubmissionStateMachineTest` (3 tests, `FakeExamDao` + `FakeExamServer`): `SUBMISSION_PENDING` on network drop, durable `idempotencyKey` reuse, `UNVERIFIED_SIMULATOR` receipt badge status + 64-hex `answersSha256Hex`, immediate exam/answer/queue/session wipe paired with encrypted-only receipt retention (`Q12`), `serverFinalized` ended-exam submission (`Q10`), and idempotent server responses.
    - `SaveStateTransitionsTest` (1 test, `FakeExamDao` + `FakeExamServer`): transitions across `SAVED_ON_SERVER`, `SAVED_ON_DEVICE`, `NOT_CONNECTED`, `SYNCING`, `SUBMITTING`, `SUBMISSION_PENDING`, and `SUBMITTED`.
    - `ExampleRobolectricTest` (1 test): verifies Android resource context string `app_name == "ExamMaker Student"` on SDK 36.
    - `ExamDatabaseRobolectricTest` (1 test): verifies real Room/SQLite (`ExamDatabase` in-memory SQLite) `saveAnswerAndEnqueueEvent` transaction, ascending `sequenceNumber` queue order, `wipeExamDataAfterSubmission()`, `pruneExpiredReceipts()`, and non-expired `SavedReceiptEntity` retention.

### Implemented Only — NOT Yet Device/UI/Integration Tested
- `KeystoreCryptoManager` real `AndroidKeyStore` hardware key generation/encryption/decryption on an Android device (unit tests use `TestPayloadCrypto`).
- Live CameraX + ZXing QR scanning on a physical camera.
- `FLAG_SECURE` OS-level blocking of screenshots, screen recording, and recent-apps previews across rotation, dialogs, and split-screen on physical Android hardware.
- TalkBack traversal, `2.0x` large font scaling, and RTL / non-English layout testing on an Android device.
- End-to-end automated Compose UI tests (`createComposeRule`).

---

## 4. Not Completed (Merely Planned / Milestone 2+)
- Real TLS X.509 SPKI certificate pinning (`CertificatePinVerifier` over HTTPS/WSS) and mismatch termination.
- Real HTTPS REST + WSS `ExamServerApi` client replacing `FakeExamServer` (plus `INTERNET` permission added only in Milestone 2).
- Real Ed25519 signature verification (`exammaker-receipt-v1` newline-separated canonical payload) on `SubmissionReceipt`.
- Aligning provisional `AnswerPayload` JSON field names (`type`, `selected`, `value`, `text`, `cleared`) with `api/openapi.yaml` once published.
- Translations (`values-*/strings.xml`) once owner confirms Q15 target language list.
- Post-exam score/answer review (`Q14`) and optional `protectionPolicy = TEACHER_APPROVAL` (`Q13` later release).
- Part B (Android server host, Tasks A2–A7).

---

## 5. Files Changed
- `.env.example`, `.github/workflows/build.yml`, `build.gradle.kts`, `gradle.properties`, `gradle/libs.versions.toml`, `app/build.gradle.kts`, `settings.gradle.kts`, `metadata.json`
- `app/src/main/AndroidManifest.xml`
- `app/src/main/res/values/strings.xml`, `app/src/main/res/drawable/ic_launcher_{background,foreground}.xml`, `app/src/main/res/mipmap-*/ic_launcher*.png`, `app/src/main/res/font/*.ttf`, `app/src/main/res/xml/{backup,data_extraction}_rules.xml`
- `app/src/main/java/com/example/MainActivity.kt`
- `app/src/main/java/com/example/ui/theme/{Color,Type,Theme}.kt`
- `app/src/main/java/com/example/core/model/{ExamModels,JsonSerialization}.kt`
- `app/src/main/java/com/example/core/network/{CertificatePinVerifier,QrPayloadParser,VerificationCodeGenerator,ExamServerApi,FakeExamServer}.kt`
- `app/src/main/java/com/example/core/security/{KeystoreCryptoManager,SafeLogger}.kt`
- `app/src/main/java/com/example/core/data/{ExamEntities,ExamDao,ExamDatabase,ExamRepository,DeviceCareMonitor,NoticePreferences}.kt`
- `app/src/main/java/com/example/core/time/ServerClock.kt`
- `app/src/main/java/com/example/ui/ExamViewModel.kt`
- `app/src/main/java/com/example/ui/components/{SecureComponents,QrScannerDialog}.kt`
- `app/src/main/java/com/example/ui/screens/{JoinScreen,LoginScreen,ExamScreen,ReceiptScreen}.kt`
- `app/src/test/java/com/example/{TestPayloadCrypto,FakeExamDao,QrAndClockUnitTest,AnswerQueueAndSyncTest,SubmissionStateMachineTest,SaveStateTransitionsTest,ExampleRobolectricTest,ExamDatabaseRobolectricTest}.kt`
- `DECISIONS.md`, `QUESTIONS.md`, `STATUS.md`, `public/assets/aistudio/handover_android_5e0fa4f9.md`

---

## 6. Known Issues & Security Notes
- **Stubbed TLS & Receipt Crypto (Milestone 1):** `TodoStubCertificatePinVerifier` only checks SPKI strings via `ExamServerApi`, and `FakeExamServer` emits `ReceiptVerificationStatus.UNVERIFIED_SIMULATOR` receipts clearly marked `"Unverified (simulator)"` in `ReceiptScreen`. Real TLS pinning and Ed25519 verification are strictly Milestone 2 scope.
- **Provisional Wire Schema:** Client uses `schemaVersion = 1` provisional answer payload JSON until `api/openapi.yaml` and `handover.md` are attached.
- **Window Protection Caveats:** `FLAG_SECURE` blocks capture on compliant unrooted Android windows from `LOGIN` onward and hard-blocks UI if disabled/unconfirmed, but cannot prevent external cameras or rooted OS bypasses (`handover_android_5e0fa4f9.md` §17).
- **Private Repo Recommended:** Make repository private if design docs stay committed (`DECISIONS.md` §6.8).

---

## 7. Decisions Made
- Applied all `DECISIONS.md` Q1–Q13 protocol, security, retention, and UI requirements plus §6 cleanup and CI setup prior to starting Milestone 2 real TLS/HTTPS work.
- Removed production in-memory Keystore fallback so device crypto fails closed (`CryptoUnavailableException`), using `TestPayloadCrypto` exclusively in JVM unit tests.
- Retained encrypted receipts (with zero questions, answers, or session tokens) in `SavedReceiptEntity` for up to 7 days (`Q12`), while deleting all exam data immediately on confirmation.

---

## 8. Device and Capacity Evidence
- `(not tested)` — No physical Android devices or emulators have been attached or benchmarked yet.

---

## 9. Next Steps
1. Attach `handover.md`, `handover_android_server.md`, and `api/openapi.yaml`, and confirm `QUESTIONS.md` Q15 language/reviewer choices.
2. Push to GitHub and verify `.github/workflows/build.yml` passes CI and produces the downloadable debug APK artifact.
3. Implement Milestone 2 real HTTPS/WSS transport + SPKI certificate pinning (`Q2`, `Q3`), `GET /v1/hello` (`Q4`), and Ed25519 receipt signature verification (`Q11`), adding `INTERNET` permission in Milestone 2 only.
4. Execute physical-device verification checklist (`public/assets/aistudio/handover_android_5e0fa4f9.md` §14 items 1–10).
