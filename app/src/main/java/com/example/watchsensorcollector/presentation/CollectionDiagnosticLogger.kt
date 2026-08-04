package com.example.watchsensorcollector.presentation

import android.content.Context
import android.util.Log
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object CollectionDiagnosticLogger {
    private const val TAG = "CollectionDiagnostics"
    private const val DIR_NAME = "collection_diagnostics"
    private val fileDateFormatter = DateTimeFormatter.BASIC_ISO_DATE
    private val timestampFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME

    @Synchronized
    fun log(context: Context, event: String, fields: Map<String, Any?> = emptyMap()) {
        val nowMs = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        val allFields = linkedMapOf<String, Any?>(
            "event" to event,
            "timestampMs" to nowMs,
            "timestampLocal" to timestampFormatter.format(now)
        ).apply {
            putAll(fields)
        }
        val line = allFields.entries.joinToString(separator = "\t") { (key, value) ->
            "$key=${escape(value)}"
        }

        Log.i(TAG, line)
        runCatching {
            val dir = File(context.applicationContext.filesDir, DIR_NAME)
            dir.mkdirs()
            File(dir, "${fileDateFormatter.format(now)}.log").appendText("$line\n")
        }.onFailure { error ->
            Log.w(TAG, "Failed to write collection diagnostic log", error)
        }
    }

    private fun escape(value: Any?): String {
        return value?.toString()
            ?.replace("\\", "\\\\")
            ?.replace("\t", "\\t")
            ?.replace("\r", "\\r")
            ?.replace("\n", "\\n")
            ?: ""
    }
}
