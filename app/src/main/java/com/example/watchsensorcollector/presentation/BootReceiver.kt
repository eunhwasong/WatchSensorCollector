package com.example.watchsensorcollector.presentation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        CollectionDiagnosticLogger.log(
            context = context,
            event = "boot_receiver_received",
            fields = mapOf(
                "action" to intent.action,
                "dailyScheduleEnabled" to CollectionScheduler.isDailyScheduleEnabled(context),
                "isCollecting" to CollectionStateStore.isCollecting(context),
                "expectedEndMs" to CollectionStateStore.expectedEndMs(context)
            )
        )

        if (intent.action == Intent.ACTION_BATTERY_LOW) {
            PowerOffSlotStore.recordBatteryLow(context)
            return
        }

        if (intent.action == Intent.ACTION_POWER_CONNECTED) {
            PendingUploadScheduler.scheduleIfPending(context, reason = "power_connected")
            return
        }

        if (intent.action == Intent.ACTION_SHUTDOWN) {
            PowerOffSlotStore.recordShutdown(context)
            return
        }

        if (!CollectionScheduler.isDailyScheduleEnabled(context)) {
            PendingUploadScheduler.scheduleIfPending(context, reason = "schedule_disabled_boot_event")
            return
        }

        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) {
                    PowerOffSlotStore.recordSlotsMissedDuringLastPowerOff(context)
                }
                val expectedEndMs = CollectionStateStore.expectedEndMs(context)
                if (CollectionStateStore.isCollecting(context) &&
                    expectedEndMs > System.currentTimeMillis()
                ) {
                    val serviceIntent = Intent(context, SensorCollectionService::class.java).apply {
                        putExtra(SensorCollectionService.EXTRA_REPEAT_AFTER_COMPLETE, true)
                        putExtra(SensorCollectionService.EXTRA_RECOVERY_RESTART, true)
                        putExtra(
                            SensorCollectionService.EXTRA_RECOVERY_EXPECTED_END_MS,
                            expectedEndMs
                        )
                        putExtra(
                            SensorCollectionService.EXTRA_PARTICIPANT_ID,
                            CollectionScheduler.participantId(context)
                        )
                    }
                    CollectionAlertNotifier.notify(
                        context,
                        "예기치 않은 실험 중단 감지",
                        "워치가 다시 켜져 실험 수집을 자동으로 재개합니다."
                    )
                    ContextCompat.startForegroundService(context, serviceIntent)
                } else {
                    if (CollectionStateStore.isCollecting(context)) {
                        CollectionStateStore.finishCollecting(
                            context,
                            CsvEpochWriter.latestCompletedStatus(context) ?: "다음 수집 예약됨"
                        )
                    }
                    CollectionScheduler.scheduleNextAt8amOrNow(context)
                }
            }
        }
        PendingUploadScheduler.scheduleIfPending(context, reason = "boot_event")
    }
}
