package com.example.core.model

enum class QuestionType {
    SINGLE_CHOICE,
    MULTIPLE_SELECT,
    TRUE_FALSE,
    SHORT_ANSWER,
}

enum class ExamStatus {
    NOT_STARTED,
    ACTIVE,
    PAUSED,
    ENDED,
}

enum class SaveState {
    SAVED_ON_DEVICE,
    SYNCING,
    SAVED_ON_SERVER,
    NOT_CONNECTED,
    SUBMITTING,
    SUBMISSION_PENDING,
    SUBMITTED,
    REJECTED,
}

enum class ObservableEventType {
    APP_BACKGROUNDED,
    APP_FOREGROUNDED,
    SCREEN_PROTECTION_UNAVAILABLE,
    LOW_BATTERY,
    LOW_STORAGE,
}

enum class ReceiptVerificationStatus {
    UNVERIFIED_SIMULATOR,
    VERIFIED_ED25519,
    VERIFICATION_FAILED,
}

enum class AnswerAckStatus {
    ACCEPTED,
    DUPLICATE,
    SEQUENCE_GAP,
    REJECTED,
    LATE_REJECTED,
}

enum class SessionRevokeReason {
    TEACHER_RESET,
    REPLACED,
    EXAM_ENDED,
    NOT_ME,
    FORBIDDEN,
    EXPIRED_OR_UNKNOWN,
}

data class ExamServerEndpoint(
    val host: String,
    val port: Int,
    val joinCode: String,
    val certFingerprint: String? = null,
    val joinedViaQr: Boolean = false,
    val qrVersion: Int = 1,
    val receiptPublicKeyBase64Url: String? = null,
    val useSimulator: Boolean = false,
)

sealed interface ServerConnectionResult {
    data class Connected(
        val serverName: String,
        val verificationCode: String,
        val apiVersion: Int,
        val minClientApiVersion: Int,
        val examTitle: String,
        val isPracticeMode: Boolean,
        val requiresVerificationConfirmation: Boolean,
        val receiptPublicKeyBase64Url: String? = null,
        val capturedSpkiFingerprintHex: String? = null,
    ) : ServerConnectionResult

    data class VersionIncompatible(val supportCode: String) : ServerConnectionResult
    data class CertificateMismatch(val supportCode: String) : ServerConnectionResult
    data class RateLimited(val supportCode: String, val retryAfterMs: Long? = null) : ServerConnectionResult
    data class NetworkError(val supportCode: String, val detail: String) : ServerConnectionResult
}

sealed interface StudentLoginResult {
    data class RosterMatch(
        val studentId: String,
        val displayName: String,
        val sessionToken: String,
        val sessionId: String,
        val examId: String,
        val examTitle: String = "",
        val serverTimeMs: Long = 0L,
        val tokenExpiresAtMs: Long? = null,
        val receiptPublicKeyBase64Url: String? = null,
    ) : StudentLoginResult

    data class InvalidCredentials(val supportCode: String) : StudentLoginResult
    data class Forbidden(val supportCode: String) : StudentLoginResult
    data class AccountLocked(val supportCode: String) : StudentLoginResult
    data class SessionExists(val supportCode: String) : StudentLoginResult
    data class KeyMismatch(val supportCode: String) : StudentLoginResult
    data class VersionIncompatible(val supportCode: String) : StudentLoginResult
    data class RateLimited(val supportCode: String, val retryAfterMs: Long? = null) : StudentLoginResult
    data class CertificateMismatch(val supportCode: String) : StudentLoginResult
    data class NetworkError(val supportCode: String, val detail: String = "") : StudentLoginResult
}

data class QuestionOption(
    val id: String,
    val label: String,
    val assetId: String? = null,
)

data class Question(
    val id: String,
    val prompt: String,
    val type: QuestionType,
    val options: List<QuestionOption> = emptyList(),
    val assetIds: List<String> = emptyList(),
    val points: Double? = null,
)

data class ExamPackage(
    val examId: String,
    val sessionId: String,
    val title: String,
    val isPracticeMode: Boolean,
    val questions: List<Question>,
    val serverTimeMs: Long,
    val deadlineEpochMs: Long,
    val extensionMinutes: Int,
    val examStatus: ExamStatus,
    val instructions: String? = null,
    val receiptPublicKeyBase64Url: String? = null,
)

data class AnswerPayload(
    val selectedOptionId: String? = null,
    val selectedOptionIds: List<String> = emptyList(),
    val booleanAnswer: Boolean? = null,
    val textAnswer: String? = null,
    val isCleared: Boolean = false,
) {
    fun isEmpty(): Boolean =
        isCleared || (
            selectedOptionId.isNullOrBlank() &&
                selectedOptionIds.isEmpty() &&
                booleanAnswer == null &&
                textAnswer.isNullOrBlank()
            )

    companion object {
        const val MAX_SHORT_ANSWER_CHARS = 5000
        const val MAX_PAYLOAD_BYTES = 8 * 1024
    }
}

data class AcceptedServerAnswer(
    val questionId: String,
    val payload: AnswerPayload,
    val updatedAtMs: Long,
)

data class LocalAnswerState(
    val payload: AnswerPayload,
    val saveState: SaveState,
    val terminalStatus: AnswerAckStatus? = null,
    val terminalReason: String? = null,
)

data class AnswerEvent(
    val eventId: String,
    val examId: String,
    val sessionId: String,
    val questionId: String,
    val payloadJson: String,
    val sequenceNumber: Long,
    val clientTimestampMs: Long,
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val questionType: QuestionType? = null,
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
    }
}

data class AnswerAck(
    val eventId: String,
    val questionId: String,
    val sequenceNumber: Long,
    val serverTimeMs: Long,
    val duplicate: Boolean,
    val status: AnswerAckStatus = if (duplicate) AnswerAckStatus.DUPLICATE else AnswerAckStatus.ACCEPTED,
    val originalStatus: AnswerAckStatus? = null,
    val expectedSequence: Long? = null,
    val reason: String? = null,
) {
    /**
     * Effective terminal outcome per api/openapi.yaml 0.2.0-draft:
     * for DUPLICATE, uses [originalStatus] when provided.
     */
    fun effectiveOutcome(): AnswerAckStatus? = when (status) {
        AnswerAckStatus.DUPLICATE -> originalStatus
        else -> status
    }
}

data class AnswerBatchResult(
    val acks: List<AnswerAck>,
    val lastAcceptedSequence: Long,
    val serverTimeMs: Long,
)

data class HeartbeatResponse(
    val serverTimeMs: Long,
    val deadlineEpochMs: Long,
    val extensionMinutes: Int,
    val examStatus: ExamStatus,
    val latestMessageSeq: Long = 0L,
    val helpRequestOpen: Boolean = false,
)

enum class HelpRequestKind {
    NEED_HELP,
    TECHNICAL_PROBLEM,
}

enum class HelpRequestStatus {
    PENDING_SEND,
    OPEN,
    RESOLVED,
}

data class HelpRequestRecord(
    val requestId: String,
    val kind: HelpRequestKind,
    val status: HelpRequestStatus,
    val createdAtMs: Long,
    val resolvedAtMs: Long? = null,
    val cooldownUntilMs: Long = 0L,
)

sealed interface HelpRequestSubmitResult {
    data class ActiveOrResolved(val record: HelpRequestRecord) : HelpRequestSubmitResult
    data class RateLimited(val retryAfterMs: Long? = null) : HelpRequestSubmitResult
    data object NetworkUnavailable : HelpRequestSubmitResult
    data object TlsError : HelpRequestSubmitResult
    data object Unauthorized : HelpRequestSubmitResult
    data object Forbidden : HelpRequestSubmitResult
    data class Rejected(val detail: String = "") : HelpRequestSubmitResult
}

enum class TeacherMessageSeverity {
    INFO,
    WARNING,
}

data class TeacherMessage(
    val messageSeq: Long,
    val text: String,
    val severity: TeacherMessageSeverity,
    val sentAtMs: Long,
    val bannerDismissed: Boolean = false,
)

data class MessagesPage(
    val messages: List<TeacherMessage>,
    val latestMessageSeq: Long,
    val hasMore: Boolean,
)

enum class ReviewQuestionStatus {
    ANSWERED,
    NOT_ANSWERED,
    NOT_COUNTED,
}

data class ResyncResponse(
    val acknowledgedEventIds: Set<String>,
    val highestSequenceAcked: Long,
    val heartbeat: HeartbeatResponse,
    val submission: SubmissionResult? = null,
    val acceptedAnswers: List<AcceptedServerAnswer> = emptyList(),
)

data class SubmissionRequest(
    val examId: String,
    val sessionId: String,
    val idempotencyKey: String,
    val finalSequenceNumber: Long,
    val serverFinalized: Boolean = false,
)

data class SubmissionReceipt(
    val receiptId: String,
    val submissionId: String,
    val examId: String,
    val sessionId: String,
    val studentId: String,
    val studentName: String,
    val examTitle: String,
    val submittedAtServerMs: Long,
    val answeredCount: Int,
    val totalQuestions: Int,
    val answersSha256Hex: String,
    val signature: String,
    val verificationShortCode: String,
    val verificationStatus: ReceiptVerificationStatus = ReceiptVerificationStatus.UNVERIFIED_SIMULATOR,
    val serverFinalized: Boolean = false,
)

data class SavedReceiptRecord(
    val receipt: SubmissionReceipt,
    val savedAtMs: Long,
    val expiresAtMs: Long,
    val markedSavedByStudent: Boolean,
)

sealed interface SubmissionResult {
    data class Confirmed(val receipt: SubmissionReceipt) : SubmissionResult
    data class PendingConnection(
        val supportCode: String,
        val retryAfterMs: Long? = null,
    ) : SubmissionResult
    data class VerificationFailed(val supportCode: String, val message: String) : SubmissionResult
    data class ServerRejected(val supportCode: String, val message: String) : SubmissionResult
}

data class ObservableEvent(
    val eventId: String,
    val type: ObservableEventType,
    val clientTimestampMs: Long,
    val durationMs: Long? = null,
    val detail: String? = null,
)

sealed interface LiveServerEvent {
    data class ExamStatusChanged(
        val status: ExamStatus,
        val studentDeadlineMs: Long,
        val serverTimeMs: Long,
    ) : LiveServerEvent

    data class TimeSync(
        val serverTimeMs: Long,
    ) : LiveServerEvent

    data class SessionRevoked(
        val reason: SessionRevokeReason,
    ) : LiveServerEvent

    data class TeacherMessageReceived(
        val message: TeacherMessage,
    ) : LiveServerEvent

    data class ConnectionDegraded(
        val retryAfterMs: Long? = null,
        val closeCode: Int? = null,
    ) : LiveServerEvent

    data class TlsPinFailed(
        val supportCode: String = "ERR-TLS-02",
    ) : LiveServerEvent

    data object Reconnected : LiveServerEvent
}

class SessionExpiredException(
    val supportCode: String = "ERR-AUTH-EXPIRED",
    message: String = "Your session expired or was reset by your teacher. Sign in again with your PIN.",
) : IllegalStateException(message)

class SessionForbiddenException(
    val supportCode: String = "ERR-AUTH-FORBIDDEN",
    message: String = "Access denied for this token type.",
) : IllegalStateException(message)

class TlsCertificateValidationException(
    val supportCode: String = "ERR-TLS-02",
    message: String = "Server TLS certificate verification failed.",
    cause: Throwable? = null,
) : java.io.IOException(message, cause)

class ApiHttpException(
    val httpCode: Int,
    val errorCode: String,
    val serverMessage: String,
    val retryable: Boolean = false,
    val retryAfterMs: Long? = null,
) : java.io.IOException(serverMessage)

data class ClientError(
    val title: String,
    val message: String,
    val nextStep: String,
    val supportCode: String,
    val isTlsRescanRequired: Boolean = false,
)
