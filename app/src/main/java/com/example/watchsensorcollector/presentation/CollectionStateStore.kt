package com.example.watchsensorcollector.presentation

import android.content.Context

object CollectionStateStore {
    const val MODE_NONE = "none"
    const val MODE_TEST = "test"
    const val MODE_EXPERIMENT = "experiment"

    private const val PREFS_NAME = "collection_state"
    private const val KEY_COLLECTING = "collecting"
    private const val KEY_STATUS_TEXT = "status_text"
    private const val KEY_EXPECTED_END_MS = "expected_end_ms"
    private const val KEY_COLLECTION_MODE = "collection_mode"

    fun isCollecting(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_COLLECTING, false)
    }

    fun startCollecting(
        context: Context,
        expectedEndMs: Long,
        mode: String = MODE_EXPERIMENT
    ) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_COLLECTING, true)
            .putString(KEY_STATUS_TEXT, "수집중..")
            .putLong(KEY_EXPECTED_END_MS, expectedEndMs)
            .putString(KEY_COLLECTION_MODE, mode)
            .apply()
        CollectionExternalStatusUpdater.requestUpdate(context)
    }

    fun setStatus(context: Context, statusText: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STATUS_TEXT, statusText)
            .apply()
    }

    fun finishCollecting(context: Context, statusText: String = "수집완료") {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_COLLECTING, false)
            .putString(KEY_STATUS_TEXT, statusText)
            .putLong(KEY_EXPECTED_END_MS, 0L)
            .putString(KEY_COLLECTION_MODE, MODE_NONE)
            .apply()
        CollectionExternalStatusUpdater.requestUpdate(context)
    }

    fun statusText(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_STATUS_TEXT, null)
            ?: if (isCollecting(context)) "수집중.." else "대기 중"
    }

    fun expectedEndMs(context: Context): Long {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_EXPECTED_END_MS, 0L)
    }

    fun collectionMode(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_COLLECTION_MODE, MODE_NONE)
            ?: MODE_NONE
    }
}
