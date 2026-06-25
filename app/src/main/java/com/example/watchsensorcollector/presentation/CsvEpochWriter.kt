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
    private val participantId: String
) {
    private val dir = File(context.filesDir, "epochs")
    private val rawTempFile = File(dir, "$epochId.raw.tmp.csv")
    private val statusFile = File(dir, "$epochId.status.txt")

    private val timestampFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS z", Locale.US)
    private val rowsByTimestamp = TreeMap<Long, MutableList<CsvRow>>()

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
    private var finalized = false

    init {
        dir.mkdirs()
        rawTempFile.writeText(csvHeader())
        statusFile.writeText("epoch_id=$epochId\nparticipant_id=$participantId\n")
    }

    @Synchronized
    fun appendStatus(message: String) {
        statusFile.appendText("${System.currentTimeMillis()},${message.replace("\n", " ")}\n")
    }

    @Synchronized
    fun appendAccelerometer(timestampMs: Long, x: Int?, y: Int?, z: Int?) {
        if (finalized) return

        if (x != null || y != null || z != null) {
            latestAccX = x
            latestAccY = y
            latestAccZ = z
        }

        appendSnapshot(sourceSensor = "accelerometer", timestampMs = timestampMs)
    }

    @Synchronized
    fun appendHeartRate(
        timestampMs: Long,
        heartRate: Int?,
        heartRateStatus: Int?,
        ibiList: List<Int>?,
        ibiStatusList: List<Int>?
    ) {
        if (finalized) return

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

        appendSnapshot(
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
    ) {
        if (finalized) return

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

        appendSnapshot(sourceSensor = "ppg", timestampMs = timestampMs)
    }

    @Synchronized
    fun appendSkinTemperature(
        timestampMs: Long,
        objectC: Float?,
        ambientC: Float?,
        status: Int?
    ) {
        if (finalized) return

        if (objectC != null) {
            latestSkinObjectC = objectC
        }
        if (ambientC != null) {
            latestSkinAmbientC = ambientC
        }
        if (status != null) {
            latestSkinStatus = status
        }

        appendSnapshot(sourceSensor = "skin_temperature", timestampMs = timestampMs)
    }

    @Synchronized
    fun appendEda(
        timestampMs: Long,
        skinConductance: Float?,
        status: Int?
    ) {
        if (finalized) return

        if (skinConductance != null) {
            latestEdaSkinConductance = skinConductance
        }
        if (status != null) {
            latestEdaStatus = status
        }

        appendSnapshot(sourceSensor = "eda", timestampMs = timestampMs)
    }

    @Synchronized
    fun markCompleted(): File {
        finalized = true
        val completedFile = File(dir, "$epochId.completed.csv")
        if (completedFile.exists()) {
            completedFile.delete()
        }
        writeMergedRowsTo(completedFile)
        rawTempFile.delete()
        return completedFile
    }

    @Synchronized
    fun markDropped(reason: String) {
        finalized = true
        val droppedFile = File(dir, "$epochId.dropped.csv")
        writeMergedRowsTo(droppedFile)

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
    ) {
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
        rawTempFile.appendText(rawRow.toCsvLine())
    }

    private fun writeMergedRowsTo(file: File) {
        forwardFillMergedRows()
        file.writeText(csvHeader())
        for (rows in rowsByTimestamp.values) {
            for (row in rows) {
                file.appendText(row.toCsvLine())
            }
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
        return "epoch_id,participant_id,source_sensor,timestamp_ms,timestamp_local," +
                "acc_x,acc_y,acc_z," +
                "heart_rate,heart_rate_status,ibi_list,ibi_status_list," +
                "ppg_green,ppg_red,ppg_ir,ppg_green_status,ppg_red_status,ppg_ir_status," +
                "skin_object_c,skin_ambient_c,skin_status," +
                "eda_skin_conductance,eda_status\n"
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

        fun toCsvLine(): String {
            return listOf(
                epochId,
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
