package com.example.core.network

import com.example.core.model.AnswerAck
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

/**
 * Routes ExamServerApi calls to either the real OpenAPI HTTPS/WSS client ([HttpExamServerApi])
 * or the in-app [FakeExamServer] simulator, preserving the active backend across process kill.
 */
class RoutingExamServerApi(
    val httpApi: HttpExamServerApi = HttpExamServerApi(),
    val fakeApi: FakeExamServer = FakeExamServer(),
) : ExamServerApi {

    @Volatile
    var useSimulator: Boolean = false

    private fun currentApi(): ExamServerApi = if (useSimulator) fakeApi else httpApi

    fun configureRestoredSession(
        endpoint: ExamServerEndpoint,
        studentId: String,
        studentName: String,
        exam: ExamPackage,
        lastKnownSequence: Long,
        answeredCount: Int,
    ) {
        useSimulator = endpoint.useSimulator
        if (!endpoint.useSimulator) {
            httpApi.configureRestoredSession(
                endpoint = endpoint,
                studentId = studentId,
                studentName = studentName,
                exam = exam,
                lastKnownSequence = lastKnownSequence,
                answeredCount = answeredCount,
            )
        }
    }

    fun updateAnswerSummary(latestSeq: Long, answeredCount: Int) {
        if (!useSimulator) {
            httpApi.updateSequenceAndAnswerSummary(latestSeq, answeredCount)
        }
    }

    fun updateActiveEndpoint(endpoint: ExamServerEndpoint) {
        useSimulator = endpoint.useSimulator
        if (!endpoint.useSimulator) {
            httpApi.updateActiveEndpoint(endpoint)
        }
    }

    override suspend fun connectAndCheckVersion(
        endpoint: ExamServerEndpoint,
        clientApiVersion: Int,
    ): ServerConnectionResult {
        useSimulator = endpoint.useSimulator
        return currentApi().connectAndCheckVersion(endpoint, clientApiVersion)
    }

    override suspend fun login(
        endpoint: ExamServerEndpoint,
        studentId: String,
        pin: String,
    ): StudentLoginResult {
        useSimulator = endpoint.useSimulator
        return currentApi().login(endpoint, studentId, pin)
    }

    override suspend fun confirmIdentity(sessionToken: String, confirmed: Boolean): Boolean =
        currentApi().confirmIdentity(sessionToken, confirmed)

    override suspend fun fetchExam(sessionToken: String): Result<ExamPackage> =
        currentApi().fetchExam(sessionToken)

    override suspend fun sendHeartbeat(sessionToken: String): Result<HeartbeatResponse> =
        currentApi().sendHeartbeat(sessionToken)

    override suspend fun submitAnswerEvent(sessionToken: String, event: AnswerEvent): Result<AnswerAck> =
        currentApi().submitAnswerEvent(sessionToken, event)

    override suspend fun submitAnswerBatch(
        sessionToken: String,
        events: List<AnswerEvent>,
    ): Result<AnswerBatchResult> = currentApi().submitAnswerBatch(sessionToken, events)

    override suspend fun resyncState(sessionToken: String, lastKnownSeq: Long): Result<ResyncResponse> =
        currentApi().resyncState(sessionToken, lastKnownSeq)

    override suspend fun submitExam(sessionToken: String, request: SubmissionRequest): SubmissionResult =
        currentApi().submitExam(sessionToken, request)

    override suspend fun pollSubmissionStatus(
        sessionToken: String,
        request: SubmissionRequest,
    ): SubmissionResult = currentApi().pollSubmissionStatus(sessionToken, request)

    override suspend fun reportObservableEvent(
        sessionToken: String,
        event: ObservableEvent,
    ): Result<Unit> = currentApi().reportObservableEvent(sessionToken, event)

    override suspend fun reportObservableEventBatch(
        sessionToken: String,
        events: List<ObservableEvent>,
    ): Result<Unit> = currentApi().reportObservableEventBatch(sessionToken, events)

    override suspend fun submitHelpRequest(
        sessionToken: String,
        requestId: String,
        kind: HelpRequestKind,
    ): HelpRequestSubmitResult = currentApi().submitHelpRequest(sessionToken, requestId, kind)

    override suspend fun getLatestHelpRequest(
        sessionToken: String,
    ): Result<HelpRequestRecord?> = currentApi().getLatestHelpRequest(sessionToken)

    override suspend fun fetchMessages(
        sessionToken: String,
        afterSeq: Long,
    ): Result<MessagesPage> = currentApi().fetchMessages(sessionToken, afterSeq)

    override suspend fun fetchAssetBytes(sessionToken: String, assetId: String): Result<ByteArray> =
        currentApi().fetchAssetBytes(sessionToken, assetId)

    override fun observeLiveEvents(sessionToken: String): Flow<LiveServerEvent> =
        currentApi().observeLiveEvents(sessionToken)
}
