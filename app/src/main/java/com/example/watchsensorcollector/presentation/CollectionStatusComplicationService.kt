package com.example.watchsensorcollector.presentation

import android.app.PendingIntent
import android.content.Intent
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceService
import androidx.wear.watchface.complications.datasource.ComplicationRequest

class CollectionStatusComplicationService : ComplicationDataSourceService() {
    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        return shortTextData("수집중")
    }

    override fun onComplicationRequest(
        request: ComplicationRequest,
        listener: ComplicationRequestListener
    ) {
        val text = if (CollectionStateStore.isCollecting(this)) "수집중" else "대기"
        listener.onComplicationData(shortTextData(text))
    }

    private fun shortTextData(text: String): ComplicationData {
        val complicationText = PlainComplicationText.Builder(text).build()
        return ShortTextComplicationData.Builder(
            complicationText,
            PlainComplicationText.Builder("센서 수집 상태").build()
        )
            .setTapAction(openAppPendingIntent())
            .build()
    }

    private fun openAppPendingIntent(): PendingIntent {
        return PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
