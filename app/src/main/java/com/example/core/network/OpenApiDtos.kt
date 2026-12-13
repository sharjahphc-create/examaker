package com.example.core.network

/**
 * Moshi wire DTOs matching `api/openapi.yaml` (ExamMaker Student API v0.3.0-draft).
 */
internal data class HelloDto(
    val apiVersion: Int,
    val minClientApiVersion: Int,
    val serverName: String? = null,
)

internal data class LoginRequestDto(
    val joinCode: String,
    val studentId: String,
    val pin: String,
    val clientApiVersion: Int,
    val appVersion: String? = null,
)

internal data class LoginStudentDto(
    val studentId: String,
    val displayName: String,
)

internal data class LoginExamDto(
    val examId: String,
    val title: String,
)

internal data class LoginResponseDto(
    val sessionId: String,
    val sessionToken: String,
    val tokenExpiresAtMs: Long,
    val student: LoginStudentDto,
    val exam: LoginExamDto,
    val serverTimeMs: Long,
    val identityConfirmed: Boolean,
    val receiptPublicKey: String,
)

internal data class AcceptedAnswerDto(
    val questionId: String,
    val payload: Map<String, Any?>,
    val updatedAtMs: Long,
)

internal data class SessionStateDto(
    val sessionId: String,
    val identityConfirmed: Boolean,
    val examStatus: String,
    val serverTimeMs: Long,
    val studentDeadlineMs: Long? = null,
    val lastAcceptedSequence: Long,
    val acceptedAnswers: List<AcceptedAnswerDto>? = null,
    val submission: SubmissionResultDto? = null,
)

internal data class OptionDto(
    val optionId: String,
    val text: String,
    val assetId: String? = null,
)

internal data class QuestionDto(
    val questionId: String,
    val type: String,
    val prompt: String,
    val points: Double? = null,
    val assetIds: List<String>? = null,
    val options: List<OptionDto>? = null,
)

internal data class ExamPayloadDto(
    val examId: String,
    val title: String,
    val schemaVersion: Int,
    val instructions: String? = null,
    val questions: List<QuestionDto>,
)

internal data class AnswerEventDto(
    val eventId: String,
    val examId: String,
    val sessionId: String,
    val questionId: String,
    val sequenceNumber: Long,
    val clientTimestampMs: Long,
    val schemaVersion: Int,
    val payload: Map<String, Any?>,
)

internal data class AnswerBatchRequestDto(
    val events: List<AnswerEventDto>,
)

internal data class AnswerAckDto(
    val eventId: String,
    val status: String,
    val originalStatus: String? = null,
    val expectedSequence: Long? = null,
    val reason: String? = null,
)

internal data class AnswerBatchResponseDto(
    val acks: List<AnswerAckDto>,
    val lastAcceptedSequence: Long,
    val serverTimeMs: Long,
)

internal data class HeartbeatRequestDto(
    val sessionId: String,
    val lastKnownSequence: Long,
)

internal data class HeartbeatResponseDto(
    val serverTimeMs: Long,
    val examStatus: String,
    val studentDeadlineMs: Long? = null,
    val latestMessageSeq: Long? = null,
    val helpRequestOpen: Boolean? = null,
)

internal data class SubmissionRequestDto(
    val sessionId: String,
    val idempotencyKey: String,
)

internal data class ReceiptDto(
    val receiptVersion: String? = "exammaker-receipt-v1",
    val receiptId: String,
    val examId: String,
    val studentId: String,
    val submissionId: String,
    val serverTimestampMs: Long,
    val answersSha256Hex: String,
    val serverFinalized: Boolean,
    val signatureAlgorithm: String? = "Ed25519",
    val signature: String,
)

internal data class SubmissionResultDto(
    val state: String,
    val receipt: ReceiptDto? = null,
)

internal data class LifecycleEventDto(
    val eventId: String,
    val type: String,
    val clientTimestampMs: Long,
    val durationMs: Long? = null,
)

internal data class LifecycleBatchRequestDto(
    val events: List<LifecycleEventDto>,
)

internal data class HelpRequestCreateDto(
    val requestId: String,
    val kind: String,
)

internal data class HelpRequestStatusDto(
    val requestId: String,
    val kind: String,
    val status: String,
    val createdAtMs: Long,
    val resolvedAtMs: Long? = null,
)

internal data class TeacherMessageDto(
    val messageSeq: Long,
    val text: String,
    val severity: String,
    val sentAtMs: Long,
)

internal data class MessagesResponseDto(
    val messages: List<TeacherMessageDto>? = null,
    val latestMessageSeq: Long? = null,
    val hasMore: Boolean? = null,
)

internal data class ApiErrorDto(
    val code: String,
    val message: String,
    val retryable: Boolean = false,
    val retryAfterMs: Long? = null,
)

internal data class WsLiveMessageDto(
    val type: String,
    val status: String? = null,
    val studentDeadlineMs: Long? = null,
    val serverTimeMs: Long? = null,
    val reason: String? = null,
    val messageSeq: Long? = null,
    val text: String? = null,
    val severity: String? = null,
    val sentAtMs: Long? = null,
)
