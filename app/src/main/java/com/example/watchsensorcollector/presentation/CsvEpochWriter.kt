package com.example.watchsensorcollector.presentation

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TreeMap

class CsvEpochWriter(
    context: Context,
    private val epochId: String,
    private val participantId: String,
    private val epochStartMs: Long = 0L,
    private val expectedEndMs: Long = 0L
) {
    companion object {
        private val rawWatchFilePattern = Regex(
            "^(P[^_]+)_(\\d{8})_(\\d{6})_(\\d{6})_watch\\.raw\\.tmp\\.csv$"
        )
        private val completedWatchFilePattern = Regex(
            "^(P[^_]+)_(\\d{8})_(\\d{6})_(\\d{6})_watch(?:_retry\\d+)?\\.csv$"
        )
        private val dateFormat = SimpleDateFormat("yyyyMMdd", Locale.US)
        private val timeFormat = SimpleDateFormat("HHmmss", Locale.US)
        private val displayDateFormat = SimpleDateFormat("MM/dd", Locale.US)
        private val displayTimeFormat = SimpleDateFormat("HH:mm", Locale.US)
        private const val RAW_FLUSH_INTERVAL_MS = 10 * 1000L
        private const val EPOCH_TIMESTAMP_TOLERANCE_MS = 5 * 1000L
        private const val ACTIVE_COLLECTION_RECOVERY_GRACE_MS = 60 * 1000L
        private const val CSV_HEADER = "epoch_id,participant_id,source_sensor,timestamp_ms,timestamp_local," +
                "acc_x,acc_y,acc_z," +
                "heart_rate,heart_rate_status,ibi_list,ibi_status_list," +
                "ppg_green,ppg_red,ppg_ir,ppg_green_status,ppg_red_status,ppg_ir_status," +
                "skin_object_c,skin_ambient_c,skin_status," +
                "eda_skin_conductance,eda_status\n"

        fun finalizeStaleRawTempFiles(context: Context, force: Boolean = false): List<File> {
            val expectedEndMs = CollectionStateStore.expectedEndMs(context)
            if (!force &&
                CollectionStateStore.isCollecting(context) &&
                expectedEndMs > 0L &&
                System.currentTimeMillis() <= expectedEndMs + ACTIVE_COLLECTION_RECOVERY_GRACE_MS
            ) {
                return emptyList()
            }

            val dir = File(context.filesDir, "epochs")
            val rawFiles = dir.listFiles { file ->
                file.isFile && file.name.endsWith("_watch.raw.tmp.csv")
            } ?: return emptyList()

            return rawFiles.mapNotNull { rawFile ->
                val completedName = completedNameForStaleRaw(rawFile)
                val completedFile = uniqueFile(dir, completedName)
                val finalizedFile = finalizeRawFile(rawFile, completedFile)
                finalizedFile?.also {
                    File(dir, "${it.name}.collection-error.txt").writeText(
                        "error=collection_interrupted\n" +
                                "recovered_from=${rawFile.name}\n" +
                                "recovered_at_ms=${System.currentTimeMillis()}\n"
                    )
                }
            }
        }

        fun hasRecoverableRawTempFiles(context: Context): Boolean {
            val expectedEndMs = CollectionStateStore.expectedEndMs(context)
            if (CollectionStateStore.isCollecting(context) &&
                expectedEndMs > 0L &&
                System.currentTimeMillis() <= expectedEndMs + ACTIVE_COLLECTION_RECOVERY_GRACE_MS
            ) {
                return false
            }

            val dir = File(context.filesDir, "epochs")
            return dir.listFiles { file ->
                file.isFile && file.name.endsWith("_watch.raw.tmp.csv")
            }?.isNotEmpty() == true
        }

        private fun finalizeRawFile(rawFile: File, completedFile: File): File? {
            return runCatching {
                val outputEpochId = completedFile.name.removeSuffix(".csv")
                completedFile.writeText(CSV_HEADER)
                rawFile.forEachLine { line ->
                    if (line.isBlank() || line.startsWith("epoch_id,participant_id,")) {
                        return@forEachLine
                    }
                    val firstCommaIndex = line.indexOf(',')
                    if (firstCommaIndex > 0) {
                        completedFile.appendText(
                            outputEpochId + line.substring(firstCommaIndex) + "\n"
                        )
                    } else {
                        completedFile.appendText("$line\n")
                    }
                }
                rawFile.delete()
                completedFile
            }.getOrNull()
        }

        fun completedStatusFor(file: File): String? {
            val match = completedWatchFilePattern.matchEntire(file.name) ?: return null
            val date = match.groupValues[2]
            val startTime = match.groupValues[3]
            val endTime = match.groupValues[4]
            val start = runCatching { dateFormat.parse(date) }.getOrNull() ?: return null
            val startClock = runCatching { timeFormat.parse(startTime) }.getOrNull() ?: return null
            val endClock = runCatching { timeFormat.parse(endTime) }.getOrNull() ?: return null

            return "최근 수집: ${displayDateFormat.format(start)} " +
                    "${displayTimeFormat.format(startClock)}~${displayTimeFormat.format(endClock)} 완료"
        }

        fun latestCompletedStatusFor(files: List<File>): String? {
            return files
                .maxByOrNull { it.lastModified() }
                ?.let { completedStatusFor(it) }
        }

        fun latestCompletedStatus(context: Context): String? {
            val dir = File(context.filesDir, "epochs")
            val completedFiles = dir.listFiles { file ->
                file.isFile && completedWatchFilePattern.matches(file.name)
            }.orEmpty()
            return latestCompletedStatusFor(completedFiles.toList())
        }

        private fun completedNameForStaleRaw(rawFile: File): String {
            val match = rawWatchFilePattern.matchEntire(rawFile.name)
                ?: return rawFile.name.removeSuffix(".raw.tmp.csv") + ".csv"

            val participantId = match.groupValues[1]
            val startDate = match.groupValues[2]
            val startTime = match.groupValues[3]
            val actualEndTime = timeFormat.format(Date(lastDataTimestampMs(rawFile) ?: rawFile.lastModified()))
            return "${participantId}_${startDate}_${startTime}_${actualEndTime}_watch.csv"
        }

        private fun lastDataTimestampMs(file: File): Long? {
            var lastTimestampMs: Long? = null
            runCatching {
                file.forEachLine { line ->
                    if (line.isBlank() || line.startsWith("epoch_id,")) return@forEachLine
                    val timestampMs = line.split(",").getOrNull(3)?.toLongOrNull()
                    if (timestampMs != null) {
                        lastTimestampMs = maxOf(lastTimestampMs ?: timestampMs, timestampMs)
                    }
                }
            }
            return lastTimestampMs
        }

        private fun uniqueFile(dir: File, fileName: String): File {
            val baseFile = File(dir, fileName)
            if (!baseFile.exists()) return baseFile

            val stem = fileName.removeSuffix(".csv")
            var index = 2
            while (true) {
                val candidate = File(dir, "${stem}_retry$index.csv")
                if (!candidate.exists()) return candidate
                index += 1
            }
        }
    }

    private val dir = File(context.filesDir, "epochs")
    private val rawTempFile = File(dir, "$epochId.raw.tmp.csv")
    private val statusFile = File(dir, "$epochId.status.txt")

    private val timestampFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS z", Locale.US)
    private val rowsByTimestamp = TreeMap<Long, MutableList<CsvRow>>()
    private val rawLineBuffer = StringBuilder()

    private var latestAccX: Int? = null
    private var latestAccY: Int? = null
    private var latestAccZ: Int? = null
    private var latestHeartRate: Int? = null
    private var latestHeartRateStatus: Int? = null
    private var latestPpgGreen: Int? = null
    private var latestPpgRed: Int? = null
    private var latestPpgIr: Int? = null
    private var latestPpgGreenStatus: Int? = null
    private var latestPpgRedStatus: Int? = null
    private var latestPpgIrStatus: Int? = null
    private var latestSkinObjectC: Float? = null
    private var latestSkinAmbientC: Float? = null
    private var latestSkinStatus: Int? = null
    private var latestEdaSkinConductance: Float? = null
    private var latestEdaStatus: Int? = null
    private var lastRawFlushMs = System.currentTimeMillis()
    private var finalized = false

    init {
        dir.mkdirs()
        if (!rawTempFile.exists()) {
            rawTempFile.writeText(csvHeader())
        } else {
            restoreRowsFromRawTempFile()
        }
        if (statusFile.exists()) {
            statusFile.appendText("${System.currentTimeMillis()},writer_reopened\n")
        } else {
            statusFile.writeText("epoch_id=$epochId\nparticipant_id=$participantId\n")
        }
    }

    @Synchronized
    fun appendStatus(message: String) {
        statusFile.appendText("${System.currentTimeMillis()},${message.replace("\n", " ")}\n")
    }

    @Synchronized
    fun appendAccelerometer(timestampMs: Long, x: Int?, y: Int?, z: Int?): Boolean {
        if (finalized) return false

        if (x != null || y != null || z != null) {
            latestAccX = x
            latestAccY = y
            latestAccZ = z
        }

        return appendSnapshot(sourceSensor = "accelerometer", timestampMs = timestampMs)
    }

    @Synchronized
    fun appendHeartRate(
        timestampMs: Long,
        heartRate: Int?,
        heartRateStatus: Int?,
        ibiList: List<Int>?,
        ibiStatusList: List<Int>?
    ): Boolean {
        if (finalized) return false

        val validHeartRate = heartRate?.takeIf { it > 0 }
        val validHeartRateStatus = if (validHeartRate != null) heartRateStatus else null

        if (validHeartRate != null) {
            latestHeartRate = validHeartRate
        }
        if (validHeartRateStatus != null) {
            latestHeartRateStatus = validHeartRateStatus
        }
        val currentIbiList = ibiList?.takeIf { it.isNotEmpty() }?.joinToString("|")
        val currentIbiStatusList = ibiStatusList?.takeIf { it.isNotEmpty() }?.joinToString("|")

        return appendSnapshot(
            sourceSensor = "heart_rate",
            timestampMs = timestampMs,
            heartRate = validHeartRate,
            heartRateStatus = validHeartRateStatus,
            ibiList = currentIbiList,
            ibiStatusList = currentIbiStatusList
        )
    }

    @Synchronized
    fun appendPpg(
        timestampMs: Long,
        green: Int?,
        red: Int?,
        ir: Int?,
        greenStatus: Int?,
        redStatus: Int?,
        irStatus: Int?
    ): Boolean {
        if (finalized) return false

        if (green != null) {
            latestPpgGreen = green
        }
        if (red != null) {
            latestPpgRed = red
        }
        if (ir != null) {
            latestPpgIr = ir
        }
        if (greenStatus != null) {
            latestPpgGreenStatus = greenStatus
        }
        if (redStatus != null) {
            latestPpgRedStatus = redStatus
        }
        if (irStatus != null) {
            latestPpgIrStatus = irStatus
        }

        return appendSnapshot(sourceSensor = "ppg", timestampMs = timestampMs)
    }

    @Synchronized
    fun appendSkinTemperature(
        timestampMs: Long,
        objectC: Float?,
        ambientC: Float?,
        status: Int?
    ): Boolean {
        if (finalized) return false

        if (objectC != null) {
            latestSkinObjectC = objectC
        }
        if (ambientC != null) {
            latestSkinAmbientC = ambientC
        }
        if (status != null) {
            latestSkinStatus = status
        }

        return appendSnapshot(sourceSensor = "skin_temperature", timestampMs = timestampMs)
    }

    @Synchronized
    fun appendEda(
        timestampMs: Long,
        skinConductance: Float?,
        status: Int?
    ): Boolean {
        if (finalized) return false

        if (skinConductance != null) {
            latestEdaSkinConductance = skinConductance
        }
        if (status != null) {
            latestEdaStatus = status
        }

        return appendSnapshot(sourceSensor = "eda", timestampMs = timestampMs)
    }

    @Synchronized
    fun flushPendingRawRows() {
        flushRawBuffer()
    }

    @Synchronized
    fun markCompleted(finalEpochId: String = epochId): File {
        finalized = true
        flushRawBuffer()
        val completedFile = uniqueFile("$finalEpochId.csv")
        writeMergedRowsTo(completedFile, finalEpochId)
        rawTempFile.delete()
        File(dir, "${rawTempFile.name}.upload-error.txt").delete()
        return completedFile
    }

    @Synchronized
    fun lastDataTimestampMs(): Long {
        flushRawBuffer()
        val inMemoryLast = if (rowsByTimestamp.isEmpty()) null else rowsByTimestamp.lastKey()
        return inMemoryLast ?: latestRawDataTimestampMs() ?: 0L
    }
    @Synchronized
    fun markDropped(reason: String) {
        finalized = true
        flushRawBuffer()
        val droppedFile = File(dir, "$epochId.dropped.csv")
        writeMergedRowsTo(droppedFile, epochId)

        droppedFile.appendText(
            "# DROPPED=true\n" +
                    "# DROP_REASON=$reason\n" +
                    "# EPOCH_ID=$epochId\n"
        )

        rawTempFile.delete()
    }

    private fun appendSnapshot(
        sourceSensor: String,
        timestampMs: Long,
        heartRate: Int? = latestHeartRate,
        heartRateStatus: Int? = latestHeartRateStatus,
        ibiList: String? = null,
        ibiStatusList: String? = null
    ): Boolean {
        if (!isTimestampWithinEpoch(timestampMs)) {
            appendStatus("Dropped out-of-epoch $sourceSensor timestamp=$timestampMs")
            return false
        }

        val rowsAtTimestamp = rowsByTimestamp.getOrPut(timestampMs) {
            mutableListOf()
        }
        val row = rowsAtTimestamp.firstOrNull { !it.hasSourceSensor(sourceSensor) }
            ?: CsvRow(
                epochId = epochId,
                participantId = participantId,
                timestampMs = timestampMs,
                timestampLocal = timestampFormat.format(Date(timestampMs))
            ).also {
                rowsAtTimestamp += it
            }

        val rawRow = CsvRow(
            epochId = epochId,
            participantId = participantId,
            timestampMs = timestampMs,
            timestampLocal = timestampFormat.format(Date(timestampMs))
        )

        row.addSourceSensor(sourceSensor)
        row.accX = latestAccX
        row.accY = latestAccY
        row.accZ = latestAccZ
        row.heartRate = heartRate
        row.heartRateStatus = heartRateStatus
        if (ibiList != null) {
            row.ibiList = ibiList
        }
        if (ibiStatusList != null) {
            row.ibiStatusList = ibiStatusList
        }
        row.ppgGreen = latestPpgGreen
        row.ppgRed = latestPpgRed
        row.ppgIr = latestPpgIr
        row.ppgGreenStatus = latestPpgGreenStatus
        row.ppgRedStatus = latestPpgRedStatus
        row.ppgIrStatus = latestPpgIrStatus
        row.skinObjectC = latestSkinObjectC
        row.skinAmbientC = latestSkinAmbientC
        row.skinStatus = latestSkinStatus
        row.edaSkinConductance = latestEdaSkinConductance
        row.edaStatus = latestEdaStatus

        rawRow.addSourceSensor(sourceSensor)
        rawRow.accX = latestAccX
        rawRow.accY = latestAccY
        rawRow.accZ = latestAccZ
        rawRow.heartRate = heartRate
        rawRow.heartRateStatus = heartRateStatus
        if (ibiList != null) {
            rawRow.ibiList = ibiList
        }
        if (ibiStatusList != null) {
            rawRow.ibiStatusList = ibiStatusList
        }
        rawRow.ppgGreen = latestPpgGreen
        rawRow.ppgRed = latestPpgRed
        rawRow.ppgIr = latestPpgIr
        rawRow.ppgGreenStatus = latestPpgGreenStatus
        rawRow.ppgRedStatus = latestPpgRedStatus
        rawRow.ppgIrStatus = latestPpgIrStatus
        rawRow.skinObjectC = latestSkinObjectC
        rawRow.skinAmbientC = latestSkinAmbientC
        rawRow.skinStatus = latestSkinStatus
        rawRow.edaSkinConductance = latestEdaSkinConductance
        rawRow.edaStatus = latestEdaStatus
        rawLineBuffer.append(rawRow.toCsvLine())
        flushRawBufferIfDue()
        return true
    }

    private fun isTimestampWithinEpoch(timestampMs: Long): Boolean {
        val lowerBound = if (epochStartMs > 0L) {
            epochStartMs - EPOCH_TIMESTAMP_TOLERANCE_MS
        } else {
            Long.MIN_VALUE
        }
        val upperBound = if (expectedEndMs > 0L) {
            expectedEndMs + EPOCH_TIMESTAMP_TOLERANCE_MS
        } else {
            Long.MAX_VALUE
        }
        return timestampMs in lowerBound..upperBound
    }

    private fun flushRawBufferIfDue() {
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastRawFlushMs >= RAW_FLUSH_INTERVAL_MS) {
            flushRawBuffer(nowMs)
        }
    }

    private fun flushRawBuffer(nowMs: Long = System.currentTimeMillis()) {
        if (rawLineBuffer.isEmpty()) {
            lastRawFlushMs = nowMs
            return
        }
        rawTempFile.appendText(rawLineBuffer.toString())
        rawLineBuffer.clear()
        lastRawFlushMs = nowMs
    }

    private fun writeMergedRowsTo(file: File, outputEpochId: String) {
        forwardFillMergedRows()
        file.writeText(csvHeader())
        for (rows in rowsByTimestamp.values) {
            for (row in rows) {
                file.appendText(row.toCsvLine(outputEpochId))
            }
        }
    }

    private fun restoreRowsFromRawTempFile() {
        runCatching {
            rawTempFile.forEachLine { line ->
                if (line.isBlank() || line.startsWith("epoch_id,")) return@forEachLine
                val cells = line.split(",")
                if (cells.size < 23) return@forEachLine

                val timestampMs = cells[3].toLongOrNull() ?: return@forEachLine
                if (!isTimestampWithinEpoch(timestampMs)) return@forEachLine

                val sourceSensors = linkedSetOf<String>().apply {
                    cells[2]
                        .split("|")
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .forEach { add(it) }
                }
                val restoredRow = CsvRow(
                    epochId = epochId,
                    participantId = participantId,
                    timestampMs = timestampMs,
                    timestampLocal = cells[4],
                    sourceSensors = sourceSensors,
                    accX = cells[5].toIntOrNull(),
                    accY = cells[6].toIntOrNull(),
                    accZ = cells[7].toIntOrNull(),
                    heartRate = cells[8].toIntOrNull(),
                    heartRateStatus = cells[9].toIntOrNull(),
                    ibiList = cells[10].ifBlank { null },
                    ibiStatusList = cells[11].ifBlank { null },
                    ppgGreen = cells[12].toIntOrNull(),
                    ppgRed = cells[13].toIntOrNull(),
                    ppgIr = cells[14].toIntOrNull(),
                    ppgGreenStatus = cells[15].toIntOrNull(),
                    ppgRedStatus = cells[16].toIntOrNull(),
                    ppgIrStatus = cells[17].toIntOrNull(),
                    skinObjectC = cells[18].toFloatOrNull(),
                    skinAmbientC = cells[19].toFloatOrNull(),
                    skinStatus = cells[20].toIntOrNull(),
                    edaSkinConductance = cells[21].toFloatOrNull(),
                    edaStatus = cells[22].toIntOrNull()
                )
                rowsByTimestamp.getOrPut(timestampMs) { mutableListOf() } += restoredRow
            }
        }.onFailure {
            appendStatus("Failed to restore raw temp rows: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun latestRawDataTimestampMs(): Long? {
        var lastTimestampMs: Long? = null
        runCatching {
            rawTempFile.forEachLine { line ->
                if (line.isBlank() || line.startsWith("epoch_id,")) return@forEachLine
                val timestampMs = line.split(",").getOrNull(3)?.toLongOrNull()
                if (timestampMs != null) {
                    lastTimestampMs = maxOf(lastTimestampMs ?: timestampMs, timestampMs)
                }
            }
        }.onFailure {
            appendStatus("Failed to inspect raw temp last timestamp: ${it.javaClass.simpleName}: ${it.message}")
        }
        return lastTimestampMs
    }

    private fun uniqueFile(fileName: String): File {
        val baseFile = File(dir, fileName)
        if (!baseFile.exists()) return baseFile

        val stem = fileName.removeSuffix(".csv")
        var index = 2
        while (true) {
            val candidate = File(dir, "${stem}_retry$index.csv")
            if (!candidate.exists()) return candidate
            index += 1
        }
    }

    private fun forwardFillMergedRows() {
        var accX: Int? = null
        var accY: Int? = null
        var accZ: Int? = null
        var heartRate: Int? = null
        var heartRateStatus: Int? = null
        var ppgGreen: Int? = null
        var ppgRed: Int? = null
        var ppgIr: Int? = null
        var ppgGreenStatus: Int? = null
        var ppgRedStatus: Int? = null
        var ppgIrStatus: Int? = null
        var skinObjectC: Float? = null
        var skinAmbientC: Float? = null
        var skinStatus: Int? = null
        var edaSkinConductance: Float? = null
        var edaStatus: Int? = null

        for (rows in rowsByTimestamp.values) {
            for (row in rows) {
                if (row.accX != null || row.accY != null || row.accZ != null) {
                    accX = row.accX
                    accY = row.accY
                    accZ = row.accZ
                } else {
                    row.accX = accX
                    row.accY = accY
                    row.accZ = accZ
                }

                if (row.heartRate != null && row.heartRate!! > 0) {
                    heartRate = row.heartRate
                } else {
                    row.heartRate = heartRate
                }
                if (row.heartRateStatus != null) {
                    heartRateStatus = row.heartRateStatus
                } else {
                    row.heartRateStatus = heartRateStatus
                }

                if (row.ppgGreen != null || row.ppgRed != null || row.ppgIr != null) {
                    ppgGreen = row.ppgGreen
                    ppgRed = row.ppgRed
                    ppgIr = row.ppgIr
                } else {
                    row.ppgGreen = ppgGreen
                    row.ppgRed = ppgRed
                    row.ppgIr = ppgIr
                }
                if (row.ppgGreenStatus != null) {
                    ppgGreenStatus = row.ppgGreenStatus
                } else {
                    row.ppgGreenStatus = ppgGreenStatus
                }
                if (row.ppgRedStatus != null) {
                    ppgRedStatus = row.ppgRedStatus
                } else {
                    row.ppgRedStatus = ppgRedStatus
                }
                if (row.ppgIrStatus != null) {
                    ppgIrStatus = row.ppgIrStatus
                } else {
                    row.ppgIrStatus = ppgIrStatus
                }

                if (row.skinObjectC != null) {
                    skinObjectC = row.skinObjectC
                } else {
                    row.skinObjectC = skinObjectC
                }
                if (row.skinAmbientC != null) {
                    skinAmbientC = row.skinAmbientC
                } else {
                    row.skinAmbientC = skinAmbientC
                }
                if (row.skinStatus != null) {
                    skinStatus = row.skinStatus
                } else {
                    row.skinStatus = skinStatus
                }

                if (row.edaSkinConductance != null) {
                    edaSkinConductance = row.edaSkinConductance
                } else {
                    row.edaSkinConductance = edaSkinConductance
                }
                if (row.edaStatus != null) {
                    edaStatus = row.edaStatus
                } else {
                    row.edaStatus = edaStatus
                }
            }
        }
    }

    private fun csvHeader(): String {
        return CSV_HEADER
    }

    private data class CsvRow(
        val epochId: String,
        val participantId: String,
        val timestampMs: Long,
        val timestampLocal: String,
        private val sourceSensors: MutableSet<String> = linkedSetOf(),
        var accX: Int? = null,
        var accY: Int? = null,
        var accZ: Int? = null,
        var heartRate: Int? = null,
        var heartRateStatus: Int? = null,
        var ibiList: String? = null,
        var ibiStatusList: String? = null,
        var ppgGreen: Int? = null,
        var ppgRed: Int? = null,
        var ppgIr: Int? = null,
        var ppgGreenStatus: Int? = null,
        var ppgRedStatus: Int? = null,
        var ppgIrStatus: Int? = null,
        var skinObjectC: Float? = null,
        var skinAmbientC: Float? = null,
        var skinStatus: Int? = null,
        var edaSkinConductance: Float? = null,
        var edaStatus: Int? = null
    ) {
        fun hasSourceSensor(sourceSensor: String): Boolean {
            return sourceSensor in sourceSensors
        }

        fun addSourceSensor(sourceSensor: String) {
            sourceSensors += sourceSensor
        }

        fun toCsvLine(outputEpochId: String = epochId): String {
            return listOf(
                outputEpochId,
                participantId,
                sourceSensors.joinToString("|"),
                timestampMs,
                timestampLocal,
                accX,
                accY,
                accZ,
                heartRate,
                heartRateStatus,
                ibiList,
                ibiStatusList,
                ppgGreen,
                ppgRed,
                ppgIr,
                ppgGreenStatus,
                ppgRedStatus,
                ppgIrStatus,
                skinObjectC,
                skinAmbientC,
                skinStatus,
                edaSkinConductance,
                edaStatus
            ).joinToString(",") { it.toCsvCell() } + "\n"
        }

        private fun Any?.toCsvCell(): String {
            return this?.toString()?.replace(",", ";") ?: ""
        }
    }
}


