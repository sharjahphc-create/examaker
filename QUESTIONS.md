# ExamMaker Student — Open Questions & Tier 1 Notes

**Last Updated:** 2026-12-12

## OpenAPI (`api/openapi.yaml` `0.3.0-draft`) Disagreements & Gaps to Confirm

1. **`ExamStatus.NOT_STARTED` vs `DECISIONS.md` (`ACTIVE`, `PAUSED`, `ENDED`):**
   - `api/openapi.yaml` defines `ExamStatus` with `NOT_STARTED`. The client handles this by showing `"Waiting to start"` and keeping answers/submission disabled until `ACTIVE`.

2. **`isPracticeMode` and Tier 1 fields on server DTOs:**
   - `api/openapi.yaml` `0.3.0-draft` includes heartbeat fields `latestMessageSeq` and `helpRequestOpen`, plus `/v1/help-request` and `/v1/messages`.

3. **Plain-Text Message Rendering Security:**
   - All teacher broadcast/targeted messages are rendered strictly as plain text (`Text(text = msg.text)` without Linkify or HTML parsing) to prevent injection risks, conforming to strict classroom security policies.

4. **Room Migration `v4 -> v5`:**
   - Successfully migrated schema with committed `5.json` and robust `MigrationTestHelper` tests.
