# ExamMaker Student — Alignment & Hardening Status

**Last Updated:** 2026-12-12
**Scope:** Part A (Student Client) — Contract `0.2.0-draft` alignment (`api/openapi.yaml`), explicit Room schema migrations with fail-closed recovery, BouncyCastle lightweight Ed25519 verification, and CI OpenAPI drift check. Part B (Android Host) is planned and not started.

---

## 1. Build & CI Status
- **Student client (Part A) APK (`minSdk 24`, `targetSdk 36`):** Debug APK builds cleanly (`./gradlew :app:assembleDebug` and `compile_applet` — **PASSED**).
- **Local JVM + Robolectric Unit Tests:** `./gradlew :app:testDebugUnitTest` (**48/48 tests across 9 suites — PASSED**, 0 failures, 0 errors, 0 skipped), including all 5 Room `MigrationTestHelper` & fail-closed migration tests, all 0.2.0 sequence/ack/`FORBIDDEN`/secret-redaction tests, and all 3 contract `x-test-vectors` + 4 RFC 8032 Ed25519 vectors + `encodeDefaults=false` receipt parsing test.
- **GitHub Actions CI (`.github/workflows/build.yml`):** Workflow prepared, awaiting a green GitHub run (includes OpenAPI contract parity diff step against `Examaker-Server/main/api/openapi.yaml`, which emits a `::warning::` and skips if the server spec cannot be fetched because of network issues or a private repository).
- **Live Server & Device Tests:** Not yet tested against a running Windows/Android exam host or on a physical Android device / emulator.
- **Android host (Part B):** Not started.

---

## 2. Completed (Implemented)

### Task 1 — Contract `0.2.0-draft` Alignment (`api/openapi.yaml`)
- Replaced root `openapi.yaml` (`0.1.0-draft`) with the server's exact `0.2.0-draft` contract at `api/openapi.yaml` (preserving all three `x-test-vectors`; `diff -u` against `Examaker-Server/main/api/openapi.yaml` returned 0 bytes of difference) and updated all Kotlin/documentation references.
- **Consumed-sequence semantics:** `lastAcceptedSequence` is treated as the highest sequence number consumed by the server (accepted OR terminally rejected). After any batch ack response or `GET /v1/session/state` resync, `ExamRepository` prunes every local queue event with `sequenceNumber <= lastAcceptedSequence` (`ExamDao.pruneEventsUpToSequence`).
- **Per-event ack handling:** `ExamRepository.flushQueue()` stops retrying an event on `ACCEPTED`, `REJECTED`, `LATE_REJECTED`, or `DUPLICATE`. On `DUPLICATE`, `AnswerAck.effectiveOutcome()` uses `originalStatus` (when present) as the true outcome. On `SEQUENCE_GAP`, the repository prunes any local queue events `< expectedSequence` and resends from `expectedSequence` (reconciling via `resyncAfterReconnect(flushPendingAfter = false)` if local queue starts ahead of `expectedSequence`).
- **Honest save states:** Only `ACCEPTED` (or `DUPLICATE` with `originalStatus == ACCEPTED`) may transition a question to `"Saved on server"` (`SaveState.SAVED_ON_SERVER`). `REJECTED` and `LATE_REJECTED` answers are stored as terminal status/reason on `LocalAnswerEntity` (`terminalStatus`, `terminalReason`), never shown as saved, marked with `SaveState.REJECTED` + warning icon in the question navigator, and display localized plain-language banners (`R.string.answer_late_rejected_message`, `R.string.answer_rejected_message`) without blocking subsequent answers.
- **`FORBIDDEN` (HTTP 403) handling:** Added `SessionRevokeReason.FORBIDDEN`, `StudentLoginResult.Forbidden`, and `SessionForbiddenException` across `HttpExamServerApi`, `FakeExamServer`, `ExamRepository`, and `ExamViewModel`. Handled like an unauthorized session with a clear localized message (`R.string.login_session_forbidden`), no crash, and no local answer wipe (`clearExpiredSessionTokenOnly`). `SESSION_EXPIRED` and `SESSION_REVOKED` behavior remains unchanged.
- **Extended `FakeExamServer`:** Added configurable `0.2.0-draft` failure modes (`rejectedQuestionIds`, `lateRejectedQuestionIds`, `simulateLateRejectAll`, `simulateForbiddenToken`, `getLastAcceptedSequence()`, `seedConsumedSequenceForTest()`, `seedEventOutcomeForTest()`) reproducing terminal rejection consuming sequence numbers, `DUPLICATE` with `originalStatus`, `SEQUENCE_GAP` with `expectedSequence`, and HTTP `403 FORBIDDEN`.
- **Log secret hygiene:** Hardened `SafeLogger.redact` to scrub `Bearer` tokens, `Authorization` headers, `pin`, `token`, `sessionToken`, `password`, `secret`, and `privateKey`. Verified no direct `android.util.Log` calls exist outside `SafeLogger`.

### Task 2 — Explicit Room Migrations & Fail-Closed Recovery (DB v1 -> v4)
- Removed `fallbackToDestructiveMigration(dropAllTables = true)` from `ExamDatabase` (0 occurrences remaining in the repository).
- Enabled `exportSchema = true`, configured KSP `room.schemaLocation = "$projectDir/schemas"`, and committed exported schema JSONs for versions `1`, `2`, `3`, and `4` under `app/schemas/com.example.core.data.ExamDatabase/`.
- Implemented explicit `Migration` objects: `MIGRATION_1_2` (`saved_receipts`), `MIGRATION_2_3` (`queued_lifecycle_events`), and `MIGRATION_3_4` (`ALTER TABLE local_answers ADD COLUMN terminalStatus TEXT; ADD COLUMN terminalReason TEXT`).
- Implemented fail-closed startup verification (`ExamDatabase.openAndVerify()`) returning `DatabaseOpenResult.MigrationFailed` without deleting or overwriting the database file if a migration path is missing or fails.
- Added `DatabaseRecoveryScreen` (`ExamRoute.DATABASE_RECOVERY`) displaying a plain-language error card plus a separate, explicitly confirmed `"Erase local exam data"` action (`ExamDatabase.eraseLocalDatabaseExplicitly()`).

### Task 3 — BouncyCastle Lightweight Ed25519 Verification
- Added `org.bouncycastle:bcprov-jdk18on:1.78.1` (`libs.bouncycastle.bcprov`) and replaced hand-written Ed25519 verification in `Ed25519Verifier` with BouncyCastle's lightweight API (`Ed25519PublicKeyParameters`, `Ed25519Signer`), with **no** `Security.addProvider(...)` / JCA provider registration.
- Kept `ReceiptSignatureVerifier` canonical 7-line `exammaker-receipt-v1` signing string logic unchanged.
- Moved the previous pure-Kotlin implementation to test-only `ReferenceEd25519Verifier.kt` for independent cross-checking in unit tests.
- **Debug APK Size Delta (`minSdk = 24`, `app/build/outputs/apk/debug/app-debug.apk`):**
  - Baseline before `bcprov-jdk18on:1.78.1`: `22,741,913` bytes (`21.69 MB`)
  - After adding `bcprov-jdk18on:1.78.1` (before debug-only schema assets): `25,990,723` bytes (`24.79 MB`) — delta `+3,248,810` bytes (`+3.10 MB`, `+14.29%`)
  - Final debug APK (including `6,962` bytes compressed debug-only Room schema assets for Robolectric `MigrationTestHelper`; excluded from release builds): `25,997,685` bytes (`24.79 MB`) — total debug delta `+3,255,772` bytes (`+3.10 MB`, `+14.32%`).

### Task 4 — CI Workflow (`.github/workflows/build.yml`)
- Preserved existing throwaway `debug.keystore` generation, JDK 17 setup, `:app:testDebugUnitTest`, `:app:assembleDebug`, and artifact upload (no secrets or release signing).
- Added `Check OpenAPI contract parity with server` step fetching `https://raw.githubusercontent.com/sharjahphc-create/Examaker-Server/main/api/openapi.yaml` and running `diff -u api/openapi.yaml /tmp/server-openapi.yaml` (fails CI on contract drift; emits `::warning::` and skips if unreachable or private).

---

## 3. Tested vs. Not Tested

### Tested (Executed & Verified Locally)
- **Build & Compilation:** `compile_applet` and `./gradlew :app:assembleDebug` — **PASSED** (`minSdk 24`).
- **Contract Parity Check:** `curl -fsSL https://raw.githubusercontent.com/sharjahphc-create/Examaker-Server/main/api/openapi.yaml -o /tmp/server-openapi.yaml && diff -u api/openapi.yaml /tmp/server-openapi.yaml` — **PASSED (0 diff)**.
- **Full Unit + Robolectric Test Run:**
  - Command: `./gradlew :app:testDebugUnitTest :app:assembleDebug`
  - Result: **PASSED (48/48 tests across 9 suites, 0 failures, 0 errors, 0 skipped)**:
    - `AnswerQueueAndSyncTest` (**22/22 PASSED**): offline queue ordering, duplicate ack idempotency, process restart recovery, Q4 version bounds, Q5 `"Not me"` lock, Q8 heartbeat/backoff, fail-closed Keystore, `401` preservation, `acceptedAnswers` resume, lifecycle queue + `durationMs`, `429` `retryAfterMs`, payload limits, **plus 0.2.0 tests**: rejected event followed by valid event in same batch and next batch without stalling, `LATE_REJECTED` never shown as saved and not blocking later answers, `DUPLICATE` of a rejected event preserving `originalStatus`, `SEQUENCE_GAP` resuming from `expectedSequence`, queue pruning by `lastAcceptedSequence`, `FORBIDDEN` (403) handling preserving local answers/queue, and `SafeLogger` secret redaction.
    - `ExamDatabaseMigrationTest` (**5/5 PASSED**): Robolectric + `MigrationTestHelper` verifying `1->2`, `2->3`, `3->4`, full `1->4` chain opening cleanly via `ExamDatabase` DAO, and unknown schema version (`99`) failing closed (`DatabaseOpenResult.MigrationFailed`) without wiping existing local SQLite rows.
    - `OpenApiContractAndCryptoTest` (**7/7 PASSED**): all 3 `api/openapi.yaml` `x-test-vectors` (`verificationCode == "CZPR-PZS3"`, `answersHash`, `Ed25519` receipt verification + tampering), RFC 8032 Section 7.1 vectors (`TEST 1`, `TEST 2`, `TEST 3`, `TEST SHA(abc)`) cross-checked against `ReferenceEd25519Verifier` + tampered inputs, wrong-length/malformed key & signature inputs returning `false` without crashing, no JCA provider mutation by `Ed25519Verifier`, SPKI pin normalization/mismatch, and `HttpExamServerApi` verifying server receipt JSON when default `receiptVersion`/`signatureAlgorithm` are omitted.
    - `QrAndClockUnitTest` (**5/5 PASSED**), `SubmissionStateMachineTest` (**5/5 PASSED**), `SaveStateTransitionsTest` (**1/1 PASSED**), `ExamDatabaseRobolectricTest` (**1/1 PASSED**), `ExampleRobolectricTest` (**1/1 PASSED**), `ExampleUnitTest` (**1/1 PASSED**).

### Implemented Only — NOT Yet CI / Live-Server / Device Tested
- **GitHub Actions CI:** Workflow prepared, awaiting a green GitHub run reported by the repository owner.
- End-to-end HTTPS REST + WSS + TLS SPKI handshake against a live Windows or Android exam host server implementing `api/openapi.yaml` (`0.2.0-draft`).
- Question/option image asset rendering (`BitmapFactory`) from live `/v1/assets/{assetId}` binary responses.
- Physical-device `AndroidKeyStore`, live CameraX QR scanning, OS-level `FLAG_SECURE`, TalkBack, `2.0x` font scaling, RTL/non-English layouts, and Compose UI tests (`createComposeRule`).

---

## 4. Not Completed (Planned Next / Deferred)
- Green GitHub Actions run on `.github/workflows/build.yml`.
- Live end-to-end integration test against the Windows exam server host once available.
- Resolving remaining open items in `QUESTIONS.md` (`isPracticeMode` contract field, `ACCOUNT_LOCKED` status code, LAN IP SAN policy, `Receipt` display metadata, and `Q15` target languages).
- `values-*/strings.xml` translations and physical-device execution of `handover_android_5e0fa4f9.md` Section 14 scenarios 1–10.
- Part B (Android server host, Tasks A2–A7).

---

## 5. Files Changed in This Alignment & Hardening Milestone
- **Contract & CI:** `api/openapi.yaml` (added exact `0.2.0-draft`; deleted root `openapi.yaml`), `.github/workflows/build.yml`
- **Build & Dependencies:** `gradle/libs.versions.toml`, `app/build.gradle.kts` (added `org.bouncycastle:bcprov-jdk18on:1.78.1` and `androidx.room:room-testing:2.7.0`, enabled KSP `room.schemaLocation`, attached debug-only schema assets for Robolectric `MigrationTestHelper`)
- **Committed Room Schemas:** `app/schemas/com.example.core.data.ExamDatabase/{1,2,3,4}.json`
- **Production Kotlin & Resources:**
  - `app/src/main/java/com/example/MainActivity.kt`
  - `app/src/main/java/com/example/core/model/{ExamModels,CanonicalAnswerHash}.kt`
  - `app/src/main/java/com/example/core/network/{ExamServerApi,OpenApiDtos,HttpExamServerApi,RoutingExamServerApi,FakeExamServer}.kt`
  - `app/src/main/java/com/example/core/data/{ExamEntities,ExamDao,ExamDatabase,ExamRepository}.kt`
  - `app/src/main/java/com/example/core/security/{Ed25519Verifier,SafeLogger}.kt`
  - `app/src/main/java/com/example/ui/ExamViewModel.kt`
  - `app/src/main/java/com/example/ui/components/SecureComponents.kt`
  - `app/src/main/java/com/example/ui/screens/{ExamScreen,DatabaseRecoveryScreen}.kt`
  - `app/src/main/res/values/strings.xml`
- **Unit & Migration Tests:**
  - `app/src/test/java/com/example/{AnswerQueueAndSyncTest,ExamDatabaseMigrationTest,FakeExamDao,OpenApiContractAndCryptoTest,ReferenceEd25519Verifier}.kt`
- **Docs:** `STATUS.md`, `QUESTIONS.md`, `public/assets/aistudio/handover_android_5e0fa4f9.md`

---

## 6. Known Issues & Decisions Made
- **Known issues:**
  - Adding `org.bouncycastle:bcprov-jdk18on:1.78.1` increases the unminified debug APK by `+3.10 MB` (`+3,248,810` bytes). Release minification (R8) is not yet enabled on `release` buildType and will strip unused BouncyCastle packages when configured for release.
  - `ExamDatabase` schema JSONs (`1.json`–`4.json`) are attached to `sourceSets.getByName("debug").assets` so Robolectric `MigrationTestHelper` can load them via `InstrumentationRegistry` during `:app:testDebugUnitTest`; they are NOT packaged into `release` builds.
  - Open contract/translation items remain tracked in `QUESTIONS.md` (`isPracticeMode`, `Q15` languages, etc.).
- **Decisions made:**
  - Treated `api/openapi.yaml` (`0.2.0-draft`) as read-only source of truth; did not modify it.
  - Used BouncyCastle lightweight API (`Ed25519Signer` / `Ed25519PublicKeyParameters`) directly rather than registering a global JCA `BouncyCastleProvider`, avoiding Android JCA conflicts across API 24–36.
  - Made Room migration failure strictly fail-closed (`DatabaseRecoveryScreen`) with a two-step user confirmation before erasing local exam data, preventing silent loss of unsent answers or saved receipts.

---

## 7. Next Steps
1. Push changes and verify a green GitHub Actions run on `.github/workflows/build.yml` (including the OpenAPI drift check, 47 unit/migration tests, and debug APK upload).
2. Connect the built APK to a running Windows exam server implementing `api/openapi.yaml` (`0.2.0-draft`) to verify TLS SPKI pinning, `Q3` manual verification, `POST /v1/answers` (`ACCEPTED`/`LATE_REJECTED`/`DUPLICATE`/`SEQUENCE_GAP`), `WSS /v1/live`, `/v1/assets/{assetId}`, and Ed25519 receipts end-to-end.
3. Resolve the open questions in `QUESTIONS.md` (`isPracticeMode`, `Q15` languages) and execute the Section 14 hardware checklist (`handover_android_5e0fa4f9.md`).
