package com.example.watchsensorcollector.presentation

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.io.File
import java.time.format.DateTimeFormatter
import java.util.Properties

object PowerOffSlotStore {
    private const val PREFS_NAME = "power_off_slot_store"
    private const val KEY_LAST_SHUTDOWN_MS = "last_shutdown_ms"
    private const val KEY_LAST_ALIVE_MS = "last_alive_ms"
    private const val KEY_LAST_BATTERY_LOW_MS = "last_battery_low_ms"
    private const val KEY_LAST_BATTERY_PERCENT = "last_battery_percent"
    private const val KEY_LAST_BATTERY_CHARGING = "last_battery_charging"
    private const val RECORD_DIR = "power_off_slots"
    private const val LOW_BATTERY_PERCENT = 15
    private const val BOOT_LOW_BATTERY_PERCENT = 20
    private val compactDateFormatter = DateTimeFormatter.BASIC_ISO_DATE
    private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    fun recordDeviceState(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val batteryState = currentBatteryState(context.applicationContext)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_ALIVE_MS, nowMs)
            .putInt(KEY_LAST_BATTERY_PERCENT, batteryState?.percent ?: -1)
            .putBoolean(KEY_LAST_BATTERY_CHARGING, batteryState?.charging ?: false)
            .apply()
    }

    fun recordBatteryLow(context: Context, nowMs: Long = System.currentTimeMillis()) {
        recordDeviceState(context, nowMs)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_BATTERY_LOW_MS, nowMs)
            .apply()
    }

    fun recordShutdown(context: Context, shutdownMs: Long = System.currentTimeMillis()) {
        recordDeviceState(context, shutdownMs)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_SHUTDOWN_MS, shutdownMs)
            .apply()
    }

    fun recordSlotsMissedDuringLastPowerOff(
        context: Context,
        bootMs: Long = System.currentTimeMillis()
    ): List<File> {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val shutdownMs = prefs.getLong(KEY_LAST_SHUTDOWN_MS, 0L)
        val lastAliveMs = prefs.getLong(KEY_LAST_ALIVE_MS, 0L)
        val batteryLowMs = prefs.getLong(KEY_LAST_BATTERY_LOW_MS, 0L)
        val lastBatteryPercent = prefs.getInt(KEY_LAST_BATTERY_PERCENT, -1)
        val lastBatteryCharging = prefs.getBoolean(KEY_LAST_BATTERY_CHARGING, false)
        val bootBatteryState = currentBatteryState(appContext)
        prefs.edit().remove(KEY_LAST_SHUTDOWN_MS).apply()

        val markerMs = when {
            shutdownMs > 0L -> shutdownMs
            shouldInferBatteryDepletion(
                lastAliveMs = lastAliveMs,
                batteryLowMs = batteryLowMs,
                lastBatteryPercent = lastBatteryPercent,
                lastBatteryCharging = lastBatteryCharging,
                bootBatteryState = bootBatteryState
            ) -> maxOf(lastAliveMs, batteryLowMs)
            else -> 0L
        }
        if (markerMs <= 0L || bootMs <= markerMs) {
            recordDeviceState(appContext, bootMs)
            return emptyList()
        }

        val participantId = CollectionScheduler.participantId(appContext)
        if (participantId.isBlank()) {
            recordDeviceState(appContext, bootMs)
            return emptyList()
        }

        val recordsDir = recordsDir(appContext)
        recordsDir.mkdirs()

        val files = CollectionScheduler.scheduledSlotsBetween(
            context = appContext,
            startMillisExclusive = markerMs,
            endMillisExclusive = bootMs
        ).mapNotNull { slot ->
            val dateCompact = compactDateFormatter.format(slot.date)
            val startCompact = timeFormatter.format(slot.startTime).replace(":", "")
            val file = File(recordsDir, "${participantId}_${dateCompact}_${startCompact}_power_off.properties")
            if (!file.exists()) {
                val properties = Properties().apply {
                    setProperty("participantId", participantId)
                    setProperty("collectionDate", slot.date.toString())
                    setProperty("collectionStartTime", timeFormatter.format(slot.startTime))
                    setProperty("collectionEndTime", timeFormatter.format(slot.endTime))
                    setProperty("slotStartMs", slot.startMs.toString())
                    setProperty("slotEndMs", slot.endMs.toString())
                    setProperty("shutdownMs", shutdownMs.toString())
                    setProperty("bootMs", bootMs.toString())
                    setProperty("recordedAtMs", System.currentTimeMillis().toString())
                    setProperty("estimated", "true")
                    setProperty("markerMs", markerMs.toString())
                    setProperty("batteryLowMs", batteryLowMs.toString())
                    setProperty("lastBatteryPercent", lastBatteryPercent.toString())
                    setProperty("bootBatteryPercent", (bootBatteryState?.percent ?: -1).toString())
                }
                file.outputStream().use { output ->
                    properties.store(output, "Estimated power-off missed collection slot")
                }
            }
            file
        }
        recordDeviceState(appContext, bootMs)
        return files
    }

    fun pendingRecords(context: Context): List<File> {
        return recordsDir(context.applicationContext)
            .listFiles { file -> file.isFile && file.name.endsWith("_power_off.properties") }
            .orEmpty()
            .sortedBy { it.name }
    }

    fun readRecord(file: File): PowerOffSlotRecord? {
        return runCatching {
            val properties = Properties()
            file.inputStream().use { input -> properties.load(input) }
            PowerOffSlotRecord(
                participantId = properties.getProperty("participantId").orEmpty(),
                collectionDate = properties.getProperty("collectionDate").orEmpty(),
                collectionStartTime = properties.getProperty("collectionStartTime").orEmpty(),
                collectionEndTime = properties.getProperty("collectionEndTime").orEmpty(),
                slotStartMs = properties.getProperty("slotStartMs")?.toLongOrNull() ?: 0L,
                slotEndMs = properties.getProperty("slotEndMs")?.toLongOrNull() ?: 0L,
                shutdownMs = properties.getProperty("shutdownMs")?.toLongOrNull() ?: 0L,
                bootMs = properties.getProperty("bootMs")?.toLongOrNull() ?: 0L,
                recordedAtMs = properties.getProperty("recordedAtMs")?.toLongOrNull() ?: 0L,
                estimated = properties.getProperty("estimated")?.toBooleanStrictOrNull() ?: true,
                markerMs = properties.getProperty("markerMs")?.toLongOrNull() ?: 0L,
                batteryLowMs = properties.getProperty("batteryLowMs")?.toLongOrNull() ?: 0L,
                lastBatteryPercent = properties.getProperty("lastBatteryPercent")?.toIntOrNull() ?: -1,
                bootBatteryPercent = properties.getProperty("bootBatteryPercent")?.toIntOrNull() ?: -1
            )
        }.getOrNull()
    }

    private fun shouldInferBatteryDepletion(
        lastAliveMs: Long,
        batteryLowMs: Long,
        lastBatteryPercent: Int,
        lastBatteryCharging: Boolean,
        bootBatteryState: BatteryState?
    ): Boolean {
        if (lastAliveMs <= 0L) return false
        if (batteryLowMs > 0L) return true
        if (!lastBatteryCharging && lastBatteryPercent in 0..LOW_BATTERY_PERCENT) return true
        return bootBatteryState != null &&
                bootBatteryState.charging &&
                bootBatteryState.percent in 0..BOOT_LOW_BATTERY_PERCENT
    }

    private fun currentBatteryState(context: Context): BatteryState? {
        val batteryIntent = context.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        ) ?: return null
        val level = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val status = batteryIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        if (level < 0 || scale <= 0) return null
        val percent = (level * 100) / scale
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
        return BatteryState(percent = percent, charging = charging)
    }

    private fun recordsDir(context: Context): File {
        return File(context.filesDir, RECORD_DIR)
    }

    data class PowerOffSlotRecord(
        val participantId: String,
        val collectionDate: String,
        val collectionStartTime: String,
        val collectionEndTime: String,
        val slotStartMs: Long,
        val slotEndMs: Long,
        val shutdownMs: Long,
        val bootMs: Long,
        val recordedAtMs: Long,
        val estimated: Boolean,
        val markerMs: Long,
        val batteryLowMs: Long,
        val lastBatteryPercent: Int,
        val bootBatteryPercent: Int
    )

    private data class BatteryState(
        val percent: Int,
        val charging: Boolean
    )
}
