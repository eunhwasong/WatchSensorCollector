package com.example.watchsensorcollector.presentation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!CollectionScheduler.isDailyScheduleEnabled(context)) {
            return
        }

        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val expectedEndMs = CollectionStateStore.expectedEndMs(context)
                if (CollectionStateStore.isCollecting(context) &&
                    expectedEndMs > System.currentTimeMillis()
                ) {
                    val serviceIntent = Intent(context, SensorCollectionService::class.java).apply {
                        putExtra(SensorCollectionService.EXTRA_REPEAT_AFTER_COMPLETE, true)
                        putExtra(SensorCollectionService.EXTRA_RECOVERY_RESTART, true)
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
                        CollectionStateStore.finishCollecting(context, "수집 재시작 예약")
                        CollectionAlertNotifier.notify(
                            context,
                            "예기치 않은 실험 중단 감지",
                            "이전 수집 시간이 지나 다음 실험 수집을 자동 예약합니다."
                        )
                        CollectionAlertNotifier.notify(
                            context,
                            "자동 수집 재개",
                            "다음 수집 시점에 실험을 자동으로 다시 시작합니다."
                        )
                    }
                    CollectionScheduler.scheduleNextAt8amOrNow(context)
                }
            }
        }
    }
}
