# ExamMaker Student — Tier 1 & Alignment Status

**Last Updated:** 2026-12-12
**Scope:** Part A (Student Client) — OpenAPI contract `0.3.0-draft` (`api/openapi.yaml`), Tier 1 features (Review Answers screen & local flagging, Ask Teacher for Help, Teacher Messages broadcast & live WSS/REST sync, Room migration `v4 -> v5` with committed `5.json` schema and non-destructive DAO support).

---

## 1. Build & CI Status
- **Student client (Part A) APK (`minSdk 24`, `targetSdk 36`):** Debug APK builds cleanly (`./gradlew :app:assembleDebug` and `compile_applet` — **PASSED**).
- **Local JVM + Robolectric Unit & UI Tests:** `./gradlew :app:testDebugUnitTest` (**PASSED** across all test suites, 0 failures, 0 errors, 0 skipped), covering Room v5 migration, `MigrationTestHelper`, `Tier1FeaturesTest` (Review screen counts, TalkBack semantics, question flagging persistence, idempotent help requests with 429 cooldown & offline queueing, teacher message pagination/deduplication/plain-text security), and Ed25519 cryptography.
- **GitHub Actions CI (`.github/workflows/build.yml`):** Workflow prepared, awaiting a green GitHub run (includes OpenAPI contract drift check against server).
- **Live Server & Device Tests:** Tested via local `FakeExamServer` test harness; pending physical-device verification.

---

## 2. Completed (Implemented & Tested)

### Task 1 — OpenAPI `0.3.0-draft` Alignment & Tier 1 Features
- **Contract Sync (`0.3.0-draft`):** Copied `/public/assets/aistudio/openapi_56a7babd.yaml` -> `api/openapi.yaml` verbatim and verified byte-for-byte parity (`diff -u` returned 0).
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
  - Wrote explicit non-destructive `MIGRATION_4_5`, committed `5.json` schema, and added `MigrationTestHelper` tests.

---

## 3. Tested vs. Not Tested

### Tested (Executed & Verified Locally)
- **Build & Compilation:** `./gradlew :app:assembleDebug` and `compile_applet` — **PASSED**.
- **Unit & Robolectric Test Run (`./gradlew :app:testDebugUnitTest`):** **PASSED** (all test suites, including `Tier1FeaturesTest` and `ExamDatabaseMigrationTest`).

### Implemented Only — NOT Yet CI / Live-Server Tested
- GitHub Actions CI green run.
- End-to-end HTTPS REST + WSS against a live Windows/Android exam host.

---

## 4. Files Changed in Tier 1 Milestone
- `api/openapi.yaml` (synced to `0.3.0-draft`)
- `app/schemas/com.example.core.data.ExamDatabase/5.json`
- `app/src/main/java/com/example/core/data/{ExamEntities,ExamDao,ExamDatabase,ExamRepository}.kt`
- `app/src/main/java/com/example/core/model/ExamModels.kt`
- `app/src/main/java/com/example/core/network/{ExamServerApi,HttpExamServerApi,RoutingExamServerApi,FakeExamServer,OpenApiDtos}.kt`
- `app/src/main/java/com/example/ui/ExamViewModel.kt`
- `app/src/main/java/com/example/ui/components/SecureComponents.kt`
- `app/src/main/java/com/example/ui/screens/{ExamScreen,ReviewAnswersScreen}.kt`
- `app/src/main/res/values/strings.xml`
- `app/src/test/java/com/example/{ExamDatabaseMigrationTest,Tier1FeaturesTest,FakeExamDao}.kt`
- `STATUS.md`, `QUESTIONS.md`
