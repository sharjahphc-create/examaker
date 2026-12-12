package com.example.core.time

import android.os.SystemClock
import com.example.core.model.ExamStatus
import kotlin.math.max

data class ExamClockSnapshot(
    val serverNowMs: Long = 0L,
    val serverOffsetMs: Long = 0L,
    val deadlineEpochMs: Long = 0L,
    val remainingMs: Long = 0L,
    val extensionMinutes: Int = 0,
    val examStatus: ExamStatus = ExamStatus.ACTIVE,
)

/**
 * Computes exam countdown using monotonic elapsedRealtime anchored to the last
 * server timestamp so device wall-clock changes cannot manipulate exam timing.
 * The client never ends an exam locally; [examStatus] comes strictly from the server.
 */
class ServerClock(
    private val elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
) {
    private var anchorServerMs: Long = 0L
    private var anchorElapsedMs: Long = 0L
    private var lastOffsetMs: Long = 0L
    private var deadlineMs: Long = 0L
    private var extensionMin: Int = 0
    private var status: ExamStatus = ExamStatus.ACTIVE
    private var pausedRemainingMs: Long? = null

    fun syncFromServer(
        serverTimeMs: Long,
        deadlineEpochMs: Long,
        extensionMinutes: Int,
        examStatus: ExamStatus,
    ): ExamClockSnapshot {
        val elapsed = elapsedRealtimeMs()
        anchorServerMs = serverTimeMs
        anchorElapsedMs = elapsed
        lastOffsetMs = serverTimeMs - wallClockMs()
        deadlineMs = deadlineEpochMs
        extensionMin = extensionMinutes
        status = examStatus
        pausedRemainingMs = if (examStatus == ExamStatus.PAUSED || examStatus == ExamStatus.NOT_STARTED) {
            max(0L, deadlineEpochMs - serverTimeMs)
        } else {
            null
        }
        return currentSnapshot()
    }

    fun restoreFromPersistence(
        serverTimeAtSyncMs: Long,
        elapsedAtSyncMs: Long,
        serverOffsetMs: Long,
        deadlineEpochMs: Long,
        extensionMinutes: Int,
        examStatus: ExamStatus,
    ): ExamClockSnapshot {
        val nowElapsed = elapsedRealtimeMs()
        // If device rebooted (nowElapsed < elapsedAtSyncMs), fall back to wallClock + stored serverOffsetMs
        if (nowElapsed >= elapsedAtSyncMs && elapsedAtSyncMs > 0L) {
            anchorServerMs = serverTimeAtSyncMs
            anchorElapsedMs = elapsedAtSyncMs
        } else {
            anchorServerMs = wallClockMs() + serverOffsetMs
            anchorElapsedMs = nowElapsed
        }
        lastOffsetMs = serverOffsetMs
        deadlineMs = deadlineEpochMs
        extensionMin = extensionMinutes
        status = examStatus
        pausedRemainingMs = if (examStatus == ExamStatus.PAUSED || examStatus == ExamStatus.NOT_STARTED) {
            max(0L, deadlineEpochMs - anchorServerMs)
        } else {
            null
        }
        return currentSnapshot()
    }

    fun currentSnapshot(): ExamClockSnapshot {
        val elapsedDelta = max(0L, elapsedRealtimeMs() - anchorElapsedMs)
        val estimatedServerNow = if (anchorServerMs > 0L) anchorServerMs + elapsedDelta else 0L
        val remaining = when (status) {
            ExamStatus.ENDED -> 0L
            ExamStatus.PAUSED, ExamStatus.NOT_STARTED -> pausedRemainingMs ?: max(0L, deadlineMs - estimatedServerNow)
            ExamStatus.ACTIVE -> if (deadlineMs > 0L) max(0L, deadlineMs - estimatedServerNow) else 0L
        }
        return ExamClockSnapshot(
            serverNowMs = estimatedServerNow,
            serverOffsetMs = lastOffsetMs,
            deadlineEpochMs = deadlineMs,
            remainingMs = remaining,
            extensionMinutes = extensionMin,
            examStatus = status,
        )
    }

    fun currentOffsetMs(): Long = lastOffsetMs
    fun currentAnchorServerMs(): Long = anchorServerMs
    fun currentAnchorElapsedMs(): Long = anchorElapsedMs
}
