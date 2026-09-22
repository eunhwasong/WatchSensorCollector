package com.example.watchsensorcollector.presentation

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.samsung.android.service.health.tracking.ConnectionListener
import com.samsung.android.service.health.tracking.HealthTracker
import com.samsung.android.service.health.tracking.HealthTrackerException
import com.samsung.android.service.health.tracking.HealthTrackingService
import com.samsung.android.service.health.tracking.data.DataPoint
import com.samsung.android.service.health.tracking.data.HealthTrackerType
import com.samsung.android.service.health.tracking.data.PpgType
import com.samsung.android.service.health.tracking.data.ValueKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class SensorCollectionService : Service() {

    companion object {
        const val EXTRA_FORCE_TEST = "force_test"
        const val EXTRA_REPEAT_AFTER_COMPLETE = "repeat_after_complete"
        const val EXTRA_PARTICIPANT_ID = "participant_id"
        const val EXTRA_RECOVERY_RESTART = "recovery_restart"
        const val EXTRA_COMPLETION_ALARM = "completion_alarm"
        const val EXTRA_SCHEDULED_START_MS = "scheduled_start_ms"
        const val EXTRA_RECOVERY_EXPECTED_END_MS = "recovery_expected_end_ms"
        const val ACTION_STOP_COLLECTION =
            "com.example.watchsensorcollector.STOP_COLLECTION"
        const val ACTION_RETRY_SAVE =
            "com.example.watchsensorcollector.RETRY_SAVE"
        const val ACTION_COLLECTION_STATUS =
            "com.example.watchsensorcollector.COLLECTION_STATUS"
        const val EXTRA_STATUS_TEXT = "status_text"
        private const val READ_ADDITIONAL_HEALTH_DATA =
            "com.samsung.android.hardware.sensormanager.permission.READ_ADDITIONAL_HEALTH_DATA"
        private const val READ_HEALTH_DATA_IN_BACKGROUND =
            "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
        private const val READ_HEART_RATE =
            "android.permission.health.READ_HEART_RATE"

        private const val TAG = "WatchSensor"
        private const val CHANNEL_ID = "sensor_collection"
        private const val NOTIFICATION_ID = 1001
        private const val TEST_COLLECTION_MS = 10 * 60 * 1000L
        private const val EXPERIMENT_COLLECTION_MS = 10 * 60 * 1000L
        private const val CONTENT_REQUEST_CODE = 2003
        private const val NOTIFICATION_REFRESH_MS = 60 * 1000L
        private const val SCHEDULED_START_LATE_GRACE_MS = 30 * 60 * 1000L
        private const val EDA_WATCHDOG_CHECK_MS = 30 * 1000L
        private const val EDA_PREFLIGHT_TIMEOUT_MS = 15 * 1000L
        private const val EDA_NO_DATA_RESTART_MS = 60 * 1000L
        private const val MAX_EDA_NO_DATA_RESTARTS = 1
        private const val EDA_RESTART_SETTLE_MS = 3 * 1000L
        private const val HEALTH_SERVICE_RECONNECT_SETTLE_MS = 3 * 1000L
        private const val MAX_HEALTH_SERVICE_RECONNECTS_PER_EPOCH = 2
        private const val MAX_IN_COLLECTION_HEALTH_SERVICE_RECONNECTS_FOR_EDA = 1
        private const val MIN_RESTART_REMAINING_MS = 30 * 1000L
        private const val SENSOR_NO_DATA_RESTART_MS = 60 * 1000L
        private const val MAX_SENSOR_NO_DATA_RESTARTS = 3
        private const val SENSOR_RESTART_SETTLE_MS = 3 * 1000L
        private const val HEART_RATE_WATCHDOG_CHECK_MS = 15 * 1000L
        private const val HEART_RATE_NO_VALID_DATA_MS = 60 * 1000L
        private const val HEART_RATE_RESTART_SETTLE_MS = 3 * 1000L
        private const val MAX_HEART_RATE_RESTARTS = 2
        private const val STALE_COLLECTION_GRACE_MS = 60 * 1000L
        private const val SAVE_RETRY_DELAY_MS = 30 * 1000L
        private const val EDA_PERIODIC_FLUSH_MS = 60 * 1000L
        private const val FINAL_FLUSH_GRACE_MS = 5 * 1000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val completionExecutor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var healthTrackingService: HealthTrackingService
    private lateinit var writer: CsvEpochWriter

    private val activeTrackers = mutableListOf<HealthTracker>()

    private var finished = false
    private var epochId: String = ""
    private var repeatAfterComplete = false
    private var collectionMode = CollectionStateStore.MODE_EXPERIMENT
    private var participantId = ""
    private var collectionMs = EXPERIMENT_COLLECTION_MS
    private var recoveryRestart = false
    private var scheduledStartMs = 0L
    private var started = false
    private var epochStartMs = 0L
    private var expectedEndMs = 0L
    private var completionFuture: ScheduledFuture<*>? = null
    private var completionInProgress = false
    private var accelerometerDataCount = 0
    private var heartRateDataCount = 0
    private var heartRateTracker: HealthTracker? = null
    private var heartRateTrackerStartedMs = 0L
    private var lastValidHeartRateMs = 0L
    private var lastHeartRateStatus: Int? = null
    private var heartRateRestartCount = 0
    private var heartRateRestartInProgress = false
    private var ppgDataCount = 0
    private var skinTemperatureDataCount = 0
    private var skinTemperatureOnDemandCount = 0
    private var edaDataCount = 0
    private var edaTracker: HealthTracker? = null
    private var edaTrackerStartedMs = 0L
    private var lastEdaCallbackMs = 0L
    private var lastEdaDataTimestampMs = 0L
    private var edaNoDataRestartCount = 0
    private var edaSupportedForEpoch = false
    private var edaRestartInProgress = false
    private var edaSkinConductancePresentCount = 0
    private var edaStatusPresentCount = 0
    private var edaBothValuesNullCount = 0
    private var lastAnySensorCallbackMs = 0L
    private var sensorNoDataRestartCount = 0
    private var sensorRestartInProgress = false
    private var healthServiceReconnectCount = 0
    private var healthServiceReconnectInProgress = false
    private var inCollectionHealthServiceReconnectForEdaCount = 0
    private var inCollectionHealthServiceReconnectForEdaInProgress = false
    private var edaFailedNoCallbackLogged = false
    private var edaPreflightReconnectLimitReachedLogged = false
    private var edaRecoveryStoppedForEpoch = false
    private var edaStartupGateActive = false
    private var nonEdaContinuousTrackersStarted = false
    private var edaWarmupActive = false
    private var edaWarmupStartedMs = 0L
    private var edaWarmupFirstCallbackMs = 0L
    private var edaWarmupDataCount = 0
    private var skinTemperatureOnDemandTracker: HealthTracker? = null
    private var collectionWakeLock: PowerManager.WakeLock? = null
    private var preStartWakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var skinTemperatureOnDemandInFlight = false
    private val notificationRefreshRunnable = object : Runnable {
        override fun run() {
            if (!finished && started) {
                updateCollectionNotification()
                handler.postDelayed(this, NOTIFICATION_REFRESH_MS)
            }
        }
    }
    private val edaWatchdogRunnable = object : Runnable {
        override fun run() {
            checkEdaStall()
        }
    }
    private val edaPreflightRunnable = object : Runnable {
        override fun run() {
            checkEdaPreflight()
        }
    }
    private val edaPeriodicFlushRunnable = object : Runnable {
        override fun run() {
            flushEdaTracker("periodic")
            if (!finished && started && !completionInProgress) {
                handler.postDelayed(this, EDA_PERIODIC_FLUSH_MS)
            }
        }
    }
    private val heartRateWatchdogRunnable = object : Runnable {
        override fun run() {
            checkHeartRateTracker()
            if (!finished && started && !completionInProgress) {
                handler.postDelayed(this, HEART_RATE_WATCHDOG_CHECK_MS)
            }
        }
    }

    private enum class CompletionReason {
        NORMAL,
        USER_STOPPED
    }

    override fun onCreate() {
        super.onCreate()
        PowerOffSlotStore.recordDeviceState(this)
        CollectionDiagnosticLogger.log(this, "service_created")
        createNotificationChannel()
        clearPersistedStaleCollectionIfNeeded()
        PendingUploadScheduler.scheduleIfPending(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        PowerOffSlotStore.recordDeviceState(this)
        CollectionDiagnosticLogger.log(
            context = this,
            event = "service_on_start_command",
            fields = mapOf(
                "action" to intent?.action,
                "startId" to startId,
                "flags" to flags,
                "scheduledStartMs" to intent?.getLongExtra(EXTRA_SCHEDULED_START_MS, 0L),
                "alarmKind" to intent?.getStringExtra(CollectionScheduler.EXTRA_ALARM_KIND),
                "alarmTriggerAtMs" to intent?.getLongExtra(
                    CollectionScheduler.EXTRA_ALARM_TRIGGER_AT_MS,
                    0L
                )
            )
        )
        if (intent?.action == ACTION_STOP_COLLECTION) {
            startAsForegroundService()
            val fromCompletionAlarm =
                intent.getBooleanExtra(EXTRA_COMPLETION_ALARM, false)
            val shouldRepeatAfterComplete =
                intent.getBooleanExtra(EXTRA_REPEAT_AFTER_COMPLETE, repeatAfterComplete)
            val completedInMemory = stopCurrentCollection(
                reason = if (fromCompletionAlarm) {
                    CompletionReason.NORMAL
                } else {
                    CompletionReason.USER_STOPPED
                },
                scheduleNext = fromCompletionAlarm && shouldRepeatAfterComplete
            )
            if (completedInMemory) {
                finalizeStaleFilesAndScheduleUpload()
            }
            if (fromCompletionAlarm &&
                shouldRepeatAfterComplete &&
                CollectionScheduler.isDailyScheduleEnabled(this)
            ) {
                CollectionScheduler.scheduleAfterSuccessfulEpoch(this)
            }
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RETRY_SAVE) {
            startAsForegroundService()
            retryPendingSaveAndUpload()
            return START_NOT_STICKY
        }

        if (started && !finished && !recoverStaleCollectionIfNeeded()) {
            CollectionDiagnosticLogger.log(
                context = this,
                event = "start_ignored_already_collecting",
                fields = mapOf(
                    "existingEpochId" to epochId,
                    "scheduledStartMs" to intent?.getLongExtra(EXTRA_SCHEDULED_START_MS, 0L),
                    "alarmKind" to intent?.getStringExtra(CollectionScheduler.EXTRA_ALARM_KIND)
                )
            )
            sendStatus("수집중..")
            return START_NOT_STICKY
        }

        val forceTest = intent?.getBooleanExtra(EXTRA_FORCE_TEST, false) ?: false
        repeatAfterComplete = intent?.getBooleanExtra(EXTRA_REPEAT_AFTER_COMPLETE, false) ?: false
        recoveryRestart = intent?.getBooleanExtra(EXTRA_RECOVERY_RESTART, false) ?: false
        val recoveryExpectedEndMs =
            intent?.getLongExtra(EXTRA_RECOVERY_EXPECTED_END_MS, 0L) ?: 0L
        scheduledStartMs = intent?.getLongExtra(EXTRA_SCHEDULED_START_MS, 0L) ?: 0L
        collectionMode = if (forceTest) {
            CollectionStateStore.MODE_TEST
        } else {
            CollectionStateStore.MODE_EXPERIMENT
        }
        collectionMs = if (forceTest) TEST_COLLECTION_MS else EXPERIMENT_COLLECTION_MS
        participantId = intent?.getStringExtra(EXTRA_PARTICIPANT_ID)
            ?: CollectionScheduler.participantId(this)
        if (participantId.isBlank()) {
            CollectionDiagnosticLogger.log(
                context = this,
                event = "start_aborted",
                fields = mapOf(
                    "reason" to "missing_participant_id",
                    "scheduledStartMs" to scheduledStartMs,
                    "alarmKind" to intent?.getStringExtra(CollectionScheduler.EXTRA_ALARM_KIND)
                )
            )
            CollectionAlertNotifier.notify(
                this,
                "참가자 ID 필요",
                "참가자 ID가 없어 수집을 시작하지 않았습니다."
            )
            CollectionStateStore.finishCollecting(this, "참가자 ID 필요")
            stopSelf()
            return START_NOT_STICKY
        }

        startAsForegroundService()

        if (recoveryRestart && recoveryExpectedEndMs > System.currentTimeMillis()) {
            val recoveredStartMs = CollectionStateStore.startedAtMs(this)
                .takeIf { it > 0L }
                ?: (recoveryExpectedEndMs - collectionMs)
            CollectionDiagnosticLogger.log(
                context = this,
                event = "start_epoch_recovery",
                fields = mapOf(
                    "recoveredStartMs" to recoveredStartMs,
                    "recoveryExpectedEndMs" to recoveryExpectedEndMs
                )
            )
            startEpoch(
                epochStartOverrideMs = recoveredStartMs,
                expectedEndOverrideMs = recoveryExpectedEndMs
            )
            return START_NOT_STICKY
        }

        if (!forceTest && scheduledStartMs > 0L) {
            val nowMs = System.currentTimeMillis()
            if (nowMs > scheduledStartMs + SCHEDULED_START_LATE_GRACE_MS) {
                Log.i(TAG, "Scheduled collection start is too stale. Scheduling next collection.")
                CollectionDiagnosticLogger.log(
                    context = this,
                    event = "start_aborted",
                    fields = mapOf(
                        "reason" to "scheduled_start_too_stale",
                        "scheduledStartMs" to scheduledStartMs,
                        "nowMs" to nowMs,
                        "lateByMs" to nowMs - scheduledStartMs,
                        "lateGraceMs" to SCHEDULED_START_LATE_GRACE_MS,
                        "alarmKind" to intent?.getStringExtra(CollectionScheduler.EXTRA_ALARM_KIND)
                    )
                )
                CollectionScheduler.scheduleNextAt8amOrNow(this)
                stopSelfSafely()
                return START_NOT_STICKY
            }

            if (scheduledStartMs <= nowMs) {
                CollectionDiagnosticLogger.log(
                    context = this,
                    event = "start_epoch_now",
                    fields = mapOf(
                        "reason" to "scheduled_start_due",
                        "scheduledStartMs" to scheduledStartMs,
                        "nowMs" to nowMs,
                        "lateByMs" to nowMs - scheduledStartMs,
                        "alarmKind" to intent?.getStringExtra(CollectionScheduler.EXTRA_ALARM_KIND)
                    )
                )
                startEpoch()
                return START_NOT_STICKY
            }

            CollectionDiagnosticLogger.log(
                context = this,
                event = "start_waiting_until_scheduled",
                fields = mapOf(
                    "scheduledStartMs" to scheduledStartMs,
                    "nowMs" to nowMs,
                    "delayMs" to scheduledStartMs - nowMs,
                    "alarmKind" to intent?.getStringExtra(CollectionScheduler.EXTRA_ALARM_KIND)
                )
            )
            if (intent?.getStringExtra(CollectionScheduler.EXTRA_ALARM_KIND) ==
                CollectionScheduler.ALARM_KIND_PREP
            ) {
                startPreStartEdaWarmup(scheduledStartMs - nowMs)
            }
            startEpochAtScheduledTime()
            return START_NOT_STICKY
        }

        val canStartNow = CollectionScheduler.canStartFullEpochNow(this)
        if (!forceTest && !canStartNow) {
            Log.i(TAG, "Not inside valid collection window. Scheduling next collection.")
            CollectionDiagnosticLogger.log(
                context = this,
                event = "start_aborted",
                fields = mapOf(
                    "reason" to "outside_collection_window",
                    "scheduledStartMs" to scheduledStartMs,
                    "alarmKind" to intent?.getStringExtra(CollectionScheduler.EXTRA_ALARM_KIND)
                )
            )
            CollectionScheduler.scheduleNextAt8amOrNow(this)
            stopSelfSafely()
            return START_NOT_STICKY
        }

        CollectionDiagnosticLogger.log(
            context = this,
            event = "start_epoch_now",
            fields = mapOf(
                "reason" to if (forceTest) "force_test" else "valid_current_window",
                "scheduledStartMs" to scheduledStartMs
            )
        )
        startEpoch()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (::writer.isInitialized) {
            writer.flushPendingRawRows()
        }
        stopAllTrackers()

        runCatching {
            if (::healthTrackingService.isInitialized) {
                healthTrackingService.disconnectService()
            }
        }

        handler.removeCallbacksAndMessages(null)
        completionFuture?.cancel(true)
        if (finished) {
            CollectionScheduler.cancelCompletionAlarm(this)
        }
        releasePreStartWakeLock()
        releaseCollectionWakeLock()
        completionExecutor.shutdownNow()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startEpoch(
        epochStartOverrideMs: Long = 0L,
        expectedEndOverrideMs: Long = 0L
    ) {
        PowerOffSlotStore.recordDeviceState(this)
        if (started && !finished && !recoverStaleCollectionIfNeeded()) {
            CollectionDiagnosticLogger.log(
                context = this,
                event = "start_epoch_ignored",
                fields = mapOf(
                    "reason" to "already_collecting",
                    "existingEpochId" to epochId,
                    "scheduledStartMs" to scheduledStartMs
                )
            )
            return
        }

        releasePreStartWakeLock()
        finished = false
        started = true
        val startMs = epochStartOverrideMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        epochStartMs = startMs
        expectedEndMs = expectedEndOverrideMs.takeIf { it > 0L } ?: (startMs + collectionMs)
        lastAnySensorCallbackMs = System.currentTimeMillis()
        CollectionStateStore.startCollecting(
            context = this,
            expectedEndMs = expectedEndMs,
            mode = collectionMode,
            startedAtMs = epochStartMs
        )
        acquireCollectionWakeLock()
        CollectionScheduler.scheduleCompletionAlarm(
            context = this,
            triggerAtMillis = expectedEndMs,
            repeatAfterComplete = repeatAfterComplete
        )

        epochId = createEpochId(startMs, expectedEndMs)
        CollectionDiagnosticLogger.log(
            context = this,
            event = "epoch_started",
            fields = mapOf(
                "epochId" to epochId,
                "epochStartMs" to epochStartMs,
                "expectedEndMs" to expectedEndMs,
                "scheduledStartMs" to scheduledStartMs,
                "collectionMode" to collectionMode,
                "recoveryRestart" to recoveryRestart
            )
        )
        finalizeStaleFilesAndScheduleUpload()
        writer = CsvEpochWriter(
            context = this,
            epochId = epochId,
            participantId = participantId,
            epochStartMs = epochStartMs,
            expectedEndMs = expectedEndMs
        )
        PendingUploadScheduler.scheduleIfPending(this)

        Log.i(TAG, "Starting epoch without motion drop: $epochId")
        val usingWarmupEda = edaWarmupActive && edaTracker != null &&
                ::healthTrackingService.isInitialized
        if (usingWarmupEda) {
            writer.appendStatus(
                "Using pre-start EDA warm-up tracker; warmupDataCount=$edaWarmupDataCount"
            )
            CollectionDiagnosticLogger.log(
                context = this,
                event = "eda_warmup_reused_for_epoch",
                fields = mapOf(
                    "epochId" to epochId,
                    "edaWarmupStartedMs" to edaWarmupStartedMs,
                    "edaWarmupFirstCallbackMs" to edaWarmupFirstCallbackMs,
                    "edaWarmupDataCount" to edaWarmupDataCount
                )
            )
        }
        sendStatus("수집중..")
        appendPermissionStatus()
        startNotificationRefresh()
        if (collectionMode == CollectionStateStore.MODE_TEST) {
            CollectionAlertNotifier.notify(
                this,
                "수집 시작",
                "10분 테스트 수집을 시작했습니다."
            )
        } else if (recoveryRestart) {
            CollectionAlertNotifier.notify(
                this,
                "실험 자동 재개",
                "예기치 않게 중단된 실험 수집을 자동으로 다시 시작했습니다."
            )
        } else {
            CollectionAlertNotifier.notify(
                this,
                "워치 데이터 수집 시작",
                "워치에서 데이터 수집을 시작합니다."
            )
        }
        scheduleCompletionTimer()
        scheduleBackupNextCollectionAlarm()
        startEdaWatchdog()
        startEdaPeriodicFlush()
        startHeartRateWatchdog()

        if (usingWarmupEda) {
            edaStartupGateActive = edaWarmupFirstCallbackMs <= 0L
            scheduleEdaPreflightCheck()
            if (edaWarmupFirstCallbackMs > 0L) {
                startNonEdaContinuousTrackers()
            }
        } else {
            if (edaWarmupActive) {
                CollectionDiagnosticLogger.log(
                    context = this,
                    event = "eda_warmup_not_reused_for_epoch",
                    fields = mapOf(
                        "epochId" to epochId,
                        "edaWarmupStartedMs" to edaWarmupStartedMs,
                        "edaWarmupDataCount" to edaWarmupDataCount,
                        "edaTrackerPresent" to (edaTracker != null)
                    )
                )
                stopAllTrackers()
                runCatching {
                    if (::healthTrackingService.isInitialized) {
                        healthTrackingService.disconnectService()
                    }
                }
            }
            connectHealthTrackingService("initial_epoch_start")
        }
    }

    private fun connectHealthTrackingService(reason: String) {
        healthTrackingService = HealthTrackingService(createHealthConnectionListener(), this)
        CollectionDiagnosticLogger.log(
            context = this,
            event = "health_service_connect_requested",
            fields = mapOf(
                "epochId" to epochId,
                "reason" to reason,
                "healthServiceReconnectAttempts" to healthServiceReconnectCount
            )
        )
        healthTrackingService.connectService()
    }

    private fun startPreStartEdaWarmup(delayUntilStartMs: Long) {
        if (edaWarmupActive || started || finished || delayUntilStartMs <= 0L) return

        edaWarmupActive = true
        edaWarmupStartedMs = System.currentTimeMillis()
        edaWarmupFirstCallbackMs = 0L
        edaWarmupDataCount = 0
        CollectionDiagnosticLogger.log(
            context = this,
            event = "eda_warmup_started",
            fields = mapOf(
                "scheduledStartMs" to scheduledStartMs,
                "delayUntilStartMs" to delayUntilStartMs,
                "edaWarmupStartedMs" to edaWarmupStartedMs
            )
        )
        connectHealthTrackingService("eda_warmup_before_scheduled_start")
    }

    private fun startEdaWarmupTracker() {
        if (!edaWarmupActive || started || finished || edaTracker != null) return

        val supported = supportedTrackerTypes()
        CollectionDiagnosticLogger.log(
            context = this,
            event = "eda_warmup_tracker_starting",
            fields = mapOf(
                "scheduledStartMs" to scheduledStartMs,
                "supportedTrackers" to supported
            )
        )
        startTrackerSafely("EDA_CONTINUOUS") {
            startEdaIfSupported(supported)
        }
    }

    private fun createHealthConnectionListener(): ConnectionListener {
        return object : ConnectionListener {
            override fun onConnectionSuccess() {
                if (finished) return

                Log.i(TAG, "Health Platform connected.")
                if (healthServiceReconnectInProgress &&
                    !inCollectionHealthServiceReconnectForEdaInProgress
                ) {
                    CollectionDiagnosticLogger.log(
                        context = this@SensorCollectionService,
                        event = "health_service_reconnect_success",
                        fields = mapOf(
                            "epochId" to epochId,
                            "healthServiceReconnectAttempts" to healthServiceReconnectCount
                        )
                    )
                    writer.appendStatus(
                        "Health Platform reconnect succeeded " +
                                "($healthServiceReconnectCount/$MAX_HEALTH_SERVICE_RECONNECTS_PER_EPOCH)"
                    )
                }
                healthServiceReconnectInProgress = false
                CollectionDiagnosticLogger.log(
                    context = this@SensorCollectionService,
                    event = "health_platform_connected",
                    fields = mapOf("epochId" to epochId)
                )
                appendStatusSafely("Health Platform connected")
                if (edaWarmupActive && !started) {
                    CollectionDiagnosticLogger.log(
                        context = this@SensorCollectionService,
                        event = "eda_warmup_health_platform_connected",
                        fields = mapOf(
                            "scheduledStartMs" to scheduledStartMs,
                            "edaWarmupStartedMs" to edaWarmupStartedMs
                        )
                    )
                    startEdaWarmupTracker()
                    return
                }
                if (inCollectionHealthServiceReconnectForEdaInProgress) {
                    inCollectionHealthServiceReconnectForEdaInProgress = false
                    nonEdaContinuousTrackersStarted = true
                    edaStartupGateActive = false
                    writer.appendStatus("Restarting all trackers after in-collection EDA reconnect")
                    CollectionDiagnosticLogger.log(
                        context = this@SensorCollectionService,
                        event = "in_collection_health_service_reconnect_for_eda_success",
                        fields = mapOf(
                            "epochId" to epochId,
                            "inCollectionReconnectAttempts" to
                                    inCollectionHealthServiceReconnectForEdaCount,
                            "edaRestartAttempts" to edaNoDataRestartCount,
                            "edaDataCount" to edaDataCount
                        )
                    )
                    startSupportedTrackers()
                } else if (!nonEdaContinuousTrackersStarted && edaDataCount == 0 && !edaFailedNoCallbackLogged) {
                    startEdaStartupGate()
                } else {
                    startNonEdaContinuousTrackers()
                }
            }

            override fun onConnectionEnded() {
                Log.i(TAG, "Health Platform connection ended.")
                if (::writer.isInitialized) {
                    writer.appendStatus("Health Platform connection ended")
                }
                CollectionDiagnosticLogger.log(
                    context = this@SensorCollectionService,
                    event = "health_platform_connection_ended",
                    fields = mapOf("epochId" to epochId)
                )
            }

            override fun onConnectionFailed(exception: HealthTrackerException) {
                Log.e(TAG, "Health Platform connection failed: $exception")
                val wasReconnect = healthServiceReconnectInProgress
                healthServiceReconnectInProgress = false
                inCollectionHealthServiceReconnectForEdaInProgress = false
                if (wasReconnect) {
                    CollectionDiagnosticLogger.log(
                        context = this@SensorCollectionService,
                        event = "health_service_reconnect_failed",
                        fields = mapOf(
                            "epochId" to epochId,
                            "errorClass" to exception.javaClass.simpleName,
                            "errorMessage" to exception.message,
                            "healthServiceReconnectAttempts" to healthServiceReconnectCount
                        )
                    )
                }
                CollectionDiagnosticLogger.log(
                    context = this@SensorCollectionService,
                    event = "health_platform_connection_failed",
                    fields = mapOf(
                        "epochId" to epochId,
                        "errorClass" to exception.javaClass.simpleName,
                        "errorMessage" to exception.message
                    )
                )
                writer.appendStatus("Health Platform connection failed: $exception")

                if (!finished) {
                    finished = true
                    completionFuture?.cancel(false)

                    /*
                     * drop 기능을 완전히 끄기 위해 markDropped()를 호출하지 않습니다.
                     * 연결 실패 시에는 실제 센서 데이터가 거의 없을 수 있지만,
                     * dropped.csv가 아니라 completed.csv로 저장합니다.
                    */
                    val actualEndMs = System.currentTimeMillis()
                    writer.markCompleted(createEpochId(epochStartMs, actualEndMs))
                    val finalStatus = collectionCompletedStatus(epochStartMs, actualEndMs)
                    CollectionStateStore.finishCollecting(this@SensorCollectionService, finalStatus)
                    sendStatus(finalStatus)

                    if (CollectionScheduler.isDailyScheduleEnabled(this@SensorCollectionService)) {
                        CollectionAlertNotifier.notify(
                            this@SensorCollectionService,
                            "에러로 인한 종료",
                            "센서 연결 실패로 실험 수집이 종료되었습니다."
                        )
                    }

                    /*
                     * 연결 실패는 수집 자체가 실패한 상황이므로 다음 정각에 재시도합니다.
                    */
                    CollectionScheduler.scheduleRetryAfterMotionDrop(this@SensorCollectionService)
                    stopSelfSafely()
                }
            }
        }
    }

    private fun startEpochAtScheduledTime() {
        val delayMs = scheduledStartMs - System.currentTimeMillis()
        if (scheduledStartMs > 0L && delayMs > 0L) {
            acquirePreStartWakeLock(delayMs + 5_000L)
            handler.postDelayed({
                CollectionDiagnosticLogger.log(
                    context = this,
                    event = "scheduled_delay_elapsed",
                    fields = mapOf(
                        "scheduledStartMs" to scheduledStartMs,
                        "actualCallbackMs" to System.currentTimeMillis()
                    )
                )
                startEpoch()
            }, delayMs)
        } else {
            CollectionDiagnosticLogger.log(
                context = this,
                event = "scheduled_delay_skipped",
                fields = mapOf(
                    "scheduledStartMs" to scheduledStartMs,
                    "delayMs" to delayMs
                )
            )
            startEpoch()
        }
    }

    private fun appendPermissionStatus() {
        writer.appendStatus(
            "Permission BODY_SENSORS: ${isPermissionGranted(Manifest.permission.BODY_SENSORS)}"
        )
        writer.appendStatus(
            "Permission ACTIVITY_RECOGNITION: ${isPermissionGranted(Manifest.permission.ACTIVITY_RECOGNITION)}"
        )
        writer.appendStatus(
            "Permission READ_ADDITIONAL_HEALTH_DATA: ${isPermissionGranted(READ_ADDITIONAL_HEALTH_DATA)}"
        )
        if (Build.VERSION.SDK_INT >= 36) {
            writer.appendStatus(
                "Permission READ_HEART_RATE: ${isPermissionGranted(READ_HEART_RATE)}"
            )
        }
        if (Build.VERSION.SDK_INT >= 36) {
            writer.appendStatus(
                "Permission READ_HEALTH_DATA_IN_BACKGROUND: " +
                        isPermissionGranted(READ_HEALTH_DATA_IN_BACKGROUND)
            )
            writer.appendStatus(
                "Permission BODY_SENSORS_BACKGROUND: " +
                        isPermissionGranted(Manifest.permission.BODY_SENSORS_BACKGROUND)
            )
        } else if (Build.VERSION.SDK_INT >= 33) {
            writer.appendStatus(
                "Permission BODY_SENSORS_BACKGROUND: " +
                        isPermissionGranted(Manifest.permission.BODY_SENSORS_BACKGROUND)
            )
        }
    }

    private fun isPermissionGranted(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) ==
                PackageManager.PERMISSION_GRANTED
    }

    private fun supportedTrackerTypes(): Set<HealthTrackerType> {
        return healthTrackingService
            .trackingCapability
            .supportHealthTrackerTypes
            .toSet()
    }

    private fun startEdaStartupGate() {
        val supported = supportedTrackerTypes()

        Log.i(TAG, "Supported trackers: $supported")
        writer.appendStatus("Supported trackers: $supported")
        writer.appendStatus("Starting EDA startup gate before other continuous trackers")
        CollectionDiagnosticLogger.log(
            context = this,
            event = "eda_startup_gate_started",
            fields = mapOf(
                "epochId" to epochId,
                "healthServiceReconnectAttempts" to healthServiceReconnectCount
            )
        )

        edaStartupGateActive = true
        startTrackerSafely("EDA_CONTINUOUS") {
            startEdaIfSupported(supported)
        }

        if (!edaSupportedForEpoch) {
            finishEdaStartupGate("eda_unsupported_or_start_failed")
        }
    }

    private fun startNonEdaContinuousTrackers() {
        if (nonEdaContinuousTrackersStarted || finished || !started) return

        val supported = supportedTrackerTypes()
        nonEdaContinuousTrackersStarted = true
        edaStartupGateActive = false

        Log.i(TAG, "Starting non-EDA continuous trackers: $supported")
        writer.appendStatus("Starting non-EDA continuous trackers")
        writer.appendStatus("Starting SKIN_TEMPERATURE_ON_DEMAND after EDA startup gate")
        CollectionDiagnosticLogger.log(
            context = this,
            event = "non_eda_continuous_trackers_starting",
            fields = mapOf(
                "epochId" to epochId,
                "edaDataCount" to edaDataCount,
                "edaFailedNoCallback" to edaFailedNoCallbackLogged,
                "healthServiceReconnectAttempts" to healthServiceReconnectCount
            )
        )

        startTrackerSafely("SKIN_TEMPERATURE_CONTINUOUS") {
            startSkinTemperatureIfSupported(supported)
        }
        startTrackerSafely("SKIN_TEMPERATURE_ON_DEMAND") {
            startSkinTemperatureOnDemandIfSupported(supported)
        }
        startTrackerSafely("ACCELEROMETER_CONTINUOUS") {
            startAccelerometerIfSupported(supported)
        }
        startTrackerSafely("HEART_RATE_CONTINUOUS") {
            startHeartRateIfSupported(supported)
        }
        startTrackerSafely("PPG_CONTINUOUS") {
            startPpgIfSupported(supported)
        }
    }

    private fun startSupportedTrackers() {
        val supported = healthTrackingService
            .trackingCapability
            .supportHealthTrackerTypes
            .toSet()

        Log.i(TAG, "Supported trackers: $supported")
        writer.appendStatus("Supported trackers: $supported")

        startTrackerSafely("SKIN_TEMPERATURE_CONTINUOUS") {
            startSkinTemperatureIfSupported(supported)
        }
        startTrackerSafely("SKIN_TEMPERATURE_ON_DEMAND") {
            startSkinTemperatureOnDemandIfSupported(supported)
        }
        startTrackerSafely("ACCELEROMETER_CONTINUOUS") {
            startAccelerometerIfSupported(supported)
        }
        startTrackerSafely("HEART_RATE_CONTINUOUS") {
            startHeartRateIfSupported(supported)
        }
        startTrackerSafely("PPG_CONTINUOUS") {
            startPpgIfSupported(supported)
        }
        startTrackerSafely("EDA_CONTINUOUS") {
            startEdaIfSupported(supported)
        }
    }

    private fun startTrackerSafely(name: String, start: () -> Unit) {
        try {
            start()
        } catch (throwable: Throwable) {
            Log.e(TAG, "$name start failed", throwable)
            appendStatusSafely(
                "$name start failed: ${throwable.javaClass.simpleName}: ${throwable.message}"
            )
            if (name == "EDA_CONTINUOUS") {
                edaSupportedForEpoch = false
                CollectionDiagnosticLogger.log(
                    context = this,
                    event = "eda_tracker_start_failed",
                    fields = mapOf(
                        "epochId" to epochId,
                        "errorClass" to throwable.javaClass.simpleName,
                        "errorMessage" to throwable.message
                    )
                )
            }
        }
    }

    private fun startAccelerometerIfSupported(supported: Set<HealthTrackerType>) {
        if (!supported.contains(HealthTrackerType.ACCELEROMETER_CONTINUOUS)) {
            Log.w(TAG, "ACCELEROMETER_CONTINUOUS unsupported")
            writer.appendStatus("ACCELEROMETER_CONTINUOUS unsupported")
            return
        }
        writer.appendStatus("Starting ACCELEROMETER_CONTINUOUS")

        val tracker = healthTrackingService.getHealthTracker(
            HealthTrackerType.ACCELEROMETER_CONTINUOUS
        )

        tracker.setEventListener(object : HealthTracker.TrackerEventListener {
            override fun onDataReceived(dataPoints: MutableList<DataPoint>) {
                if (completeIfPastDeadline()) return

                markSensorCallback("accelerometer", dataPoints.size)
                for (dp in dataPoints) {
                    accelerometerDataCount += 1
                    val x = dp.safeGet(ValueKey.AccelerometerSet.ACCELEROMETER_X)
                    val y = dp.safeGet(ValueKey.AccelerometerSet.ACCELEROMETER_Y)
                    val z = dp.safeGet(ValueKey.AccelerometerSet.ACCELEROMETER_Z)

                    /*
                     * accelerometer 데이터는 CSV에 저장만 합니다.
                     * motionGate로 보내지 않으므로 절대 motion drop이 발생하지 않습니다.
                     */
                    writer.appendAccelerometer(dp.timestamp, x, y, z)
                }
            }

            override fun onFlushCompleted() {
                Log.i(TAG, "Accelerometer flush completed")
            }

            override fun onError(error: HealthTracker.TrackerError) {
                Log.e(TAG, "Accelerometer error: $error")
                writer.appendStatus("Accelerometer error: $error")
            }
        })

        activeTrackers += tracker
    }

    private fun startHeartRateIfSupported(supported: Set<HealthTrackerType>) {
        if (!supported.contains(HealthTrackerType.HEART_RATE_CONTINUOUS)) {
            Log.w(TAG, "HEART_RATE_CONTINUOUS unsupported")
            writer.appendStatus("HEART_RATE_CONTINUOUS unsupported")
            return
        }
        if (heartRateTracker != null) return
        writer.appendStatus("Starting HEART_RATE_CONTINUOUS")

        val tracker = healthTrackingService.getHealthTracker(
            HealthTrackerType.HEART_RATE_CONTINUOUS
        )
        heartRateTracker = tracker
        heartRateTrackerStartedMs = System.currentTimeMillis()
        lastHeartRateStatus = null

        tracker.setEventListener(object : HealthTracker.TrackerEventListener {
            override fun onDataReceived(dataPoints: MutableList<DataPoint>) {
                if (completeIfPastDeadline()) return

                markSensorCallback("heart_rate", dataPoints.size)
                for (dp in dataPoints) {
                    heartRateDataCount += 1
                    val heartRate = dp.safeGet(ValueKey.HeartRateSet.HEART_RATE)
                    val heartRateStatus = dp.safeGet(ValueKey.HeartRateSet.HEART_RATE_STATUS)
                    lastHeartRateStatus = heartRateStatus
                    if (heartRate != null && heartRate > 0) {
                        lastValidHeartRateMs = System.currentTimeMillis()
                    }
                    writer.appendHeartRate(
                        timestampMs = dp.timestamp,
                        heartRate = heartRate,
                        heartRateStatus = heartRateStatus,
                        ibiList = dp.safeGet(ValueKey.HeartRateSet.IBI_LIST),
                        ibiStatusList = dp.safeGet(ValueKey.HeartRateSet.IBI_STATUS_LIST)
                    )
                }
            }

            override fun onFlushCompleted() {
                Log.i(TAG, "Heart rate flush completed")
            }

            override fun onError(error: HealthTracker.TrackerError) {
                Log.e(TAG, "Heart rate error: $error")
                writer.appendStatus("Heart rate error: $error")
                handler.post { restartHeartRateTracker("tracker error: $error") }
            }
        })

        activeTrackers += tracker
    }

    private fun startPpgIfSupported(supported: Set<HealthTrackerType>) {
        if (!supported.contains(HealthTrackerType.PPG_CONTINUOUS)) {
            Log.w(TAG, "PPG_CONTINUOUS unsupported")
            writer.appendStatus("PPG_CONTINUOUS unsupported")
            return
        }
        writer.appendStatus("Starting PPG_CONTINUOUS")

        val ppgTypes = setOf(PpgType.GREEN, PpgType.RED, PpgType.IR)

        val tracker = healthTrackingService.getHealthTracker(
            HealthTrackerType.PPG_CONTINUOUS,
            ppgTypes
        )

        tracker.setEventListener(object : HealthTracker.TrackerEventListener {
            override fun onDataReceived(dataPoints: MutableList<DataPoint>) {
                if (completeIfPastDeadline()) return

                markSensorCallback("ppg", dataPoints.size)
                for (dp in dataPoints) {
                    ppgDataCount += 1
                    writer.appendPpg(
                        timestampMs = dp.timestamp,
                        green = dp.safeGet(ValueKey.PpgSet.PPG_GREEN),
                        red = dp.safeGet(ValueKey.PpgSet.PPG_RED),
                        ir = dp.safeGet(ValueKey.PpgSet.PPG_IR),
                        greenStatus = dp.safeGet(ValueKey.PpgSet.GREEN_STATUS),
                        redStatus = dp.safeGet(ValueKey.PpgSet.RED_STATUS),
                        irStatus = dp.safeGet(ValueKey.PpgSet.IR_STATUS)
                    )
                }
            }

            override fun onFlushCompleted() {
                Log.i(TAG, "PPG flush completed")
            }

            override fun onError(error: HealthTracker.TrackerError) {
                Log.e(TAG, "PPG error: $error")
                writer.appendStatus("PPG error: $error")
            }
        })

        activeTrackers += tracker
    }

    private fun startSkinTemperatureIfSupported(supported: Set<HealthTrackerType>) {
        if (!supported.contains(HealthTrackerType.SKIN_TEMPERATURE_CONTINUOUS)) {
            Log.w(TAG, "SKIN_TEMPERATURE_CONTINUOUS unsupported")
            writer.appendStatus("SKIN_TEMPERATURE_CONTINUOUS unsupported")
            return
        }
        writer.appendStatus("Starting SKIN_TEMPERATURE_CONTINUOUS")

        val tracker = healthTrackingService.getHealthTracker(
            HealthTrackerType.SKIN_TEMPERATURE_CONTINUOUS
        )

        tracker.setEventListener(object : HealthTracker.TrackerEventListener {
            override fun onDataReceived(dataPoints: MutableList<DataPoint>) {
                if (completeIfPastDeadline()) return

                markSensorCallback("skin_temperature", dataPoints.size)
                for (dp in dataPoints) {
                    skinTemperatureDataCount += 1
                    val objectC = dp.safeGet(ValueKey.SkinTemperatureSet.OBJECT_TEMPERATURE)
                    val ambientC = dp.safeGet(ValueKey.SkinTemperatureSet.AMBIENT_TEMPERATURE)
                    val status = dp.safeGet(ValueKey.SkinTemperatureSet.STATUS)

                    if (skinTemperatureDataCount <= 5 ||
                        objectC != null ||
                        ambientC != null ||
                        status != null
                    ) {
                        writer.appendStatus(
                            "Skin temperature data #$skinTemperatureDataCount: " +
                                    "object=$objectC, ambient=$ambientC, status=$status"
                        )
                    }

                    writer.appendSkinTemperature(
                        timestampMs = dp.timestamp,
                        objectC = objectC,
                        ambientC = ambientC,
                        status = status
                    )
                }
            }

            override fun onFlushCompleted() {
                Log.i(TAG, "Skin temperature flush completed")
            }

            override fun onError(error: HealthTracker.TrackerError) {
                Log.e(TAG, "Skin temperature error: $error")
                writer.appendStatus("Skin temperature error: $error")
            }
        })

        activeTrackers += tracker
    }

    private fun startEdaIfSupported(supported: Set<HealthTrackerType>) {
        if (!supported.contains(HealthTrackerType.EDA_CONTINUOUS)) {
            Log.i(TAG, "EDA_CONTINUOUS unsupported")
            appendStatusSafely("EDA_CONTINUOUS unsupported")
            edaSupportedForEpoch = false
            CollectionDiagnosticLogger.log(
                context = this,
                event = "eda_unsupported",
                fields = mapOf(
                    "epochId" to epochId,
                    "supportedTrackers" to supported
                )
            )
            return
        }
        edaSupportedForEpoch = true
        edaTrackerStartedMs = System.currentTimeMillis()
        appendStatusSafely("Starting EDA_CONTINUOUS")
        CollectionDiagnosticLogger.log(
            context = this,
            event = "eda_tracker_starting",
            fields = mapOf(
                "epochId" to epochId,
                "scheduledStartMs" to scheduledStartMs,
                "edaWarmupActive" to edaWarmupActive,
                "edaRestartAttempts" to edaNoDataRestartCount,
                "sensorRestartAttempts" to sensorNoDataRestartCount
            )
        )

        val tracker = healthTrackingService.getHealthTracker(
            HealthTrackerType.EDA_CONTINUOUS
        )
        edaTracker = tracker

        tracker.setEventListener(object : HealthTracker.TrackerEventListener {
            override fun onDataReceived(dataPoints: MutableList<DataPoint>) {
                if (completeIfPastDeadline()) return

                markSensorCallback("eda", dataPoints.size)
                if (!started || !::writer.isInitialized) {
                    handleEdaWarmupData(dataPoints)
                    return
                }
                for (dp in dataPoints) {
                    if (epochStartMs > 0L && dp.timestamp < epochStartMs) {
                        if (edaDataCount == 0) {
                            CollectionDiagnosticLogger.log(
                                context = this@SensorCollectionService,
                                event = "eda_pre_epoch_datapoint_dropped",
                                fields = mapOf(
                                    "epochId" to epochId,
                                    "epochStartMs" to epochStartMs,
                                    "dataPointTimestampMs" to dp.timestamp
                                )
                            )
                        }
                        continue
                    }
                    lastEdaCallbackMs = System.currentTimeMillis()
                    lastEdaDataTimestampMs = dp.timestamp
                    edaDataCount += 1
                    if (edaDataCount == 1) {
                        handler.removeCallbacks(edaPreflightRunnable)
                        finishEdaStartupGate("eda_first_callback")
                        if (edaPreflightReconnectLimitReachedLogged || healthServiceReconnectCount > 0) {
                            CollectionDiagnosticLogger.log(
                                context = this@SensorCollectionService,
                                event = "eda_late_first_callback_after_preflight_failure",
                                fields = mapOf(
                                    "epochId" to epochId,
                                    "callbackDelayMs" to System.currentTimeMillis() - epochStartMs,
                                    "trackerDelayMs" to System.currentTimeMillis() - edaTrackerStartedMs,
                                    "healthServiceReconnectAttempts" to healthServiceReconnectCount,
                                    "edaRestartAttempts" to edaNoDataRestartCount,
                                    "dataPointTimestampMs" to dp.timestamp,
                                    "dataPointCountInCallback" to dataPoints.size
                                )
                            )
                        }
                        writer.appendStatus(
                            "First EDA callback after ${System.currentTimeMillis() - edaTrackerStartedMs}ms"
                        )
                        CollectionDiagnosticLogger.log(
                            context = this@SensorCollectionService,
                            event = "eda_first_callback",
                            fields = mapOf(
                                "epochId" to epochId,
                                "callbackDelayMs" to System.currentTimeMillis() - edaTrackerStartedMs,
                                "dataPointTimestampMs" to dp.timestamp,
                                "dataPointCountInCallback" to dataPoints.size
                            )
                        )
                    }
                    val skinConductance = dp.safeGet(ValueKey.EdaSet.SKIN_CONDUCTANCE)
                    val status = dp.safeGet(ValueKey.EdaSet.STATUS)
                    if (skinConductance != null) {
                        edaSkinConductancePresentCount += 1
                    }
                    if (status != null) {
                        edaStatusPresentCount += 1
                    }
                    if (skinConductance == null && status == null) {
                        edaBothValuesNullCount += 1
                        if (edaBothValuesNullCount <= 3) {
                            CollectionDiagnosticLogger.log(
                                context = this@SensorCollectionService,
                                event = "eda_callback_values_null",
                                fields = mapOf(
                                    "epochId" to epochId,
                                    "edaDataCount" to edaDataCount,
                                    "dataPointTimestampMs" to dp.timestamp,
                                    "nullValueCount" to edaBothValuesNullCount
                                )
                            )
                        }
                    } else if (edaSkinConductancePresentCount + edaStatusPresentCount <= 3) {
                        CollectionDiagnosticLogger.log(
                            context = this@SensorCollectionService,
                            event = "eda_callback_values_present",
                            fields = mapOf(
                                "epochId" to epochId,
                                "edaDataCount" to edaDataCount,
                                "dataPointTimestampMs" to dp.timestamp,
                                "skinConductancePresent" to (skinConductance != null),
                                "statusPresent" to (status != null),
                                "status" to status
                            )
                        )
                    }

                    if (edaDataCount <= 5 || skinConductance != null || status != null) {
                        writer.appendStatus(
                            "EDA data #$edaDataCount: " +
                                    "skinConductance=$skinConductance, status=$status"
                        )
                    }

                    writer.appendEda(
                        timestampMs = dp.timestamp,
                        skinConductance = skinConductance,
                        status = status
                    )
                }
            }

            override fun onFlushCompleted() {
                Log.i(TAG, "EDA flush completed")
                CollectionDiagnosticLogger.log(
                    context = this@SensorCollectionService,
                    event = "eda_flush_completed",
                    fields = mapOf(
                        "epochId" to epochId,
                        "edaDataCount" to edaDataCount,
                        "lastEdaCallbackMs" to lastEdaCallbackMs,
                        "completionInProgress" to completionInProgress
                    )
                )
            }

            override fun onError(error: HealthTracker.TrackerError) {
                Log.e(TAG, "EDA error: $error")
                appendStatusSafely("EDA error: $error")
                CollectionDiagnosticLogger.log(
                    context = this@SensorCollectionService,
                    event = "eda_tracker_error",
                    fields = mapOf(
                        "epochId" to epochId,
                        "error" to error,
                        "edaDataCount" to edaDataCount,
                        "lastEdaCallbackMs" to lastEdaCallbackMs
                    )
                )
                scheduleEdaRestart("EDA error: $error")
            }
        })

        activeTrackers += tracker
        scheduleEdaPreflightCheck()
        CollectionDiagnosticLogger.log(
            context = this,
            event = "eda_tracker_started",
            fields = mapOf(
                "epochId" to epochId,
                "scheduledStartMs" to scheduledStartMs,
                "edaWarmupActive" to edaWarmupActive,
                "edaTrackerStartedMs" to edaTrackerStartedMs
            )
        )
    }

    private fun handleEdaWarmupData(dataPoints: MutableList<DataPoint>) {
        val nowMs = System.currentTimeMillis()
        for (dp in dataPoints) {
            lastEdaCallbackMs = nowMs
            lastEdaDataTimestampMs = dp.timestamp
            edaWarmupDataCount += 1
            if (edaWarmupFirstCallbackMs <= 0L) {
                edaWarmupFirstCallbackMs = nowMs
                CollectionDiagnosticLogger.log(
                    context = this,
                    event = "eda_warmup_first_callback",
                    fields = mapOf(
                        "scheduledStartMs" to scheduledStartMs,
                        "callbackBeforeStartMs" to if (scheduledStartMs > 0L) {
                            scheduledStartMs - nowMs
                        } else {
                            ""
                        },
                        "trackerDelayMs" to nowMs - edaTrackerStartedMs,
                        "dataPointTimestampMs" to dp.timestamp,
                        "dataPointCountInCallback" to dataPoints.size
                    )
                )
            }
        }
        if (edaWarmupDataCount <= 5) {
            CollectionDiagnosticLogger.log(
                context = this,
                event = "eda_warmup_callback",
                fields = mapOf(
                    "scheduledStartMs" to scheduledStartMs,
                    "edaWarmupDataCount" to edaWarmupDataCount,
                    "dataPointCountInCallback" to dataPoints.size,
                    "lastEdaDataTimestampMs" to lastEdaDataTimestampMs
                )
            )
        }
    }

    private fun startSkinTemperatureOnDemandIfSupported(supported: Set<HealthTrackerType>) {
        if (!supported.contains(HealthTrackerType.SKIN_TEMPERATURE_ON_DEMAND)) {
            writer.appendStatus("SKIN_TEMPERATURE_ON_DEMAND unsupported")
            return
        }

        skinTemperatureOnDemandTracker = healthTrackingService.getHealthTracker(
            HealthTrackerType.SKIN_TEMPERATURE_ON_DEMAND
        )
        writer.appendStatus("Starting SKIN_TEMPERATURE_ON_DEMAND polling")
        requestSkinTemperatureOnDemand()
    }

    private fun requestSkinTemperatureOnDemand() {
        if (finished || skinTemperatureOnDemandInFlight || completeIfPastDeadline()) return

        val tracker = skinTemperatureOnDemandTracker ?: return
        skinTemperatureOnDemandInFlight = true

        tracker.setEventListener(object : HealthTracker.TrackerEventListener {
            override fun onDataReceived(dataPoints: MutableList<DataPoint>) {
                try {
                    if (completeIfPastDeadline()) return

                    markSensorCallback("skin_temperature_on_demand", dataPoints.size)
                    for (dp in dataPoints) {
                        skinTemperatureOnDemandCount += 1
                        val objectC = dp.safeGet(ValueKey.SkinTemperatureSet.OBJECT_TEMPERATURE)
                        val ambientC = dp.safeGet(ValueKey.SkinTemperatureSet.AMBIENT_TEMPERATURE)
                        val status = dp.safeGet(ValueKey.SkinTemperatureSet.STATUS)

                        writer.appendStatus(
                            "Skin temperature on-demand #$skinTemperatureOnDemandCount: " +
                                    "object=$objectC, ambient=$ambientC, status=$status"
                        )

                        writer.appendSkinTemperature(
                            timestampMs = dp.timestamp,
                            objectC = objectC,
                            ambientC = ambientC,
                            status = status
                        )
                    }
                } finally {
                    runCatching { tracker.unsetEventListener() }
                    skinTemperatureOnDemandInFlight = false
                    scheduleNextSkinTemperatureOnDemand()
                }
            }

            override fun onFlushCompleted() {
                writer.appendStatus("Skin temperature on-demand flush completed")
            }

            override fun onError(error: HealthTracker.TrackerError) {
                writer.appendStatus("Skin temperature on-demand error: $error")
                runCatching { tracker.unsetEventListener() }
                skinTemperatureOnDemandInFlight = false
                scheduleNextSkinTemperatureOnDemand()
            }
        })
    }

    private fun scheduleNextSkinTemperatureOnDemand() {
        if (finished || completeIfPastDeadline()) return

        handler.postDelayed(
            { requestSkinTemperatureOnDemand() },
            60_000L
        )
    }

    private fun stopCurrentCollection(
        reason: CompletionReason = CompletionReason.USER_STOPPED,
        scheduleNext: Boolean = false
    ): Boolean {
        if (!started || finished) {
            val recoveredStatus = if (reason == CompletionReason.NORMAL) {
                finalizeStaleFilesAndScheduleUpload(force = true)
                    .let { CsvEpochWriter.latestCompletedStatusFor(it) }
            } else {
                null
            }
            val finalStatus = recoveredStatus ?: "대기 중"
            CollectionStateStore.finishCollecting(this, finalStatus)
            sendStatus(finalStatus)
            stopSelfSafely()
            return false
        }

        completeEpoch(scheduleNext = scheduleNext, reason = reason)
        return true
    }

    private fun scheduleCompletionTimer() {
        completionFuture?.cancel(true)
        val delayMs = (expectedEndMs - System.currentTimeMillis()).coerceAtLeast(0L)
        completionFuture = completionExecutor.schedule(
            { completeEpoch(reason = CompletionReason.NORMAL) },
            delayMs,
            TimeUnit.MILLISECONDS
        )
        writer.appendStatus("Completion timer scheduled for ${delayMs}ms")
    }

    private fun completeIfPastDeadline(): Boolean {
        if (finished || !started || expectedEndMs <= 0L) return finished
        if (completionInProgress) return false
        if (System.currentTimeMillis() < expectedEndMs) return false

        Log.i(TAG, "Collection deadline reached; stopping trackers immediately.")
        if (::writer.isInitialized) {
            writer.appendStatus("Collection deadline reached; stopping trackers immediately")
        }
        completeEpoch(reason = CompletionReason.NORMAL)
        return true
    }

    private fun scheduleBackupNextCollectionAlarm() {
        if (collectionMode != CollectionStateStore.MODE_EXPERIMENT ||
            !CollectionScheduler.isDailyScheduleEnabled(this)
        ) {
            return
        }

        val nextStartMs = CollectionScheduler.scheduleAfterSuccessfulEpoch(this)
        if (::writer.isInitialized && nextStartMs > 0L) {
            writer.appendStatus("Backup next collection alarm scheduled for $nextStartMs")
        }
    }

    private fun finalizeStaleFilesAndScheduleUpload(force: Boolean = false): List<File> {
        val idForUpload = participantId.ifBlank {
            CollectionScheduler.participantId(this)
        }
        if (idForUpload.isBlank()) return emptyList()

        val completedFiles = CsvEpochWriter.finalizeStaleRawTempFiles(this, force = force)
        if (completedFiles.isNotEmpty()) {
            PendingUploadScheduler.scheduleIfPending(this)
        }
        return completedFiles
    }

    private fun clearPersistedStaleCollectionIfNeeded() {
        val expectedEnd = CollectionStateStore.expectedEndMs(this)
        if (!CollectionStateStore.isCollecting(this) || expectedEnd <= 0L) return
        if (System.currentTimeMillis() <= expectedEnd + STALE_COLLECTION_GRACE_MS) return

        Log.w(TAG, "Clearing persisted stale collection state.")
        CollectionStateStore.finishCollecting(this, "이전 수집 정리됨")
        finalizeStaleFilesAndScheduleUpload()
    }

    @Synchronized
    private fun recoverStaleCollectionIfNeeded(): Boolean {
        if (!started || finished) return false

        val nowMs = System.currentTimeMillis()
        val staleAfterMs = when {
            expectedEndMs > 0L -> expectedEndMs + STALE_COLLECTION_GRACE_MS
            epochStartMs > 0L -> epochStartMs + collectionMs + STALE_COLLECTION_GRACE_MS
            else -> return false
        }
        if (nowMs <= staleAfterMs) return false

        Log.w(TAG, "Recovering stale collection before starting next epoch: $epochId")
        completionFuture?.cancel(false)
        handler.removeCallbacks(notificationRefreshRunnable)
        handler.removeCallbacks(edaWatchdogRunnable)
        handler.removeCallbacks(edaPreflightRunnable)
        handler.removeCallbacks(edaPeriodicFlushRunnable)
        handler.removeCallbacks(heartRateWatchdogRunnable)

        if (::writer.isInitialized) {
            writer.appendStatus("Stale collection recovered before next scheduled epoch")
            writer.flushPendingRawRows()
            runCatching {
                writer.markCompleted(createEpochId(epochStartMs, actualDataEndMs(nowMs)))
            }.onFailure {
                Log.w(TAG, "Failed to mark stale collection completed.", it)
            }
        }

        stopAllTrackers()
        runCatching {
            if (::healthTrackingService.isInitialized) {
                healthTrackingService.disconnectService()
            }
        }
        CollectionStateStore.finishCollecting(this, "이전 수집 정리됨")
        PendingUploadScheduler.scheduleIfPending(this)
        releaseCollectionWakeLock()
        resetCollectionRuntimeState()
        return true
    }

    private fun resetCollectionRuntimeState() {
        finished = false
        started = false
        epochId = ""
        epochStartMs = 0L
        expectedEndMs = 0L
        completionFuture = null
        completionInProgress = false
        accelerometerDataCount = 0
        heartRateDataCount = 0
        heartRateTracker = null
        heartRateTrackerStartedMs = 0L
        lastValidHeartRateMs = 0L
        lastHeartRateStatus = null
        heartRateRestartCount = 0
        heartRateRestartInProgress = false
        ppgDataCount = 0
        skinTemperatureDataCount = 0
        skinTemperatureOnDemandCount = 0
        edaDataCount = 0
        edaTracker = null
        edaTrackerStartedMs = 0L
        lastEdaCallbackMs = 0L
        lastEdaDataTimestampMs = 0L
        edaNoDataRestartCount = 0
        edaSupportedForEpoch = false
        edaRestartInProgress = false
        edaSkinConductancePresentCount = 0
        edaStatusPresentCount = 0
        edaBothValuesNullCount = 0
        lastAnySensorCallbackMs = 0L
        sensorNoDataRestartCount = 0
        sensorRestartInProgress = false
        healthServiceReconnectCount = 0
        healthServiceReconnectInProgress = false
        inCollectionHealthServiceReconnectForEdaCount = 0
        inCollectionHealthServiceReconnectForEdaInProgress = false
        edaFailedNoCallbackLogged = false
        edaPreflightReconnectLimitReachedLogged = false
        edaRecoveryStoppedForEpoch = false
        edaStartupGateActive = false
        nonEdaContinuousTrackersStarted = false
        edaWarmupActive = false
        edaWarmupStartedMs = 0L
        edaWarmupFirstCallbackMs = 0L
        edaWarmupDataCount = 0
        skinTemperatureOnDemandTracker = null
        skinTemperatureOnDemandInFlight = false
    }

    @Synchronized
    private fun completeEpoch(
        scheduleNext: Boolean = repeatAfterComplete,
        reason: CompletionReason = CompletionReason.NORMAL
    ) {
        PowerOffSlotStore.recordDeviceState(this)
        if (finished || completionInProgress) return
        completionInProgress = true
        completionFuture?.cancel(false)
        CollectionScheduler.cancelCompletionAlarm(this)
        handler.removeCallbacks(notificationRefreshRunnable)
        handler.removeCallbacks(edaWatchdogRunnable)
        handler.removeCallbacks(edaPreflightRunnable)
        handler.removeCallbacks(edaPeriodicFlushRunnable)
        handler.removeCallbacks(heartRateWatchdogRunnable)

        appendStatusSafely("Final tracker flush requested; waiting ${FINAL_FLUSH_GRACE_MS}ms")
        CollectionDiagnosticLogger.log(
            context = this,
            event = "final_tracker_flush_requested",
            fields = mapOf(
                "epochId" to epochId,
                "edaDataCount" to edaDataCount,
                "lastEdaCallbackMs" to lastEdaCallbackMs,
                "finalFlushGraceMs" to FINAL_FLUSH_GRACE_MS
            )
        )
        flushEdaTracker("final")
        for (tracker in activeTrackers) {
            runCatching { tracker.flush() }
        }
        handler.postDelayed(
            { completeEpochAfterFinalFlush(scheduleNext = scheduleNext, reason = reason) },
            FINAL_FLUSH_GRACE_MS
        )
    }

    @Synchronized
    private fun completeEpochAfterFinalFlush(
        scheduleNext: Boolean,
        reason: CompletionReason
    ) {
        if (finished) return
        finished = true

        Log.i(TAG, "Completing epoch. Drop is disabled: $epochId")
        if (::writer.isInitialized) {
            writer.appendStatus("Completing epoch")
            if (edaSupportedForEpoch && edaDataCount == 0) {
                logEdaFailedNoCallback("epoch_completed_without_eda_callback")
            }
            writer.appendStatus("Accelerometer data count: $accelerometerDataCount")
            writer.appendStatus("Heart rate data count: $heartRateDataCount")
            writer.appendStatus("Heart rate restart attempts: $heartRateRestartCount")
            writer.appendStatus("Last heart rate status: $lastHeartRateStatus")
            writer.appendStatus("PPG data count: $ppgDataCount")
            writer.appendStatus("Skin temperature data count: $skinTemperatureDataCount")
            writer.appendStatus("Skin temperature on-demand count: $skinTemperatureOnDemandCount")
            writer.appendStatus("EDA data count: $edaDataCount")
            writer.appendStatus("EDA skin conductance present count: $edaSkinConductancePresentCount")
            writer.appendStatus("EDA status present count: $edaStatusPresentCount")
            writer.appendStatus("EDA both-values-null count: $edaBothValuesNullCount")
            writer.appendStatus("EDA restart attempts: $edaNoDataRestartCount")
            writer.appendStatus("Health service reconnect attempts: $healthServiceReconnectCount")
            writer.appendStatus(
                "In-collection EDA health service reconnect attempts: " +
                        inCollectionHealthServiceReconnectForEdaCount
            )
            writer.appendStatus(
                "EDA preflight reconnect limit reached: $edaPreflightReconnectLimitReachedLogged"
            )
            writer.appendStatus("EDA startup gate active: $edaStartupGateActive")
            writer.appendStatus("Non-EDA continuous trackers started: $nonEdaContinuousTrackersStarted")
            writer.appendStatus("EDA recovery stopped for epoch: $edaRecoveryStoppedForEpoch")
            writer.appendStatus("EDA warm-up active: $edaWarmupActive")
            writer.appendStatus("EDA warm-up data count: $edaWarmupDataCount")
            writer.appendStatus("EDA warm-up first callback ms: $edaWarmupFirstCallbackMs")
            writer.appendStatus("Last sensor callback ms: $lastAnySensorCallbackMs")
        }
        CollectionDiagnosticLogger.log(
            context = this,
            event = "eda_epoch_summary",
            fields = mapOf(
                "epochId" to epochId,
                "edaSupported" to edaSupportedForEpoch,
                "edaDataCount" to edaDataCount,
                "edaSkinConductancePresentCount" to edaSkinConductancePresentCount,
                "edaStatusPresentCount" to edaStatusPresentCount,
                "edaBothValuesNullCount" to edaBothValuesNullCount,
                "edaRestartAttempts" to edaNoDataRestartCount,
                "healthServiceReconnectAttempts" to healthServiceReconnectCount,
                "inCollectionHealthServiceReconnectForEdaAttempts" to
                        inCollectionHealthServiceReconnectForEdaCount,
                "edaPreflightReconnectLimitReached" to edaPreflightReconnectLimitReachedLogged,
                "edaStartupGateActive" to edaStartupGateActive,
                "nonEdaContinuousTrackersStarted" to nonEdaContinuousTrackersStarted,
                "edaRecoveryStoppedForEpoch" to edaRecoveryStoppedForEpoch,
                "edaWarmupActive" to edaWarmupActive,
                "edaWarmupStartedMs" to edaWarmupStartedMs,
                "edaWarmupFirstCallbackMs" to edaWarmupFirstCallbackMs,
                "edaWarmupDataCount" to edaWarmupDataCount,
                "edaTrackerStartedMs" to edaTrackerStartedMs,
                "lastEdaCallbackMs" to lastEdaCallbackMs,
                "lastEdaDataTimestampMs" to lastEdaDataTimestampMs
            )
        )

        for (tracker in activeTrackers) {
            runCatching { tracker.flush() }
        }
        stopAllTrackers()

        /*
         * motion 여부와 상관없이 항상 completed.csv로 저장합니다.
        */
        val completionMs = System.currentTimeMillis()
        val actualEndMs = actualDataEndMs(completionMs)
        val finalEpochId = createEpochId(epochStartMs, actualEndMs)
        if (completionMs - actualEndMs > SENSOR_NO_DATA_RESTART_MS && ::writer.isInitialized) {
            writer.appendStatus("Completed after sensor callback gap: ${completionMs - actualEndMs}ms")
            CollectionDiagnosticLogger.log(
                context = this,
                event = "collection_completed_after_sensor_gap",
                fields = mapOf(
                    "epochId" to epochId,
                    "completionMs" to completionMs,
                    "actualDataEndMs" to actualEndMs,
                    "sensorGapMs" to completionMs - actualEndMs,
                    "sensorRestartAttempts" to sensorNoDataRestartCount,
                    "edaRestartAttempts" to edaNoDataRestartCount
                )
            )
        }
        val epochWriter = writer
        CollectionStateStore.setStatus(this, "저장 처리 중")
        sendStatus("저장 처리 중")

        serviceScope.launch {
            saveCompletedCsvWithRetry(
                epochWriter = epochWriter,
                finalEpochId = finalEpochId,
                actualStartMs = epochStartMs,
                actualEndMs = actualEndMs,
                scheduleNext = scheduleNext,
                reason = reason
            )
        }
    }

    private fun saveCompletedCsvWithRetry(
        epochWriter: CsvEpochWriter,
        finalEpochId: String,
        actualStartMs: Long,
        actualEndMs: Long,
        scheduleNext: Boolean,
        reason: CompletionReason
    ) {
        val completedFile = runCatching {
            epochWriter.markCompleted(finalEpochId)
        }.getOrElse { error ->
            Log.e(TAG, "Failed to save completed CSV. Retrying.", error)
            epochWriter.appendStatus(
                "Failed to save completed CSV; retrying in ${SAVE_RETRY_DELAY_MS}ms: " +
                        "${error.javaClass.simpleName}: ${error.message}"
            )
            CollectionStateStore.setStatus(this, "저장 재시도 중")
            sendStatus("저장 재시도 중")
            CollectionScheduler.scheduleSaveRetryAlarm(
                context = this,
                triggerAtMillis = System.currentTimeMillis() + SAVE_RETRY_DELAY_MS
            )
            handler.postDelayed(
                {
                    serviceScope.launch {
                        saveCompletedCsvWithRetry(
                            epochWriter = epochWriter,
                            finalEpochId = finalEpochId,
                            actualStartMs = actualStartMs,
                            actualEndMs = actualEndMs,
                            scheduleNext = scheduleNext,
                            reason = reason
                        )
                    }
                },
                SAVE_RETRY_DELAY_MS
            )
            return
        }

        Log.i(TAG, "Completed CSV saved: ${completedFile.absolutePath}")
        handler.post {
            CollectionScheduler.cancelSaveRetryAlarm(this)
            val finalStatus = collectionCompletedStatus(actualStartMs, actualEndMs)
            CollectionStateStore.finishCollecting(this, finalStatus)
            sendStatus(finalStatus)

            runCatching {
                notifyCompletion(reason, scheduleNext)
                if (scheduleNext && CollectionScheduler.isDailyScheduleEnabled(this)) {
                    CollectionScheduler.scheduleAfterSuccessfulEpoch(this)
                }
                PendingUploadScheduler.scheduleIfPending(this)
            }.onFailure { error ->
                Log.w(TAG, "Post-completion work failed after status was saved.", error)
            }.also {
                releaseCollectionWakeLock()
                stopSelfSafely()
            }
        }
    }

    private fun retryPendingSaveAndUpload() {
        PowerOffSlotStore.recordDeviceState(this)
        CollectionStateStore.setStatus(this, "저장 재시도 중")
        sendStatus("저장 재시도 중")

        val recoveredFiles = CsvEpochWriter.finalizeStaleRawTempFiles(this, force = true)
        val finalStatus = CsvEpochWriter.latestCompletedStatusFor(recoveredFiles)
            ?: CsvEpochWriter.latestCompletedStatus(this)
            ?: CollectionStateStore.statusText(this)

        if (recoveredFiles.isNotEmpty() || finalStatus.startsWith("최근 수집:")) {
            CollectionScheduler.cancelSaveRetryAlarm(this)
            CollectionStateStore.finishCollecting(this, finalStatus)
            sendStatus(finalStatus)
            PendingUploadScheduler.scheduleIfPending(this)
            if (CollectionScheduler.isDailyScheduleEnabled(this)) {
                CollectionScheduler.scheduleAfterSuccessfulEpoch(this)
            }
            releaseCollectionWakeLock()
            stopSelfSafely()
            return
        }

        CollectionScheduler.scheduleSaveRetryAlarm(
            context = this,
            triggerAtMillis = System.currentTimeMillis() + SAVE_RETRY_DELAY_MS
        )
        stopSelfSafely()
    }
    private fun notifyCompletion(reason: CompletionReason, scheduleNext: Boolean) {
        if (reason == CompletionReason.USER_STOPPED) {
            CollectionAlertNotifier.notify(
                this,
                "수집 중단",
                if (collectionMode == CollectionStateStore.MODE_TEST) {
                    "10분 테스트 수집이 중단되었습니다."
                } else {
                    "실험 수집이 중단되었습니다."
                }
            )
            return
        }

        if (collectionMode == CollectionStateStore.MODE_TEST) {
            CollectionAlertNotifier.notify(
                this,
                "수집 완료",
                "10분 테스트 수집이 완료되었습니다."
            )
            return
        }

        if (scheduleNext && CollectionScheduler.isExperimentComplete(this)) {
            CollectionAlertNotifier.notify(
                this,
                "수집 완료",
                "21일 실험 수집이 완료되었습니다."
            )
        }
    }

    private fun sendStatus(statusText: String) {
        CollectionStateStore.setStatus(this, statusText)
        sendBroadcast(
            Intent(ACTION_COLLECTION_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_STATUS_TEXT, statusText)
        )
    }

    private fun appendStatusSafely(message: String) {
        if (::writer.isInitialized) {
            writer.appendStatus(message)
        }
    }

    private fun stopAllTrackers() {
        runCatching {
            skinTemperatureOnDemandTracker?.unsetEventListener()
        }
        skinTemperatureOnDemandTracker = null
        skinTemperatureOnDemandInFlight = false

        for (tracker in activeTrackers) {
            runCatching { tracker.unsetEventListener() }
        }

        activeTrackers.clear()
        heartRateTracker = null
        edaTracker = null
    }

    private fun startEdaWatchdog() {
        handler.removeCallbacks(edaWatchdogRunnable)
        handler.postDelayed(edaWatchdogRunnable, EDA_WATCHDOG_CHECK_MS)
    }

    private fun startEdaPeriodicFlush() {
        handler.removeCallbacks(edaPeriodicFlushRunnable)
        handler.postDelayed(edaPeriodicFlushRunnable, EDA_PERIODIC_FLUSH_MS)
    }

    private fun startHeartRateWatchdog() {
        handler.removeCallbacks(heartRateWatchdogRunnable)
        handler.postDelayed(heartRateWatchdogRunnable, HEART_RATE_WATCHDOG_CHECK_MS)
    }

    private fun checkHeartRateTracker() {
        if (finished || !started || completionInProgress || heartRateRestartInProgress) return
        if (heartRateTracker == null || heartRateTrackerStartedMs <= 0L) return
        if (heartRateRestartCount >= MAX_HEART_RATE_RESTARTS) return
        if (expectedEndMs - System.currentTimeMillis() <=
            MIN_RESTART_REMAINING_MS + HEART_RATE_RESTART_SETTLE_MS
        ) {
            return
        }

        val referenceMs = maxOf(heartRateTrackerStartedMs, lastValidHeartRateMs)
        val noValidDataMs = System.currentTimeMillis() - referenceMs
        if (noValidDataMs < HEART_RATE_NO_VALID_DATA_MS) return

        restartHeartRateTracker(
            "no valid BPM for ${noValidDataMs}ms, lastStatus=$lastHeartRateStatus"
        )
    }

    private fun restartHeartRateTracker(reason: String) {
        if (finished || !started || completionInProgress || heartRateRestartInProgress) return
        if (heartRateRestartCount >= MAX_HEART_RATE_RESTARTS) return
        if (expectedEndMs - System.currentTimeMillis() <=
            MIN_RESTART_REMAINING_MS + HEART_RATE_RESTART_SETTLE_MS
        ) {
            return
        }

        val tracker = heartRateTracker ?: return
        heartRateRestartCount += 1
        heartRateRestartInProgress = true
        writer.appendStatus(
            "Restarting HEART_RATE_CONTINUOUS: $reason " +
                    "($heartRateRestartCount/$MAX_HEART_RATE_RESTARTS)"
        )
        CollectionDiagnosticLogger.log(
            context = this,
            event = "heart_rate_restart_scheduled",
            fields = mapOf(
                "epochId" to epochId,
                "reason" to reason,
                "restartAttempts" to heartRateRestartCount,
                "lastHeartRateStatus" to lastHeartRateStatus
            )
        )

        runCatching { tracker.flush() }
        runCatching { tracker.unsetEventListener() }
        activeTrackers.remove(tracker)
        heartRateTracker = null
        heartRateTrackerStartedMs = 0L
        lastHeartRateStatus = null

        handler.postDelayed(
            {
                if (finished || !started || completionInProgress) {
                    heartRateRestartInProgress = false
                    return@postDelayed
                }
                try {
                    startHeartRateIfSupported(supportedTrackerTypes())
                    writer.appendStatus("HEART_RATE_CONTINUOUS restarted")
                } catch (throwable: Throwable) {
                    writer.appendStatus(
                        "HEART_RATE_CONTINUOUS restart failed: " +
                                "${throwable.javaClass.simpleName}: ${throwable.message}"
                    )
                } finally {
                    heartRateRestartInProgress = false
                }
            },
            HEART_RATE_RESTART_SETTLE_MS
        )
    }

    private fun flushEdaTracker(reason: String) {
        val tracker = edaTracker ?: return
        CollectionDiagnosticLogger.log(
            context = this,
            event = "eda_flush_requested",
            fields = mapOf(
                "epochId" to epochId,
                "reason" to reason,
                "edaDataCount" to edaDataCount,
                "lastEdaCallbackMs" to lastEdaCallbackMs,
                "completionInProgress" to completionInProgress
            )
        )
        runCatching { tracker.flush() }
            .onFailure {
                CollectionDiagnosticLogger.log(
                    context = this,
                    event = "eda_flush_request_failed",
                    fields = mapOf(
                        "epochId" to epochId,
                        "reason" to reason,
                        "errorClass" to it.javaClass.simpleName,
                        "errorMessage" to it.message
                    )
                )
            }
    }

    private fun scheduleEdaPreflightCheck() {
        handler.removeCallbacks(edaPreflightRunnable)
        handler.postDelayed(edaPreflightRunnable, EDA_PREFLIGHT_TIMEOUT_MS)
    }

    private fun finishEdaStartupGate(reason: String) {
        if (!edaStartupGateActive && nonEdaContinuousTrackersStarted) return

        edaStartupGateActive = false
        CollectionDiagnosticLogger.log(
            context = this,
            event = "eda_startup_gate_finished",
            fields = mapOf(
                "epochId" to epochId,
                "reason" to reason,
                "edaDataCount" to edaDataCount,
                "edaFailedNoCallback" to edaFailedNoCallbackLogged,
                "healthServiceReconnectAttempts" to healthServiceReconnectCount
            )
        )
        writer.appendStatus("EDA startup gate finished: $reason")
        startNonEdaContinuousTrackers()
    }

    private fun checkEdaPreflight() {
        if (finished || !started || completeIfPastDeadline()) return
        if (!edaSupportedForEpoch || edaTrackerStartedMs <= 0L || edaDataCount > 0) return

        val nowMs = System.currentTimeMillis()
        val missingMs = nowMs - edaTrackerStartedMs
        CollectionDiagnosticLogger.log(
            context = this,
            event = "eda_preflight_failed",
            fields = mapOf(
                "epochId" to epochId,
                "edaTrackerStartedMs" to edaTrackerStartedMs,
                "missingMs" to missingMs,
                "healthServiceReconnectAttempts" to healthServiceReconnectCount
            )
        )
        writer.appendStatus("EDA preflight failed: no callback for ${missingMs}ms")

        if (edaStartupGateActive && !nonEdaContinuousTrackersStarted) {
            if (!scheduleHealthServiceReconnect("eda_preflight_no_callback_${missingMs}ms")) {
                finishEdaStartupGate("eda_preflight_failed_no_reconnect_available")
            }
            return
        }

        if (nonEdaContinuousTrackersStarted &&
            edaNoDataRestartCount >= MAX_EDA_NO_DATA_RESTARTS &&
            !edaRecoveryStoppedForEpoch
        ) {
            val reconnectReason = "eda_tracker_only_restart_preflight_failed_${missingMs}ms"
            if (!scheduleInCollectionHealthServiceReconnectForEda(reconnectReason)) {
                stopEdaRecoveryForEpoch(reconnectReason)
            }
            return
        }

        if (!nonEdaContinuousTrackersStarted) {
            finishEdaStartupGate("eda_preflight_failed_no_reconnect_available")
        }
    }

    private fun checkEdaStall() {
        if (finished || !started || completeIfPastDeadline()) return

        val nowMs = System.currentTimeMillis()
        val remainingMs = expectedEndMs - nowMs
        if (checkSensorCallbackStall(nowMs, remainingMs)) {
            if (!finished && started) {
                handler.postDelayed(edaWatchdogRunnable, EDA_WATCHDOG_CHECK_MS)
            }
            return
        }
        if (shouldRestartForMissingEda(nowMs, remainingMs)) {
            val missingMs = nowMs - maxOf(lastEdaCallbackMs, edaTrackerStartedMs)
            edaNoDataRestartCount += 1
            scheduleEdaRestart(
                "EDA callback missing for ${missingMs}ms " +
                        "(tracker-only attempt $edaNoDataRestartCount/$MAX_EDA_NO_DATA_RESTARTS)"
            )
        } else if (edaSupportedForEpoch &&
            edaTrackerStartedMs > 0L &&
            edaDataCount == 0 &&
            !edaRecoveryStoppedForEpoch &&
            edaNoDataRestartCount >= MAX_EDA_NO_DATA_RESTARTS
        ) {
            if (!scheduleInCollectionHealthServiceReconnectForEda(
                    "eda_tracker_only_restart_limit_reached"
                )
            ) {
                stopEdaRecoveryForEpoch("eda_tracker_only_restart_limit_reached")
            }
        }

        if (!finished && started) {
            handler.postDelayed(edaWatchdogRunnable, EDA_WATCHDOG_CHECK_MS)
        }
    }

    private fun shouldRestartForMissingEda(nowMs: Long, remainingMs: Long): Boolean {
        if (!edaSupportedForEpoch || edaTrackerStartedMs <= 0L) return false
        if (edaFailedNoCallbackLogged) return false
        if (edaRecoveryStoppedForEpoch) return false
        if (edaRestartInProgress || sensorRestartInProgress || healthServiceReconnectInProgress ||
            remainingMs <= MIN_RESTART_REMAINING_MS + EDA_RESTART_SETTLE_MS
        ) {
            return false
        }
        if (edaNoDataRestartCount >= MAX_EDA_NO_DATA_RESTARTS) return false
        val lastSeenMs = maxOf(lastEdaCallbackMs, edaTrackerStartedMs)
        return nowMs - lastSeenMs >= EDA_NO_DATA_RESTART_MS
    }

    private fun stopEdaRecoveryForEpoch(reason: String) {
        if (edaRecoveryStoppedForEpoch) return
        edaRecoveryStoppedForEpoch = true
        writer.appendStatus("Stopping EDA recovery for this epoch: $reason")
        CollectionDiagnosticLogger.log(
            context = this,
            event = "eda_recovery_stopped_for_epoch",
            fields = mapOf(
                "epochId" to epochId,
                "reason" to reason,
                "edaDataCount" to edaDataCount,
                "edaRestartAttempts" to edaNoDataRestartCount,
                "healthServiceReconnectAttempts" to healthServiceReconnectCount,
                "nonEdaContinuousTrackersStarted" to nonEdaContinuousTrackersStarted
            )
        )
    }

    private fun scheduleInCollectionHealthServiceReconnectForEda(reason: String): Boolean {
        if (finished || !started || healthServiceReconnectInProgress ||
            inCollectionHealthServiceReconnectForEdaInProgress
        ) {
            return false
        }
        if (inCollectionHealthServiceReconnectForEdaCount >=
            MAX_IN_COLLECTION_HEALTH_SERVICE_RECONNECTS_FOR_EDA
        ) {
            return false
        }

        val remainingMs = expectedEndMs - System.currentTimeMillis()
        if (remainingMs <= MIN_RESTART_REMAINING_MS + HEALTH_SERVICE_RECONNECT_SETTLE_MS) {
            CollectionDiagnosticLogger.log(
                context = this,
                event = "in_collection_health_service_reconnect_for_eda_skipped",
                fields = mapOf(
                    "epochId" to epochId,
                    "reason" to reason,
                    "skipReason" to "near_collection_completion",
                    "remainingMs" to remainingMs,
                    "inCollectionReconnectAttempts" to
                            inCollectionHealthServiceReconnectForEdaCount
                )
            )
            return false
        }

        inCollectionHealthServiceReconnectForEdaCount += 1
        inCollectionHealthServiceReconnectForEdaInProgress = true
        healthServiceReconnectInProgress = true
        edaRestartInProgress = false
        sensorRestartInProgress = false
        handler.removeCallbacks(edaPreflightRunnable)
        handler.removeCallbacks(edaWatchdogRunnable)

        writer.appendStatus(
            "In-collection Health Platform reconnect for EDA: $reason " +
                    "($inCollectionHealthServiceReconnectForEdaCount/" +
                    "$MAX_IN_COLLECTION_HEALTH_SERVICE_RECONNECTS_FOR_EDA)"
        )
        CollectionDiagnosticLogger.log(
            context = this,
            event = "in_collection_health_service_reconnect_for_eda",
            fields = mapOf(
                "epochId" to epochId,
                "reason" to reason,
                "inCollectionReconnectAttempts" to
                        inCollectionHealthServiceReconnectForEdaCount,
                "edaRestartAttempts" to edaNoDataRestartCount,
                "edaDataCount" to edaDataCount,
                "lastEdaCallbackMs" to lastEdaCallbackMs,
                "nonEdaContinuousTrackersStarted" to nonEdaContinuousTrackersStarted
            )
        )

        handler.post {
            stopAllTrackers()
            runCatching {
                if (::healthTrackingService.isInitialized) {
                    healthTrackingService.disconnectService()
                }
            }.onFailure {
                CollectionDiagnosticLogger.log(
                    context = this,
                    event = "in_collection_health_service_disconnect_for_eda_failed",
                    fields = mapOf(
                        "epochId" to epochId,
                        "reason" to reason,
                        "errorClass" to it.javaClass.simpleName,
                        "errorMessage" to it.message
                    )
                )
            }
            handler.postDelayed(
                {
                    if (finished || !started) {
                        healthServiceReconnectInProgress = false
                        inCollectionHealthServiceReconnectForEdaInProgress = false
                        return@postDelayed
                    }
                    try {
                        connectHealthTrackingService("in_collection_eda_reconnect:$reason")
                        startEdaWatchdog()
                    } catch (throwable: Throwable) {
                        healthServiceReconnectInProgress = false
                        inCollectionHealthServiceReconnectForEdaInProgress = false
                        writer.appendStatus(
                            "In-collection Health Platform reconnect for EDA failed: " +
                                    "${throwable.javaClass.simpleName}: ${throwable.message}"
                        )
                        CollectionDiagnosticLogger.log(
                            context = this,
                            event = "in_collection_health_service_reconnect_for_eda_failed",
                            fields = mapOf(
                                "epochId" to epochId,
                                "reason" to reason,
                                "errorClass" to throwable.javaClass.simpleName,
                                "errorMessage" to throwable.message,
                                "inCollectionReconnectAttempts" to
                                        inCollectionHealthServiceReconnectForEdaCount
                            )
                        )
                    }
                },
                HEALTH_SERVICE_RECONNECT_SETTLE_MS
            )
        }
        return true
    }

    private fun scheduleHealthServiceReconnect(reason: String): Boolean {
        if (finished || !started || healthServiceReconnectInProgress) return false
        if (!edaStartupGateActive || nonEdaContinuousTrackersStarted) {
            CollectionDiagnosticLogger.log(
                context = this,
                event = "health_service_reconnect_skipped",
                fields = mapOf(
                    "epochId" to epochId,
                    "reason" to reason,
                    "skipReason" to "non_eda_trackers_already_started_or_not_in_eda_gate",
                    "nonEdaContinuousTrackersStarted" to nonEdaContinuousTrackersStarted,
                    "edaStartupGateActive" to edaStartupGateActive,
                    "healthServiceReconnectAttempts" to healthServiceReconnectCount
                )
            )
            return false
        }
        val remainingMs = expectedEndMs - System.currentTimeMillis()
        if (remainingMs <= MIN_RESTART_REMAINING_MS + HEALTH_SERVICE_RECONNECT_SETTLE_MS) {
            CollectionDiagnosticLogger.log(
                context = this,
                event = "health_service_reconnect_skipped",
                fields = mapOf(
                    "epochId" to epochId,
                    "reason" to reason,
                    "remainingMs" to remainingMs,
                    "healthServiceReconnectAttempts" to healthServiceReconnectCount
                )
            )
            return false
        }
        if (healthServiceReconnectCount >= MAX_HEALTH_SERVICE_RECONNECTS_PER_EPOCH) {
            logEdaPreflightReconnectLimitReached(reason)
            return false
        }

        healthServiceReconnectCount += 1
        healthServiceReconnectInProgress = true
        edaRestartInProgress = false
        sensorRestartInProgress = false
        handler.removeCallbacks(edaPreflightRunnable)
        handler.removeCallbacks(edaWatchdogRunnable)
        CollectionDiagnosticLogger.log(
            context = this,
            event = "health_service_reconnect_for_eda",
            fields = mapOf(
                "epochId" to epochId,
                "reason" to reason,
                "healthServiceReconnectAttempts" to healthServiceReconnectCount,
                "maxHealthServiceReconnects" to MAX_HEALTH_SERVICE_RECONNECTS_PER_EPOCH,
                "edaDataCount" to edaDataCount,
                "lastEdaCallbackMs" to lastEdaCallbackMs,
                "edaTrackerStartedMs" to edaTrackerStartedMs
            )
        )
        writer.appendStatus(
            "Reconnecting Health Platform for EDA: $reason " +
                    "($healthServiceReconnectCount/$MAX_HEALTH_SERVICE_RECONNECTS_PER_EPOCH)"
        )

        handler.post {
            stopAllTrackers()
            runCatching {
                if (::healthTrackingService.isInitialized) {
                    healthTrackingService.disconnectService()
                }
            }.onFailure {
                CollectionDiagnosticLogger.log(
                    context = this,
                    event = "health_service_disconnect_before_reconnect_failed",
                    fields = mapOf(
                        "epochId" to epochId,
                        "reason" to reason,
                        "errorClass" to it.javaClass.simpleName,
                        "errorMessage" to it.message
                    )
                )
            }
            handler.postDelayed(
                {
                    if (finished || !started) {
                        healthServiceReconnectInProgress = false
                        return@postDelayed
                    }
                    try {
                        connectHealthTrackingService("eda_reconnect:$reason")
                        startEdaWatchdog()
                    } catch (throwable: Throwable) {
                        healthServiceReconnectInProgress = false
                        writer.appendStatus(
                            "Health Platform reconnect failed: " +
                                    "${throwable.javaClass.simpleName}: ${throwable.message}"
                        )
                        CollectionDiagnosticLogger.log(
                            context = this,
                            event = "health_service_reconnect_failed",
                            fields = mapOf(
                                "epochId" to epochId,
                                "reason" to reason,
                                "errorClass" to throwable.javaClass.simpleName,
                                "errorMessage" to throwable.message,
                                "healthServiceReconnectAttempts" to healthServiceReconnectCount
                            )
                        )
                    }
                },
                HEALTH_SERVICE_RECONNECT_SETTLE_MS
            )
        }
        return true
    }

    private fun logEdaPreflightReconnectLimitReached(reason: String) {
        if (edaPreflightReconnectLimitReachedLogged) return
        edaPreflightReconnectLimitReachedLogged = true
        if (::writer.isInitialized) {
            writer.appendStatus(
                "EDA preflight reconnect limit reached; keeping EDA tracker alive: $reason"
            )
        }
        CollectionDiagnosticLogger.log(
            context = this,
            event = "eda_preflight_reconnect_limit_reached",
            fields = mapOf(
                "epochId" to epochId,
                "reason" to reason,
                "edaDataCount" to edaDataCount,
                "healthServiceReconnectAttempts" to healthServiceReconnectCount,
                "edaTrackerStartedMs" to edaTrackerStartedMs,
                "lastEdaCallbackMs" to lastEdaCallbackMs
            )
        )
    }

    private fun logEdaFailedNoCallback(reason: String) {
        if (edaFailedNoCallbackLogged) return
        edaFailedNoCallbackLogged = true
        if (::writer.isInitialized) {
            writer.appendStatus(
                "EDA failed with no callback after " +
                        "$healthServiceReconnectCount Health Platform reconnect attempts"
            )
        }
        CollectionDiagnosticLogger.log(
            context = this,
            event = "eda_failed_no_callback",
            fields = mapOf(
                "epochId" to epochId,
                "reason" to reason,
                "edaDataCount" to edaDataCount,
                "edaRestartAttempts" to edaNoDataRestartCount,
                "healthServiceReconnectAttempts" to healthServiceReconnectCount,
                "edaTrackerStartedMs" to edaTrackerStartedMs,
                "lastEdaCallbackMs" to lastEdaCallbackMs
            )
        )
        if (edaStartupGateActive) {
            finishEdaStartupGate(reason)
        }
    }

    private fun scheduleEdaRestart(reason: String) {
        if (edaFailedNoCallbackLogged) return
        if (finished || !started || edaRestartInProgress ||
            sensorRestartInProgress || healthServiceReconnectInProgress
        ) {
            return
        }
        if (expectedEndMs - System.currentTimeMillis() <=
            MIN_RESTART_REMAINING_MS + EDA_RESTART_SETTLE_MS
        ) {
            return
        }

        edaRestartInProgress = true
        CollectionDiagnosticLogger.log(
            context = this,
            event = "eda_restart_scheduled",
            fields = mapOf(
                "epochId" to epochId,
                "reason" to reason,
                "edaRestartAttempts" to edaNoDataRestartCount,
                "edaDataCount" to edaDataCount,
                "lastEdaCallbackMs" to lastEdaCallbackMs
            )
        )
        writer.appendStatus(
            "Restarting EDA tracker only: $reason; waiting ${EDA_RESTART_SETTLE_MS}ms before restart"
        )
        handler.post {
            detachEdaTrackerForRestart()
            handler.postDelayed(
                {
                    restartEdaTrackerAfterSettle()
                },
                EDA_RESTART_SETTLE_MS
            )
        }
    }

    private fun detachEdaTrackerForRestart() {
        try {
            edaTracker?.let { tracker ->
                runCatching { tracker.flush() }
                    .onFailure {
                        writer.appendStatus(
                            "EDA tracker flush before restart failed: " +
                                    "${it.javaClass.simpleName}: ${it.message}"
                        )
                        CollectionDiagnosticLogger.log(
                            context = this,
                            event = "eda_tracker_flush_before_restart_failed",
                            fields = mapOf(
                                "epochId" to epochId,
                                "errorClass" to it.javaClass.simpleName,
                                "errorMessage" to it.message
                            )
                        )
                    }
                runCatching { tracker.unsetEventListener() }
                    .onFailure {
                        writer.appendStatus(
                            "EDA tracker unset before restart failed: " +
                                    "${it.javaClass.simpleName}: ${it.message}"
                        )
                        CollectionDiagnosticLogger.log(
                            context = this,
                            event = "eda_tracker_unset_before_restart_failed",
                            fields = mapOf(
                                "epochId" to epochId,
                                "errorClass" to it.javaClass.simpleName,
                                "errorMessage" to it.message
                            )
                        )
                    }
                activeTrackers.remove(tracker)
            }
            edaTracker = null
        } catch (throwable: Throwable) {
            writer.appendStatus(
                "EDA tracker detach failed: ${throwable.javaClass.simpleName}: ${throwable.message}"
            )
            CollectionDiagnosticLogger.log(
                context = this,
                event = "eda_tracker_detach_failed",
                fields = mapOf(
                    "epochId" to epochId,
                    "errorClass" to throwable.javaClass.simpleName,
                    "errorMessage" to throwable.message
                )
            )
        }
    }

    private fun restartEdaTrackerAfterSettle() {
        if (finished || !started) {
            edaRestartInProgress = false
            return
        }

        if (expectedEndMs - System.currentTimeMillis() <= MIN_RESTART_REMAINING_MS) {
            writer.appendStatus("Skipped EDA tracker restart because collection is near completion")
            edaRestartInProgress = false
            return
        }

        try {
            val supported = healthTrackingService
                .trackingCapability
                .supportHealthTrackerTypes
                .toSet()
            writer.appendStatus("Restarting EDA tracker after settle")
            startEdaIfSupported(supported)
            writer.appendStatus("EDA tracker restarted")
            CollectionDiagnosticLogger.log(
                context = this,
                event = "eda_tracker_restarted",
                fields = mapOf(
                    "epochId" to epochId,
                    "edaRestartAttempts" to edaNoDataRestartCount
                )
            )
        } catch (throwable: Throwable) {
            writer.appendStatus(
                "EDA tracker restart failed: ${throwable.javaClass.simpleName}: ${throwable.message}"
            )
            CollectionDiagnosticLogger.log(
                context = this,
                event = "eda_tracker_restart_failed",
                fields = mapOf(
                    "epochId" to epochId,
                    "errorClass" to throwable.javaClass.simpleName,
                    "errorMessage" to throwable.message
                )
            )
        } finally {
            edaRestartInProgress = false
        }
    }

    private fun markSensorCallback(sourceSensor: String, dataPointCount: Int) {
        if (dataPointCount <= 0) return
        lastAnySensorCallbackMs = System.currentTimeMillis()
    }

    private fun checkSensorCallbackStall(nowMs: Long, remainingMs: Long): Boolean {
        if (lastAnySensorCallbackMs <= 0L) return false
        if (sensorRestartInProgress || healthServiceReconnectInProgress ||
            remainingMs <= MIN_RESTART_REMAINING_MS + SENSOR_RESTART_SETTLE_MS
        ) {
            return false
        }
        if (sensorNoDataRestartCount >= MAX_SENSOR_NO_DATA_RESTARTS) return false

        val noDataMs = nowMs - lastAnySensorCallbackMs
        if (noDataMs < SENSOR_NO_DATA_RESTART_MS) return false

        sensorNoDataRestartCount += 1
        scheduleAllTrackerRestart(
            "No sensor callback for ${noDataMs}ms " +
                    "(attempt $sensorNoDataRestartCount/$MAX_SENSOR_NO_DATA_RESTARTS)"
        )
        return true
    }

    private fun scheduleAllTrackerRestart(reason: String) {
        if (finished || !started || sensorRestartInProgress) return
        sensorRestartInProgress = true
        CollectionDiagnosticLogger.log(
            context = this,
            event = "sensor_callbacks_stalled",
            fields = mapOf(
                "epochId" to epochId,
                "reason" to reason,
                "lastAnySensorCallbackMs" to lastAnySensorCallbackMs,
                "expectedEndMs" to expectedEndMs
            )
        )
        if (::writer.isInitialized) {
            writer.appendStatus(
                "Restarting all trackers: $reason; waiting ${SENSOR_RESTART_SETTLE_MS}ms before restart"
            )
        }
        handler.post {
            stopAllTrackers()
            handler.postDelayed(
                { restartAllTrackersAfterSettle() },
                SENSOR_RESTART_SETTLE_MS
            )
        }
    }

    private fun restartAllTrackersAfterSettle() {
        if (finished || !started) {
            sensorRestartInProgress = false
            return
        }
        if (expectedEndMs - System.currentTimeMillis() <= MIN_RESTART_REMAINING_MS) {
            if (::writer.isInitialized) {
                writer.appendStatus("Skipped all-tracker restart because collection is near completion")
            }
            sensorRestartInProgress = false
            return
        }

        try {
            if (!::healthTrackingService.isInitialized) {
                if (::writer.isInitialized) {
                    writer.appendStatus("Cannot restart trackers because HealthTrackingService is not initialized")
                }
                return
            }
            if (::writer.isInitialized) {
                writer.appendStatus("Restarting all supported trackers after callback stall")
            }
            startSupportedTrackers()
            CollectionDiagnosticLogger.log(
                context = this,
                event = "sensor_trackers_restarted",
                fields = mapOf(
                    "epochId" to epochId,
                    "sensorRestartAttempts" to sensorNoDataRestartCount
                )
            )
        } catch (throwable: Throwable) {
            if (::writer.isInitialized) {
                writer.appendStatus(
                    "All-tracker restart failed: ${throwable.javaClass.simpleName}: ${throwable.message}"
                )
            }
            CollectionDiagnosticLogger.log(
                context = this,
                event = "sensor_trackers_restart_failed",
                fields = mapOf(
                    "epochId" to epochId,
                    "errorClass" to throwable.javaClass.simpleName,
                    "errorMessage" to throwable.message
                )
            )
        } finally {
            sensorRestartInProgress = false
            lastAnySensorCallbackMs = System.currentTimeMillis()
        }
    }

    private fun startAsForegroundService() {
        val notification = buildNotification()

        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            CollectionDiagnosticLogger.log(
                context = this,
                event = "foreground_started",
                fields = mapOf(
                    "scheduledStartMs" to scheduledStartMs,
                    "started" to started,
                    "finished" to finished
                )
            )
        } catch (error: Throwable) {
            CollectionDiagnosticLogger.log(
                context = this,
                event = "foreground_start_failed",
                fields = mapOf(
                    "scheduledStartMs" to scheduledStartMs,
                    "errorClass" to error.javaClass.simpleName,
                    "errorMessage" to error.message
                )
            )
            throw error
        }
    }

    private fun startNotificationRefresh() {
        handler.removeCallbacks(notificationRefreshRunnable)
        updateCollectionNotification()
        handler.postDelayed(notificationRefreshRunnable, NOTIFICATION_REFRESH_MS)
    }

    private fun updateCollectionNotification() {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val remainingText = if (started && expectedEndMs > 0L && !finished) {
            "남은 시간: ${formatRemainingTime(expectedEndMs - System.currentTimeMillis())}"
        } else {
            "${collectionDurationMinutes()}분 동안 Galaxy Watch 센서 데이터를 수집합니다."
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            CONTENT_REQUEST_CODE,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle("수집중")
            .setContentText(remainingText)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
    }

    private fun formatRemainingTime(remainingMs: Long): String {
        val totalMinutes = (remainingMs.coerceAtLeast(0L) + 59_999L) / 60_000L
        return if (totalMinutes <= 0L) {
            "1분 미만"
        } else {
            "${totalMinutes}분"
        }
    }

    private fun collectionDurationMinutes(): Long {
        return collectionMs / 60_000L
    }

    private fun acquirePreStartWakeLock(timeoutMs: Long) {
        releasePreStartWakeLock()
        val powerManager = getSystemService(PowerManager::class.java)
        preStartWakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "$packageName:SensorPreStart"
        ).apply {
            setReferenceCounted(false)
            acquire(timeoutMs)
        }
    }

    private fun releasePreStartWakeLock() {
        preStartWakeLock?.let { wakeLock ->
            if (wakeLock.isHeld) {
                runCatching { wakeLock.release() }
            }
        }
        preStartWakeLock = null
    }

    private fun acquireCollectionWakeLock() {
        releaseCollectionWakeLock()
        val powerManager = getSystemService(PowerManager::class.java)
        collectionWakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "$packageName:SensorCollection"
        ).apply {
            setReferenceCounted(false)
            val timeoutMs = (expectedEndMs - System.currentTimeMillis()).coerceAtLeast(0L) + 60_000L
            acquire(timeoutMs)
        }
    }

    private fun releaseCollectionWakeLock() {
        collectionWakeLock?.let { wakeLock ->
            if (wakeLock.isHeld) {
                runCatching { wakeLock.release() }
            }
        }
        collectionWakeLock = null
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Sensor collection",
            NotificationManager.IMPORTANCE_DEFAULT
        )

        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    private fun stopSelfSafely() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun collectionCompletedStatus(startMs: Long, endMs: Long): String {
        val date = SimpleDateFormat("MM/dd", Locale.US).format(Date(startMs))
        val startTime = SimpleDateFormat("HH:mm", Locale.US).format(Date(startMs))
        val endTime = SimpleDateFormat("HH:mm", Locale.US).format(Date(endMs))
        return "최근 수집: $date $startTime~$endTime 완료"
    }

    private fun createEpochId(startMs: Long, endMs: Long): String {
        val formattedParticipantId = formatParticipantId(participantId)
        val date = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(startMs))
        val startTime = SimpleDateFormat("HHmmss", Locale.US).format(Date(startMs))
        val endTime = SimpleDateFormat("HHmmss", Locale.US).format(Date(endMs))
        return "${formattedParticipantId}_${date}_${startTime}_${endTime}_watch"
    }

    private fun actualDataEndMs(fallbackEndMs: Long): Long {
        if (!::writer.isInitialized) return fallbackEndMs
        val lastDataTimestampMs = writer.lastDataTimestampMs()
        return if (lastDataTimestampMs >= epochStartMs) {
            lastDataTimestampMs.coerceAtMost(fallbackEndMs)
        } else {
            fallbackEndMs
        }
    }

    private fun formatParticipantId(rawParticipantId: String): String {
        val trimmed = rawParticipantId.trim()
        val withoutPrefix = trimmed.removePrefix("P").removePrefix("p")
        val number = withoutPrefix.toIntOrNull()
        return if (number != null) {
            "P${number.toString().padStart(2, '0')}"
        } else {
            trimmed.uppercase(Locale.US)
        }
    }

    private fun <T> DataPoint.safeGet(key: ValueKey<T>): T? {
        return try {
            getValue(key)
        } catch (_: Throwable) {
            null
        }
    }
}
