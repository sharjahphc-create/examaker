# ExamMaker Student — Tier 1 & Alignment Status

**Last Updated:** 2026-12-14
**Scope:** Part A (Student Client) — OpenAPI contract `0.3.0-draft` (`api/openapi.yaml`), Tier 1 features, Room migration `v4 -> v5` with committed `5.json`, and Examaker-Server Phase 2 security hardening compatibility.

---

## 1. Build & CI Status
- **Student client (Part A) APK (`minSdk 24`, `targetSdk 36`):** Debug APK builds cleanly (`compile_applet` — **PASSED**).
- **OpenAPI Contract (`api/openapi.yaml`):** Replaced verbatim with the attached `0.3.0-draft` spec (`36,571` bytes) to match `Examaker-Server/main/api/openapi.yaml`.
- **Room Schema Export (`5.json`):** Successfully generated `app/schemas/com.example.core.data.ExamDatabase/5.json` directly from the real Room entities via `./gradlew :app:compileDebugKotlin --rerun-tasks` (identityHash `94991016bdd322a4cd7adc41150050a6`). Confirmed neither `/.gitignore` nor `/app/.gitignore` excludes `app/schemas`.
- **Local JVM + Robolectric Unit & UI Tests:** `./gradlew :app:testDebugUnitTest` (**PASSED** across all 75 tests, 0 failures, 0 errors, 0 skipped), including `ExamDatabaseMigrationTest`, `Tier1FeaturesTest`, `Phase2SecurityHardeningTest` (12 tests), and `Phase2SecurityUiTest` (1 UI test).
- **GitHub Actions CI (`.github/workflows/build.yml`):** workflow updated, awaiting a green GitHub run.
- **Live Server & Device Tests:** Tested via local `FakeExamServer` and loopback `SSLServerSocket` harnesses; pending physical-device verification against live `Examaker-Server`.

---

## 2. Completed (Implemented & Tested)

### Phase 2 Security Hardening Compatibility (Latest Update)
- **Strict Bearer Authentication:** Centralized `ClientInputValidator.buildBearerAuthorizationHeader` validating exact `Authorization: Bearer <token>` formatting (no control chars/spaces, never query-string credentials) across every authenticated HTTP route and `/v1/live` WSS upgrade.
- **Active-Only Exam Assets, Bounds & MIME Allowlist:** Gated `ExamRepository.fetchAssetBytes` and `ExamViewModel.prefetchExamAssets` strictly on `ExamStatus.ACTIVE` (`409` handling stops prefetching), bounded client IDs (`<= 64` chars) and resource/asset IDs (`<= 128` chars, safe path segments via `HttpUrl.Builder.addPathSegment`), and enforced `image/png`, `image/jpeg`, `image/webp` `Accept` and response `Content-Type`.
- **Rate-Limit (`429`) & Timeout Handling:** Unified `Retry-After` / `retryAfterMs` parsing across all endpoints in `HttpExamServerApi`, added per-endpoint cooldowns and `SAVED_ON_DEVICE` preservation on `429` in `ExamRepository` and `ExamViewModel`, and enforced TLS 1.2/1.3 `ConnectionSpec` with 15s connect / 30s read / 20s write timeouts.
- **`/v1/live` WebSocket Lifecycle & Pre-Confirm Gating:** Enforced at most 1 active `/v1/live` WebSocket (`liveSocketLock` + generation tracking), clean termination without aggressive reconnect loops on `1008`/`4401` (`callbackFlow` closes cleanly), exponential backoff + REST polling fallback on `1013`/`429`/`503`, and strict `identityConfirmed == true` gating for `/v1/messages` and `teacher.message` events.
- **TLS Certificate Validity & QR Re-Pairing:** Added `leaf.checkValidity()` alongside SPKI pinning in `SpkiCertificatePinVerifier`, surfaced `isTlsRescanRequired` across login, confirm, exam, review, heartbeat, help, and submission flows, and added live `QrScannerDialog` re-pairing (`rescanQrForCertificateRotation`) that preserves local answers and queue state.

### Contract Parity, Room Schema Export & CI Hardening
- **Synced `api/openapi.yaml` to `0.3.0-draft`:** Replaced the repo's `0.2.0-draft` copy verbatim with the attached `0.3.0-draft` student contract so Step 7 (`Check OpenAPI contract parity with server`) matches `Examaker-Server/main/api/openapi.yaml`.
- **Generated `app/schemas/com.example.core.data.ExamDatabase/5.json`:** Deleted any prior copy and regenerated `5.json` via Room/KSP (`./gradlew :app:compileDebugKotlin --rerun-tasks`) from the actual entity classes so `MigrationTestHelper` validates `MIGRATION_4_5` against the real v5 schema.
- **Verified `.gitignore`:** Confirmed neither root `.gitignore` nor `app/.gitignore` ignores `app/schemas`.
- **Updated `.github/workflows/build.yml`:** Replaced the single `"Run unit and Robolectric tests"` step with four ordered steps while keeping all other steps unchanged:
  1. `Generate Room schema files` (`./gradlew :app:compileDebugKotlin`)
  2. `Run unit and Robolectric tests` (`./gradlew :app:testDebugUnitTest`)
  3. `Upload Room schemas` (`actions/upload-artifact@v4`, `if: always()`, artifact `room-schemas`, path `app/schemas/`)
  4. `Verify Room schemas are committed` (fails with instructions to download `room-schemas` and commit `app/schemas/` if `git status --porcelain app/schemas` is non-empty)

### Task 1 — OpenAPI `0.3.0-draft` Alignment & Tier 1 Features
- **Review Before Submit & Question Flagging:**
  - Dedicated `"Review answers"` screen (`ReviewAnswersScreen`) listing every question with status `Answered`, `Not answered`, or `"Not counted"` (terminally rejected by server, never `"Saved"`). Tapping any row jumps directly to that question on `ExamScreen`.
  - `"Flag for review"` local toggle per question persisted across process death in Room and wiped upon confirmed submission.
  - Plain-language submit confirmation dialog (`formatSubmitConfirmationMessage`, e.g., `"2 questions are not answered and 1 is flagged. Submit anyway?"`) with TalkBack accessibility announcements.
- **Ask Teacher for Help:**
  - Exam menu action opening a dialog with strictly two choices (`"I need help"` and `"Technical problem"`).
  - Calls `POST /v1/help-request` with persistent UUID `requestId` for idempotent retries.
  - Handles `OPEN`, `RESOLVED`, `429` rate-limit cooldowns, and offline queueing (`PENDING_SEND`), automatically flushing when reconnected.
- **Teacher Messages:**
  - Polling `GET /v1/messages?after=lastShownSeq` with `hasMore = true` paging + WSS `/v1/live` `teacher.message` push.
  - Non-blocking dismissible banner at top of `ExamScreen` (`INFO` or `WARNING`), announced to TalkBack via live regions.
  - Dedicated `"Messages"` dialog in exam menu listing received messages.
  - **Plain-text security:** Renders message text strictly as plain text (no Linkify or HTML parsing). Wiped on submission or session end.
- **Room Migration (`v4 -> v5`):**
  - Added `QuestionFlagEntity`, `HelpRequestEntity`, `TeacherMessageEntity`, and `lastShownMessageSeq` on `active_session`.
  - Wrote explicit non-destructive `MIGRATION_4_5`, generated `5.json` schema via Room/KSP, and added `MigrationTestHelper` tests.

---

## 3. Tested vs. Not Tested

### Tested (Executed & Verified Locally)
- **Room Schema Export:** `./gradlew :app:compileDebugKotlin --rerun-tasks` — **PASSED** (generated `app/schemas/com.example.core.data.ExamDatabase/5.json`).
- **Unit & Robolectric Test Run:** `./gradlew :app:testDebugUnitTest` — **PASSED** (75/75 tests, 0 failures, 0 skipped, including `ExamDatabaseMigrationTest`, `Tier1FeaturesTest`, `Phase2SecurityHardeningTest`, and `Phase2SecurityUiTest`).
- **Build & Compilation:** `compile_applet` — **PASSED**.

### Implemented Only — NOT Yet CI / Live-Server Tested
- GitHub Actions CI green run (workflow updated, awaiting a green GitHub run).
- End-to-end HTTPS REST + WSS against a live Windows/Android exam host.

---

## 4. Files Changed
### Latest Update (Phase 2 Security Hardening Compatibility)
- `app/src/main/java/com/example/core/network/{CertificatePinVerifier,ClientInputValidator,HttpExamServerApi,RoutingExamServerApi}.kt`
- `app/src/main/java/com/example/core/model/ExamModels.kt`
- `app/src/main/java/com/example/core/data/ExamRepository.kt`
- `app/src/main/java/com/example/ui/ExamViewModel.kt`
- `app/src/main/java/com/example/ui/components/{QrScannerDialog,SecureComponents}.kt`
- `app/src/main/java/com/example/ui/screens/{ExamScreen,JoinScreen,LoginScreen,ReviewAnswersScreen}.kt`
- `app/src/main/java/com/example/MainActivity.kt`
- `app/src/main/res/values/strings.xml`
- `app/src/test/java/com/example/{Phase2SecurityHardeningTest,Phase2SecurityUiTest}.kt`
- `STATUS.md`

### Room Schema 5.json & CI Workflow
- `app/schemas/com.example.core.data.ExamDatabase/5.json` (regenerated by Room/KSP via `./gradlew :app:compileDebugKotlin --rerun-tasks`)
- `.github/workflows/build.yml` (added `Generate Room schema files`, `Upload Room schemas`, and `Verify Room schemas are committed` around `Run unit and Robolectric tests`)
- `STATUS.md`

### Prior Tier 1 Milestone Files
- `app/src/main/java/com/example/core/data/{ExamEntities,ExamDao,ExamDatabase,ExamRepository}.kt`
- `app/src/main/java/com/example/core/model/ExamModels.kt`
- `app/src/main/java/com/example/core/network/{ExamServerApi,HttpExamServerApi,RoutingExamServerApi,FakeExamServer,OpenApiDtos}.kt`
- `app/src/main/java/com/example/ui/ExamViewModel.kt`
- `app/src/main/java/com/example/ui/components/SecureComponents.kt`
- `app/src/main/java/com/example/ui/screens/{ExamScreen,ReviewAnswersScreen}.kt`
- `app/src/main/res/values/strings.xml`
- `app/src/test/java/com/example/{ExamDatabaseMigrationTest,Tier1FeaturesTest,FakeExamDao}.kt`
- `QUESTIONS.md`
