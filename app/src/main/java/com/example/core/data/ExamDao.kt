package com.example.core.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface ExamDao {
    @Query("SELECT * FROM local_answers")
    fun observeAnswers(): Flow<List<LocalAnswerEntity>>

    @Query("SELECT * FROM local_answers")
    suspend fun getAnswersSnapshot(): List<LocalAnswerEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAnswer(answer: LocalAnswerEntity)

    @Query("UPDATE local_answers SET saveState = :saveState WHERE questionId = :questionId AND latestSequenceNumber <= :maxSeq")
    suspend fun updateAnswerSaveState(questionId: String, saveState: String, maxSeq: Long)

    @Query(
        "UPDATE local_answers SET saveState = :saveState, terminalStatus = :terminalStatus, terminalReason = :terminalReason " +
            "WHERE questionId = :questionId AND latestSequenceNumber <= :maxSeq"
    )
    suspend fun updateAnswerTerminalState(
        questionId: String,
        saveState: String,
        terminalStatus: String?,
        terminalReason: String?,
        maxSeq: Long,
    )

    @Query("UPDATE local_answers SET saveState = :newState WHERE saveState = :currentState")
    suspend fun replaceAnswerSaveState(currentState: String, newState: String)

    @Query("SELECT * FROM queued_answer_events WHERE status != :acknowledgedStatus ORDER BY sequenceNumber ASC")
    fun observeUnacknowledgedEvents(
        acknowledgedStatus: String = QueuedEventStatus.ACKNOWLEDGED.name,
    ): Flow<List<QueuedEventEntity>>

    @Query("SELECT * FROM queued_answer_events WHERE status != :acknowledgedStatus ORDER BY sequenceNumber ASC")
    suspend fun getUnacknowledgedEvents(
        acknowledgedStatus: String = QueuedEventStatus.ACKNOWLEDGED.name,
    ): List<QueuedEventEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEvent(event: QueuedEventEntity)

    @Query("UPDATE queued_answer_events SET status = :status, retryCount = :retryCount, lastAttemptMs = :attemptMs WHERE eventId = :eventId")
    suspend fun updateEventStatus(eventId: String, status: String, retryCount: Int, attemptMs: Long)

    @Query("DELETE FROM queued_answer_events WHERE eventId = :eventId")
    suspend fun deleteEvent(eventId: String)

    @Query("DELETE FROM queued_answer_events WHERE sequenceNumber <= :lastAcceptedSeq")
    suspend fun pruneEventsUpToSequence(lastAcceptedSeq: Long)

    @Query("UPDATE queued_answer_events SET status = :pendingStatus WHERE status = :inFlightStatus")
    suspend fun resetInFlightEventsToPending(
        pendingStatus: String = QueuedEventStatus.PENDING.name,
        inFlightStatus: String = QueuedEventStatus.IN_FLIGHT.name,
    )

    @Query("SELECT * FROM active_session WHERE id = 1 LIMIT 1")
    fun observeSession(): Flow<SessionStateEntity?>

    @Query("SELECT * FROM active_session WHERE id = 1 LIMIT 1")
    suspend fun getSession(): SessionStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSession(session: SessionStateEntity)

    @Query("UPDATE active_session SET nextSequenceNumber = :nextSeq WHERE id = 1")
    suspend fun updateNextSequence(nextSeq: Long)

    @Query(
        "UPDATE active_session SET serverTimeAtSyncMs = :serverTimeAtSyncMs, elapsedAtSyncMs = :elapsedAtSyncMs, " +
            "serverOffsetMs = :serverOffsetMs, deadlineEpochMs = :deadlineEpochMs, extensionMinutes = :extensionMinutes, " +
            "examStatus = :examStatus WHERE id = 1"
    )
    suspend fun updateTiming(
        serverTimeAtSyncMs: Long,
        elapsedAtSyncMs: Long,
        serverOffsetMs: Long,
        deadlineEpochMs: Long,
        extensionMinutes: Int,
        examStatus: String,
    )

    @Query("UPDATE active_session SET submissionState = :submissionState, idempotencyKey = :idempotencyKey WHERE id = 1")
    suspend fun updateSubmissionState(submissionState: String, idempotencyKey: String?)

    @Query("UPDATE active_session SET lastShownMessageSeq = :lastShownSeq WHERE id = 1 AND lastShownMessageSeq < :lastShownSeq")
    suspend fun updateLastShownMessageSeq(lastShownSeq: Long)

    @Query("DELETE FROM local_answers")
    suspend fun clearAnswers()

    @Query("DELETE FROM queued_answer_events")
    suspend fun clearQueue()

    @Query("DELETE FROM active_session")
    suspend fun clearSession()

    @Query("DELETE FROM queued_lifecycle_events")
    suspend fun clearLifecycleEvents()

    @Query("DELETE FROM flagged_questions")
    suspend fun clearQuestionFlags()

    @Query("DELETE FROM help_requests")
    suspend fun clearHelpRequests()

    @Query("DELETE FROM teacher_messages")
    suspend fun clearTeacherMessages()

    // Question flags (local-only, wiped after submission)
    @Query("SELECT * FROM flagged_questions WHERE flagged = 1")
    fun observeFlaggedQuestions(): Flow<List<QuestionFlagEntity>>

    @Query("SELECT * FROM flagged_questions WHERE questionId = :questionId LIMIT 1")
    suspend fun getQuestionFlag(questionId: String): QuestionFlagEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertQuestionFlag(flag: QuestionFlagEntity)

    @Query("DELETE FROM flagged_questions WHERE questionId = :questionId")
    suspend fun deleteQuestionFlag(questionId: String)

    // Help request (at most one active row, persisted for idempotent retries)
    @Query("SELECT * FROM help_requests WHERE id = 1 LIMIT 1")
    fun observeHelpRequest(): Flow<HelpRequestEntity?>

    @Query("SELECT * FROM help_requests WHERE id = 1 LIMIT 1")
    suspend fun getHelpRequest(): HelpRequestEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHelpRequest(helpRequest: HelpRequestEntity)

    // Teacher messages (ordered by messageSeq ascending; banners tracked per messageSeq)
    @Query("SELECT * FROM teacher_messages ORDER BY messageSeq ASC")
    fun observeTeacherMessages(): Flow<List<TeacherMessageEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertTeacherMessagesIgnore(messages: List<TeacherMessageEntity>)

    @Query("UPDATE teacher_messages SET bannerDismissed = 1 WHERE messageSeq = :messageSeq")
    suspend fun markMessageBannerDismissed(messageSeq: Long)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertLifecycleEvent(event: QueuedLifecycleEventEntity)

    @Query("SELECT * FROM queued_lifecycle_events WHERE sent = 0 ORDER BY clientTimestampMs ASC LIMIT 50")
    suspend fun getUnsentLifecycleEvents(): List<QueuedLifecycleEventEntity>

    @Query("UPDATE queued_lifecycle_events SET sent = 1 WHERE eventId IN (:eventIds)")
    suspend fun markLifecycleEventsSent(eventIds: List<String>)

    @Transaction
    suspend fun saveAnswerAndEnqueueEvent(
        answer: LocalAnswerEntity,
        event: QueuedEventEntity,
        nextSeq: Long,
    ) {
        upsertAnswer(answer)
        insertEvent(event)
        updateNextSequence(nextSeq)
    }

    @Transaction
    suspend fun persistNewTeacherMessages(
        messages: List<TeacherMessageEntity>,
        newLastShownSeq: Long,
    ) {
        if (messages.isNotEmpty()) {
            insertTeacherMessagesIgnore(messages)
        }
        if (newLastShownSeq > 0L) {
            updateLastShownMessageSeq(newLastShownSeq)
        }
    }

    @Transaction
    suspend fun wipeExamDataAfterSubmission() {
        clearAnswers()
        clearQueue()
        clearSession()
        clearLifecycleEvents()
        clearQuestionFlags()
        clearHelpRequests()
        clearTeacherMessages()
    }

    // Encrypted receipt-only retention (DECISIONS.md Q12)
    @Query("SELECT * FROM saved_receipts WHERE expiresAtMs > :nowMs ORDER BY savedAtMs DESC")
    fun observeSavedReceipts(nowMs: Long = System.currentTimeMillis()): Flow<List<SavedReceiptEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSavedReceipt(receipt: SavedReceiptEntity)

    @Query("UPDATE saved_receipts SET markedSavedByStudent = 1 WHERE receiptId = :receiptId")
    suspend fun markReceiptSaved(receiptId: String)

    @Query("DELETE FROM saved_receipts WHERE receiptId = :receiptId")
    suspend fun deleteSavedReceipt(receiptId: String)

    @Query("DELETE FROM saved_receipts WHERE expiresAtMs <= :nowMs")
    suspend fun pruneExpiredReceipts(nowMs: Long)
}
