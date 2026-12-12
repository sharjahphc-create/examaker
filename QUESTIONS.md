# ExamMaker Student — Open Questions

All 14 resolved questions and platform proposals (`Q1`–`Q14`, `Q16`) from Milestone 1 are recorded in `DECISIONS.md`. This file tracks only items still open, plus disagreements/gaps noticed when applying `openapi.yaml` (`0.1.0-draft`).

## OpenAPI (`0.1.0-draft`) Disagreements & Gaps to Confirm

1. **`ExamStatus.NOT_STARTED` vs `DECISIONS.md` (`ACTIVE`, `PAUSED`, `ENDED`):**
   - `openapi.yaml` defines `ExamStatus` with `NOT_STARTED`, whereas `DECISIONS.md` only listed `ACTIVE`, `PAUSED`, and `ENDED`.
   - The client now supports `NOT_STARTED` (shows `"Waiting to start"`, keeps answers/submission disabled until the server transitions to `ACTIVE`). Confirm what server behaviors apply if a student logs in before `ACTIVE` (for example whether `/v1/exam` returns `409 EXAM_NOT_STARTED` or returns the payload in read-only waiting state).

2. **`isPracticeMode` omitted from `openapi.yaml` (`Hello`, `LoginResponse`, `ExamPayload`):**
   - `handover_android.md` and `FakeExamServer` support practice mode (`isPracticeMode = true`), while `openapi.yaml` `0.1.0-draft` does not include an `isPracticeMode` boolean on `/v1/hello`, `/v1/login`, `/v1/session/state`, or `/v1/exam`.
   - Confirm which endpoint should carry `isPracticeMode` so live classroom practice exams display the `"Practice mode"` badge.

3. **`ACCOUNT_LOCKED` HTTP status (`401` vs `403`):**
   - `openapi.yaml` `/v1/login` mentions `ACCOUNT_LOCKED` inside the `401 InvalidCredentials` response description, while `403 Forbidden` is separate.
   - The client currently checks `error.code == "ACCOUNT_LOCKED"` on both `401` and `403`. Confirm the canonical status code for `ACCOUNT_LOCKED` on the server.

4. **LAN IP `HostnameVerifier` & Subject Alternative Name (SAN) expectations:**
   - Classroom LAN hosts typically serve HTTPS on private IPs (e.g., `192.168.1.20:8443`). Standard Android `HttpsURLConnection` hostname verification fails if a self-signed certificate omits the IP SAN.
   - Confirm whether server-generated LAN TLS certificates always include the host IP in SAN (`iPAddress`), or whether binding strictly to the target `host` + pinned leaf X.509 SPKI SHA-256 fingerprint (as currently implemented in `SpkiCertificatePinVerifier`) is the intended LAN contract.

5. **`openapi.yaml` `x-open-questions` & wire limits:**
   - Exact late-answer rule after a student's deadline (`LATE_REJECTED` handling vs grace window).
   - Final limits on events per `/v1/answers` batch (`50` proposed), per-payload byte cap (`8 KB` proposed), and short-answer length (`5000` chars in `ShortAnswerPayload`).
   - Confirmed server-side parity for `answersSha256Hex` (client reproduces all 3 `x-test-vectors` locally; server parity must still be verified against the running host).

6. **Remaining `Receipt` metadata vs `openapi.yaml` schema:**
   - `Receipt` in `openapi.yaml` includes `receiptId`, `examId`, `studentId`, `submissionId`, `serverTimestampMs`, `answersSha256Hex`, `serverFinalized`, `signatureAlgorithm`, `signature`, omitting `studentName`, `examTitle`, `answeredCount`, and `totalQuestions`. The client populates those display fields from local session context while verifying Ed25519 against the canonical 7-line `exammaker-receipt-v1` payload. Confirm whether display metadata stays client-derived or should be added to `Receipt`.

## Remaining Non-API Open Items

7. **`Q15` — Target languages and translation reviewers (Owner):**
   - `DECISIONS.md` proposes English first, then Arabic (`supportsRtl="true"` already enabled in `AndroidManifest.xml`), with user-facing strings isolated in `res/values/strings.xml`.
   - Owner to confirm the full target language list and translation reviewers before adding `values-*/strings.xml`.

8. **Still missing shared workspace documents:**
   - **`handover.md` (Revision 2):** Authoritative shared engine spec (Sections 6.2, 10.7, 18). Not yet attached in this workspace.
   - **`handover_android_server.md`:** Part B Android server host scope and SDK decisions (`DECISIONS.md` Q7, Q16). Not yet attached in this workspace.
