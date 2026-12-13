package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.data.DatabaseOpenResult
import com.example.core.data.ExamDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies every explicit Room migration step (1->2, 2->3, 3->4, 4->5, and full 1->5 chain)
 * using exported schema JSONs and `MigrationTestHelper`, and proves that an unknown/unsupported
 * schema version fails CLOSED without silently wiping existing student data.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExamDatabaseMigrationTest {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        ExamDatabase::class.java,
    )

    @Test
    fun `migrate 1 to 2 preserves local answers, queue, and session and creates saved_receipts`() {
        val dbName = "migration_1_2.db"
        helper.createDatabase(dbName, 1).apply {
            execSQL(
                """
                INSERT INTO local_answers
                (questionId, examId, sessionId, encryptedPayload, latestSequenceNumber, updatedAtMs, saveState)
                VALUES ('q_1', 'exam_1', 'sess_1', 'ENC:ans1', 1, 1000, 'SAVED_ON_DEVICE')
                """.trimIndent()
            )
            execSQL(
                """
                INSERT INTO queued_answer_events
                (eventId, examId, sessionId, questionId, encryptedPayload, sequenceNumber, clientTimestampMs, schemaVersion, status, retryCount, lastAttemptMs)
                VALUES ('ev_1', 'exam_1', 'sess_1', 'q_1', 'ENC:ans1', 1, 1000, 1, 'PENDING', 0, 0)
                """.trimIndent()
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(dbName, 2, true, ExamDatabase.MIGRATION_1_2)
        migrated.query("SELECT questionId, encryptedPayload, saveState FROM local_answers").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("q_1", c.getString(0))
            assertEquals("ENC:ans1", c.getString(1))
            assertEquals("SAVED_ON_DEVICE", c.getString(2))
        }
        migrated.query("SELECT eventId, sequenceNumber FROM queued_answer_events").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("ev_1", c.getString(0))
            assertEquals(1L, c.getLong(1))
        }
        // Verify saved_receipts accepts inserts
        migrated.execSQL(
            """
            INSERT INTO saved_receipts
            (receiptId, examId, encryptedReceiptJson, savedAtMs, expiresAtMs, markedSavedByStudent)
            VALUES ('rcpt_1', 'exam_1', 'ENC:rcpt', 2000, 9000, 0)
            """.trimIndent()
        )
        migrated.close()
    }

    @Test
    fun `migrate 2 to 3 preserves saved receipts and creates queued_lifecycle_events`() {
        val dbName = "migration_2_3.db"
        helper.createDatabase(dbName, 2).apply {
            execSQL(
                """
                INSERT INTO saved_receipts
                (receiptId, examId, encryptedReceiptJson, savedAtMs, expiresAtMs, markedSavedByStudent)
                VALUES ('rcpt_2', 'exam_1', 'ENC:rcpt2', 2000, 9000, 1)
                """.trimIndent()
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(dbName, 3, true, ExamDatabase.MIGRATION_2_3)
        migrated.query("SELECT receiptId, markedSavedByStudent FROM saved_receipts").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("rcpt_2", c.getString(0))
            assertEquals(1, c.getInt(1))
        }
        migrated.execSQL(
            """
            INSERT INTO queued_lifecycle_events (eventId, type, clientTimestampMs, durationMs, sent)
            VALUES ('lc_1', 'APP_BACKGROUNDED', 3000, NULL, 0)
            """.trimIndent()
        )
        migrated.close()
    }

    @Test
    fun `migrate 3 to 4 preserves answers and adds nullable terminalStatus and terminalReason`() {
        val dbName = "migration_3_4.db"
        helper.createDatabase(dbName, 3).apply {
            execSQL(
                """
                INSERT INTO local_answers
                (questionId, examId, sessionId, encryptedPayload, latestSequenceNumber, updatedAtMs, saveState)
                VALUES ('q_3', 'exam_1', 'sess_1', 'ENC:ans3', 4, 4000, 'SAVED_ON_SERVER')
                """.trimIndent()
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(dbName, 4, true, ExamDatabase.MIGRATION_3_4)
        migrated.query("SELECT questionId, saveState, terminalStatus, terminalReason FROM local_answers").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("q_3", c.getString(0))
            assertEquals("SAVED_ON_SERVER", c.getString(1))
            assertTrue(c.isNull(2))
            assertTrue(c.isNull(3))
        }
        migrated.close()
    }

    @Test
    fun `migrate 4 to 5 preserves session and answers and creates Tier 1 tables and column`() {
        val dbName = "migration_4_5.db"
        helper.createDatabase(dbName, 4).apply {
            execSQL(
                """
                INSERT INTO local_answers
                (questionId, examId, sessionId, encryptedPayload, latestSequenceNumber, updatedAtMs, saveState, terminalStatus, terminalReason)
                VALUES ('q_4', 'exam_1', 'sess_1', 'ENC:ans4', 5, 5000, 'REJECTED', 'LATE_REJECTED', 'DEADLINE_PASSED')
                """.trimIndent()
            )
            execSQL(
                """
                INSERT INTO active_session
                (id, endpointJson, studentId, studentName, encryptedSessionToken, examId, sessionId, encryptedExamJson, serverTimeAtSyncMs, elapsedAtSyncMs, serverOffsetMs, deadlineEpochMs, extensionMinutes, examStatus, submissionState, idempotencyKey, nextSequenceNumber, identityConfirmed)
                VALUES (1, '{}', 'S1', 'Sara', 'ENC:tok', 'exam_1', 'sess_1', 'ENC:exam', 1000, 500, 0, 9000, 0, 'ACTIVE', 'NONE', NULL, 6, 1)
                """.trimIndent()
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(dbName, 5, true, ExamDatabase.MIGRATION_4_5)
        migrated.query("SELECT questionId, saveState, terminalStatus FROM local_answers").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("q_4", c.getString(0))
            assertEquals("REJECTED", c.getString(1))
            assertEquals("LATE_REJECTED", c.getString(2))
        }
        migrated.query("SELECT studentId, lastShownMessageSeq FROM active_session").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("S1", c.getString(0))
            assertEquals(0L, c.getLong(1))
        }
        migrated.execSQL("INSERT INTO flagged_questions (questionId, flagged) VALUES ('q_4', 1)")
        migrated.execSQL(
            """
            INSERT INTO help_requests (id, requestId, kind, status, createdAtMs, resolvedAtMs, cooldownUntilMs)
            VALUES (1, 'req-1', 'NEED_HELP', 'OPEN', 5100, NULL, 0)
            """.trimIndent()
        )
        migrated.execSQL(
            """
            INSERT INTO teacher_messages (messageSeq, text, severity, sentAtMs, bannerDismissed)
            VALUES (1, 'Stay focused', 'INFO', 5200, 0)
            """.trimIndent()
        )
        migrated.close()
    }

    @Test
    fun `migrate 1 to 5 full chain opens cleanly with ExamDatabase DAO`() = runBlocking {
        val dbName = "migration_1_5_full.db"
        helper.createDatabase(dbName, 1).apply {
            execSQL(
                """
                INSERT INTO local_answers
                (questionId, examId, sessionId, encryptedPayload, latestSequenceNumber, updatedAtMs, saveState)
                VALUES ('q_1', 'exam_bio_101', 'sess_1', 'ENC:preserved', 7, 5000, 'SAVED_ON_DEVICE')
                """.trimIndent()
            )
            execSQL(
                """
                INSERT INTO queued_answer_events
                (eventId, examId, sessionId, questionId, encryptedPayload, sequenceNumber, clientTimestampMs, schemaVersion, status, retryCount, lastAttemptMs)
                VALUES ('ev_7', 'exam_bio_101', 'sess_1', 'q_1', 'ENC:preserved', 7, 5000, 1, 'PENDING', 0, 0)
                """.trimIndent()
            )
            close()
        }

        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.databaseBuilder(context, ExamDatabase::class.java, dbName)
            .addMigrations(*ExamDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val answers = db.examDao().getAnswersSnapshot()
            assertEquals(1, answers.size)
            assertEquals("q_1", answers.first().questionId)
            assertEquals("ENC:preserved", answers.first().encryptedPayload)
            assertNull(answers.first().terminalStatus)
            assertNull(answers.first().terminalReason)

            val queued = db.examDao().getUnacknowledgedEvents()
            assertEquals(listOf("ev_7"), queued.map { it.eventId })

            // Verify Tier 1 v5 DAO tables work on the migrated database
            db.examDao().upsertQuestionFlag(com.example.core.data.QuestionFlagEntity("q_1", true))
            assertTrue(db.examDao().getQuestionFlag("q_1")?.flagged == true)
        } finally {
            db.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun `unknown schema version fails closed without wiping existing local exam data`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "unknown_version_fail_closed.db"
        context.deleteDatabase(dbName)
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        // Create a SQLite database with an unsupported/unknown schema version (e.g. 99)
        // and store a sentinel answer row that MUST NOT be silently dropped.
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { raw ->
            raw.execSQL(
                "CREATE TABLE local_answers (questionId TEXT PRIMARY KEY NOT NULL, encryptedPayload TEXT NOT NULL)"
            )
            raw.execSQL(
                "INSERT INTO local_answers (questionId, encryptedPayload) VALUES ('q_sentinel', 'ENC:DO_NOT_WIPE')"
            )
            raw.version = 99
        }

        // openAndVerify must fail CLOSED (MigrationFailed) instead of dropping tables
        val openResult = ExamDatabase.openAndVerify(context, dbName)
        assertTrue(
            "Expected fail-closed MigrationFailed for unknown version 99, got $openResult",
            openResult is DatabaseOpenResult.MigrationFailed,
        )

        // Prove the database file and sentinel row on disk are completely intact!
        assertTrue("Database file must still exist after failed migration", dbFile.exists())
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { raw ->
            assertEquals(99, raw.version)
            raw.rawQuery("SELECT encryptedPayload FROM local_answers WHERE questionId = 'q_sentinel'", null).use { c ->
                assertTrue("Sentinel student answer must NOT be wiped!", c.moveToFirst())
                assertEquals("ENC:DO_NOT_WIPE", c.getString(0))
            }
        }

        // Only explicit user-confirmed erase recovers to a fresh Ready v4 database
        val recovered = ExamDatabase.eraseLocalDatabaseExplicitly(context, dbName)
        assertTrue(recovered is DatabaseOpenResult.Ready)
        (recovered as DatabaseOpenResult.Ready).database.close()
        context.deleteDatabase(dbName)
    }
}
