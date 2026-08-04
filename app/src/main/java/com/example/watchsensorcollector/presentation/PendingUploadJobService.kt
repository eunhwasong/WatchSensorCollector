package com.example.watchsensorcollector.presentation

import android.app.job.JobParameters
import android.app.job.JobService
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class PendingUploadJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters): Boolean {
        val expectedEndMs = CollectionStateStore.expectedEndMs(this)
        if (CollectionStateStore.isCollecting(this) &&
            (expectedEndMs <= 0L || expectedEndMs > System.currentTimeMillis())
        ) {
            PendingUploadScheduler.scheduleIfPending(this, reason = "collection_active")
            jobFinished(params, false)
            return false
        }

        val participantId = params.extras.getString(EXTRA_PARTICIPANT_ID).orEmpty()
            .ifBlank { CollectionScheduler.participantId(this) }

        scope.launch {
            val result = runCatching {
                FirebaseBackupUploader.recoverAndUploadPendingEpochFilesNow(
                    context = this@PendingUploadJobService,
                    participantId = participantId
                )
            }.getOrElse { error ->
                Log.e(TAG, "Pending upload job failed", error)
                FirebaseBackupUploader.PendingUploadResult(
                    pendingRemaining = FirebaseBackupUploader.hasPendingUploadWork(
                        this@PendingUploadJobService
                    ),
                    failed = true,
                    alreadyRunning = false
                )
            }

            if (result.alreadyRunning) {
                PendingUploadScheduler.recordAutomaticUploadAlreadyRunning(
                    this@PendingUploadJobService
                )
            } else {
                PendingUploadScheduler.recordAutomaticUploadFinished(
                    context = this@PendingUploadJobService,
                    pendingRemaining = result.pendingRemaining,
                    failed = result.failed
                )
            }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PARTICIPANT_ID = "participant_id"
        private const val TAG = "PendingUploadJobService"
    }
}
