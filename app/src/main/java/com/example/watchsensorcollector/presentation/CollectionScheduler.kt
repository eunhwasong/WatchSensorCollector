
package com.example.watchsensorcollector.presentation

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

object CollectionScheduler {

    const val ACTION_START_COLLECTION = "com.example.watchsensorcollector.START_COLLECTION"
    const val EXTRA_ALARM_KIND = "collection_alarm_kind"
    const val EXTRA_ALARM_TRIGGER_AT_MS = "collection_alarm_trigger_at_ms"
    const val ALARM_KIND_PREP = "prep"
    const val ALARM_KIND_EXACT = "exact"
    const val ALARM_KIND_BACKUP = "backup"
    private const val TAG = "CollectionScheduler"

    private const val PREFS_NAME = "collection_scheduler"
    private const val KEY_DAILY_SCHEDULE_ENABLED = "daily_schedule_enabled"
    private const val KEY_PARTICIPANT_ID = "participant_id"
    private const val KEY_EXPERIMENT_START_MS = "experiment_start_ms"
    private const val KEY_EXPERIMENT_START_DATE = "experiment_start_date"
    private const val KEY_EXPERIMENT_END_DATE = "experiment_end_date"
    private const val KEY_NEXT_SCHEDULED_START_MS = "next_scheduled_start_ms"
    private const val KEY_NEXT_PREP_TRIGGER_MS = "next_prep_trigger_ms"
    private const val KEY_NEXT_EXACT_TRIGGER_MS = "next_exact_trigger_ms"
    private const val KEY_NEXT_BACKUP_TRIGGER_MS = "next_backup_trigger_ms"
    private const val START_PREP_REQUEST_CODE = 2001
    private const val STOP_REQUEST_CODE = 2002
    private const val START_EXACT_REQUEST_CODE = 2004
    private const val SAVE_RETRY_REQUEST_CODE = 2005
    private const val START_BACKUP_REQUEST_CODE = 2006
    private const val COLLECTION_WINDOW_MS = 60 * 1000L
    private const val FIRST_COLLECTION_HOUR = 9
    private const val LAST_COLLECTION_HOUR = 19
    private const val COLLECTION_INTERVAL_HOURS = 2
    private const val START_ALARM_LEAD_MS = 60 * 1000L
    private const val START_ALARM_BACKUP_DELAY_MS = 20 * 1000L
    private const val ALLOW_WEEKEND_COLLECTION_FOR_PILOT = false
    private val dateFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    data class ScheduledSlot(
        val startMs: Long,
        val endMs: Long,
        val date: LocalDate,
        val startTime: LocalTime,
        val endTime: LocalTime
    )

    fun scheduleNextAt8amOrNow(
        context: Context,
        participantId: String? = null,
        startDate: LocalDate? = null,
        endDate: LocalDate? = null
    ): Long {
        if (participantId == null && isExperimentComplete(context)) {
            stopDailySchedule(context, "schedule_next_experiment_complete")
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
            stopDailySchedule(context, "schedule_next_no_trigger")
            return 0L
        }

        scheduleAt(context, triggerAtMillis)
        return triggerAtMillis
    }

    fun scheduleAfterSuccessfulEpoch(context: Context): Long {
        if (!isDailyScheduleEnabled(context)) return 0L
        if (isExperimentComplete(context)) {
            stopDailySchedule(context, "after_successful_epoch_experiment_complete")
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
            stopDailySchedule(context, "after_successful_epoch_no_trigger")
        }
        return triggerAtMillis
    }

    fun scheduleRetryAfterMotionDrop(context: Context): Long {
        if (!isDailyScheduleEnabled(context)) return 0L
        if (isExperimentComplete(context)) {
            stopDailySchedule(context, "motion_drop_experiment_complete")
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
            stopDailySchedule(context, "motion_drop_no_trigger")
        }
        return triggerAtMillis
    }

    fun isDailyScheduleEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_DAILY_SCHEDULE_ENABLED, false)
    }

    fun cancelPendingAlarm(context: Context, reason: String = "unspecified") {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val intent = Intent(context, CollectionAlarmReceiver::class.java).apply {
            action = ACTION_START_COLLECTION
        }
        cancelStartPendingIntent(
            context = context,
            alarmManager = alarmManager,
            intent = intent,
            requestCode = START_PREP_REQUEST_CODE,
            alarmKind = ALARM_KIND_PREP,
            reason = reason
        )
        cancelStartPendingIntent(
            context = context,
            alarmManager = alarmManager,
            intent = intent,
            requestCode = START_EXACT_REQUEST_CODE,
            alarmKind = ALARM_KIND_EXACT,
            reason = reason
        )
        cancelStartPendingIntent(
            context = context,
            alarmManager = alarmManager,
            intent = intent,
            requestCode = START_BACKUP_REQUEST_CODE,
            alarmKind = ALARM_KIND_BACKUP,
            reason = reason
        )
    }

    fun stopDailySchedule(context: Context, reason: String = "unspecified") {
        CollectionDiagnosticLogger.log(
            context = context,
            event = "daily_schedule_stopped",
            fields = scheduleSnapshotFields(context) + mapOf("reason" to reason)
        )
        setDailyScheduleEnabled(context, false)
        setParticipantId(context, "")
        setExperimentStartMs(context, 0L)
        setExperimentDates(context, null, null)
        clearNextAlarmSnapshot(context)
        cancelPendingAlarm(context, "stop_daily_schedule:$reason")
        cancelCompletionAlarm(context)
    }

    fun scheduleCompletionAlarm(context: Context, triggerAtMillis: Long, repeatAfterComplete: Boolean) {
        val intent = Intent(context, CollectionAlarmReceiver::class.java).apply {
            action = SensorCollectionService.ACTION_STOP_COLLECTION
            putExtra(SensorCollectionService.EXTRA_COMPLETION_ALARM, true)
            putExtra(SensorCollectionService.EXTRA_REPEAT_AFTER_COMPLETE, repeatAfterComplete)
        }
        scheduleBroadcastAt(
            context = context,
            triggerAtMillis = triggerAtMillis,
            requestCode = STOP_REQUEST_CODE,
            intent = intent,
            logLabel = "completion"
        )
    }

    fun cancelCompletionAlarm(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val intent = Intent(context, CollectionAlarmReceiver::class.java).apply {
            action = SensorCollectionService.ACTION_STOP_COLLECTION
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            STOP_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )

        if (pendingIntent != null) {
            alarmManager.cancel(pendingIntent)
            pendingIntent.cancel()
        }
    }

    fun scheduleSaveRetryAlarm(context: Context, triggerAtMillis: Long) {
        val intent = Intent(context, CollectionAlarmReceiver::class.java).apply {
            action = SensorCollectionService.ACTION_RETRY_SAVE
        }
        scheduleBroadcastAt(
            context = context,
            triggerAtMillis = triggerAtMillis,
            requestCode = SAVE_RETRY_REQUEST_CODE,
            intent = intent,
            logLabel = "save retry"
        )
    }

    fun cancelSaveRetryAlarm(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val intent = Intent(context, CollectionAlarmReceiver::class.java).apply {
            action = SensorCollectionService.ACTION_RETRY_SAVE
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            SAVE_RETRY_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )

        if (pendingIntent != null) {
            alarmManager.cancel(pendingIntent)
            pendingIntent.cancel()
        }
    }

    fun participantId(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PARTICIPANT_ID, "")
            ?: ""
    }

    fun scheduledSlotsBetween(
        context: Context,
        startMillisExclusive: Long,
        endMillisExclusive: Long
    ): List<ScheduledSlot> {
        if (endMillisExclusive <= startMillisExclusive) return emptyList()

        val zone = ZoneId.systemDefault()
        val start = Instant.ofEpochMilli(startMillisExclusive).atZone(zone)
        val end = Instant.ofEpochMilli(endMillisExclusive).atZone(zone)
        val slots = mutableListOf<ScheduledSlot>()
        var date = start.toLocalDate()

        while (!date.isAfter(end.toLocalDate())) {
            if (isInExperimentDateRange(context, date) && isCollectionDayAllowed(date)) {
                var hour = FIRST_COLLECTION_HOUR
                while (hour <= LAST_COLLECTION_HOUR) {
                    val slotStart = date.atTime(hour, 0).atZone(zone)
                    val slotStartMs = slotStart.toInstant().toEpochMilli()
                    if (slotStartMs > startMillisExclusive && slotStartMs < endMillisExclusive) {
                        val slotEnd = slotStart.plusMinutes(10)
                        slots += ScheduledSlot(
                            startMs = slotStartMs,
                            endMs = slotEnd.toInstant().toEpochMilli(),
                            date = date,
                            startTime = slotStart.toLocalTime(),
                            endTime = slotEnd.toLocalTime()
                        )
                    }
                    hour += COLLECTION_INTERVAL_HOURS
                }
            }
            date = date.plusDays(1)
        }

        return slots
    }

    fun saveParticipantId(context: Context, participantId: String) {
        setParticipantId(context, participantId)
    }

    fun isExperimentComplete(context: Context): Boolean {
        val endDate = experimentEndDate(context) ?: return false
        val today = LocalDate.now(ZoneId.systemDefault())
        return today.isAfter(endDate)
    }

    fun configuredStartDate(context: Context): LocalDate? {
        return experimentStartDate(context)
    }

    fun configuredEndDate(context: Context): LocalDate? {
        return experimentEndDate(context)
    }

    fun canStartFullEpochNow(context: Context): Boolean {
        val now = Instant.ofEpochMilli(System.currentTimeMillis())
            .atZone(ZoneId.systemDefault())
        return canStartFullEpochAtTime(context, now)
    }

    fun shouldStartScheduledAlarm(
        context: Context,
        scheduledStartMs: Long,
        receivedAtMs: Long = System.currentTimeMillis()
    ): Boolean {
        val startMs = if (scheduledStartMs > 0L) scheduledStartMs else receivedAtMs
        return isDailyScheduleEnabled(context) && canStartFullEpochAt(context, startMs)
    }

    fun defaultStartDate(): LocalDate {
        return LocalDate.now(ZoneId.systemDefault())
    }

    fun defaultEndDate(startDate: LocalDate = defaultStartDate()): LocalDate {
        var date = startDate
        var weekdays = 0
        while (true) {
            if (isWeekday(date)) {
                weekdays += 1
                if (weekdays == 15) return date
            }
            date = date.plusDays(1)
        }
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
        return canStartFullEpochAtTime(context, time)
    }

    private fun canStartFullEpochAtTime(context: Context, time: ZonedDateTime): Boolean {
        val date = time.toLocalDate()
        if (!isInExperimentDateRange(context, date) || !isCollectionDayAllowed(date)) {
            return false
        }

        val currentHour = time.withMinute(0).withSecond(0).withNano(0)
        val collectionWindowEnd = currentHour.plusNanos(COLLECTION_WINDOW_MS * 1_000_000L)

        return isScheduledHour(time.hour) &&
                time.isBefore(collectionWindowEnd)
    }

    private fun nextScheduledStartMillis(
        context: Context,
        nowMillis: Long,
        allowCurrentHour: Boolean
    ): Long {
        val zone = ZoneId.systemDefault()
        val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
        val startDate = experimentStartDate(context) ?: now.toLocalDate()
        val endDate = experimentEndDate(context) ?: defaultEndDate(startDate)

        var candidateDateTime = LocalDateTime.of(
            maxOf(now.toLocalDate(), startDate),
            LocalTime.of(FIRST_COLLECTION_HOUR, 0)
        ).atZone(zone)

        if (!candidateDateTime.isAfter(now)) {
            candidateDateTime = if (allowCurrentHour && canStartFullEpochAt(context, nowMillis)) {
                now
            } else {
                nextScheduledSlotAfter(now)
            }
        }

        while (!candidateDateTime.toLocalDate().isAfter(endDate)) {
            val date = candidateDateTime.toLocalDate()
            if (!isCollectionDayAllowed(date)) {
                candidateDateTime = date.plusDays(1)
                    .atTime(FIRST_COLLECTION_HOUR, 0)
                    .atZone(zone)
                continue
            }

            if (candidateDateTime.hour < FIRST_COLLECTION_HOUR) {
                candidateDateTime = date.atTime(FIRST_COLLECTION_HOUR, 0).atZone(zone)
                continue
            }

            if (isScheduledHour(candidateDateTime.hour)) {
                return candidateDateTime.toInstant().toEpochMilli()
            }

            candidateDateTime = nextScheduledSlotAfter(candidateDateTime)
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

    private fun isCollectionDayAllowed(date: LocalDate): Boolean {
        return isWeekday(date) || ALLOW_WEEKEND_COLLECTION_FOR_PILOT
    }

    private fun isScheduledHour(hour: Int): Boolean {
        return hour in FIRST_COLLECTION_HOUR..LAST_COLLECTION_HOUR &&
                (hour - FIRST_COLLECTION_HOUR) % COLLECTION_INTERVAL_HOURS == 0
    }

    private fun nextScheduledSlotAfter(time: ZonedDateTime): ZonedDateTime {
        var candidate = time.toLocalDate()
            .atTime(FIRST_COLLECTION_HOUR, 0)
            .atZone(time.zone)

        while (!candidate.isAfter(time)) {
            candidate = candidate.plusHours(COLLECTION_INTERVAL_HOURS.toLong())
            if (candidate.hour > LAST_COLLECTION_HOUR) {
                candidate = candidate.toLocalDate()
                    .plusDays(1)
                    .atTime(FIRST_COLLECTION_HOUR, 0)
                    .atZone(time.zone)
            }
        }

        return candidate
    }

    private fun scheduleAt(context: Context, triggerAtMillis: Long) {
        val prepAlarmAtMillis = (triggerAtMillis - START_ALARM_LEAD_MS)
            .coerceAtLeast(System.currentTimeMillis())
        val backupAlarmAtMillis = triggerAtMillis + START_ALARM_BACKUP_DELAY_MS

        recordNextAlarmSnapshot(
            context = context,
            scheduledStartMs = triggerAtMillis,
            prepTriggerMs = prepAlarmAtMillis,
            exactTriggerMs = triggerAtMillis,
            backupTriggerMs = backupAlarmAtMillis
        )

        scheduleBroadcastAt(
            context = context,
            triggerAtMillis = prepAlarmAtMillis,
            requestCode = START_PREP_REQUEST_CODE,
            intent = startCollectionIntent(
                context = context,
                scheduledStartMs = triggerAtMillis,
                alarmTriggerAtMs = prepAlarmAtMillis,
                alarmKind = ALARM_KIND_PREP
            ),
            logLabel = "collection prep"
        )
        scheduleBroadcastAt(
            context = context,
            triggerAtMillis = triggerAtMillis,
            requestCode = START_EXACT_REQUEST_CODE,
            intent = startCollectionIntent(
                context = context,
                scheduledStartMs = triggerAtMillis,
                alarmTriggerAtMs = triggerAtMillis,
                alarmKind = ALARM_KIND_EXACT
            ),
            logLabel = "collection exact"
        )
        scheduleBroadcastAt(
            context = context,
            triggerAtMillis = backupAlarmAtMillis,
            requestCode = START_BACKUP_REQUEST_CODE,
            intent = startCollectionIntent(
                context = context,
                scheduledStartMs = triggerAtMillis,
                alarmTriggerAtMs = backupAlarmAtMillis,
                alarmKind = ALARM_KIND_BACKUP
            ),
            logLabel = "collection backup"
        )
    }

    private fun startCollectionIntent(
        context: Context,
        scheduledStartMs: Long,
        alarmTriggerAtMs: Long,
        alarmKind: String
    ): Intent {
        return Intent(context, CollectionAlarmReceiver::class.java).apply {
            action = ACTION_START_COLLECTION
            putExtra(SensorCollectionService.EXTRA_SCHEDULED_START_MS, scheduledStartMs)
            putExtra(EXTRA_ALARM_TRIGGER_AT_MS, alarmTriggerAtMs)
            putExtra(EXTRA_ALARM_KIND, alarmKind)
        }
    }

    private fun scheduleBroadcastAt(
        context: Context,
        triggerAtMillis: Long,
        requestCode: Int,
        intent: Intent,
        logLabel: String
    ) {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentIntent = PendingIntent.getActivity(
            context,
            requestCode,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.setAlarmClock(
            AlarmManager.AlarmClockInfo(triggerAtMillis, contentIntent),
            pendingIntent
        )
        CollectionDiagnosticLogger.log(
            context = context,
            event = "alarm_scheduled",
            fields = mapOf(
                "logLabel" to logLabel,
                "requestCode" to requestCode,
                "triggerAtMs" to triggerAtMillis,
                "scheduledStartMs" to intent.getLongExtra(
                    SensorCollectionService.EXTRA_SCHEDULED_START_MS,
                    0L
                ),
                "alarmKind" to intent.getStringExtra(EXTRA_ALARM_KIND)
            )
        )
        Log.i(TAG, "Scheduled alarm-clock $logLabel alarm: $triggerAtMillis")
    }

    private fun cancelStartPendingIntent(
        context: Context,
        alarmManager: AlarmManager,
        intent: Intent,
        requestCode: Int,
        alarmKind: String,
        reason: String
    ) {
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        CollectionDiagnosticLogger.log(
            context = context,
            event = "start_alarm_cancel_requested",
            fields = scheduleSnapshotFields(context) + mapOf(
                "reason" to reason,
                "requestCode" to requestCode,
                "alarmKind" to alarmKind,
                "pendingIntentExists" to (pendingIntent != null),
                "caller" to cancelCaller()
            )
        )
        if (pendingIntent != null) {
            alarmManager.cancel(pendingIntent)
            pendingIntent.cancel()
            CollectionDiagnosticLogger.log(
                context = context,
                event = "start_alarm_cancelled",
                fields = scheduleSnapshotFields(context) + mapOf(
                    "reason" to reason,
                    "requestCode" to requestCode,
                    "alarmKind" to alarmKind
                )
            )
        }
    }

    private fun recordNextAlarmSnapshot(
        context: Context,
        scheduledStartMs: Long,
        prepTriggerMs: Long,
        exactTriggerMs: Long,
        backupTriggerMs: Long
    ) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_NEXT_SCHEDULED_START_MS, scheduledStartMs)
            .putLong(KEY_NEXT_PREP_TRIGGER_MS, prepTriggerMs)
            .putLong(KEY_NEXT_EXACT_TRIGGER_MS, exactTriggerMs)
            .putLong(KEY_NEXT_BACKUP_TRIGGER_MS, backupTriggerMs)
            .apply()
    }

    private fun clearNextAlarmSnapshot(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_NEXT_SCHEDULED_START_MS)
            .remove(KEY_NEXT_PREP_TRIGGER_MS)
            .remove(KEY_NEXT_EXACT_TRIGGER_MS)
            .remove(KEY_NEXT_BACKUP_TRIGGER_MS)
            .apply()
    }

    private fun scheduleSnapshotFields(context: Context): Map<String, Any?> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return mapOf(
            "dailyScheduleEnabled" to prefs.getBoolean(KEY_DAILY_SCHEDULE_ENABLED, false),
            "nextScheduledStartMs" to prefs.getLong(KEY_NEXT_SCHEDULED_START_MS, 0L),
            "nextPrepTriggerMs" to prefs.getLong(KEY_NEXT_PREP_TRIGGER_MS, 0L),
            "nextExactTriggerMs" to prefs.getLong(KEY_NEXT_EXACT_TRIGGER_MS, 0L),
            "nextBackupTriggerMs" to prefs.getLong(KEY_NEXT_BACKUP_TRIGGER_MS, 0L)
        )
    }

    private fun cancelCaller(): String {
        return Throwable().stackTrace
            .dropWhile { it.className == CollectionScheduler::class.java.name }
            .take(4)
            .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
    }
}
