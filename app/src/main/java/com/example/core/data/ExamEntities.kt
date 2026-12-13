package com.example.core.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.example.core.model.AnswerEvent
import com.example.core.model.SaveState

enum class QueuedEventStatus {
    PENDING,
    IN_FLIGHT,
    ACKNOWLEDGED,
}

enum class PersistedSubmissionState {
    NOT_SUBMITTED,
    SUBMITTING,
    SUBMISSION_PENDING,
    SUBMITTED,
}

@Entity(tableName = "local_answers")
data class LocalAnswerEntity(
    @PrimaryKey val questionId: String,
    val examId: String,
    val sessionId: String,
    val encryptedPayload: String,
    val latestSequenceNumber: Long,
    val updatedAtMs: Long,
    val saveState: String = SaveState.SAVED_ON_DEVICE.name,
    val terminalStatus: String? = null,
    val terminalReason: String? = null,
)

@Entity(
    tableName = "queued_answer_events",
    indices = [
        Index(value = ["sequenceNumber"]),
        Index(value = ["status"]),
        Index(value = ["questionId"]),
    ],
)
data class QueuedEventEntity(
    @PrimaryKey val eventId: String,
    val examId: String,
    val sessionId: String,
    val questionId: String,
    val encryptedPayload: String,
    val sequenceNumber: Long,
    val clientTimestampMs: Long,
    val schemaVersion: Int = AnswerEvent.CURRENT_SCHEMA_VERSION,
    val status: String = QueuedEventStatus.PENDING.name,
    val retryCount: Int = 0,
    val lastAttemptMs: Long = 0L,
)

@Entity(tableName = "active_session")
data class SessionStateEntity(
    @PrimaryKey val id: Int = 1,
    val endpointJson: String,
    val studentId: String,
    val studentName: String,
    val encryptedSessionToken: String,
    val examId: String,
    val sessionId: String,
    val encryptedExamJson: String,
    val serverTimeAtSyncMs: Long,
    val elapsedAtSyncMs: Long,
    val serverOffsetMs: Long,
    val deadlineEpochMs: Long,
    val extensionMinutes: Int,
    val examStatus: String,
    val submissionState: String = PersistedSubmissionState.NOT_SUBMITTED.name,
    val idempotencyKey: String? = null,
    val nextSequenceNumber: Long = 1L,
    val identityConfirmed: Boolean = false,
    @ColumnInfo(defaultValue = "0")
    val lastShownMessageSeq: Long = 0L,
)

/**
 * Stores ONLY the encrypted submission receipt (no questions or answers) for up to 7 days
 * or until the student saves/deletes it (DECISIONS.md Q12).
 */
@Entity(tableName = "saved_receipts")
data class SavedReceiptEntity(
    @PrimaryKey val receiptId: String,
    val examId: String,
    val encryptedReceiptJson: String,
    val savedAtMs: Long,
    val expiresAtMs: Long,
    val markedSavedByStudent: Boolean = false,
)

@Entity(
    tableName = "queued_lifecycle_events",
    indices = [Index(value = ["sent"])],
)
data class QueuedLifecycleEventEntity(
    @PrimaryKey val eventId: String,
    val type: String,
    val clientTimestampMs: Long,
    val durationMs: Long? = null,
    val sent: Boolean = false,
)

/**
 * Local-only per-question review flags. Never transmitted to the server and wiped on submission.
 */
@Entity(tableName = "flagged_questions")
data class QuestionFlagEntity(
    @PrimaryKey val questionId: String,
    val flagged: Boolean = true,
)

/**
 * Current or pending student help request (at most one active row, keyed by id = 1).
 * Stores the client-generated UUID requestId for idempotent retries across network drops/restarts.
 */
@Entity(tableName = "help_requests")
data class HelpRequestEntity(
    @PrimaryKey val id: Int = 1,
    val requestId: String,
    val kind: String,
    val status: String,
    val createdAtMs: Long,
    val resolvedAtMs: Long? = null,
    val cooldownUntilMs: Long = 0L,
)

/**
 * Teacher broadcast or targeted plain-text messages received for the active session.
 * Wiped on submission or when the session ends.
 */
@Entity(tableName = "teacher_messages")
data class TeacherMessageEntity(
    @PrimaryKey val messageSeq: Long,
    val text: String,
    val severity: String,
    val sentAtMs: Long,
    val bannerDismissed: Boolean = false,
)
