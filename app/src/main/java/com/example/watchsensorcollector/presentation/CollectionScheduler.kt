
package com.example.watchsensorcollector.presentation

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object CollectionScheduler {

    const val ACTION_START_COLLECTION = "com.example.watchsensorcollector.START_COLLECTION"

    private const val PREFS_NAME = "collection_scheduler"
    private const val KEY_DAILY_SCHEDULE_ENABLED = "daily_schedule_enabled"
    private const val KEY_PARTICIPANT_ID = "participant_id"
    private const val KEY_EXPERIMENT_START_MS = "experiment_start_ms"
    private const val KEY_EXPERIMENT_START_DATE = "experiment_start_date"
    private const val KEY_EXPERIMENT_END_DATE = "experiment_end_date"
    private const val REQUEST_CODE = 2001
    private val dateFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    fun scheduleNextAt8amOrNow(
        context: Context,
        participantId: String? = null,
        startDate: LocalDate? = null,
        endDate: LocalDate? = null
    ): Long {
        if (participantId == null && isExperimentComplete(context)) {
            stopDailySchedule(context)
            return 0L
        }

        setDailyScheduleEnabled(context, true)
        if (participantId != null) {
            setParticipantId(context, participantId)
            setExperimentStartMs(context, System.currentTimeMillis())
        } else if (experimentStartMs(context) <= 0L) {
            setExperimentStartMs(context, System.currentTimeMillis())
        }
        if (startDate != null && endDate != null) {
            setExperimentDates(context, startDate, endDate)
        }

        val triggerAtMillis = nextScheduledStartMillis(
            context = context,
            nowMillis = System.currentTimeMillis(),
            allowCurrentHour = true
        )
        if (triggerAtMillis <= 0L) {
            stopDailySchedule(context)
            return 0L
        }

        scheduleAt(context, triggerAtMillis)
        return triggerAtMillis
    }

    fun scheduleAfterSuccessfulEpoch(context: Context): Long {
        if (!isDailyScheduleEnabled(context)) return 0L
        if (isExperimentComplete(context)) {
            stopDailySchedule(context)
            return 0L
        }

        val triggerAtMillis = nextScheduledStartMillis(
            context = context,
            nowMillis = System.currentTimeMillis(),
            allowCurrentHour = false
        )
        if (triggerAtMillis > 0L) {
            scheduleAt(context, triggerAtMillis)
        } else {
            stopDailySchedule(context)
        }
        return triggerAtMillis
    }

    fun scheduleRetryAfterMotionDrop(context: Context): Long {
        if (!isDailyScheduleEnabled(context)) return 0L
        if (isExperimentComplete(context)) {
            stopDailySchedule(context)
            return 0L
        }

        val triggerAtMillis = nextScheduledStartMillis(
            context = context,
            nowMillis = System.currentTimeMillis(),
            allowCurrentHour = false
        )
        if (triggerAtMillis > 0L) {
            scheduleAt(context, triggerAtMillis)
        } else {
            stopDailySchedule(context)
        }
        return triggerAtMillis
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
        setExperimentDates(context, null, null)
        cancelPendingAlarm(context)
    }

    fun participantId(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PARTICIPANT_ID, "")
            ?: ""
    }

    fun saveParticipantId(context: Context, participantId: String) {
        setParticipantId(context, participantId)
    }

    fun isExperimentComplete(context: Context): Boolean {
        val endDate = experimentEndDate(context) ?: return false
        val today = LocalDate.now(ZoneId.systemDefault())
        return today.isAfter(endDate)
    }

    fun canStartFullEpochNow(context: Context): Boolean {
        return canStartFullEpochAt(context, System.currentTimeMillis())
    }

    fun defaultStartDate(): LocalDate {
        return LocalDate.now(ZoneId.systemDefault())
    }

    fun defaultEndDate(startDate: LocalDate = defaultStartDate()): LocalDate {
        return startDate.plusDays(20)
    }

    fun parseDate(input: String): LocalDate? {
        return runCatching { LocalDate.parse(input.trim(), dateFormatter) }.getOrNull()
    }

    fun formatDate(date: LocalDate): String {
        return dateFormatter.format(date)
    }

    fun formattedStartMessage(triggerAtMillis: Long): String {
        if (triggerAtMillis <= 0L) return "수집 가능한 실험 기간이 없습니다."

        val time = Instant.ofEpochMilli(triggerAtMillis)
            .atZone(ZoneId.systemDefault())
        val amPm = if (time.hour < 12) "오전" else "오후"
        val hour12 = when (val hour = time.hour % 12) {
            0 -> 12
            else -> hour
        }
        return "${time.year}년 ${time.monthValue}월 ${time.dayOfMonth}일 $amPm ${hour12}시부터 데이터 수집이 시작됩니다."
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

    private fun canStartFullEpochAt(context: Context, millis: Long): Boolean {
        val zone = ZoneId.systemDefault()
        val time = Instant.ofEpochMilli(millis).atZone(zone)
        val date = time.toLocalDate()
        if (!isInExperimentDateRange(context, date) || !isWeekday(date)) {
            return false
        }

        val start = time.toLocalDate().atTime(8, 0).atZone(zone)
        val latestStart = time.toLocalDate().atTime(23, 0).atZone(zone)

        return !time.isBefore(start) && !time.isAfter(latestStart)
    }

    private fun nextScheduledStartMillis(
        context: Context,
        nowMillis: Long,
        allowCurrentHour: Boolean
    ): Long {
        val zone = ZoneId.systemDefault()
        val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
        val startDate = experimentStartDate(context) ?: now.toLocalDate()
        val endDate = experimentEndDate(context) ?: startDate.plusDays(20)

        var candidateDateTime = LocalDateTime.of(
            maxOf(now.toLocalDate(), startDate),
            LocalTime.of(8, 0)
        ).atZone(zone)

        if (!candidateDateTime.isAfter(now)) {
            val currentHour = now.withMinute(0).withSecond(0).withNano(0)
            candidateDateTime = if (allowCurrentHour && now == currentHour) {
                currentHour
            } else {
                now.plusHours(1).withMinute(0).withSecond(0).withNano(0)
            }
        }

        while (!candidateDateTime.toLocalDate().isAfter(endDate)) {
            val date = candidateDateTime.toLocalDate()
            if (!isWeekday(date)) {
                candidateDateTime = date.plusDays(1).atTime(8, 0).atZone(zone)
                continue
            }

            if (candidateDateTime.hour < 8) {
                candidateDateTime = date.atTime(8, 0).atZone(zone)
                continue
            }

            if (candidateDateTime.hour <= 23) {
                return candidateDateTime.toInstant().toEpochMilli()
            }

            candidateDateTime = date.plusDays(1).atTime(8, 0).atZone(zone)
        }

        return 0L
    }

    private fun experimentStartDate(context: Context): LocalDate? {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_EXPERIMENT_START_DATE, null)
            ?.let { parseDate(it) }
    }

    private fun experimentEndDate(context: Context): LocalDate? {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_EXPERIMENT_END_DATE, null)
            ?.let { parseDate(it) }
    }

    private fun setExperimentDates(context: Context, startDate: LocalDate?, endDate: LocalDate?) {
        val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        if (startDate == null || endDate == null) {
            editor
                .remove(KEY_EXPERIMENT_START_DATE)
                .remove(KEY_EXPERIMENT_END_DATE)
        } else {
            editor
                .putString(KEY_EXPERIMENT_START_DATE, formatDate(startDate))
                .putString(KEY_EXPERIMENT_END_DATE, formatDate(endDate))
        }
        editor.apply()
    }

    private fun isInExperimentDateRange(context: Context, date: LocalDate): Boolean {
        val startDate = experimentStartDate(context)
        val endDate = experimentEndDate(context)

        if (startDate != null && date.isBefore(startDate)) return false
        if (endDate != null && date.isAfter(endDate)) return false
        return true
    }

    private fun isWeekday(date: LocalDate): Boolean {
        return date.dayOfWeek != DayOfWeek.SATURDAY &&
                date.dayOfWeek != DayOfWeek.SUNDAY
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
