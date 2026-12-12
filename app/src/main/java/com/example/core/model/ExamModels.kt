package com.example.core.model

enum class QuestionType {
    SINGLE_CHOICE,
    MULTIPLE_SELECT,
    TRUE_FALSE,
    SHORT_ANSWER,
}

enum class ExamStatus {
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
}

enum class ObservableEventType {
    APP_BACKGROUNDED,
    APP_FOREGROUNDED,
    WINDOW_FOCUS_LOST,
    SCREEN_PROTECTION_UNAVAILABLE,
}

enum class ReceiptVerificationStatus {
    UNVERIFIED_SIMULATOR,
    VERIFIED_ED25519,
    VERIFICATION_FAILED,
}

data class ExamServerEndpoint(
    val host: String,
    val port: Int,
    val joinCode: String,
    val certFingerprint: String? = null,
    val joinedViaQr: Boolean = false,
    val qrVersion: Int = 1,
    val receiptPublicKeyBase64Url: String? = null,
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
    ) : ServerConnectionResult

    data class VersionIncompatible(val supportCode: String) : ServerConnectionResult
    data class CertificateMismatch(val supportCode: String) : ServerConnectionResult
    data class NetworkError(val supportCode: String, val detail: String) : ServerConnectionResult
}

sealed interface StudentLoginResult {
    data class RosterMatch(
        val studentId: String,
        val displayName: String,
        val sessionToken: String,
        val sessionId: String,
        val examId: String,
    ) : StudentLoginResult

    data class InvalidCredentials(val supportCode: String) : StudentLoginResult
    data class AccountLocked(val supportCode: String) : StudentLoginResult
    data class NetworkError(val supportCode: String) : StudentLoginResult
}

data class QuestionOption(
    val id: String,
    val label: String,
)

data class Question(
    val id: String,
    val prompt: String,
    val type: QuestionType,
    val options: List<QuestionOption> = emptyList(),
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
}

data class AnswerEvent(
    val eventId: String,
    val examId: String,
    val sessionId: String,
    val questionId: String,
    val payloadJson: String,
    val sequenceNumber: Long,
    val clientTimestampMs: Long,
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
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
)

data class HeartbeatResponse(
    val serverTimeMs: Long,
    val deadlineEpochMs: Long,
    val extensionMinutes: Int,
    val examStatus: ExamStatus,
)

data class ResyncResponse(
    val acknowledgedEventIds: Set<String>,
    val highestSequenceAcked: Long,
    val heartbeat: HeartbeatResponse,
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
    data class PendingConnection(val supportCode: String) : SubmissionResult
    data class ServerRejected(val supportCode: String, val message: String) : SubmissionResult
}

data class ObservableEvent(
    val eventId: String,
    val type: ObservableEventType,
    val clientTimestampMs: Long,
    val detail: String? = null,
)

data class ClientError(
    val title: String,
    val message: String,
    val nextStep: String,
    val supportCode: String,
)
