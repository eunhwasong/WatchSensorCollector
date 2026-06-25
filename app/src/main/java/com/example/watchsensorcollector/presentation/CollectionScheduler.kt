
package com.example.watchsensorcollector.presentation

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

object CollectionScheduler {

    const val ACTION_START_COLLECTION = "com.example..watchsensorcollector.START_COLLECTION"

    private const val PREFS_NAME = "collection_scheduler"
    private const val KEY_DAILY_SCHEDULE_ENABLED = "daily_schedule_enabled"
    private const val KEY_PARTICIPANT_ID = "participant_id"
    private const val KEY_EXPERIMENT_START_MS = "experiment_start_ms"
    private const val EXPERIMENT_DURATION_MS = 21L * 24L * 60L * 60L * 1000L
    private const val REQUEST_CODE = 2001

    fun scheduleNextAt8amOrNow(context: Context, participantId: String? = null) {
        if (participantId == null && isExperimentComplete(context)) {
            stopDailySchedule(context)
            return
        }

        setDailyScheduleEnabled(context, true)
        if (participantId != null) {
            setParticipantId(context, participantId)
            setExperimentStartMs(context, System.currentTimeMillis())
        } else if (experimentStartMs(context) <= 0L) {
            setExperimentStartMs(context, System.currentTimeMillis())
        }
        scheduleAt(context, nextHourlyStartMillis(System.currentTimeMillis(), allowCurrentHour = true))
    }

    fun scheduleAfterSuccessfulEpoch(context: Context) {
        if (!isDailyScheduleEnabled(context)) return
        if (isExperimentComplete(context)) {
            stopDailySchedule(context)
            return
        }

        scheduleAt(context, nextHourlyStartMillis(System.currentTimeMillis(), allowCurrentHour = false))
    }

    fun scheduleRetryAfterMotionDrop(context: Context) {
        if (!isDailyScheduleEnabled(context)) return
        if (isExperimentComplete(context)) {
            stopDailySchedule(context)
            return
        }

        scheduleAt(context, nextHourlyStartMillis(System.currentTimeMillis(), allowCurrentHour = false))
    }

    fun isDailyScheduleEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_DAILY_SCHEDULE_ENABLED, false)
    }

    fun cancelPendingAlarm(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val intent = Intent(context, CollectionAlarmReceiver::class.java).apply {
            action = ACTION_START_COLLECTION
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )

        if (pendingIntent != null) {
            alarmManager.cancel(pendingIntent)
            pendingIntent.cancel()
        }
    }

    fun stopDailySchedule(context: Context) {
        setDailyScheduleEnabled(context, false)
        setParticipantId(context, "")
        setExperimentStartMs(context, 0L)
        cancelPendingAlarm(context)
    }

    fun participantId(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PARTICIPANT_ID, "")
            ?: ""
    }

    fun isExperimentComplete(context: Context): Boolean {
        val startMs = experimentStartMs(context)
        return startMs > 0L && System.currentTimeMillis() - startMs >= EXPERIMENT_DURATION_MS
    }

    private fun setDailyScheduleEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DAILY_SCHEDULE_ENABLED, enabled)
            .apply()
    }

    private fun setParticipantId(context: Context, participantId: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PARTICIPANT_ID, participantId)
            .apply()
    }

    private fun experimentStartMs(context: Context): Long {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_EXPERIMENT_START_MS, 0L)
    }

    private fun setExperimentStartMs(context: Context, startMs: Long) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_EXPERIMENT_START_MS, startMs)
            .apply()
    }

    fun canStartFullEpochNow(): Boolean {
        return canStartFullEpochAt(System.currentTimeMillis())
    }

    private fun canStartFullEpochAt(millis: Long): Boolean {
        val zone = ZoneId.systemDefault()
        val time = Instant.ofEpochMilli(millis).atZone(zone)

        val start = time.toLocalDate().atTime(8, 0).atZone(zone)
        val latestStart = time.toLocalDate().atTime(23, 0).atZone(zone)

        return !time.isBefore(start) && !time.isAfter(latestStart)
    }

    private fun nextHourlyStartMillis(nowMillis: Long, allowCurrentHour: Boolean): Long {
        val zone = ZoneId.systemDefault()
        val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
        val today8 = now.toLocalDate().atTime(8, 0).atZone(zone)
        val today23 = now.toLocalDate().atTime(23, 0).atZone(zone)

        val currentHour = now
            .withMinute(0)
            .withSecond(0)
            .withNano(0)

        val nextHour = if (allowCurrentHour && now == currentHour) {
            currentHour
        } else {
            now.plusHours(1)
                .withMinute(0)
                .withSecond(0)
                .withNano(0)
        }

        val next = if (now.isBefore(today8)) {
            today8
        } else if (!nextHour.isAfter(today23)) {
            nextHour
        } else {
            now.toLocalDate().plusDays(1).atTime(8, 0).atZone(zone)
        }

        return next.toInstant().toEpochMilli()
    }

    private fun scheduleAt(context: Context, triggerAtMillis: Long) {
        val alarmManager = context.getSystemService(AlarmManager::class.java)

        val intent = Intent(context, CollectionAlarmReceiver::class.java).apply {
            action = ACTION_START_COLLECTION
        }

        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAtMillis,
                pendingIntent
            )
        } else {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAtMillis,
                pendingIntent
            )
        }
    }
}
