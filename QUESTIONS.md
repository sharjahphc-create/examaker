# ExamMaker Student — Open Questions

`handover.md` (the shared engine specification referenced throughout `handover_android.md`) was not attached in this workspace. Rather than inventing exam rules or wire formats, the following questions are logged for confirmation before connecting to the real server in Milestone 2.

## 1. Wire Protocol & QR Format (`handover.md` §§4.4, 9.2)
1. What is the exact QR code payload format emitted by the Windows/Android host? (Currently `QrPayloadParser` accepts both `exammaker://join?host=...&port=...&code=...&fp=...` and JSON `{"host":...,"port":...,"joinCode":...,"fingerprint":...}`.)
2. How should the certificate fingerprint be encoded (SHA-256 hex vs Base64 SPKI pin) and what TLS port/ALPN/protocol (HTTPS REST + SSE/WebSocket vs raw TLS) will the host expose?
3. When joining via typed address fallback, how is the short verification code (`9.2`) derived or exchanged so a MITM cannot spoof the code?
4. What is the exact API version negotiation request/response schema (`4.4`), and are minimum/maximum compatible versions checked by integer or SemVer?

## 2. Authentication, Session Recovery & "Not Me" (`handover.md` §§6.6, 9.3)
5. What happens on the server after a student taps **"Not me"**? Is the student ID temporarily locked until the teacher clears the alert?
6. After an unexpected app kill/restart during an active exam, should the client resume using an encrypted persisted `sessionToken` in Room (current Milestone 1 behavior), or require the student to re-enter their PIN to obtain a fresh token?

## 3. Answer Events, Ordering & Sync (`handover.md` §§6.3, 10.1)
7. What are the exact JSON field names and `schemaVersion` values expected by the real server for each question type (`SINGLE_CHOICE`, `MULTIPLE_SELECT`, `TRUE_FALSE`, `SHORT_ANSWER`)?
8. What is the agreed heartbeat interval (currently 5 seconds in `ExamViewModel` for demo responsiveness) and exponential backoff ceiling (currently 1s → 30s)?
9. If the student clears a selection or erases all text in a short answer, should that transmit an explicit "cleared" `AnswerEvent` so the server removes any earlier answer?

## 4. Timing, Pause & Submission (`handover.md` §§6.4, 6.5)
10. When the server transitions the exam to `ENDED` (`6.5`), should the client auto-submit immediately, or prompt the student with a final submit action while locking edits (current Milestone 1 behavior)?
11. What cryptographic algorithm (e.g., Ed25519 or ECDSA P-256) signs `SubmissionReceipt`, and how does the client obtain/pin the server's verification public key?
12. If the student kills the app while viewing `ReceiptScreen` before tapping "Save receipt copy", should the signed receipt itself remain encrypted on device for later export, or be wiped immediately with all exam data upon server confirmation (current Milestone 1 behavior)?

## 5. Security Policy & Device Care (`handover.md` §§9.7, 10.6, 10.7)
13. If `FLAG_SECURE` cannot be confirmed on a device (`handover_android.md` §5), should the policy **hard-block** joining/viewing questions (current Milestone 1 behavior) or allow a **teacher-approved override**?
14. On `ReceiptScreen`, when and how are post-exam score/answer review policies (`10.7`) fetched and shown, if enabled by the teacher?
15. Which target languages beyond English should be prioritized for `values-*/strings.xml` translations?
16. Refer to `handover_android.md` §16 for platform host/client open decisions (minimum supported Android SDK — currently `minSdk 24`, foreground service type for Part B, kiosk/screen-pinning policy).
