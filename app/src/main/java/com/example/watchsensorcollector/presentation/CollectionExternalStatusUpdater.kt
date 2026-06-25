package com.example.watchsensorcollector.presentation

import android.content.ComponentName
import android.content.Context
import androidx.wear.tiles.TileService
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester

object CollectionExternalStatusUpdater {
    fun requestUpdate(context: Context) {
        runCatching {
            TileService.getUpdater(context)
                .requestUpdate(CollectionStatusTileService::class.java)
        }

        runCatching {
            ComplicationDataSourceUpdateRequester.create(
                context,
                ComponentName(context, CollectionStatusComplicationService::class.java)
            ).requestUpdateAll()
        }
    }
}
