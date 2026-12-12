package com.example.core.network

import com.example.core.model.AnswerAck
import com.example.core.model.AnswerEvent
import com.example.core.model.ExamPackage
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.HeartbeatResponse
import com.example.core.model.ObservableEvent
import com.example.core.model.ResyncResponse
import com.example.core.model.ServerConnectionResult
import com.example.core.model.StudentLoginResult
import com.example.core.model.SubmissionRequest
import com.example.core.model.SubmissionResult

/**
 * Contract for the local-network ExamMaker server.
 * Milestone 1 uses [FakeExamServer]; a real local-network TLS client will implement this later.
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

    suspend fun resyncState(
        sessionToken: String,
        lastKnownSeq: Long,
    ): Result<ResyncResponse>

    suspend fun submitExam(
        sessionToken: String,
        request: SubmissionRequest,
    ): SubmissionResult

    suspend fun reportObservableEvent(
        sessionToken: String,
        event: ObservableEvent,
    ): Result<Unit>
}
