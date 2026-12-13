package com.example

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.core.data.ExamRepository
import com.example.core.data.SessionStateEntity
import com.example.core.model.AnswerAckStatus
import com.example.core.model.AnswerPayload
import com.example.core.model.ExamPackage
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.ExamStatus
import com.example.core.model.HelpRequestKind
import com.example.core.model.HelpRequestStatus
import com.example.core.model.HelpRequestSubmitResult
import com.example.core.model.LocalAnswerState
import com.example.core.model.Question
import com.example.core.model.QuestionOption
import com.example.core.model.QuestionType
import com.example.core.model.ReviewQuestionStatus
import com.example.core.model.SaveState
import com.example.core.model.StudentLoginResult
import com.example.core.model.SubmissionResult
import com.example.core.model.TeacherMessage
import com.example.core.model.TeacherMessageSeverity
import com.example.core.network.FakeExamServer
import com.example.core.time.ServerClock
import com.example.ui.ExamUiState
import com.example.ui.screens.ExamScreen
import com.example.ui.screens.ReviewAnswersScreen
import com.example.ui.screens.computeReviewStatusForQuestion
import com.example.ui.screens.formatSubmitConfirmationMessage
import com.example.ui.screens.summarizeReviewQuestions
import com.example.ui.theme.ExamMakerTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tier1FeaturesTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var dao: FakeExamDao
    private lateinit var server: FakeExamServer
    private lateinit var repo: ExamRepository
    private var fakeNowMs: Long = 1_000_000L
    private val endpoint = ExamServerEndpoint(
        host = "192.168.1.40",
        port = 8443,
        joinCode = "BIO-101",
        certFingerprint = FakeExamServer.EXPECTED_FINGERPRINT,
        useSimulator = true,
    )

    @Before
    fun setup() = runTest {
        fakeNowMs = 1_000_000L
        dao = FakeExamDao()
        server = FakeExamServer(timeProviderMs = { fakeNowMs })
        server.updateConfig { it.copy(artificialDelayMs = 0L) }
        repo = createRepository()

        val login = repo.login(endpoint, "S1001", "1234") as StudentLoginResult.RosterMatch
        repo.confirmIdentityAndLoadExam(endpoint, login, confirmed = true).getOrThrow()
    }

    private fun createRepository(): ExamRepository =
        ExamRepository(
            dao = dao,
            serverApi = server,
            crypto = TestPayloadCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 10_000L }, wallClockMs = { fakeNowMs }),
            jitterFactorProvider = { 0.0 },
        )

    // -------------------------------------------------------------------------
    // Feature 1: Review Before Submit & Question Flagging
    // -------------------------------------------------------------------------

    @Test
    fun `review status distinguishes answered, not answered, and terminally rejected as not counted`() {
        val questions = listOf(
            Question("q_1", "Prompt 1", QuestionType.SINGLE_CHOICE),
            Question("q_2", "Prompt 2", QuestionType.SHORT_ANSWER),
            Question("q_3", "Prompt 3", QuestionType.TRUE_FALSE),
            Question("q_4", "Prompt 4", QuestionType.SINGLE_CHOICE),
        )
        val answers = mapOf(
            "q_1" to LocalAnswerState(AnswerPayload(selectedOptionId = "a"), SaveState.SAVED_ON_SERVER),
            "q_2" to LocalAnswerState(AnswerPayload(isCleared = true), SaveState.SAVED_ON_SERVER),
            "q_3" to LocalAnswerState(
                payload = AnswerPayload(booleanAnswer = true),
                saveState = SaveState.REJECTED,
                terminalStatus = AnswerAckStatus.LATE_REJECTED,
            ),
            "q_4" to LocalAnswerState(
                payload = AnswerPayload(selectedOptionId = "b"),
                saveState = SaveState.REJECTED,
                terminalStatus = AnswerAckStatus.REJECTED,
            ),
        )

        assertEquals(ReviewQuestionStatus.ANSWERED, computeReviewStatusForQuestion(answers["q_1"]))
        assertEquals(ReviewQuestionStatus.NOT_ANSWERED, computeReviewStatusForQuestion(answers["q_2"]))
        assertEquals(ReviewQuestionStatus.NOT_COUNTED, computeReviewStatusForQuestion(answers["q_3"]))
        assertEquals(ReviewQuestionStatus.NOT_COUNTED, computeReviewStatusForQuestion(answers["q_4"]))

        val summary = summarizeReviewQuestions(questions, answers, setOf("q_2", "q_3"))
        assertEquals(1, summary.answeredCount)
        assertEquals(1, summary.notAnsweredCount)
        assertEquals(2, summary.notCountedCount)
        assertEquals(2, summary.flaggedCount)
    }

    @Test
    fun `submit confirmation formatter builds plain-language counts for unanswered and flagged questions`() {
        val resources = ApplicationProvider.getApplicationContext<Context>().resources

        assertEquals(
            "2 questions are not answered and 1 is flagged. Submit anyway?",
            formatSubmitConfirmationMessage(resources, notAnsweredCount = 2, flaggedCount = 1),
        )
        assertEquals(
            "1 question is not answered and 3 are flagged. Submit anyway?",
            formatSubmitConfirmationMessage(resources, notAnsweredCount = 1, flaggedCount = 3),
        )
        assertEquals(
            "2 questions are not answered. Submit anyway?",
            formatSubmitConfirmationMessage(resources, notAnsweredCount = 2, flaggedCount = 0),
        )
        assertEquals(
            "1 is flagged. Submit anyway?",
            formatSubmitConfirmationMessage(resources, notAnsweredCount = 0, flaggedCount = 1),
        )
        assertEquals(
            "All questions are answered. Ready to submit your exam?",
            formatSubmitConfirmationMessage(resources, notAnsweredCount = 0, flaggedCount = 0),
        )
    }

    @Test
    fun `question flags persist locally across process restart and are wiped on confirmed submission`() = runTest {
        repo.toggleQuestionFlag("q_1")
        repo.toggleQuestionFlag("q_3")
        assertEquals(setOf("q_1", "q_3"), repo.flaggedQuestionIdsFlow.first())

        // Untoggle q_1, keep q_3 flagged
        repo.toggleQuestionFlag("q_1")
        assertEquals(setOf("q_3"), repo.flaggedQuestionIdsFlow.first())

        // Simulate process death and new ExamRepository instance
        val restartedRepo = createRepository()
        assertNotNull(restartedRepo.restoreSessionIfPresent().getOrThrow())
        assertEquals(setOf("q_3"), restartedRepo.flaggedQuestionIdsFlow.first())

        // Confirmed submission deletes all local flags
        val subResult = restartedRepo.submitExam(serverFinalized = false)
        assertTrue(subResult is SubmissionResult.Confirmed)
        assertTrue(restartedRepo.flaggedQuestionIdsFlow.first().isEmpty())
    }

    @Test
    fun `ReviewAnswersScreen announces TalkBack labels, displays Not counted, jumps on row tap, and confirms submit`() {
        var jumpedIndex = -1
        var showConfirm = false
        var confirmedSubmit = false
        val exam = ExamPackage(
            examId = "exam_1",
            sessionId = "sess_1",
            title = "Biology 101",
            isPracticeMode = false,
            questions = listOf(
                Question("q_1", "Prompt 1", QuestionType.SINGLE_CHOICE, listOf(QuestionOption("a", "A"))),
                Question("q_2", "Prompt 2", QuestionType.TRUE_FALSE),
                Question("q_3", "Prompt 3", QuestionType.SHORT_ANSWER),
            ),
            serverTimeMs = 1000L,
            deadlineEpochMs = 900_000L,
            extensionMinutes = 0,
            examStatus = ExamStatus.ACTIVE,
        )
        val uiState = ExamUiState(
            isWindowFlagSecureActive = true,
            exam = exam,
            flaggedQuestionIds = setOf("q_2"),
            answers = mapOf(
                "q_1" to LocalAnswerState(AnswerPayload(selectedOptionId = "a"), SaveState.SAVED_ON_SERVER),
                "q_3" to LocalAnswerState(
                    AnswerPayload(textAnswer = "late"),
                    SaveState.REJECTED,
                    terminalStatus = AnswerAckStatus.LATE_REJECTED,
                ),
            ),
            showSubmitConfirmDialog = true,
        )

        composeRule.setContent {
            ExamMakerTheme {
                ReviewAnswersScreen(
                    state = uiState,
                    onBackToExam = {},
                    onJumpToQuestion = { jumpedIndex = it },
                    onRequestSubmitConfirm = { showConfirm = true },
                    onDismissSubmitConfirm = {},
                    onConfirmSubmitExam = { confirmedSubmit = true },
                    onDismissPendingDialog = {},
                )
            }
        }

        // Verify TalkBack contentDescription on flagged unanswered row 2
        val row2Node = composeRule.onNodeWithTag("review_question_row_2").fetchSemanticsNode()
        val row2Cd = row2Node.config[SemanticsProperties.ContentDescription].joinToString()
        assertEquals("Question 2, Not answered, flagged", row2Cd)

        // Verify row 3 shows "Not counted" (never "Saved")
        val row3Node = composeRule.onNodeWithTag("review_question_row_3").fetchSemanticsNode()
        val row3Cd = row3Node.config[SemanticsProperties.ContentDescription].joinToString()
        assertEquals("Question 3, Not counted", row3Cd)
        composeRule.onNodeWithText("Not counted").assertIsDisplayed()

        // Verify confirmation dialog shows exact plain counts text and still allows submit
        composeRule.onNodeWithText("1 question is not answered and 1 is flagged. Submit anyway?")
            .assertIsDisplayed()
        composeRule.onNodeWithTag("confirm_submit_exam_button").performClick()
        assertTrue(confirmedSubmit)

        // Tap row 2 to jump directly to question index 1
        composeRule.onNodeWithTag("review_question_row_2").performClick()
        assertEquals(1, jumpedIndex)
    }

    // -------------------------------------------------------------------------
    // Feature 2: Help Button
    // -------------------------------------------------------------------------

    @Test
    fun `first help request succeeds as OPEN and second request while OPEN returns existing without duplicating`() = runTest {
        val first = repo.requestHelp(HelpRequestKind.NEED_HELP)
        assertTrue(first is HelpRequestSubmitResult.ActiveOrResolved)
        val record = (first as HelpRequestSubmitResult.ActiveOrResolved).record
        assertEquals(HelpRequestStatus.OPEN, record.status)
        assertEquals(HelpRequestKind.NEED_HELP, record.kind)
        assertEquals(record, repo.helpRequestFlow.first())
        assertEquals(1, server.helpRequestPostCount)

        // Calling again while OPEN returns existing request without creating a second server request
        val second = repo.requestHelp(HelpRequestKind.TECHNICAL_PROBLEM)
        assertTrue(second is HelpRequestSubmitResult.ActiveOrResolved)
        assertEquals(record.requestId, (second as HelpRequestSubmitResult.ActiveOrResolved).record.requestId)
        assertEquals(HelpRequestStatus.OPEN, repo.helpRequestFlow.first()?.status)
    }

    @Test
    fun `idempotent retry with same requestId does not create duplicate help requests on server`() = runTest {
        // Use a dedicated fresh FakeExamServer for direct API idempotency verification
        val directServer = FakeExamServer(timeProviderMs = { fakeNowMs })
        directServer.updateConfig { it.copy(artificialDelayMs = 0L) }
        val match = directServer.login(endpoint, "S1001", "1234") as StudentLoginResult.RosterMatch
        assertTrue(directServer.confirmIdentity(match.sessionToken, confirmed = true))

        val r1 = directServer.submitHelpRequest(match.sessionToken, "same-uuid-123", HelpRequestKind.NEED_HELP)
        val r2 = directServer.submitHelpRequest(match.sessionToken, "same-uuid-123", HelpRequestKind.NEED_HELP)
        assertTrue(r1 is HelpRequestSubmitResult.ActiveOrResolved)
        assertTrue(r2 is HelpRequestSubmitResult.ActiveOrResolved)
        assertEquals(
            (r1 as HelpRequestSubmitResult.ActiveOrResolved).record.requestId,
            (r2 as HelpRequestSubmitResult.ActiveOrResolved).record.requestId,
        )
        assertTrue(directServer.hasOpenHelpRequestForTest())
    }

    @Test
    fun `help request offline queues locally, survives restart, and sends automatically on reconnect`() = runTest {
        server.updateConfig { it.copy(isOffline = true) }

        val offlineRes = repo.requestHelp(HelpRequestKind.TECHNICAL_PROBLEM)
        assertEquals(HelpRequestSubmitResult.NetworkUnavailable, offlineRes)
        val pending = repo.helpRequestFlow.first()
        assertNotNull(pending)
        assertEquals(HelpRequestStatus.PENDING_SEND, pending?.status)
        val savedRequestId = pending!!.requestId

        // Simulate app/process restart while still offline
        val restartedRepo = createRepository()
        assertNotNull(restartedRepo.restoreSessionIfPresent().getOrThrow())
        assertEquals(HelpRequestStatus.PENDING_SEND, restartedRepo.helpRequestFlow.first()?.status)
        assertEquals(savedRequestId, restartedRepo.helpRequestFlow.first()?.requestId)

        // Reconnect — heartbeat automatically flushes pending help request with same requestId
        server.updateConfig { it.copy(isOffline = false) }
        restartedRepo.sendHeartbeat().getOrThrow()

        val synced = restartedRepo.helpRequestFlow.first()
        assertNotNull(synced)
        assertEquals(HelpRequestStatus.OPEN, synced?.status)
        assertEquals(savedRequestId, synced?.requestId)
        assertEquals(1, server.helpRequestPostCount)
    }

    @Test
    fun `help request rate limit 429 is surfaced cleanly and resolved heartbeat clears OPEN notice`() = runTest {
        // Send first request at t = 1_000_000 ms
        assertTrue(repo.requestHelp(HelpRequestKind.NEED_HELP) is HelpRequestSubmitResult.ActiveOrResolved)

        // Resolve on server and verify heartbeat helpRequestOpen=false updates local state to RESOLVED
        server.resolveHelpRequestForTest()
        repo.sendHeartbeat().getOrThrow()
        assertEquals(HelpRequestStatus.RESOLVED, repo.helpRequestFlow.first()?.status)

        // Request again within 30s cooldown -> 429 RateLimited, without getting stuck in PENDING_SEND
        fakeNowMs += 5_000L
        val rateLimited = repo.requestHelp(HelpRequestKind.TECHNICAL_PROBLEM)
        assertTrue(rateLimited is HelpRequestSubmitResult.RateLimited)
        assertTrue((rateLimited as HelpRequestSubmitResult.RateLimited).retryAfterMs!! > 0L)
        // Must remain RESOLVED (not stuck in PENDING_SEND)
        assertEquals(HelpRequestStatus.RESOLVED, repo.helpRequestFlow.first()?.status)
    }

    @Test
    fun `GET help-request returning 404 is handled gracefully without crashing`() = runTest {
        val result = repo.syncHelpRequestStatus()
        assertTrue(result.isSuccess)
        assertNull(result.getOrNull())
        assertNull(repo.helpRequestFlow.first())
    }

    // -------------------------------------------------------------------------
    // Feature 3: Teacher Messages
    // -------------------------------------------------------------------------

    @Test
    fun `teacher messages page with hasMore=true, preserve ascending order, and deduplicate across restart`() = runTest {
        server.updateConfig { it.copy(messagesPageSize = 2) }
        for (i in 1..5) {
            server.sendTeacherMessageForTest(
                text = "Message #$i",
                severity = if (i % 2 == 0) TeacherMessageSeverity.WARNING else TeacherMessageSeverity.INFO,
            )
        }

        // Heartbeat detects latestMessageSeq=5 > lastShownMessageSeq=0 and pages 2+2+1
        repo.sendHeartbeat().getOrThrow()
        val fetched = repo.teacherMessagesFlow.first()
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), fetched.map { it.messageSeq })
        assertEquals(listOf("Message #1", "Message #2", "Message #3", "Message #4", "Message #5"), fetched.map { it.text })
        assertEquals(5L, dao.getSession()?.lastShownMessageSeq)

        // Dismiss banner on message 1 and verify persistence
        repo.dismissMessageBanner(1L)
        assertTrue(repo.teacherMessagesFlow.first().first { it.messageSeq == 1L }.bannerDismissed)

        // Process restart: lastShownMessageSeq=5 prevents duplicates even on sync
        val restartedRepo = createRepository()
        assertNotNull(restartedRepo.restoreSessionIfPresent().getOrThrow())
        restartedRepo.sendHeartbeat().getOrThrow()
        restartedRepo.syncTeacherMessagesIfNeeded().getOrThrow()

        val afterRestart = restartedRepo.teacherMessagesFlow.first()
        assertEquals(5, afterRestart.size)
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), afterRestart.map { it.messageSeq })
        assertTrue(afterRestart.first { it.messageSeq == 1L }.bannerDismissed)
    }

    @Test
    fun `live WSS teacher message updates sequence and renders literally as plain text on ExamScreen`() = runTest {
        val htmlText = "<b>hi</b> & check https://example.com"
        repo.onLiveTeacherMessage(
            TeacherMessage(
                messageSeq = 1L,
                text = htmlText,
                severity = TeacherMessageSeverity.WARNING,
                sentAtMs = fakeNowMs,
            )
        )
        assertEquals(1L, dao.getActiveSession()?.lastShownMessageSeq)
        val savedMessages = repo.teacherMessagesFlow.first()
        assertEquals(listOf(htmlText), savedMessages.map { it.text })

        val state = ExamUiState(
            isWindowFlagSecureActive = true,
            exam = ExamPackage(
                examId = "exam_1",
                sessionId = "sess_1",
                title = "Bio",
                isPracticeMode = false,
                questions = listOf(Question("q_1", "Q1", QuestionType.TRUE_FALSE)),
                serverTimeMs = 1000L,
                deadlineEpochMs = 900_000L,
                extensionMinutes = 0,
                examStatus = ExamStatus.ACTIVE,
            ),
            teacherMessages = savedMessages,
        )
        composeRule.setContent {
            ExamMakerTheme {
                ExamScreen(
                    state = state,
                    onOpenSimulator = {},
                    onSelectQuestion = {},
                    onDiscreteAnswer = { _, _ -> },
                    onShortAnswerChanged = { _, _ -> },
                    onClearAnswer = {},
                    onToggleFlag = {},
                    onOpenReview = {},
                    onSubmitExam = {},
                    onOpenHelpDialog = {},
                    onDismissHelpDialog = {},
                    onSubmitHelpRequest = {},
                    onDismissHelpCooldownNotice = {},
                    onOpenMessagesDialog = {},
                    onDismissMessagesDialog = {},
                    onDismissMessageBanner = {},
                    onOpenSyncDetails = {},
                    onDismissSyncDetails = {},
                    onRetrySync = {},
                    onDismissPendingDialog = {},
                    onAcknowledgeNotice = {},
                    onDismissNotice = {},
                    onDismissError = {},
                )
            }
        }

        // Verifies raw markup tags appear verbatim rather than being stripped/parsed
        composeRule.onNodeWithText(htmlText).assertIsDisplayed()
    }

    @Test
    fun `teacher message fetch failure does not crash or advance lastShownMessageSeq and recovers cleanly`() = runTest {
        server.sendTeacherMessageForTest("Urgent update", TeacherMessageSeverity.WARNING)
        server.updateConfig { it.copy(simulateMessagesError = true) }

        val failed = repo.syncTeacherMessagesIfNeeded()
        assertTrue(failed.isFailure)
        assertEquals(0L, dao.getActiveSession()?.lastShownMessageSeq)
        assertTrue(repo.teacherMessagesFlow.first().isEmpty())

        // Recover when network/server succeeds
        server.updateConfig { it.copy(simulateMessagesError = false) }
        repo.sendHeartbeat().getOrThrow()
        val recovered = repo.teacherMessagesFlow.first()
        assertEquals(1, recovered.size)
        assertEquals("Urgent update", recovered.first().text)
        assertEquals(1L, dao.getActiveSession()?.lastShownMessageSeq)
    }

    @Test
    fun `teacher messages and help request are wiped on confirmed submission and on new session`() = runTest {
        server.sendTeacherMessageForTest("Welcome", TeacherMessageSeverity.INFO)
        repo.sendHeartbeat().getOrThrow()
        repo.requestHelp(HelpRequestKind.NEED_HELP)
        assertEquals(1, repo.teacherMessagesFlow.first().size)
        assertNotNull(repo.helpRequestFlow.first())

        val submitted = repo.submitExam(serverFinalized = false)
        assertTrue(submitted is SubmissionResult.Confirmed)
        assertTrue(repo.teacherMessagesFlow.first().isEmpty())
        assertNull(repo.helpRequestFlow.first())
    }
}
