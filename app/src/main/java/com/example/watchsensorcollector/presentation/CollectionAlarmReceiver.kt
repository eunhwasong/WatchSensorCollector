package com.example.watchsensorcollector.presentation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

class CollectionAlarmReceiver : BroadcastReceiver() {
    private companion object {
        const val TAG = "CollectionAlarmReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        PowerOffSlotStore.recordDeviceState(context)
        when (intent.action) {
            CollectionScheduler.ACTION_START_COLLECTION -> {
                Log.i(TAG, "Received scheduled collection alarm")
                val receivedAtMs = System.currentTimeMillis()
                val scheduledStartMs =
                    intent.getLongExtra(SensorCollectionService.EXTRA_SCHEDULED_START_MS, 0L)
                val alarmTriggerAtMs =
                    intent.getLongExtra(CollectionScheduler.EXTRA_ALARM_TRIGGER_AT_MS, 0L)
                val alarmKind = intent.getStringExtra(CollectionScheduler.EXTRA_ALARM_KIND)
                    ?: "unknown"
                CollectionDiagnosticLogger.log(
                    context = context,
                    event = "alarm_received",
                    fields = mapOf(
                        "alarmKind" to alarmKind,
                        "scheduledStartMs" to scheduledStartMs,
                        "alarmTriggerAtMs" to alarmTriggerAtMs,
                        "deliveryDelayMs" to if (alarmTriggerAtMs > 0L) {
                            receivedAtMs - alarmTriggerAtMs
                        } else {
                            ""
                        }
                    )
                )
                if (!CollectionScheduler.shouldStartScheduledAlarm(
                        context = context,
                        scheduledStartMs = scheduledStartMs,
                        receivedAtMs = receivedAtMs
                    )
                ) {
                    val nextScheduledStartMs = CollectionScheduler.scheduleAfterSuccessfulEpoch(context)
                    CollectionDiagnosticLogger.log(
                        context = context,
                        event = "scheduled_alarm_ignored",
                        fields = mapOf(
                            "alarmKind" to alarmKind,
                            "scheduledStartMs" to scheduledStartMs,
                            "alarmTriggerAtMs" to alarmTriggerAtMs,
                            "nextScheduledStartMs" to nextScheduledStartMs
                        )
                    )
                    Log.i(
                        TAG,
                        "Ignored scheduled collection alarm outside allowed collection window"
                    )
                    return
                }
                val serviceIntent = Intent(context, SensorCollectionService::class.java).apply {
                    putExtra(SensorCollectionService.EXTRA_REPEAT_AFTER_COMPLETE, true)
                    putExtra(
                        SensorCollectionService.EXTRA_SCHEDULED_START_MS,
                        scheduledStartMs
                    )
                    putExtra(CollectionScheduler.EXTRA_ALARM_KIND, alarmKind)
                    putExtra(CollectionScheduler.EXTRA_ALARM_TRIGGER_AT_MS, alarmTriggerAtMs)
                    putExtra(
                        SensorCollectionService.EXTRA_PARTICIPANT_ID,
                        CollectionScheduler.participantId(context)
                    )
                }
                try {
                    ContextCompat.startForegroundService(context, serviceIntent)
                    CollectionDiagnosticLogger.log(
                        context = context,
                        event = "service_start_requested",
                        fields = mapOf(
                            "alarmKind" to alarmKind,
                            "scheduledStartMs" to scheduledStartMs,
                            "alarmTriggerAtMs" to alarmTriggerAtMs
                        )
                    )
                } catch (error: Throwable) {
                    CollectionDiagnosticLogger.log(
                        context = context,
                        event = "service_start_request_failed",
                        fields = mapOf(
                            "alarmKind" to alarmKind,
                            "scheduledStartMs" to scheduledStartMs,
                            "alarmTriggerAtMs" to alarmTriggerAtMs,
                            "errorClass" to error.javaClass.simpleName,
                            "errorMessage" to error.message
                        )
                    )
                    Log.e(TAG, "Failed to start scheduled collection service", error)
                }
            }

            SensorCollectionService.ACTION_STOP_COLLECTION -> {
                Log.i(TAG, "Received scheduled stop alarm")
                val serviceIntent = Intent(context, SensorCollectionService::class.java).apply {
                    action = SensorCollectionService.ACTION_STOP_COLLECTION
                    putExtra(
                        SensorCollectionService.EXTRA_COMPLETION_ALARM,
                        intent.getBooleanExtra(
                            SensorCollectionService.EXTRA_COMPLETION_ALARM,
                            false
                        )
                    )
                    putExtra(
                        SensorCollectionService.EXTRA_REPEAT_AFTER_COMPLETE,
                        intent.getBooleanExtra(
                            SensorCollectionService.EXTRA_REPEAT_AFTER_COMPLETE,
                            false
                        )
                    )
                }
                ContextCompat.startForegroundService(context, serviceIntent)
            }

            SensorCollectionService.ACTION_RETRY_SAVE -> {
                Log.i(TAG, "Received scheduled save retry alarm")
                val serviceIntent = Intent(context, SensorCollectionService::class.java).apply {
                    action = SensorCollectionService.ACTION_RETRY_SAVE
                }
                ContextCompat.startForegroundService(context, serviceIntent)
            }
        }
    }
}
