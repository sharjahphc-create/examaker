# ExamMaker Student — Milestone 2 Server Connectivity Status

**Last Updated:** 2026-12-12
**Scope:** Part A (Student Client) — Milestone 1 (`FakeExamServer` simulator) + Milestone 2 OpenAPI `0.1.0-draft` real HTTPS REST + WSS connectivity, TLS 1.2+ SPKI pinning, and Ed25519 receipt verification. Part B (Android Host) is planned and not started.

---

## 1. Build Status
- **Student client (Part A):** Debug APK builds cleanly (`compile_applet` — **PASSED**).
- **Pure JVM Unit Tests:** `./gradlew :app:testDebugUnitTest` pure JVM suites (**25/25 tests across 6 suites — PASSED**, including all 3 `openapi.yaml` `x-test-vectors`).
- **Robolectric Tests (Offline Sandbox):** `ExamDatabaseRobolectricTest` and `ExampleRobolectricTest` could not run in this offline sandbox because `MavenArtifactFetcher` requires network access to resolve `android-all` SDK jars (both previously passed 2/2 when Maven was reachable and run in online GitHub Actions CI via `.github/workflows/build.yml`).
- **Live Server & Device Tests:** Not yet tested against a running Windows/Android exam host or on a physical Android device / emulator.
- **Android host (Part B):** Not started.

---

## 2. Completed (Implemented)

### OpenAPI `0.1.0-draft` HTTPS REST & WSS Client (`HttpExamServerApi`, `RoutingExamServerApi`)
- Added `OkHttp 4.10.0` (`libs.okhttp`) and `android.permission.INTERNET` (`DECISIONS.md` §6.7 — Milestone 2 only).
- Implemented `HttpExamServerApi` behind `ExamServerApi` plus `RoutingExamServerApi` so users can toggle between **Classroom server (HTTPS)** (default on `JoinScreen`) and **Offline simulator** (`FakeExamServer`), preserving backend choice across process kill/restart:
  - `GET /v1/hello` integer API compatibility negotiation (`CLIENT_API_VERSION >= minClientApiVersion && apiVersion >= MIN_SERVER_API_VERSION`) and `429 Retry-After` / `retryAfterMs` rate-limit handling.
  - `POST /v1/login` with `Authorization: Bearer` tokens never placed in URLs or logs, handling `200`, `401`/`403` (`INVALID_CREDENTIALS`, `ACCOUNT_LOCKED`), `409` (`SESSION_EXISTS`), `426` (`UNSUPPORTED_CLIENT_VERSION`), and `429` (`RATE_LIMITED`).
  - `POST /v1/session/confirm` and `POST /v1/session/not-me`, `GET /v1/session/state`, `GET /v1/exam`, and `GET /v1/assets/{assetId}` (image prefetching and rendering inside `ExamScreen` questions and options, plus `exam.instructions` display and `ExamStatus.NOT_STARTED` waiting UI).
  - `POST /v1/answers` batching (up to 50 events/request, canonical OpenAPI `AnswerPayload` JSON with `type`/`selected`/`value`/`text`/`cleared`), handling `ACCEPTED`, `DUPLICATE`, `SEQUENCE_GAP` (reconciling via `resyncAfterReconnect(flushPendingAfter = false)` without `flushMutex` deadlock), `REJECTED`, and `LATE_REJECTED`.
  - `POST /v1/heartbeat` and `WSS GET /v1/live` (`observeLiveEvents`) carrying `Authorization: Bearer <token>` exclusively in the upgrade header with 1s–30s ±20% jittered reconnect backoff and `exam.status`, `time.sync`, and `session.revoked` handling (`EXAM_ENDED` auto-finalizes; `TEACHER_RESET`/`REPLACED`/`NOT_ME` preserve local answers while prompting re-sign-in).
  - `POST /v1/submission` and `GET /v1/submission` with idempotency keys, handling `401` expiry without wiping local answers (`clearExpiredSessionTokenOnly`).
  - `POST /v1/lifecycle-events` supporting `APP_BACKGROUNDED`, `APP_FOREGROUNDED`, `SCREEN_PROTECTION_UNAVAILABLE`, `LOW_BATTERY`, and `LOW_STORAGE`.

### Cryptography & Pinning (`SpkiCertificatePinVerifier`, `Ed25519Verifier`, `CanonicalAnswerHash`)
- **`SpkiCertificatePinVerifier`:** Real TLS 1.2+ `X509TrustManager` hashing the leaf certificate's X.509 `publicKey.encoded` (SPKI) SHA-256 hex digest, pinning typed-address connections to the captured SPKI after `Q3` verification confirmation, failing closed (`CertificatePinMismatchException`) on mismatch, and supporting pinned LAN IP `HostnameVerifier`. (`TodoStubCertificatePinVerifier` retained strictly for `FakeExamServer`.)
- **`Ed25519Verifier` & `ReceiptSignatureVerifier`:** Pure Kotlin RFC 8032 Ed25519 verification + Base64url no-padding decoder (compatible with `minSdk = 24` through 36 and JVM tests). Live receipts verify the exact 7-line UTF-8 `exammaker-receipt-v1` signature against `receiptPublicKey` (`ReceiptVerificationStatus.VERIFIED_ED25519`), while failed signatures stay in `SUBMISSION_PENDING` without deleting local exam data. Simulator receipts remain clearly marked `UNVERIFIED_SIMULATOR`.
- **`CanonicalAnswerHash`:** Deterministic alphabetical-key wire JSON (`SINGLE_CHOICE`, `MULTIPLE_SELECT`, `TRUE_FALSE`, `SHORT_ANSWER`, `cleared`) and `<questionId>\t<canonicalJson>\n` SHA-256 computation (`computeAnswersSha256Hex`).

---

## 3. Tested vs. Not Tested

### Tested (Verified)
- **Compilation:** `compile_applet` — **PASSED**.
- **Pure JVM Unit Tests:**
  - Command: `./gradlew :app:testDebugUnitTest --tests "com.example.ExampleUnitTest" --tests "com.example.QrAndClockUnitTest" --tests "com.example.AnswerQueueAndSyncTest" --tests "com.example.SubmissionStateMachineTest" --tests "com.example.SaveStateTransitionsTest" --tests "com.example.OpenApiContractAndCryptoTest"`
  - Result: **PASSED (25/25 tests across 6 suites, 0 failures, 0 errors, 0 skipped)**:
    - `OpenApiContractAndCryptoTest` (4 tests): reproduces all 3 `openapi.yaml` `x-test-vectors` (`verificationCode == "CZPR-PZS3"`, `answersHash == "bd67a918c3bcea577b42da08ea5c096d51d7f1394aec5fc04589b0a7e0be3b49"` with cleared question omitted, `Ed25519` positive + tampered signature/timestamp/hash/key negative checks), plus `SpkiCertificatePinVerifier` `SHA256:` normalization & mismatch rejection.
    - `AnswerQueueAndSyncTest` (10 tests): includes `SEQUENCE_GAP` + `highestSequenceAcked` reconciliation and `401` session expiration preserving local answers alongside Milestone 1 queue/restart/version/not-me/heartbeat/backoff/fail-closed-Keystore tests.
    - `SubmissionStateMachineTest` (4 tests): includes `SubmissionResult.VerificationFailed` keeping `SUBMISSION_PENDING` without wiping Room exam data alongside drop/pending/confirm/wipe/retention/server-finalized/idempotency tests.
    - `QrAndClockUnitTest` (5 tests), `SaveStateTransitionsTest` (1 test), `ExampleUnitTest` (1 test).

### Blocked Offline in This Container (Verified Earlier / CI Ready)
- `ExamDatabaseRobolectricTest` & `ExampleRobolectricTest`: Failed offline here at `MavenArtifactFetcher.java:129` (`IOException` fetching `android-all`). Both run in online GitHub Actions CI (`build.yml`).

### Implemented Only — NOT Yet Integration / Live-Server / Device Tested
- End-to-end REST + WSS + TLS handshake against a live Windows or Android exam host server.
- Question/option image asset rendering (`BitmapFactory`) from real `/v1/assets/{assetId}` binary responses.
- Physical-device `KeystoreCryptoManager`, live CameraX QR scan, OS-level `FLAG_SECURE`, TalkBack, `2.0x` font scaling, RTL/non-English layouts, and Compose UI tests (`createComposeRule`).

---

## 4. Not Completed (Planned Next / Deferred)
- Live end-to-end integration test against the Windows exam server host once available.
- Resolving `QUESTIONS.md` items (including `isPracticeMode` OpenAPI field, `NOT_STARTED` / `LATE_REJECTED` server semantics, LAN IP SAN policy, and `Q15` target languages).
- `values-*/strings.xml` translations and physical-device execution of `handover_android_5e0fa4f9.md` Section 14 scenarios 1–10.
- Part B (Android server host, Tasks A2–A7).

---

## 5. Files Changed in This Milestone 2 Pass
- `app/build.gradle.kts`, `app/src/main/AndroidManifest.xml`, `app/src/main/res/values/strings.xml`
- `app/src/main/java/com/example/MainActivity.kt`
- `app/src/main/java/com/example/core/model/{ExamModels,CanonicalAnswerHash}.kt`
- `app/src/main/java/com/example/core/security/Ed25519Verifier.kt`
- `app/src/main/java/com/example/core/network/{CertificatePinVerifier,ExamServerApi,OpenApiDtos,HttpExamServerApi,RoutingExamServerApi,FakeExamServer}.kt`
- `app/src/main/java/com/example/core/time/ServerClock.kt`
- `app/src/main/java/com/example/core/data/ExamRepository.kt`
- `app/src/main/java/com/example/ui/ExamViewModel.kt`
- `app/src/main/java/com/example/ui/components/QrScannerDialog.kt`
- `app/src/main/java/com/example/ui/screens/{JoinScreen,LoginScreen,ExamScreen}.kt`
- `app/src/test/java/com/example/{OpenApiContractAndCryptoTest,AnswerQueueAndSyncTest,SubmissionStateMachineTest}.kt`
- `QUESTIONS.md`, `STATUS.md`, `public/assets/aistudio/handover_android_5e0fa4f9.md`

---

## 6. Next Steps
1. Run `.github/workflows/build.yml` in GitHub Actions to verify full online `:app:testDebugUnitTest` (including Room Robolectric) + `:app:assembleDebug` APK artifact.
2. Connect the built APK to a running Windows exam server implementing `openapi.yaml` (`0.1.0-draft`) to verify TLS SPKI pinning, `Q3` manual verification, `POST /v1/answers`, `WSS /v1/live`, `/v1/assets/{assetId}`, and Ed25519 receipts end-to-end.
3. Resolve the OpenAPI & translation questions logged in `QUESTIONS.md` and execute the Section 14 hardware checklist (`handover_android_5e0fa4f9.md`).
