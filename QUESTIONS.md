# ExamMaker Student — Open Questions

All 14 resolved questions and platform proposals (Q1–Q14, Q16) from Milestone 1 have been answered in `DECISIONS.md` and applied in the codebase. This file tracks only items still open or awaiting external documents/owner confirmation before Milestone 2.

## Remaining Open Items

1. **Q15 — Target languages and translation reviewers (Owner):**
   - `DECISIONS.md` proposes English first, then Arabic (RTL layout is already enabled in `AndroidManifest.xml`), with all user-facing strings kept in `res/values/strings.xml`.
   - Owner to confirm the full target language list and who will review translations before adding `values-*/strings.xml` files.

2. **Missing shared workspace documents (needed before Milestone 2):**
   - **`handover.md` (Revision 2):** Referenced as the authoritative shared engine spec (including Section 6.2 option-ID rules, Section 10.7 post-exam score/answer review rules, and Section 18 late-answer rules). Not yet attached in this workspace.
   - **`handover_android_server.md`:** Referenced for Part B Android server host scope and SDK decisions (`DECISIONS.md` Q7, Q16). Not yet attached in this workspace.
   - **`api/openapi.yaml`:** Authoritative REST/WSS wire contract (`DECISIONS.md` Q7). Currently answer payloads (`type`, `selected`, `value`, `text`, `cleared`) remain provisional (`schemaVersion = 1`) until `api/openapi.yaml` is published; any mismatch between the provisional client models and `api/openapi.yaml` must be reconciled when Milestone 2 begins.
