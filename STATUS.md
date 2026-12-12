# ExamMaker Student — Milestone 1 Status

**Last Updated:** 2026-12-12
**Scope:** Part A (Student Client), Tasks A1 (partial — against in-app `FakeExamServer`, no real LAN server yet). Part B (Android Host) is planned and not started.

---

## 1. Build Status
- **Student client (Part A):** Debug build compiles cleanly (`compile_applet` passed). Pure JVM unit tests (11/11) pass. Full `./gradlew :app:testDebugUnitTest` fails in this offline container on `ExampleRobolectricTest` because Robolectric's `MavenArtifactFetcher` attempts an outbound HTTP request. No physical-device or emulator tests have been executed yet.
- **Android host (Part B):** Not started (planned after Windows host passes its acceptance tests).

---

## 2. Completed (Implemented)

### App Setup, Security & Adaptive Icon
- Updated app name to `ExamMaker Student` in `app/src/main/res/values/strings.xml`, `settings.gradle.kts`, and `metadata.json`.
- Set unique `applicationId` (`com.aistudio.exammakerstudent.qrzxkm`) while keeping `namespace = "com.example"`.
- Configured custom adaptive launcher icon (`ic_launcher_background.xml`, `ic_launcher_foreground.xml`, and density PNGs in `mipmap-*`).
- Bundled local fonts (`Plus Jakarta Sans`, `Inter`, `JetBrains Mono`) and built light/dark Material 3 `ExamMakerTheme` with semantic save-state colors.
- Disabled Android cloud backup and device transfer (`android:allowBackup="false"`, `backup_rules.xml`, `data_extraction_rules.xml`) so exam payloads do not leak off-device.
- Implemented `FLAG_SECURE` window protection in `MainActivity` (applied before sensitive screens render and re-verified in `onResume`) plus `ApplySecureDialogFlag` / `SecureAlertDialog` for exam dialogs (`Review`, `Sync Details`, `Submission Pending`, `Privacy Notice`, `Simulator Controls`).
- Added `SafeLogger` to redact PINs and tokens; client never logs PINs or session tokens and contains zero answer keys or grading logic.

### Join, Login, and Identity Confirmation
- Implemented `QrPayloadParser` supporting `exammaker://join?...` URI and JSON payloads, plus manual host/port/join-code validation.
- Implemented `QrScannerDialog` using CameraX (`PreviewView` + `ImageAnalysis`) and ZXing (`com.google.zxing:core`) with runtime `CAMERA` permission requested only when opening the scanner, plus a sample classroom QR loader and manual fallback.
- Defined `CertificatePinVerifier` interface and `TodoStubCertificatePinVerifier` (explicitly marked `TODO` for Milestone 2 real TLS pinning) with mismatch refusal (`"This is not the expected exam server. Ask your teacher."`).
- Implemented server API version compatibility check (`"Please update ExamMaker before joining."`), typed-address short verification code confirmation dialog, and first-exam privacy notice (`NoticePreferences` via DataStore).
- Implemented `LoginScreen` (`student_id` + `PIN`) and `ConfirmIdentityScreen` (`"Hi <name>, is this you?"` with `Yes, continue to exam` and `Not me`, which alerts `FakeExamServer`).

### Exam, Local-First Storage, Sync Engine, and Submission
- Built Room persistence (`ExamDatabase`, `ExamDao`, `ExamEntities.kt`) with `KeystoreCryptoManager` (`AndroidKeyStore` AES-256-GCM on device; ephemeral AES key fallback in JVM unit tests).
- Transactional local-first answer saving (`saveAnswerAndEnqueueEvent`) writes `LocalAnswerEntity` + `QueuedEventEntity` (`eventId`, `examId`, `sessionId`, `questionId`, `payloadJson`, monotonic `sequenceNumber`, `clientTimestampMs`, `schemaVersion`) before attempting network sync.
- Built `ExamRepository` sync engine:
  - Strict ascending `sequenceNumber` queue flushing
  - Idempotent retries reusing the same `eventId`
  - Exponential backoff (`computeBackoffMs`)
  - Heartbeat loop and reconnect resync (`resyncAfterReconnect`)
  - Recovery of session, clock offset, and unacknowledged events after process kill / restart (`restoreSessionIfPresent`)
- Built `ServerClock` anchored to server timestamps and monotonic `SystemClock.elapsedRealtime()`, honoring server `ACTIVE`, `PAUSED`, `ENDED`, and time extensions.
- Built `ExamScreen` supporting `SINGLE_CHOICE`, `MULTIPLE_SELECT`, `TRUE_FALSE`, and `SHORT_ANSWER` questions, all 7 visible save states (`Saved on device`, `Syncing`, `Saved on server`, `Not connected`, `Submitting`, `Submission pending`, `Submitted`), low battery/storage warnings (`DeviceCareMonitor`), and observable lifecycle events (`APP_BACKGROUNDED`, `APP_FOREGROUNDED`, `SCREEN_PROTECTION_UNAVAILABLE`).
- Built `SubmissionStateMachine` with durable `idempotencyKey`, `SUBMISSION_PENDING` state on network drops (never showing `Submitted` without a signed receipt), `ReceiptScreen` with zero-permission receipt file export (`CreateDocument`), and immediate Room cleanup (`wipeExamDataAfterSubmission`) upon confirmed receipt.
- Built `FakeExamServer` and in-app `SimulatorControlsDialog` for testing delays, disconnects, submit drops, duplicate acks, certificate mismatch, version mismatch, `FLAG_SECURE` failure simulation, pause/extend/end, and practice mode.

---

## 3. Tested vs. Not Tested

### Tested (Verified)
- **Compilation:** `compile_applet` — **PASSED**.
- **Pure JVM Unit Tests (11 tests across 5 classes):**
  - Command: `./gradlew :app:testDebugUnitTest --tests "com.example.ExampleUnitTest" --tests "com.example.QrAndClockUnitTest" --tests "com.example.AnswerQueueAndSyncTest" --tests "com.example.SubmissionStateMachineTest" --tests "com.example.SaveStateTransitionsTest"`
  - Result: **PASSED** (`BUILD SUCCESSFUL`).
  - Covered:
    - `AnswerQueueAndSyncTest` (with `FakeExamDao` + `FakeExamServer`): offline local-first saving, ascending sequence ordering, reconnect flush, duplicate retry idempotency, and restart recovery.
    - `SubmissionStateMachineTest` (with `FakeExamDao` + `FakeExamServer`): `SUBMISSION_PENDING` on network drop, `idempotencyKey` reuse on retry, `SUBMITTED` only after signed receipt, and local wipe after confirmation.
    - `SaveStateTransitionsTest` (with `FakeExamDao` + `FakeExamServer`): transitions across `SAVED_ON_SERVER`, `SAVED_ON_DEVICE`, `NOT_CONNECTED`, `SYNCING`, `SUBMITTING`, `SUBMISSION_PENDING`, and `SUBMITTED`.
    - `QrAndClockUnitTest`: QR URI/JSON parsing, manual validation, stub certificate mismatch check, monotonic `ServerClock` immunity to wall-clock tampering, pause, and server end.

### Implemented Only — NOT Yet Device/UI/Integration Tested
- Real Room SQLite persistence on an Android device/emulator (tested via `FakeExamDao` in JVM tests only; `ExampleRobolectricTest` failed in this offline container at `MavenArtifactFetcher.java:129`).
- `KeystoreCryptoManager` real `AndroidKeyStore` hardware key generation/decryption on an Android device (JVM unit tests used `TestPassThroughCrypto`).
- Live CameraX + ZXing QR scanning on a physical camera.
- `FLAG_SECURE` screenshot/screen-recording/recent-apps blocking on physical devices, across rotation, dialogs, and split-screen.
- TalkBack screen reader traversal, large font scaling (`2.0x`), and non-default locale translations on an Android device.
- App kill/restart persistence against real SQLite (`exammaker_student.db`).

---

## 4. Not Completed (Merely Planned / Future Milestones)

- Real TLS X.509 certificate pinning (`CertificatePinVerifier` over OkHttp/TLS sockets) against the real Windows/Android host server.
- Real HTTP/WebSocket transport client replacing `FakeExamServer`.
- Real cryptographic signature verification of `SubmissionReceipt` using the teacher/server public key.
- Additional translations (`values-ar/`, etc.) beyond base English `strings.xml`.
- Full automated Compose UI tests (`createComposeRule`) and physical-device/emulator test plan execution (`public/assets/aistudio/handover_android_5e0fa4f9.md` §14 scenarios 1–10).
- Part B (Android server host, Tasks A2–A7) — out of scope for this milestone.

---

## 5. Files Changed

- `metadata.json`
- `settings.gradle.kts`
- `gradle/libs.versions.toml`
- `app/build.gradle.kts`
- `app/src/main/AndroidManifest.xml`
- `app/src/main/res/values/strings.xml`
- `app/src/main/res/drawable/ic_launcher_background.xml`
- `app/src/main/res/drawable/ic_launcher_foreground.xml`
- `app/src/main/res/mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher{,_round}.png` (replaced default `.webp` icons)
- `app/src/main/res/font/{plus_jakarta_sans,inter,jetbrains_mono}.ttf`
- `app/src/main/res/xml/backup_rules.xml`
- `app/src/main/res/xml/data_extraction_rules.xml`
- `app/src/main/java/com/example/MainActivity.kt`
- `app/src/main/java/com/example/ui/theme/{Color,Type,Theme}.kt`
- `app/src/main/java/com/example/core/model/{ExamModels,JsonSerialization}.kt`
- `app/src/main/java/com/example/core/network/{CertificatePinVerifier,QrPayloadParser,ExamServerApi,FakeExamServer}.kt`
- `app/src/main/java/com/example/core/security/{KeystoreCryptoManager,SafeLogger}.kt`
- `app/src/main/java/com/example/core/data/{ExamEntities,ExamDao,ExamDatabase,ExamRepository,DeviceCareMonitor,NoticePreferences}.kt`
- `app/src/main/java/com/example/core/time/ServerClock.kt`
- `app/src/main/java/com/example/ui/ExamViewModel.kt`
- `app/src/main/java/com/example/ui/components/{SecureComponents,QrScannerDialog}.kt`
- `app/src/main/java/com/example/ui/screens/{JoinScreen,LoginScreen,ExamScreen,ReceiptScreen}.kt`
- `app/src/test/java/com/example/{ExampleRobolectricTest,FakeExamDao,QrAndClockUnitTest,AnswerQueueAndSyncTest,SubmissionStateMachineTest,SaveStateTransitionsTest}.kt`
- `public/assets/aistudio/handover_android_5e0fa4f9.md`
- `STATUS.md`, `QUESTIONS.md`

---

## 6. Known Issues & Security Notes

- **Robolectric offline failure:** Running `./gradlew :app:testDebugUnitTest` without `--tests` filters fails `ExampleRobolectricTest` in this offline container (`MavenArtifactFetcher.java:129` `IOException`) because Robolectric attempts an outbound HTTP check.
- **Stub certificate pinning:** `TodoStubCertificatePinVerifier` only compares fingerprint strings passed via `ExamServerApi`; it does NOT perform real X.509 TLS socket pinning yet.
- **Stub receipt signature:** `FakeExamServer` generates a SHA-256 hash string; the client does not yet verify an asymmetric server signature because key distribution is undefined (`QUESTIONS.md`).
- **Session token recovery across app kill:** `SessionStateEntity` persists the encrypted `sessionToken` in Room until confirmed submission so process kill can resume and flush pending answers without re-entering a PIN. Confirm whether server-side session re-auth is preferred (`QUESTIONS.md`).
- **Window protection caveats:** `FLAG_SECURE` is active on sensitive screens and exam dialogs and blocks rendering if unavailable, but as noted in `handover_android_5e0fa4f9.md` §17, it cannot stop external photographs or rooted-device bypasses.
- **Missing shared handover:** `handover.md` (the shared engine specification) was not attached in the workspace; shared protocol items remain open in `QUESTIONS.md`.

---

## 7. Decisions Made

- Used pure JVM `FakeExamDao` for repository state-machine unit tests so queue ordering, retry idempotency, and save-state transitions run fast and deterministically even offline.
- Used `SystemClock.elapsedRealtime()` anchored to server timestamps in `ServerClock` so manual device clock changes cannot alter the exam countdown.
- Cleared Room exam data (`wipeExamDataAfterSubmission()`) immediately upon receiving the signed `SubmissionReceipt`, keeping the receipt only in memory on `ReceiptScreen` (with optional user export via Android's zero-permission `CreateDocument`).

---

## 8. Device and Capacity Evidence

- `(not tested)` — No physical Android devices or emulators were attached or benchmarked during Milestone 1.

---

## 9. Next Steps

1. Attach or review `handover.md` and answer all open items in `QUESTIONS.md`.
2. Run `./gradlew :app:testDebugUnitTest` in an online CI environment (e.g., GitHub Actions) to verify `ExampleRobolectricTest` and add Room DAO tests against real SQLite.
3. Implement Milestone 2 real TLS `CertificatePinVerifier` (`OkHttp` / custom `X509TrustManager`) and real LAN REST/WebSocket `ExamServerApi` client.
4. Execute physical-device verification checklist (`public/assets/aistudio/handover_android_5e0fa4f9.md` §14 items 1–10) for `FLAG_SECURE`, CameraX QR scanning, TalkBack, font scaling, and process kill.
