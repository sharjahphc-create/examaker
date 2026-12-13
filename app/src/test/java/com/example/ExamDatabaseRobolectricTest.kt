package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.data.ExamDao
import com.example.core.data.ExamDatabase
import com.example.core.data.LocalAnswerEntity
import com.example.core.data.QueuedEventEntity
import com.example.core.data.QueuedLifecycleEventEntity
import com.example.core.data.SavedReceiptEntity
import com.example.core.data.SessionStateEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies real Room/SQLite queries, transactions, ordering, and post-submission wipe.
 * Runs in online CI environments (GitHub Actions); Robolectric cannot download runtime SDK
 * jars inside offline sandboxes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExamDatabaseRobolectricTest {

    private lateinit var db: ExamDatabase
    private lateinit var dao: ExamDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, ExamDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.examDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `room stores answers in transaction, orders events by sequence, and retains only non-expired receipts after wipe`() = runBlocking {
        dao.upsertSession(
            SessionStateEntity(
                id = 1,
                endpointJson = """{"host":"192.168.1.40","port":8443,"joinCode":"BIO-101"}""",
                studentId = "S1001",
                studentName = "Sara Ahmed",
                encryptedSessionToken = "ENC:tok",
                examId = "exam_bio_101",
                sessionId = "sess_1",
                encryptedExamJson = "ENC:{}",
                serverTimeAtSyncMs = 1_000L,
                elapsedAtSyncMs = 500L,
                serverOffsetMs = 500L,
                deadlineEpochMs = 100_000L,
                extensionMinutes = 0,
                examStatus = "ACTIVE",
                identityConfirmed = true,
            )
        )

        dao.saveAnswerAndEnqueueEvent(
            answer = LocalAnswerEntity("q_1", "exam_bio_101", "sess_1", "ENC:a", 2L, 2000L),
            event = QueuedEventEntity("ev-2", "exam_bio_101", "sess_1", "q_1", "ENC:a", 2L, 2000L),
            nextSeq = 3L,
        )
        dao.saveAnswerAndEnqueueEvent(
            answer = LocalAnswerEntity("q_2", "exam_bio_101", "sess_1", "ENC:b", 1L, 1500L),
            event = QueuedEventEntity("ev-1", "exam_bio_101", "sess_1", "q_2", "ENC:b", 1L, 1500L),
            nextSeq = 3L,
        )

        val ordered = dao.getUnacknowledgedEvents()
        assertEquals(listOf("ev-1", "ev-2"), ordered.map { it.eventId })
        assertEquals(3L, dao.getSession()?.nextSequenceNumber)

        dao.upsertSavedReceipt(
            SavedReceiptEntity("rcpt-active", "exam_bio_101", "ENC:receipt1", savedAtMs = 5000L, expiresAtMs = 50_000L)
        )
        dao.upsertSavedReceipt(
            SavedReceiptEntity("rcpt-expired", "exam_bio_101", "ENC:receipt2", savedAtMs = 1000L, expiresAtMs = 4000L)
        )

        dao.insertLifecycleEvent(
            QueuedLifecycleEventEntity("lc-1", "APP_BACKGROUNDED", 3000L, durationMs = null, sent = false)
        )
        assertEquals(1, dao.getUnsentLifecycleEvents().size)

        dao.wipeExamDataAfterSubmission()
        assertTrue(dao.getAnswersSnapshot().isEmpty())
        assertTrue(dao.getUnacknowledgedEvents().isEmpty())
        assertTrue(dao.getUnsentLifecycleEvents().isEmpty())
        assertNull(dao.getSession())

        dao.pruneExpiredReceipts(nowMs = 5000L)
        val retained = dao.observeSavedReceipts(nowMs = 5000L).first()
        assertEquals(1, retained.size)
        assertEquals("rcpt-active", retained.first().receiptId)
    }
}
