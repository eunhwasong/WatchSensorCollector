package com.example.watchsensorcollector.presentation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class CollectionAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            CollectionScheduler.ACTION_START_COLLECTION -> {
                val serviceIntent = Intent(context, SensorCollectionService::class.java).apply {
                    putExtra(SensorCollectionService.EXTRA_REPEAT_AFTER_COMPLETE, true)
                    putExtra(
                        SensorCollectionService.EXTRA_PARTICIPANT_ID,
                        CollectionScheduler.participantId(context)
                    )
                }
                ContextCompat.startForegroundService(context, serviceIntent)
            }

            SensorCollectionService.ACTION_STOP_COLLECTION -> {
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
        }
    }
}
