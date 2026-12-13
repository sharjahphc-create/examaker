package com.example.core.data

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.core.security.SafeLogger

sealed interface DatabaseOpenResult {
    data class Ready(val database: ExamDatabase) : DatabaseOpenResult
    data class MigrationFailed(
        val supportCode: String,
        val detail: String,
    ) : DatabaseOpenResult
}

@Database(
    entities = [
        LocalAnswerEntity::class,
        QueuedEventEntity::class,
        SessionStateEntity::class,
        SavedReceiptEntity::class,
        QueuedLifecycleEventEntity::class,
        QuestionFlagEntity::class,
        HelpRequestEntity::class,
        TeacherMessageEntity::class,
    ],
    version = 5,
    exportSchema = true,
)
abstract class ExamDatabase : RoomDatabase() {
    abstract fun examDao(): ExamDao

    companion object {
        const val DB_NAME = "exammaker_student.db"

        /**
         * v1 -> v2: Added encrypted receipt-only retention table (`saved_receipts`).
         */
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `saved_receipts` (
                        `receiptId` TEXT NOT NULL,
                        `examId` TEXT NOT NULL,
                        `encryptedReceiptJson` TEXT NOT NULL,
                        `savedAtMs` INTEGER NOT NULL,
                        `expiresAtMs` INTEGER NOT NULL,
                        `markedSavedByStudent` INTEGER NOT NULL,
                        PRIMARY KEY(`receiptId`)
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * v2 -> v3: Added persisted observable lifecycle event queue (`queued_lifecycle_events`).
         */
        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `queued_lifecycle_events` (
                        `eventId` TEXT NOT NULL,
                        `type` TEXT NOT NULL,
                        `clientTimestampMs` INTEGER NOT NULL,
                        `durationMs` INTEGER,
                        `sent` INTEGER NOT NULL,
                        PRIMARY KEY(`eventId`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_queued_lifecycle_events_sent` ON `queued_lifecycle_events` (`sent`)"
                )
            }
        }

        /**
         * v3 -> v4: Added terminal ack status/reason columns on `local_answers` so REJECTED and
         * LATE_REJECTED answers are preserved honestly and never displayed as saved on server.
         */
        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `local_answers` ADD COLUMN `terminalStatus` TEXT")
                db.execSQL("ALTER TABLE `local_answers` ADD COLUMN `terminalReason` TEXT")
            }
        }

        /**
         * v4 -> v5: Added Tier 1 tables (`flagged_questions`, `help_requests`, `teacher_messages`)
         * and per-session `lastShownMessageSeq` on `active_session`.
         */
        val MIGRATION_4_5: Migration = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `active_session` ADD COLUMN `lastShownMessageSeq` INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `flagged_questions` (
                        `questionId` TEXT NOT NULL,
                        `flagged` INTEGER NOT NULL,
                        PRIMARY KEY(`questionId`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `help_requests` (
                        `id` INTEGER NOT NULL,
                        `requestId` TEXT NOT NULL,
                        `kind` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `createdAtMs` INTEGER NOT NULL,
                        `resolvedAtMs` INTEGER,
                        `cooldownUntilMs` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `teacher_messages` (
                        `messageSeq` INTEGER NOT NULL,
                        `text` TEXT NOT NULL,
                        `severity` TEXT NOT NULL,
                        `sentAtMs` INTEGER NOT NULL,
                        `bannerDismissed` INTEGER NOT NULL,
                        PRIMARY KEY(`messageSeq`)
                    )
                    """.trimIndent()
                )
            }
        }

        val ALL_MIGRATIONS: Array<Migration> = arrayOf(
            MIGRATION_1_2,
            MIGRATION_2_3,
            MIGRATION_3_4,
            MIGRATION_4_5,
        )

        @Volatile
        private var INSTANCE: ExamDatabase? = null

        private fun buildDatabase(context: Context, dbName: String): ExamDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                ExamDatabase::class.java,
                dbName,
            )
                .addMigrations(*ALL_MIGRATIONS)
                .build()

        fun getInstance(context: Context): ExamDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: buildDatabase(context, DB_NAME).also { INSTANCE = it }
            }
        }

        /**
         * Opens and immediately verifies Room schema/migrations.
         * Fails CLOSED on missing migration paths or SQLite errors without dropping or deleting
         * any student data on disk.
         */
        fun openAndVerify(
            context: Context,
            dbName: String = DB_NAME,
        ): DatabaseOpenResult = synchronized(this) {
            if (dbName == DB_NAME) {
                INSTANCE?.let { existing ->
                    if (existing.isOpen) {
                        return@synchronized DatabaseOpenResult.Ready(existing)
                    }
                }
            }
            val candidate = buildDatabase(context, dbName)
            try {
                // Force immediate open & migration validation before exposing the DAO.
                candidate.openHelper.writableDatabase
                if (dbName == DB_NAME) {
                    INSTANCE = candidate
                }
                DatabaseOpenResult.Ready(candidate)
            } catch (e: IllegalStateException) {
                SafeLogger.warn("Database migration verification failed closed")
                runCatching { candidate.close() }
                DatabaseOpenResult.MigrationFailed(
                    supportCode = "ERR-DB-MIGRATION",
                    detail = e.message ?: "Missing Room migration path",
                )
            } catch (e: SQLiteException) {
                SafeLogger.warn("Database SQLite open failed closed")
                runCatching { candidate.close() }
                DatabaseOpenResult.MigrationFailed(
                    supportCode = "ERR-DB-SQLITE",
                    detail = e.message ?: "SQLite error opening exam database",
                )
            }
        }

        /**
         * Explicitly erases the local exam database ONLY after a confirmed user recovery action,
         * then opens a clean v4 database.
         */
        fun eraseLocalDatabaseExplicitly(
            context: Context,
            dbName: String = DB_NAME,
        ): DatabaseOpenResult = synchronized(this) {
            if (dbName == DB_NAME) {
                runCatching { INSTANCE?.close() }
                INSTANCE = null
            }
            context.applicationContext.deleteDatabase(dbName)
            openAndVerify(context, dbName)
        }
    }
}
