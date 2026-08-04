package com.example.watchsensorcollector.presentation

import android.content.Context
import android.net.Uri
import android.util.Log
import com.google.firebase.auth.ktx.auth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import com.google.firebase.storage.ktx.storageMetadata
import com.google.firebase.storage.ktx.storage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern

object FirebaseBackupUploader {

    private const val TAG = "FirebaseBackupUploader"
    private const val BACKUP_ROOT = "backups"
    private const val WATCH_FOLDER = "WatchSensorCollector"
    private const val STATUS_SUCCESS = "success"
    private const val STATUS_FAILED = "failed"
    private const val STATUS_POWER_OFF = "power_off"
    private const val SOURCE_DEVICE = "watch"
    private const val WEAR_STATUS_WORN = "worn"
    private const val WEAR_STATUS_NOT_WORN = "not_worn"
    private const val WEAR_STATUS_UNKNOWN = "unknown"
    private const val EDA_DETACHED_NOT_WORN_THRESHOLD = 0.8
    private const val HR_MISSING_NOT_WORN_THRESHOLD = 0.8
    private val collectionDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val timestampTextFormat = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
    private val watchFileNamePattern = Pattern.compile(
        "^(P[0-9A-Z]{1,6})_(\\d{8})_(\\d{6})_(\\d{6})_watch(?:_retry\\d+)?\\.csv$"
    )
    private val pendingUploadRunInProgress = AtomicBoolean(false)
    private val uploadsInProgress = Collections.synchronizedSet(mutableSetOf<String>())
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

    suspend fun uploadCompletedFileNow(
        context: Context,
        participantId: String,
        completedFile: File
    ): Boolean {
        return uploadFile(context.applicationContext, participantId, completedFile)
    }

    fun uploadPendingCompletedFiles(context: Context, participantId: String) {
        val appContext = context.applicationContext
        scope.launch {
            uploadPendingCompletedFilesNow(appContext, participantId)
        }
    }

    fun recoverAndUploadPendingEpochFiles(context: Context, participantId: String) {
        val appContext = context.applicationContext
        scope.launch {
            recoverAndUploadPendingEpochFilesNow(appContext, participantId)
        }
    }

    suspend fun recoverAndUploadPendingEpochFilesNow(
        context: Context,
        participantId: String
    ): PendingUploadResult {
        val appContext = context.applicationContext
        if (!pendingUploadRunInProgress.compareAndSet(false, true)) {
            Log.i(TAG, "Skipping pending upload run because another run is already active")
            return PendingUploadResult(
                pendingRemaining = hasPendingUploadWork(appContext),
                failed = false,
                alreadyRunning = true
            )
        }

        return try {
            CsvEpochWriter.finalizeStaleRawTempFiles(appContext)
            val completedFailed = uploadPendingCompletedFilesNow(appContext, participantId)
            val powerOffFailed = uploadPendingPowerOffRecordsNow(appContext, participantId)
            val repairFailed = repairUploadedFileMetadataNow(appContext, participantId)
            PendingUploadResult(
                pendingRemaining = hasPendingUploadWork(appContext),
                failed = completedFailed || powerOffFailed || repairFailed,
                alreadyRunning = false
            )
        } finally {
            pendingUploadRunInProgress.set(false)
        }
    }

    fun hasPendingUploadWork(context: Context): Boolean {
        val appContext = context.applicationContext
        return CsvEpochWriter.hasRecoverableRawTempFiles(appContext) ||
                pendingCompletedFiles(appContext).isNotEmpty() ||
                uploadedCompletedFiles(appContext).isNotEmpty() ||
                PowerOffSlotStore.pendingRecords(appContext).isNotEmpty()
    }

    private suspend fun uploadPendingCompletedFilesNow(
        context: Context,
        participantId: String
    ): Boolean {
        val pendingFiles = pendingCompletedFiles(context, participantId)
        var failed = false
        for (file in pendingFiles) {
            if (!uploadFile(context, participantId, file)) {
                failed = true
            }
        }
        if (!hasPendingUploadWork(context)) {
            PendingUploadScheduler.cancel(context)
        }
        return failed
    }

    private suspend fun uploadPendingPowerOffRecordsNow(
        context: Context,
        participantId: String
    ): Boolean {
        val records = PowerOffSlotStore.pendingRecords(context)
        var failed = false
        for (file in records) {
            if (!uploadPowerOffRecord(context, participantId, file)) {
                failed = true
            }
        }
        return failed
    }

    private suspend fun uploadPowerOffRecord(
        context: Context,
        participantId: String,
        file: File
    ): Boolean {
        val record = PowerOffSlotStore.readRecord(file) ?: return file.delete()
        val uploadParticipantId = formatParticipantId(record.participantId)
            .ifBlank { formatParticipantId(participantId) }
        if (uploadParticipantId.isBlank()) return false

        return try {
            ensureSignedIn()
            val uploadedAtMs = System.currentTimeMillis()
            val uploadedAtText = timestampTextFormat.format(Date(uploadedAtMs))
            val documentId = powerOffDocumentId(uploadParticipantId, record)
            val document = mapOf(
                "participantId" to uploadParticipantId,
                "sourceDevice" to SOURCE_DEVICE,
                "fileName" to documentId,
                "storagePath" to "",
                "fileSizeBytes" to 0L,
                "fileSizeMb" to 0.0,
                "collectionDate" to record.collectionDate,
                "collectionStartTime" to record.collectionStartTime,
                "collectionEndTime" to record.collectionEndTime,
                "status" to STATUS_POWER_OFF,
                "powerOff" to true,
                "powerOffEstimated" to true,
                "reason" to STATUS_POWER_OFF,
                "slotStartMs" to record.slotStartMs,
                "slotEndMs" to record.slotEndMs,
                "shutdownMs" to record.shutdownMs,
                "bootMs" to record.bootMs,
                "recordedAtMs" to record.recordedAtMs,
                "markerMs" to record.markerMs,
                "batteryLowMs" to record.batteryLowMs,
                "lastBatteryPercent" to record.lastBatteryPercent,
                "bootBatteryPercent" to record.bootBatteryPercent,
                "uploadedAtMs" to uploadedAtMs,
                "uploadedAtText" to uploadedAtText,
                "updatedAtMs" to uploadedAtMs,
                "updatedAtText" to uploadedAtText,
                "edaStatusTotalCount" to 0,
                "edaNormalCount" to 0,
                "edaDetachedCount" to 0,
                "edaNormalRatio" to 0.0,
                "edaDetachedRatio" to 0.0,
                "edaDetachedPercent" to 0.0
            )

            Firebase.firestore
                .collection("users").document(uploadParticipantId)
                .collection("watch_uploads").document(documentId)
                .set(document, SetOptions.merge())
                .await()
            file.delete()
            true
        } catch (exception: Exception) {
            Log.e(TAG, "Power-off slot metadata upload failed: ${file.name}", exception)
            false
        }
    }

    private fun pendingCompletedFiles(context: Context, participantId: String = ""): List<File> {
        val epochsDir = File(context.filesDir, "epochs")
        val candidates = epochsDir
            .listFiles { file ->
                isUploadableCsv(file) &&
                        parseWatchFileName(file.name) != null &&
                        !supersededMarker(file).exists() &&
                        !uploadedMarker(file).exists()
            }
            .orEmpty()
            .toList()
        return canonicalEpochFiles(candidates, includeUploaded = false)
            .sortedWith(uploadRepairOrder(participantId))
    }

    private fun uploadedCompletedFiles(context: Context, participantId: String = ""): List<File> {
        val epochsDir = File(context.filesDir, "epochs")
        val candidates = epochsDir
            .listFiles { file ->
                isUploadableCsv(file) &&
                        parseWatchFileName(file.name) != null &&
                        uploadedMarker(file).exists() &&
                        !supersededMarker(file).exists() &&
                        !metadataSyncedMarker(file).exists()
            }
            .orEmpty()
            .toList()
        return canonicalEpochFiles(candidates, includeUploaded = true)
            .sortedWith(uploadRepairOrder(participantId))
    }

    private fun canonicalEpochFiles(files: List<File>, includeUploaded: Boolean): List<File> {
        return files
            .groupBy { file -> epochKey(file) ?: file.absolutePath }
            .mapNotNull { (_, epochFiles) ->
                val canonical = epochFiles.maxWithOrNull(canonicalFileComparator()) ?: return@mapNotNull null
                markSupersededEpochFiles(canonical, epochFiles)
                if (includeUploaded || !uploadedMarker(canonical).exists()) canonical else null
            }
    }

    private fun canonicalFileComparator(): Comparator<File> {
        return compareBy<File> { uploadCandidateScore(it) }
            .thenBy { it.length() }
            .thenBy { it.lastModified() }
    }

    private fun uploadCandidateScore(file: File): Int {
        var score = 0
        if (collectionErrorMarker(file).exists()) score += 1
        if (uploadedMarker(file).exists()) score += 2
        if (!isRetryFile(file)) score += 4
        return score
    }

    private fun markSupersededEpochFiles(canonical: File, epochFiles: List<File>) {
        epochFiles
            .filter { it != canonical }
            .forEach { file ->
                supersededMarker(file).writeText(
                    "canonical_file=${canonical.name}\n" +
                            "marked_at_ms=${System.currentTimeMillis()}\n"
                )
            }
    }

    private fun canonicalFileForEpoch(file: File): File? {
        val key = epochKey(file) ?: return null
        val siblings = file.parentFile
            ?.listFiles { candidate ->
                isUploadableCsv(candidate) &&
                        epochKey(candidate) == key
            }
            ?.toList()
            .orEmpty()
        val canonical = siblings.maxWithOrNull(canonicalFileComparator()) ?: return null
        markSupersededEpochFiles(canonical, siblings)
        return canonical
    }

    private fun epochKey(file: File): String? {
        val parsed = parseWatchFileName(file.name) ?: return null
        val participantId = formatParticipantId(parsed.participantId)
        return listOf(
            participantId,
            parsed.collectionDate,
            parsed.startTime
        ).joinToString("|")
    }

    private fun isRetryFile(file: File): Boolean {
        return Regex("_retry\\d+\\.csv$").containsMatchIn(file.name)
    }

    private suspend fun repairUploadedFileMetadataNow(
        context: Context,
        participantId: String
    ): Boolean {
        val files = uploadedCompletedFiles(context, participantId)
        var failed = false
        for (file in files) {
            if (!repairUploadedFileMetadata(context, participantId, file)) {
                failed = true
            }
        }
        return failed
    }

    private fun uploadRepairOrder(participantId: String): Comparator<File> {
        val currentParticipantId = formatParticipantId(participantId)
        return compareByDescending<File> { file ->
            currentParticipantId.isNotBlank() &&
                    parseWatchFileName(file.name)?.participantId?.let { formatParticipantId(it) } == currentParticipantId
        }.thenByDescending { it.lastModified() }
    }
    

    private suspend fun repairUploadedFileMetadata(
        context: Context,
        participantId: String,
        completedFile: File
    ): Boolean {
        if (!completedFile.exists() || !uploadedMarker(completedFile).exists()) return false

        val currentParticipantId = formatParticipantId(participantId)
        val parsedFileName = parseWatchFileName(completedFile.name)
        val uploadParticipantId = parsedFileName?.participantId
            ?.let { formatParticipantId(it) }
            ?: currentParticipantId
        if (uploadParticipantId.isBlank()) return false

        return try {
            ensureSignedIn()


            val remotePath = uploadedRemotePath(completedFile)
                ?: "$BACKUP_ROOT/$uploadParticipantId/$WATCH_FOLDER/${completedFile.name}"
            val metadataWritten = tryWriteUploadMetadata(
                participantId = uploadParticipantId,
                file = completedFile,
                remotePath = remotePath,
                status = STATUS_SUCCESS,
                errorMessage = null,
                correctedRawTempFailure = false
            )
            if (metadataWritten) {
                errorMarker(completedFile).delete()
                metadataSyncedMarker(completedFile).writeText(
                    "synced_at_ms=${System.currentTimeMillis()}\n"
                )
                true
            } else {
                errorMarker(completedFile).writeText(
                    "stage=firestore_metadata_repair\n" +
                            "remote_path=$remotePath\n" +
                            "failed_at_ms=${System.currentTimeMillis()}\n" +
                            "error=firestore_metadata_repair_failed\n"
                )
                false
            }
        } catch (exception: Exception) {
            errorMarker(completedFile).writeText(
                "stage=firestore_metadata_repair\n" +
                        "failed_at_ms=${System.currentTimeMillis()}\n" +
                        "error=${exception.javaClass.simpleName}: ${exception.message}\n"
            )
            Log.e(TAG, "Firestore metadata repair failed: ${completedFile.name}", exception)
            false
        }
    }

    private suspend fun uploadFile(
        context: Context,
        participantId: String,
        completedFile: File
    ): Boolean {
        if (!completedFile.exists()) return false
        if (uploadedMarker(completedFile).exists()) return true
        val canonicalFile = canonicalFileForEpoch(completedFile)
        if (canonicalFile != null && canonicalFile != completedFile) {
            supersededMarker(completedFile).writeText(
                "canonical_file=${canonicalFile.name}\n" +
                        "marked_at_ms=${System.currentTimeMillis()}\n"
            )
            Log.i(TAG, "Skipping superseded epoch file ${completedFile.name}; canonical=${canonicalFile.name}")
            return uploadedMarker(canonicalFile).exists()
        }

        val uploadKey = completedFile.absolutePath
        if (!uploadsInProgress.add(uploadKey)) {
            Log.i(TAG, "Skipping duplicate in-flight upload: ${completedFile.name}")
            return false
        }

        val currentParticipantId = formatParticipantId(participantId)
        val parsedFileName = parseWatchFileName(completedFile.name)
        val uploadParticipantId = parsedFileName?.participantId
            ?.let { formatParticipantId(it) }
            ?: currentParticipantId
        val remotePath = "$BACKUP_ROOT/$uploadParticipantId/$WATCH_FOLDER/${completedFile.name}"
        val correctedRawTempFailure = rawTempUploadErrorMarker(completedFile).exists()
        var failureStage = "auth"
        try {
            if (uploadParticipantId.isBlank()) {
                Log.w(TAG, "Skipping Firebase upload because participant ID is blank")
                errorMarker(completedFile).writeText(
                    "stage=validation\n" +
                            "error=participant_id_blank\n" +
                            "failed_at_ms=${System.currentTimeMillis()}\n"
                )
                return false
            }

            if (currentParticipantId.isNotBlank() && uploadParticipantId != currentParticipantId) {
                Log.i(
                    TAG,
                    "Uploading pending file under file participant ID $uploadParticipantId instead of current participant ID $currentParticipantId: ${completedFile.name}"
                )
            }

            ensureSignedIn()
            errorMarker(completedFile).delete()
            participantMismatchMarker(completedFile).delete()

            val metadata = storageMetadata {
                contentType = "text/csv"
            }
            failureStage = "storage_upload"
            Firebase.storage.reference
                .child(remotePath)
                .putFile(Uri.fromFile(completedFile), metadata)
                .await()

            val metadataWritten = tryWriteUploadMetadata(
                participantId = uploadParticipantId,
                file = completedFile,
                remotePath = remotePath,
                status = STATUS_SUCCESS,
                errorMessage = null,
                correctedRawTempFailure = correctedRawTempFailure
            )
            if (!metadataWritten) {
                errorMarker(completedFile).writeText(
                    "stage=firestore_metadata\n" +
                            "remote_path=$remotePath\n" +
                            "failed_at_ms=${System.currentTimeMillis()}\n" +
                            "error=firestore_metadata_write_failed\n"
                )
                return false
            }

            uploadedMarker(completedFile).writeText(
                "remote_path=$remotePath\nuploaded_at_ms=${System.currentTimeMillis()}\n"
            )
            metadataSyncedMarker(completedFile).writeText(
                "synced_at_ms=${System.currentTimeMillis()}\n"
            )
            errorMarker(completedFile).delete()
            rawTempUploadErrorMarker(completedFile).delete()
            Log.i(TAG, "Firebase upload complete: $remotePath")
            return true
        } catch (exception: Exception) {
            tryWriteUploadMetadata(
                participantId = uploadParticipantId,
                file = completedFile,
                remotePath = remotePath,
                status = STATUS_FAILED,
                errorMessage = "${exception.javaClass.simpleName}: ${exception.message}",
                correctedRawTempFailure = false
            )
            errorMarker(completedFile).writeText(
                "stage=$failureStage\n" +
                        "remote_path=$remotePath\n" +
                        "failed_at_ms=${System.currentTimeMillis()}\n" +
                        "error=${exception.javaClass.simpleName}: ${exception.message}\n"
            )
            Log.e(TAG, "Firebase upload failed: $remotePath", exception)
            return false
        } finally {
            uploadsInProgress.remove(uploadKey)
        }
    }

    private fun isUploadableCsv(file: File): Boolean {
        if (!file.isFile) return false
        val name = file.name
        if (name.endsWith(".raw.tmp.csv")) return false
        if (name.endsWith(".dropped.csv")) return false
        if (name.endsWith(".upload-error.txt")) return false
        if (name.endsWith(".participant-id-mismatch.txt")) return false
        if (name.endsWith(".metadata-synced")) return false
        if (name.endsWith(".uploaded")) return false
        if (name.endsWith(".superseded")) return false
        return name.endsWith(".completed.csv") ||
                (name.endsWith(".csv") && name.contains("_watch"))
    }

    private suspend fun ensureSignedIn() {
        val auth = Firebase.auth
        if (auth.currentUser != null) return

        auth.signInAnonymously().await()
        Log.i(TAG, "Firebase anonymous auth sign-in complete")
    }

    private suspend fun tryWriteUploadMetadata(
        participantId: String,
        file: File,
        remotePath: String,
        status: String,
        errorMessage: String?,
        correctedRawTempFailure: Boolean
    ): Boolean {
        return try {
            withContext(NonCancellable) {
                writeUploadMetadata(
                    participantId = participantId,
                    file = file,
                    remotePath = remotePath,
                    status = status,
                    errorMessage = errorMessage,
                    correctedRawTempFailure = correctedRawTempFailure
                )
            }
            true
        } catch (exception: Exception) {
            Log.e(TAG, "Firestore metadata write failed: $remotePath", exception)
            false
        }
    }

    private suspend fun writeUploadMetadata(
        participantId: String,
        file: File,
        remotePath: String,
        status: String,
        errorMessage: String?,
        correctedRawTempFailure: Boolean
    ) {
        val collectionDate = collectionDateFormat.format(Date(file.lastModified()))
        val parsedFileName = parseWatchFileName(file.name)
        val uploadedAtMs = System.currentTimeMillis()
        val uploadedAtText = timestampTextFormat.format(Date(uploadedAtMs))
        val sizeBytes = file.length()
        val wearSummary = summarizeWearStatus(file)
        val canonicalFile = canonicalFileForEpoch(file) ?: file
        val fileDocument = mapOf(
            "participantId" to participantId,
            "sourceDevice" to SOURCE_DEVICE,
            "fileName" to file.name,
            "canonicalFileName" to canonicalFile.name,
            "canonical" to (canonicalFile == file),
            "storagePath" to remotePath,
            "fileSizeBytes" to sizeBytes,
            "fileSizeMb" to sizeBytes / (1024.0 * 1024.0),
            "collectionDate" to (parsedFileName?.collectionDate ?: collectionDate),
            "collectionStartTime" to parsedFileName?.startTime,
            "collectionEndTime" to parsedFileName?.endTime,
            "status" to status,
            "uploadedAtMs" to uploadedAtMs,
            "uploadedAtText" to uploadedAtText,
            "updatedAtMs" to uploadedAtMs,
            "updatedAtText" to uploadedAtText,
            "errorMessage" to errorMessage,
            "edaStatusTotalCount" to wearSummary.eda.totalCount,
            "edaNormalCount" to wearSummary.eda.normalCount,
            "edaDetachedCount" to wearSummary.eda.detachedCount,
            "edaNormalRatio" to wearSummary.eda.normalRatio,
            "edaDetachedRatio" to wearSummary.eda.detachedRatio,
            "edaDetachedPercent" to wearSummary.eda.detachedPercent,
            "heartRateValidCount" to wearSummary.heartRate.validCount,
            "heartRateValidRatio" to wearSummary.heartRate.validRatio,
            "wearStatus" to wearSummary.wearStatus,
            "wearReason" to wearSummary.wearReason
        )
        val firestore = Firebase.firestore
        val fileRef = firestore
            .collection("users").document(participantId)
            .collection("watch_uploads").document(file.name)
        val dailyRef = firestore
            .collection("users").document(participantId)
            .collection("watch_daily").document(parsedFileName?.collectionDate ?: collectionDate)

        val previousStatus = runCatching {
            fileRef.get().await().getString("status")
        }.getOrElse { exception ->
            Log.w(TAG, "Could not read previous upload status for ${file.name}", exception)
            null
        }

        fileRef.set(fileDocument, SetOptions.merge()).await()

        runCatching {
            firestore.runTransaction { transaction ->
                val dailySnapshot = transaction.get(dailyRef)
                val dailySummary = dailySummaryUpdates(
                    participantId = participantId,
                    collectionDate = parsedFileName?.collectionDate ?: collectionDate,
                    fileName = file.name,
                    remotePath = remotePath,
                    status = status,
                    uploadedAtMs = uploadedAtMs,
                    uploadedAtText = uploadedAtText,
                    wearSummary = wearSummary,
                    previousStatus = previousStatus,
                    correctedRawTempFailure = correctedRawTempFailure,
                    currentDailyEdaTotalCount = dailySnapshot.getLong("edaStatusTotalCount") ?: 0L,
                    currentDailyEdaNormalCount = dailySnapshot.getLong("edaNormalCount") ?: 0L,
                    currentDailyEdaDetachedCount = dailySnapshot.getLong("edaDetachedCount") ?: 0L
                )

                transaction.set(dailyRef, dailySummary, SetOptions.merge())
                null
            }.await()
        }.onFailure { exception ->
            Log.w(TAG, "Firestore daily summary update failed: $remotePath", exception)
        }
    }

    private fun dailySummaryUpdates(
        participantId: String,
        collectionDate: String,
        fileName: String,
        remotePath: String,
        status: String,
        uploadedAtMs: Long,
        uploadedAtText: String,
        wearSummary: WearSummary,
        previousStatus: String?,
        correctedRawTempFailure: Boolean,
        currentDailyEdaTotalCount: Long,
        currentDailyEdaNormalCount: Long,
        currentDailyEdaDetachedCount: Long
    ): MutableMap<String, Any> {
        val dailySummary = mutableMapOf<String, Any>(
            "participantId" to participantId,
            "sourceDevice" to SOURCE_DEVICE,
            "collectionDate" to collectionDate,
            "lastFileName" to fileName,
            "canonicalFileName" to fileName,
            "lastStoragePath" to remotePath,
            "lastStatus" to status,
            "lastUpdatedAtMs" to uploadedAtMs,
            "lastUpdatedAtText" to uploadedAtText
        )

        if (previousStatus == null) {
            dailySummary["totalFiles"] = FieldValue.increment(1)
        }

        if (status == STATUS_SUCCESS) {
            if (previousStatus != STATUS_SUCCESS) {
                dailySummary["successCount"] = FieldValue.increment(1)
                dailySummary["edaStatusTotalCount"] = FieldValue.increment(wearSummary.eda.totalCount.toLong())
                dailySummary["edaNormalCount"] = FieldValue.increment(wearSummary.eda.normalCount.toLong())
                dailySummary["edaDetachedCount"] = FieldValue.increment(wearSummary.eda.detachedCount.toLong())
                val newDailyEdaTotalCount = currentDailyEdaTotalCount + wearSummary.eda.totalCount
                val newDailyEdaNormalCount = currentDailyEdaNormalCount + wearSummary.eda.normalCount
                val newDailyEdaDetachedCount = currentDailyEdaDetachedCount + wearSummary.eda.detachedCount
                dailySummary["edaNormalRatio"] = ratio(newDailyEdaNormalCount, newDailyEdaTotalCount)
                dailySummary["edaDetachedRatio"] = ratio(newDailyEdaDetachedCount, newDailyEdaTotalCount)
                dailySummary["edaDetachedPercent"] = ratio(newDailyEdaDetachedCount, newDailyEdaTotalCount) * 100.0
            }
            if (previousStatus == STATUS_FAILED || correctedRawTempFailure) {
                dailySummary["failedCount"] = FieldValue.increment(-1)
            }
        } else if (status == STATUS_FAILED && previousStatus == null) {
            dailySummary["failedCount"] = FieldValue.increment(1)
        }

        return dailySummary
    }

    private fun summarizeWearStatus(file: File): WearSummary {
        return runCatching {
            file.bufferedReader().useLines { lines ->
                val iterator = lines.iterator()
                if (!iterator.hasNext()) return@useLines WearSummary()
                val header = iterator.next().split(",")
                val edaStatusIndex = header.indexOf("eda_status")
                val edaSkinConductanceIndex = header.indexOf("eda_skin_conductance")
                val heartRateIndex = header.indexOf("heart_rate")

                var dataRowCount = 0
                var edaTotalCount = 0
                var edaNormalCount = 0
                var edaDetachedCount = 0
                var edaSkinConductanceValidCount = 0
                var heartRateTotalCount = 0
                var heartRateValidCount = 0
                iterator.forEach { line ->
                    val columns = line.split(",")
                    dataRowCount += 1
                    if (edaStatusIndex >= 0) {
                        val status = columns.getOrNull(edaStatusIndex)?.trim()?.toIntOrNull()
                        if (status != null) {
                            edaTotalCount += 1
                            if (status == 0) edaNormalCount += 1
                            if (status == -5) edaDetachedCount += 1
                        }
                    }
                    if (edaSkinConductanceIndex >= 0) {
                        val skinConductance = columns
                            .getOrNull(edaSkinConductanceIndex)
                            ?.trim()
                            ?.toDoubleOrNull()
                        if (skinConductance != null) {
                            edaSkinConductanceValidCount += 1
                        }
                    }
                    if (heartRateIndex >= 0) {
                        heartRateTotalCount += 1
                        val heartRate = columns.getOrNull(heartRateIndex)?.trim()?.toIntOrNull()
                        if (heartRate != null && heartRate > 0) {
                            heartRateValidCount += 1
                        }
                    }
                }
                wearSummary(
                    dataRowCount = dataRowCount,
                    edaTotalCount = edaTotalCount,
                    edaNormalCount = edaNormalCount,
                    edaDetachedCount = edaDetachedCount,
                    edaSkinConductanceValidCount = edaSkinConductanceValidCount,
                    heartRateTotalCount = heartRateTotalCount,
                    heartRateValidCount = heartRateValidCount
                )
            }
        }.getOrElse { exception ->
            Log.w(TAG, "Failed to summarize wear status for ${file.name}", exception)
            WearSummary()
        }
    }

    private fun wearSummary(
        dataRowCount: Int,
        edaTotalCount: Int,
        edaNormalCount: Int,
        edaDetachedCount: Int,
        edaSkinConductanceValidCount: Int,
        heartRateTotalCount: Int,
        heartRateValidCount: Int
    ): WearSummary {
        val heartRateMissingCount = (heartRateTotalCount - heartRateValidCount).coerceAtLeast(0)
        val edaDetachedRatio = ratio(edaDetachedCount.toLong(), edaTotalCount.toLong())
        val edaNotWorn = edaTotalCount == 0 ||
                edaDetachedRatio >= EDA_DETACHED_NOT_WORN_THRESHOLD ||
                edaSkinConductanceValidCount == 0
        val edaSummary = EdaStatusSummary(
            totalCount = edaTotalCount,
            normalCount = edaNormalCount,
            detachedCount = edaDetachedCount,
            normalRatio = ratio(edaNormalCount.toLong(), edaTotalCount.toLong()),
            detachedRatio = edaDetachedRatio,
            detachedPercent = edaDetachedRatio * 100.0,
            notWorn = edaNotWorn
        )
        val heartRateSummary = HeartRateSummary(
            totalCount = heartRateTotalCount,
            validCount = heartRateValidCount,
            missingCount = heartRateMissingCount,
            validRatio = ratio(heartRateValidCount.toLong(), heartRateTotalCount.toLong()),
            missingRatio = ratio(heartRateMissingCount.toLong(), heartRateTotalCount.toLong())
        )
        val heartRateNotWorn =
            heartRateSummary.totalCount == 0 ||
                    heartRateSummary.missingRatio >= HR_MISSING_NOT_WORN_THRESHOLD
        val finalHeartRateSummary = heartRateSummary.copy(notWorn = heartRateNotWorn)
        val wearStatus = if (edaSummary.notWorn || finalHeartRateSummary.notWorn) {
            WEAR_STATUS_NOT_WORN
        } else if (dataRowCount == 0) {
            WEAR_STATUS_UNKNOWN
        } else {
            WEAR_STATUS_WORN
        }
        val wearReason = when {
            edaSummary.notWorn && finalHeartRateSummary.notWorn -> "eda_detached_or_hr_missing"
            edaSummary.notWorn -> "eda_missing_or_detached"
            finalHeartRateSummary.notWorn -> "heart_rate_missing"
            wearStatus == WEAR_STATUS_UNKNOWN -> "insufficient_data"
            else -> "wear_detected"
        }
        return WearSummary(
            eda = edaSummary,
            heartRate = finalHeartRateSummary,
            wearStatus = wearStatus,
            wearReason = wearReason
        )
    }

    private fun ratio(count: Long, total: Long): Double {
        return if (total > 0L) count.toDouble() / total.toDouble() else 0.0
    }

    private fun uploadedMarker(file: File): File {
        return File(file.parentFile, "${file.name}.uploaded")
    }

    private fun metadataSyncedMarker(file: File): File {
        return File(file.parentFile, "${file.name}.metadata-synced")
    }

    private fun supersededMarker(file: File): File {
        return File(file.parentFile, "${file.name}.superseded")
    }

    private fun collectionErrorMarker(file: File): File {
        return File(file.parentFile, "${file.name}.collection-error.txt")
    }

    private fun uploadedRemotePath(file: File): String? {
        val marker = uploadedMarker(file)
        if (!marker.exists()) return null
        return marker.readLines()
            .firstOrNull { it.startsWith("remote_path=") }
            ?.substringAfter("remote_path=")
            ?.takeIf { it.isNotBlank() }
    }

    private fun errorMarker(file: File): File {
        return File(file.parentFile, "${file.name}.upload-error.txt")
    }

    private fun rawTempUploadErrorMarker(file: File): File {
        val rawTempName = file.name.removeSuffix(".csv") + ".raw.tmp.csv.upload-error.txt"
        return File(file.parentFile, rawTempName)
    }

    private fun participantMismatchMarker(file: File): File {
        return File(file.parentFile, "${file.name}.participant-id-mismatch.txt")
    }

    private fun powerOffDocumentId(
        participantId: String,
        record: PowerOffSlotStore.PowerOffSlotRecord
    ): String {
        val compactDate = record.collectionDate.replace("-", "")
        val compactStart = record.collectionStartTime.replace(":", "")
        return "${participantId}_${compactDate}_${compactStart}_power_off"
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

    private fun parseWatchFileName(fileName: String): ParsedWatchFileName? {
        val matcher = watchFileNamePattern.matcher(fileName)
        if (!matcher.matches()) return null

        val rawParticipantId = matcher.group(1) ?: return null
        val rawDate = matcher.group(2) ?: return null
        val rawStart = matcher.group(3) ?: return null
        val rawEnd = matcher.group(4) ?: return null
        return ParsedWatchFileName(
            participantId = rawParticipantId,
            collectionDate = "${rawDate.substring(0, 4)}-${rawDate.substring(4, 6)}-${rawDate.substring(6, 8)}",
            startTime = "${rawStart.substring(0, 2)}:${rawStart.substring(2, 4)}:${rawStart.substring(4, 6)}",
            endTime = "${rawEnd.substring(0, 2)}:${rawEnd.substring(2, 4)}:${rawEnd.substring(4, 6)}"
        )
    }

    private data class ParsedWatchFileName(
        val participantId: String,
        val collectionDate: String,
        val startTime: String,
        val endTime: String
    )

    private data class EdaStatusSummary(
        val totalCount: Int = 0,
        val normalCount: Int = 0,
        val detachedCount: Int = 0,
        val normalRatio: Double = 0.0,
        val detachedRatio: Double = 0.0,
        val detachedPercent: Double = 0.0,
        val notWorn: Boolean = false
    )

    private data class HeartRateSummary(
        val totalCount: Int = 0,
        val validCount: Int = 0,
        val missingCount: Int = 0,
        val validRatio: Double = 0.0,
        val missingRatio: Double = 0.0,
        val notWorn: Boolean = false
    )

    private data class WearSummary(
        val eda: EdaStatusSummary = EdaStatusSummary(),
        val heartRate: HeartRateSummary = HeartRateSummary(),
        val wearStatus: String = WEAR_STATUS_UNKNOWN,
        val wearReason: String = "insufficient_data"
    )

    data class PendingUploadResult(
        val pendingRemaining: Boolean,
        val failed: Boolean,
        val alreadyRunning: Boolean
    )
}








