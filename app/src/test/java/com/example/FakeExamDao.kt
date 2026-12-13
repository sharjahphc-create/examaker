package com.example

import com.example.core.data.ExamDao
import com.example.core.data.HelpRequestEntity
import com.example.core.data.LocalAnswerEntity
import com.example.core.data.QuestionFlagEntity
import com.example.core.data.QueuedEventEntity
import com.example.core.data.QueuedLifecycleEventEntity
import com.example.core.data.SavedReceiptEntity
import com.example.core.data.SessionStateEntity
import com.example.core.data.TeacherMessageEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class FakeExamDao : ExamDao {
    private val mutex = Mutex()
    private val answers = MutableStateFlow<Map<String, LocalAnswerEntity>>(emptyMap())
    private val queue = MutableStateFlow<Map<String, QueuedEventEntity>>(emptyMap())
    private val session = MutableStateFlow<SessionStateEntity?>(null)
    private val savedReceipts = MutableStateFlow<Map<String, SavedReceiptEntity>>(emptyMap())
    private val lifecycleEvents = MutableStateFlow<Map<String, QueuedLifecycleEventEntity>>(emptyMap())
    private val flags = MutableStateFlow<Map<String, QuestionFlagEntity>>(emptyMap())
    private val helpRequest = MutableStateFlow<HelpRequestEntity?>(null)
    private val teacherMessages = MutableStateFlow<Map<Long, TeacherMessageEntity>>(emptyMap())

    override fun observeAnswers(): Flow<List<LocalAnswerEntity>> =
        answers.map { it.values.toList() }

    override suspend fun getAnswersSnapshot(): List<LocalAnswerEntity> =
        mutex.withLock { answers.value.values.toList() }

    override suspend fun upsertAnswer(answer: LocalAnswerEntity) {
        mutex.withLock {
            answers.value = answers.value + (answer.questionId to answer)
        }
    }

    override suspend fun updateAnswerSaveState(questionId: String, saveState: String, maxSeq: Long) {
        mutex.withLock {
            val current = answers.value[questionId] ?: return@withLock
            if (current.latestSequenceNumber <= maxSeq) {
                answers.value = answers.value + (questionId to current.copy(saveState = saveState))
            }
        }
    }

    override suspend fun updateAnswerTerminalState(
        questionId: String,
        saveState: String,
        terminalStatus: String?,
        terminalReason: String?,
        maxSeq: Long,
    ) {
        mutex.withLock {
            val current = answers.value[questionId] ?: return@withLock
            if (current.latestSequenceNumber <= maxSeq) {
                answers.value = answers.value + (
                    questionId to current.copy(
                        saveState = saveState,
                        terminalStatus = terminalStatus,
                        terminalReason = terminalReason,
                    )
                    )
            }
        }
    }

    override suspend fun replaceAnswerSaveState(currentState: String, newState: String) {
        mutex.withLock {
            answers.value = answers.value.mapValues { (_, entity) ->
                if (entity.saveState == currentState) entity.copy(saveState = newState) else entity
            }
        }
    }

    override fun observeUnacknowledgedEvents(acknowledgedStatus: String): Flow<List<QueuedEventEntity>> =
        queue.map { map ->
            map.values
                .filter { it.status != acknowledgedStatus }
                .sortedBy { it.sequenceNumber }
        }

    override suspend fun getUnacknowledgedEvents(acknowledgedStatus: String): List<QueuedEventEntity> =
        mutex.withLock {
            queue.value.values
                .filter { it.status != acknowledgedStatus }
                .sortedBy { it.sequenceNumber }
        }

    override suspend fun insertEvent(event: QueuedEventEntity) {
        mutex.withLock {
            if (!queue.value.containsKey(event.eventId)) {
                queue.value = queue.value + (event.eventId to event)
            }
        }
    }

    override suspend fun updateEventStatus(eventId: String, status: String, retryCount: Int, attemptMs: Long) {
        mutex.withLock {
            val existing = queue.value[eventId] ?: return@withLock
            queue.value = queue.value + (
                eventId to existing.copy(
                    status = status,
                    retryCount = retryCount,
                    lastAttemptMs = attemptMs,
                )
                )
        }
    }

    override suspend fun deleteEvent(eventId: String) {
        mutex.withLock {
            queue.value = queue.value - eventId
        }
    }

    override suspend fun pruneEventsUpToSequence(lastAcceptedSeq: Long) {
        mutex.withLock {
            queue.value = queue.value.filterValues { it.sequenceNumber > lastAcceptedSeq }
        }
    }

    override suspend fun resetInFlightEventsToPending(pendingStatus: String, inFlightStatus: String) {
        mutex.withLock {
            queue.value = queue.value.mapValues { (_, event) ->
                if (event.status == inFlightStatus) event.copy(status = pendingStatus) else event
            }
        }
    }

    override fun observeSession(): Flow<SessionStateEntity?> = session

    override suspend fun getSession(): SessionStateEntity? = mutex.withLock { session.value }

    override suspend fun upsertSession(session: SessionStateEntity) {
        mutex.withLock { this.session.value = session }
    }

    override suspend fun updateNextSequence(nextSeq: Long) {
        mutex.withLock {
            session.value = session.value?.copy(nextSequenceNumber = nextSeq)
        }
    }

    override suspend fun updateTiming(
        serverTimeAtSyncMs: Long,
        elapsedAtSyncMs: Long,
        serverOffsetMs: Long,
        deadlineEpochMs: Long,
        extensionMinutes: Int,
        examStatus: String,
    ) {
        mutex.withLock {
            session.value = session.value?.copy(
                serverTimeAtSyncMs = serverTimeAtSyncMs,
                elapsedAtSyncMs = elapsedAtSyncMs,
                serverOffsetMs = serverOffsetMs,
                deadlineEpochMs = deadlineEpochMs,
                extensionMinutes = extensionMinutes,
                examStatus = examStatus,
            )
        }
    }

    override suspend fun updateSubmissionState(submissionState: String, idempotencyKey: String?) {
        mutex.withLock {
            session.value = session.value?.copy(
                submissionState = submissionState,
                idempotencyKey = idempotencyKey,
            )
        }
    }

    override suspend fun updateLastShownMessageSeq(lastShownSeq: Long) {
        mutex.withLock {
            val current = session.value ?: return@withLock
            if (current.lastShownMessageSeq < lastShownSeq) {
                session.value = current.copy(lastShownMessageSeq = lastShownSeq)
            }
        }
    }

    override suspend fun clearAnswers() {
        mutex.withLock { answers.value = emptyMap() }
    }

    override suspend fun clearQueue() {
        mutex.withLock { queue.value = emptyMap() }
    }

    override suspend fun clearSession() {
        mutex.withLock { session.value = null }
    }

    override suspend fun clearLifecycleEvents() {
        mutex.withLock { lifecycleEvents.value = emptyMap() }
    }

    override suspend fun clearQuestionFlags() {
        mutex.withLock { flags.value = emptyMap() }
    }

    override suspend fun clearHelpRequests() {
        mutex.withLock { helpRequest.value = null }
    }

    override suspend fun clearTeacherMessages() {
        mutex.withLock { teacherMessages.value = emptyMap() }
    }

    override fun observeFlaggedQuestions(): Flow<List<QuestionFlagEntity>> =
        flags.map { map -> map.values.filter { it.flagged } }

    override suspend fun getQuestionFlag(questionId: String): QuestionFlagEntity? =
        mutex.withLock { flags.value[questionId] }

    override suspend fun upsertQuestionFlag(flag: QuestionFlagEntity) {
        mutex.withLock { flags.value = flags.value + (flag.questionId to flag) }
    }

    override suspend fun deleteQuestionFlag(questionId: String) {
        mutex.withLock { flags.value = flags.value - questionId }
    }

    override fun observeHelpRequest(): Flow<HelpRequestEntity?> = helpRequest

    override suspend fun getHelpRequest(): HelpRequestEntity? = mutex.withLock { helpRequest.value }

    override suspend fun upsertHelpRequest(helpRequest: HelpRequestEntity) {
        mutex.withLock { this.helpRequest.value = helpRequest }
    }

    override fun observeTeacherMessages(): Flow<List<TeacherMessageEntity>> =
        teacherMessages.map { map -> map.values.sortedBy { it.messageSeq } }

    override suspend fun insertTeacherMessagesIgnore(messages: List<TeacherMessageEntity>) {
        mutex.withLock {
            val updated = teacherMessages.value.toMutableMap()
            for (msg in messages) {
                if (!updated.containsKey(msg.messageSeq)) {
                    updated[msg.messageSeq] = msg
                }
            }
            teacherMessages.value = updated
        }
    }

    override suspend fun markMessageBannerDismissed(messageSeq: Long) {
        mutex.withLock {
            val existing = teacherMessages.value[messageSeq] ?: return@withLock
            teacherMessages.value = teacherMessages.value + (
                messageSeq to existing.copy(bannerDismissed = true)
                )
        }
    }

    override suspend fun insertLifecycleEvent(event: QueuedLifecycleEventEntity) {
        mutex.withLock {
            if (!lifecycleEvents.value.containsKey(event.eventId)) {
                lifecycleEvents.value = lifecycleEvents.value + (event.eventId to event)
            }
        }
    }

    override suspend fun getUnsentLifecycleEvents(): List<QueuedLifecycleEventEntity> =
        mutex.withLock {
            lifecycleEvents.value.values
                .filter { !it.sent }
                .sortedBy { it.clientTimestampMs }
                .take(50)
        }

    override suspend fun markLifecycleEventsSent(eventIds: List<String>) {
        val idSet = eventIds.toSet()
        mutex.withLock {
            lifecycleEvents.value = lifecycleEvents.value.mapValues { (id, ev) ->
                if (id in idSet) ev.copy(sent = true) else ev
            }
        }
    }

    override fun observeSavedReceipts(nowMs: Long): Flow<List<SavedReceiptEntity>> =
        savedReceipts.map { map ->
            map.values
                .filter { it.expiresAtMs > nowMs }
                .sortedByDescending { it.savedAtMs }
        }

    override suspend fun upsertSavedReceipt(receipt: SavedReceiptEntity) {
        mutex.withLock {
            savedReceipts.value = savedReceipts.value + (receipt.receiptId to receipt)
        }
    }

    override suspend fun markReceiptSaved(receiptId: String) {
        mutex.withLock {
            val existing = savedReceipts.value[receiptId] ?: return@withLock
            savedReceipts.value = savedReceipts.value + (
                receiptId to existing.copy(markedSavedByStudent = true)
                )
        }
    }

    override suspend fun deleteSavedReceipt(receiptId: String) {
        mutex.withLock {
            savedReceipts.value = savedReceipts.value - receiptId
        }
    }

    override suspend fun pruneExpiredReceipts(nowMs: Long) {
        mutex.withLock {
            savedReceipts.value = savedReceipts.value.filterValues { it.expiresAtMs > nowMs }
        }
    }
}
