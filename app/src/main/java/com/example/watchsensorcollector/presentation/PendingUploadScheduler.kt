package com.example.watchsensorcollector.presentation

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.util.Log
import androidx.core.content.ContextCompat
import kotlin.math.max

object PendingUploadScheduler {
    private const val TAG = "PendingUploadScheduler"
    private const val DELAYED_UPLOAD_JOB_ID = 702031
    private const val CHARGING_UPLOAD_JOB_ID = 702032
    private const val FOREGROUND_UPLOAD_THROTTLE_MS = 10 * 60 * 1000L
    private const val IN_PROGRESS_RECHECK_MS = 60 * 1000L
    private const val NON_CHARGING_DEADLINE_MS = 2 * 60 * 60 * 1000L
    private const val PREFS_NAME = "pending_upload_scheduler"
    private const val KEY_FAILURE_COUNT = "failure_count"
    private const val KEY_NEXT_AUTO_UPLOAD_AT_MS = "next_auto_upload_at_ms"
    private var lastForegroundUploadStartMs = 0L

    fun scheduleIfPending(context: Context, reason: String = "unspecified") {
        val appContext = context.applicationContext
        if (!FirebaseBackupUploader.hasPendingUploadWork(appContext)) return

        val nowMs = System.currentTimeMillis()
        val nextAllowedMs = prefs(appContext).getLong(KEY_NEXT_AUTO_UPLOAD_AT_MS, 0L)
        val backoffDelayMs = max(0L, nextAllowedMs - nowMs)

        scheduleJobOnly(
            appContext,
            requireCharging = true,
            minimumLatencyMs = backoffDelayMs,
            reason = "$reason:charging"
        )
        scheduleJobOnly(
            appContext,
            requireCharging = false,
            minimumLatencyMs = backoffDelayMs,
            overrideDeadlineMs = NON_CHARGING_DEADLINE_MS,
            reason = "$reason:network_delayed"
        )
    }

    fun startForegroundUploadForUserAction(context: Context) {
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastForegroundUploadStartMs < FOREGROUND_UPLOAD_THROTTLE_MS) {
            return
        }
        lastForegroundUploadStartMs = nowMs

        val participantId = CollectionScheduler.participantId(context)
        val intent = Intent(context, PendingUploadForegroundService::class.java).apply {
            putExtra(PendingUploadForegroundService.EXTRA_PARTICIPANT_ID, participantId)
        }
        runCatching {
            ContextCompat.startForegroundService(context, intent)
        }.onFailure { error ->
            lastForegroundUploadStartMs = 0L
            Log.w(TAG, "Could not start foreground pending upload; job fallback remains scheduled", error)
            scheduleIfPending(context, reason = "foreground_start_failed")
        }
    }

    fun scheduleJobOnly(
        context: Context,
        requireCharging: Boolean = false,
        minimumLatencyMs: Long = 0L,
        overrideDeadlineMs: Long? = null,
        reason: String = "job_only"
    ) {
        val appContext = context.applicationContext
        val participantId = CollectionScheduler.participantId(appContext)
        if (!FirebaseBackupUploader.hasPendingUploadWork(appContext)) return
        val jobId = if (requireCharging) CHARGING_UPLOAD_JOB_ID else DELAYED_UPLOAD_JOB_ID

        val jobInfo = JobInfo.Builder(
            jobId,
            ComponentName(appContext, PendingUploadJobService::class.java)
        )
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setRequiresCharging(requireCharging)
            .setMinimumLatency(minimumLatencyMs)
            .setPersisted(true)
            .apply {
                if (overrideDeadlineMs != null) {
                    setOverrideDeadline(max(minimumLatencyMs, overrideDeadlineMs))
                }
            }
            .setExtras(
                PersistableBundle().apply {
                    putString(PendingUploadJobService.EXTRA_PARTICIPANT_ID, participantId)
                }
            )
            .build()

        val result = appContext
            .getSystemService(JobScheduler::class.java)
            .schedule(jobInfo)
        Log.i(
            TAG,
            "Pending upload job scheduled id=$jobId charging=$requireCharging " +
                    "latencyMs=$minimumLatencyMs deadlineMs=$overrideDeadlineMs " +
                    "reason=$reason result=$result"
        )
    }

    fun recordAutomaticUploadFinished(
        context: Context,
        pendingRemaining: Boolean,
        failed: Boolean
    ) {
        val appContext = context.applicationContext
        if (!pendingRemaining) {
            prefs(appContext).edit()
                .remove(KEY_FAILURE_COUNT)
                .remove(KEY_NEXT_AUTO_UPLOAD_AT_MS)
                .apply()
            cancel(appContext)
            Log.i(TAG, "Pending upload completed; jobs canceled")
            return
        }

        val prefs = prefs(appContext)
        if (!failed) {
            prefs.edit()
                .remove(KEY_FAILURE_COUNT)
                .remove(KEY_NEXT_AUTO_UPLOAD_AT_MS)
                .apply()
            Log.i(TAG, "Pending upload remains after successful run; scheduling immediate follow-up")
            scheduleIfPending(appContext, reason = "automatic_upload_pending_followup")
            return
        }
        val nextFailureCount = prefs.getInt(KEY_FAILURE_COUNT, 0) + 1
        val delayMs = retryDelayMs(nextFailureCount)
        val nextAllowedMs = System.currentTimeMillis() + delayMs
        prefs.edit()
            .putInt(KEY_FAILURE_COUNT, nextFailureCount)
            .putLong(KEY_NEXT_AUTO_UPLOAD_AT_MS, nextAllowedMs)
            .apply()

        Log.w(
            TAG,
            "Pending upload remains; scheduling retry failureCount=$nextFailureCount " +
                    "delayMs=$delayMs failed=$failed"
        )
        scheduleIfPending(appContext, reason = "automatic_upload_incomplete")
    }

    fun recordAutomaticUploadAlreadyRunning(context: Context) {
        val appContext = context.applicationContext
        if (!FirebaseBackupUploader.hasPendingUploadWork(appContext)) {
            cancel(appContext)
            return
        }

        val nowMs = System.currentTimeMillis()
        val nextAllowedMs = prefs(appContext).getLong(KEY_NEXT_AUTO_UPLOAD_AT_MS, 0L)
        val delayMs = max(IN_PROGRESS_RECHECK_MS, nextAllowedMs - nowMs)
        Log.i(TAG, "Pending upload run already active; rechecking delayMs=$delayMs")
        scheduleJobOnly(
            appContext,
            requireCharging = true,
            minimumLatencyMs = delayMs,
            reason = "already_running:charging"
        )
        scheduleJobOnly(
            appContext,
            requireCharging = false,
            minimumLatencyMs = delayMs,
            overrideDeadlineMs = NON_CHARGING_DEADLINE_MS,
            reason = "already_running:network"
        )
    }

    fun cancel(context: Context) {
        val jobScheduler = context.applicationContext
            .getSystemService(JobScheduler::class.java)
        jobScheduler.cancel(DELAYED_UPLOAD_JOB_ID)
        jobScheduler.cancel(CHARGING_UPLOAD_JOB_ID)
    }

    private fun retryDelayMs(failureCount: Int): Long {
        return when (failureCount) {
            0 -> 0L
            1 -> 5 * 60 * 1000L
            2 -> 15 * 60 * 1000L
            3 -> 30 * 60 * 1000L
            else -> 60 * 60 * 1000L
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
