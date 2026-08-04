package com.example.watchsensorcollector.presentation

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class PendingUploadForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        val participantId = intent?.getStringExtra(EXTRA_PARTICIPANT_ID).orEmpty()
            .ifBlank { CollectionScheduler.participantId(this) }

        serviceScope.launch {
            runCatching {
                FirebaseBackupUploader.recoverAndUploadPendingEpochFilesNow(
                    context = this@PendingUploadForegroundService,
                    participantId = participantId
                )
            }.onFailure { error ->
                Log.e(TAG, "Foreground pending upload failed", error)
            }

            if (FirebaseBackupUploader.hasPendingUploadWork(this@PendingUploadForegroundService)) {
                PendingUploadScheduler.scheduleJobOnly(this@PendingUploadForegroundService)
            } else {
                PendingUploadScheduler.cancel(this@PendingUploadForegroundService)
            }
            stopSelf(startId)
        }

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startAsForeground() {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("워치 데이터 백업 중")
            .setContentText("Firebase에 누락된 업로드 기록을 동기화하고 있습니다.")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            "Watch data backup",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        const val EXTRA_PARTICIPANT_ID = "participant_id"
        private const val TAG = "PendingUploadForeground"
        private const val CHANNEL_ID = "pending_upload"
        private const val NOTIFICATION_ID = 1002
    }
}
