package com.example.core.network

import com.example.core.model.AnswerAck
import com.example.core.model.AnswerEvent
import com.example.core.model.ExamPackage
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.HeartbeatResponse
import com.example.core.model.LiveServerEvent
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
    ): Result<List<AnswerAck>> {
        val acks = mutableListOf<AnswerAck>()
        for (event in events) {
            val res = submitAnswerEvent(sessionToken, event)
            if (res.isFailure) {
                return Result.failure(res.exceptionOrNull() ?: IllegalStateException("Batch failure"))
            }
            acks.add(res.getOrThrow())
        }
        return Result.success(acks)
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

    suspend fun fetchAssetBytes(
        sessionToken: String,
        assetId: String,
    ): Result<ByteArray> = Result.failure(UnsupportedOperationException("Assets not bundled in simulator"))

    fun observeLiveEvents(sessionToken: String): Flow<LiveServerEvent> = emptyFlow()
}
