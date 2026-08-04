package com.example.watchsensorcollector.presentation

import android.content.Context

object CollectionStateStore {
    const val MODE_NONE = "none"
    const val MODE_TEST = "test"
    const val MODE_EXPERIMENT = "experiment"

    private const val PREFS_NAME = "collection_state"
    private const val KEY_COLLECTING = "collecting"
    private const val KEY_STATUS_TEXT = "status_text"
    private const val KEY_STARTED_AT_MS = "started_at_ms"
    private const val KEY_EXPECTED_END_MS = "expected_end_ms"
    private const val KEY_COLLECTION_MODE = "collection_mode"

    fun isCollecting(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_COLLECTING, false)
    }

    fun startCollecting(
        context: Context,
        expectedEndMs: Long,
        mode: String = MODE_EXPERIMENT,
        startedAtMs: Long = System.currentTimeMillis()
    ) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_COLLECTING, true)
            .putString(KEY_STATUS_TEXT, "수집중..")
            .putLong(KEY_STARTED_AT_MS, startedAtMs)
            .putLong(KEY_EXPECTED_END_MS, expectedEndMs)
            .putString(KEY_COLLECTION_MODE, mode)
            .apply()
        CollectionExternalStatusUpdater.requestUpdate(context)
    }

    fun setStatus(context: Context, statusText: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STATUS_TEXT, participantFacingStatus(statusText))
            .apply()
    }

    fun finishCollecting(context: Context, statusText: String = "대기 중") {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_COLLECTING, false)
            .putString(KEY_STATUS_TEXT, participantFacingStatus(statusText))
            .putLong(KEY_STARTED_AT_MS, 0L)
            .putLong(KEY_EXPECTED_END_MS, 0L)
            .putString(KEY_COLLECTION_MODE, MODE_NONE)
            .apply()
        CollectionExternalStatusUpdater.requestUpdate(context)
    }

    fun statusText(context: Context): String {
        val stored = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_STATUS_TEXT, null)
            ?: if (isCollecting(context)) "수집중.." else "대기 중"
        return participantFacingStatus(stored)
    }

    private fun participantFacingStatus(statusText: String): String {
        val lower = statusText.lowercase()
        return when {
            "firebase" in lower -> "대기 중"
            "firestore" in lower -> "대기 중"
            "업로드" in statusText -> "대기 중"
            statusText == "수집 재시작 예약" -> "다음 수집 예약됨"
            else -> statusText
        }
    }

    fun expectedEndMs(context: Context): Long {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_EXPECTED_END_MS, 0L)
    }

    fun startedAtMs(context: Context): Long {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_STARTED_AT_MS, 0L)
    }

    fun collectionMode(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_COLLECTION_MODE, MODE_NONE)
            ?: MODE_NONE
    }
}




