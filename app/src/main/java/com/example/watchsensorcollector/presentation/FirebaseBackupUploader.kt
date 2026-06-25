package com.example.watchsensorcollector.presentation

import android.content.Context
import android.net.Uri
import android.util.Log
import com.google.firebase.ktx.Firebase
import com.google.firebase.storage.ktx.storage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.io.File
import java.util.Locale

object FirebaseBackupUploader {

    private const val TAG = "FirebaseBackupUploader"
    private const val BACKUP_ROOT = "backups"
    private const val WATCH_FOLDER = "WatchSensorCollector"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun uploadCompletedFile(
        context: Context,
        participantId: String,
        completedFile: File
    ) {
        val appContext = context.applicationContext
        scope.launch {
            uploadFile(appContext, participantId, completedFile)
        }
    }

    fun uploadPendingCompletedFiles(context: Context, participantId: String) {
        val appContext = context.applicationContext
        scope.launch {
            val epochsDir = File(appContext.filesDir, "epochs")
            val pendingFiles = epochsDir
                .listFiles { file ->
                    file.isFile &&
                            file.name.endsWith(".completed.csv") &&
                            !uploadedMarker(file).exists()
                }
                .orEmpty()

            for (file in pendingFiles) {
                uploadFile(appContext, participantId, file)
            }
        }
    }

    private suspend fun uploadFile(
        context: Context,
        participantId: String,
        completedFile: File
    ) {
        if (!completedFile.exists()) return

        val formattedParticipantId = formatParticipantId(participantId)
        if (formattedParticipantId.isBlank()) {
            Log.w(TAG, "Skipping Firebase upload because participant ID is blank")
            return
        }

        val remotePath = "$BACKUP_ROOT/$formattedParticipantId/$WATCH_FOLDER/${completedFile.name}"
        try {
            Firebase.storage.reference
                .child(remotePath)
                .putFile(Uri.fromFile(completedFile))
                .await()

            uploadedMarker(completedFile).writeText(
                "remote_path=$remotePath\nuploaded_at_ms=${System.currentTimeMillis()}\n"
            )
            Log.i(TAG, "Firebase upload complete: $remotePath")
        } catch (exception: Exception) {
            Log.e(TAG, "Firebase upload failed: $remotePath", exception)
        }
    }

    private fun uploadedMarker(file: File): File {
        return File(file.parentFile, "${file.name}.uploaded")
    }

    private fun formatParticipantId(participantId: String): String {
        val trimmed = participantId.trim()
        if (trimmed.isBlank()) return ""

        val withoutPrefix = trimmed.removePrefix("P").removePrefix("p")
        val number = withoutPrefix.toIntOrNull()
        return if (number != null) {
            "P${number.toString().padStart(2, '0')}"
        } else {
            trimmed.uppercase(Locale.US)
        }
    }
}
