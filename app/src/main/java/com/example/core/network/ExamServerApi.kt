package com.example.core.network

import com.example.core.model.AnswerAck
import com.example.core.model.AnswerAckStatus
import com.example.core.model.AnswerBatchResult
import com.example.core.model.AnswerEvent
import com.example.core.model.ExamPackage
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.HeartbeatResponse
import com.example.core.model.HelpRequestKind
import com.example.core.model.HelpRequestRecord
import com.example.core.model.HelpRequestSubmitResult
import com.example.core.model.LiveServerEvent
import com.example.core.model.MessagesPage
import com.example.core.model.ObservableEvent
import com.example.core.model.ResyncResponse
import com.example.core.model.ServerConnectionResult
import com.example.core.model.StudentLoginResult
import com.example.core.model.SubmissionRequest
import com.example.core.model.SubmissionResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Contract for the local-network ExamMaker server.
 * Implemented by [HttpExamServerApi] (HTTPS REST + WSS + SPKI pinning) and [FakeExamServer] (tests/simulator).
 */
interface ExamServerApi {
    suspend fun connectAndCheckVersion(
        endpoint: ExamServerEndpoint,
        clientApiVersion: Int,
    ): ServerConnectionResult

    suspend fun login(
        endpoint: ExamServerEndpoint,
        studentId: String,
        pin: String,
    ): StudentLoginResult

    suspend fun confirmIdentity(
        sessionToken: String,
        confirmed: Boolean,
    ): Boolean

    suspend fun fetchExam(sessionToken: String): Result<ExamPackage>

    suspend fun sendHeartbeat(sessionToken: String): Result<HeartbeatResponse>

    suspend fun submitAnswerEvent(
        sessionToken: String,
        event: AnswerEvent,
    ): Result<AnswerAck>

    suspend fun submitAnswerBatch(
        sessionToken: String,
        events: List<AnswerEvent>,
    ): Result<AnswerBatchResult> {
        val acks = mutableListOf<AnswerAck>()
        var lastConsumed = 0L
        var serverTime = 0L
        for (event in events) {
            val res = submitAnswerEvent(sessionToken, event)
            if (res.isFailure) {
                return Result.failure(res.exceptionOrNull() ?: IllegalStateException("Batch failure"))
            }
            val ack = res.getOrThrow()
            acks.add(ack)
            serverTime = maxOf(serverTime, ack.serverTimeMs)
            val outcome = ack.effectiveOutcome()
            if (outcome == AnswerAckStatus.ACCEPTED ||
                outcome == AnswerAckStatus.REJECTED ||
                outcome == AnswerAckStatus.LATE_REJECTED
            ) {
                lastConsumed = maxOf(lastConsumed, ack.sequenceNumber)
            }
        }
        return Result.success(
            AnswerBatchResult(
                acks = acks,
                lastAcceptedSequence = lastConsumed,
                serverTimeMs = serverTime,
            )
        )
    }

    suspend fun resyncState(
        sessionToken: String,
        lastKnownSeq: Long,
    ): Result<ResyncResponse>

    suspend fun submitExam(
        sessionToken: String,
        request: SubmissionRequest,
    ): SubmissionResult

    suspend fun pollSubmissionStatus(
        sessionToken: String,
        request: SubmissionRequest,
    ): SubmissionResult = submitExam(sessionToken, request)

    suspend fun reportObservableEvent(
        sessionToken: String,
        event: ObservableEvent,
    ): Result<Unit>

    suspend fun reportObservableEventBatch(
        sessionToken: String,
        events: List<ObservableEvent>,
    ): Result<Unit> {
        for (event in events) {
            val res = reportObservableEvent(sessionToken, event)
            if (res.isFailure) return res
        }
        return Result.success(Unit)
    }

    suspend fun submitHelpRequest(
        sessionToken: String,
        requestId: String,
        kind: HelpRequestKind,
    ): HelpRequestSubmitResult = HelpRequestSubmitResult.Rejected("Help requests not supported")

    suspend fun getLatestHelpRequest(
        sessionToken: String,
    ): Result<HelpRequestRecord?> = Result.success(null)

    suspend fun fetchMessages(
        sessionToken: String,
        afterSeq: Long,
    ): Result<MessagesPage> = Result.success(
        MessagesPage(
            messages = emptyList(),
            latestMessageSeq = 0L,
            hasMore = false,
        )
    )

    suspend fun fetchAssetBytes(
        sessionToken: String,
        assetId: String,
    ): Result<ByteArray> = Result.failure(UnsupportedOperationException("Assets not bundled in simulator"))

    fun observeLiveEvents(sessionToken: String): Flow<LiveServerEvent> = emptyFlow()
}
