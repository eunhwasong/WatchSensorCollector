package com.example.watchsensorcollector.presentation

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.AlarmManager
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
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
        const val ACTION_STOP_COLLECTION =
            "com.example.watchsensorcollector.STOP_COLLECTION"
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
        private const val COLLECTION_MS = 10 * 60 * 1000L
        private const val COMPLETE_REQUEST_CODE = 2002
        private const val CONTENT_REQUEST_CODE = 2003
    }

    private val handler = Handler(Looper.getMainLooper())
    private val completionExecutor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor()

    private lateinit var healthTrackingService: HealthTrackingService
    private lateinit var writer: CsvEpochWriter

    private val activeTrackers = mutableListOf<HealthTracker>()

    private var finished = false
    private var epochId: String = ""
    private var repeatAfterComplete = false
    private var collectionMode = CollectionStateStore.MODE_EXPERIMENT
    private var participantId = ""
    private var recoveryRestart = false
    private var started = false
    private var expectedEndMs = 0L
    private var completionFuture: ScheduledFuture<*>? = null
    private var accelerometerDataCount = 0
    private var heartRateDataCount = 0
    private var ppgDataCount = 0
    private var skinTemperatureDataCount = 0
    private var skinTemperatureOnDemandCount = 0
    private var edaDataCount = 0
    private var skinTemperatureOnDemandTracker: HealthTracker? = null
    @Volatile
    private var skinTemperatureOnDemandInFlight = false
    private val notificationRefreshRunnable = object : Runnable {
        override fun run() {
            if (!finished && started) {
                updateCollectionNotification()
                handler.postDelayed(this, 1000L)
            }
        }
    }

    private enum class CompletionReason {
        NORMAL,
        USER_STOPPED
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_COLLECTION) {
            startAsForegroundService()
            val fromCompletionAlarm =
                intent.getBooleanExtra(EXTRA_COMPLETION_ALARM, false)
            val shouldRepeatAfterComplete =
                intent.getBooleanExtra(EXTRA_REPEAT_AFTER_COMPLETE, repeatAfterComplete)
            stopCurrentCollection(
                reason = if (fromCompletionAlarm) {
                    CompletionReason.NORMAL
                } else {
                    CompletionReason.USER_STOPPED
                },
                scheduleNext = fromCompletionAlarm && shouldRepeatAfterComplete
            )
            return START_NOT_STICKY
        }

        if (started && !finished) {
            sendStatus("수집중..")
            return START_NOT_STICKY
        }

        val forceTest = intent?.getBooleanExtra(EXTRA_FORCE_TEST, false) ?: false
        repeatAfterComplete = intent?.getBooleanExtra(EXTRA_REPEAT_AFTER_COMPLETE, false) ?: false
        recoveryRestart = intent?.getBooleanExtra(EXTRA_RECOVERY_RESTART, false) ?: false
        collectionMode = if (forceTest) {
            CollectionStateStore.MODE_TEST
        } else {
            CollectionStateStore.MODE_EXPERIMENT
        }
        participantId = intent?.getStringExtra(EXTRA_PARTICIPANT_ID)
            ?: if (forceTest) "" else CollectionScheduler.participantId(this)

        startAsForegroundService()

        if (!forceTest && !CollectionScheduler.canStartFullEpochNow()) {
            Log.i(TAG, "Not inside valid collection window. Scheduling next 08:00.")
            CollectionScheduler.scheduleNextAt8amOrNow(this)
            stopSelfSafely()
            return START_NOT_STICKY
        }

        startEpoch()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopAllTrackers()

        runCatching {
            if (::healthTrackingService.isInitialized) {
                healthTrackingService.disconnectService()
            }
        }

        handler.removeCallbacksAndMessages(null)
        completionFuture?.cancel(true)
        completionExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun startEpoch() {
        finished = false
        started = true
        expectedEndMs = System.currentTimeMillis() + COLLECTION_MS
        CollectionStateStore.startCollecting(this, expectedEndMs, collectionMode)

        epochId = createEpochId()
        writer = CsvEpochWriter(this, epochId, participantId)
        FirebaseBackupUploader.uploadPendingCompletedFiles(this, participantId)

        Log.i(TAG, "Starting epoch without motion drop: $epochId")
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
        }
        scheduleCompletionTimer()
        scheduleCompletionAlarm(expectedEndMs)

        val listener = object : ConnectionListener {
            override fun onConnectionSuccess() {
                if (finished) return

                Log.i(TAG, "Health Platform connected.")
                writer.appendStatus("Health Platform connected")
                startSupportedTrackers()
            }

            override fun onConnectionEnded() {
                Log.i(TAG, "Health Platform connection ended.")
                if (::writer.isInitialized) {
                    writer.appendStatus("Health Platform connection ended")
                }
            }

            override fun onConnectionFailed(exception: HealthTrackerException) {
                Log.e(TAG, "Health Platform connection failed: $exception")
                writer.appendStatus("Health Platform connection failed: $exception")

                if (!finished) {
                    finished = true
                    completionFuture?.cancel(false)

                    /*
                     * drop 기능을 완전히 끄기 위해 markDropped()를 호출하지 않습니다.
                     * 연결 실패 시에는 실제 센서 데이터가 거의 없을 수 있지만,
                     * dropped.csv가 아니라 completed.csv로 저장합니다.
                    */
                    writer.markCompleted()
                    cancelCompletionAlarm()
                    CollectionStateStore.finishCollecting(this@SensorCollectionService)
                    sendStatus("수집완료")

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
                    if (CollectionScheduler.isDailyScheduleEnabled(this@SensorCollectionService)) {
                        CollectionAlertNotifier.notify(
                            this@SensorCollectionService,
                            "자동 수집 재개",
                            "다음 수집 시점에 실험을 자동으로 다시 시작합니다."
                        )
                    }
                    stopSelfSafely()
                }
            }
        }

        healthTrackingService = HealthTrackingService(listener, this)
        healthTrackingService.connectService()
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
            writer.appendStatus("$name start failed: ${throwable.javaClass.simpleName}: ${throwable.message}")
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
        writer.appendStatus("Starting HEART_RATE_CONTINUOUS")

        val tracker = healthTrackingService.getHealthTracker(
            HealthTrackerType.HEART_RATE_CONTINUOUS
        )

        tracker.setEventListener(object : HealthTracker.TrackerEventListener {
            override fun onDataReceived(dataPoints: MutableList<DataPoint>) {
                for (dp in dataPoints) {
                    heartRateDataCount += 1
                    writer.appendHeartRate(
                        timestampMs = dp.timestamp,
                        heartRate = dp.safeGet(ValueKey.HeartRateSet.HEART_RATE),
                        heartRateStatus = dp.safeGet(ValueKey.HeartRateSet.HEART_RATE_STATUS),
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
            writer.appendStatus("EDA_CONTINUOUS unsupported")
            return
        }
        writer.appendStatus("Starting EDA_CONTINUOUS")

        val tracker = healthTrackingService.getHealthTracker(
            HealthTrackerType.EDA_CONTINUOUS
        )

        tracker.setEventListener(object : HealthTracker.TrackerEventListener {
            override fun onDataReceived(dataPoints: MutableList<DataPoint>) {
                for (dp in dataPoints) {
                    edaDataCount += 1
                    val skinConductance = dp.safeGet(ValueKey.EdaSet.SKIN_CONDUCTANCE)
                    val status = dp.safeGet(ValueKey.EdaSet.STATUS)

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
            }

            override fun onError(error: HealthTracker.TrackerError) {
                Log.e(TAG, "EDA error: $error")
                writer.appendStatus("EDA error: $error")
            }
        })

        activeTrackers += tracker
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
        if (finished || skinTemperatureOnDemandInFlight) return

        val tracker = skinTemperatureOnDemandTracker ?: return
        skinTemperatureOnDemandInFlight = true

        tracker.setEventListener(object : HealthTracker.TrackerEventListener {
            override fun onDataReceived(dataPoints: MutableList<DataPoint>) {
                try {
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
        if (finished) return

        handler.postDelayed(
            { requestSkinTemperatureOnDemand() },
            60_000L
        )
    }

    private fun stopCurrentCollection(
        reason: CompletionReason = CompletionReason.USER_STOPPED,
        scheduleNext: Boolean = false
    ) {
        if (!started || finished) {
            CollectionStateStore.finishCollecting(this, "대기 중")
            sendStatus("대기 중")
            stopSelfSafely()
            return
        }

        completeEpoch(scheduleNext = scheduleNext, reason = reason)
    }

    private fun scheduleCompletionTimer() {
        completionFuture?.cancel(true)
        completionFuture = completionExecutor.schedule(
            { completeEpoch(reason = CompletionReason.NORMAL) },
            COLLECTION_MS,
            TimeUnit.MILLISECONDS
        )
        writer.appendStatus("Completion timer scheduled for ${COLLECTION_MS}ms")
    }

    @Synchronized
    private fun completeEpoch(
        scheduleNext: Boolean = repeatAfterComplete,
        reason: CompletionReason = CompletionReason.NORMAL
    ) {
        if (finished) return
        finished = true
        completionFuture?.cancel(false)
        handler.removeCallbacks(notificationRefreshRunnable)
        cancelCompletionAlarm()

        Log.i(TAG, "Completing epoch. Drop is disabled: $epochId")
        if (::writer.isInitialized) {
            writer.appendStatus("Completing epoch")
            writer.appendStatus("Accelerometer data count: $accelerometerDataCount")
            writer.appendStatus("Heart rate data count: $heartRateDataCount")
            writer.appendStatus("PPG data count: $ppgDataCount")
            writer.appendStatus("Skin temperature data count: $skinTemperatureDataCount")
            writer.appendStatus("Skin temperature on-demand count: $skinTemperatureOnDemandCount")
            writer.appendStatus("EDA data count: $edaDataCount")
        }

        for (tracker in activeTrackers) {
            runCatching { tracker.flush() }
        }
        stopAllTrackers()

        /*
         * motion 여부와 상관없이 항상 completed.csv로 저장합니다.
        */
        val completedFile = writer.markCompleted()
        Log.i(TAG, "Completed CSV saved: ${completedFile.absolutePath}")
        FirebaseBackupUploader.uploadCompletedFile(this, participantId, completedFile)
        CollectionStateStore.finishCollecting(this)
        sendStatus("수집완료")

        notifyCompletion(reason, scheduleNext)

        if (scheduleNext && CollectionScheduler.isDailyScheduleEnabled(this)) {
            CollectionScheduler.scheduleAfterSuccessfulEpoch(this)
        }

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

    private fun scheduleCompletionAlarm(triggerAtMillis: Long) {
        val alarmManager = getSystemService(AlarmManager::class.java)
        val pendingIntent = completionPendingIntent(PendingIntent.FLAG_UPDATE_CURRENT) ?: return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAtMillis,
                pendingIntent
            )
        } else {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAtMillis,
                pendingIntent
            )
        }

        writer.appendStatus("Completion alarm scheduled for $triggerAtMillis")
    }

    private fun cancelCompletionAlarm() {
        val alarmManager = getSystemService(AlarmManager::class.java)
        val pendingIntent = completionPendingIntent(PendingIntent.FLAG_NO_CREATE) ?: return
        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()
    }

    private fun completionPendingIntent(flags: Int): PendingIntent? {
        val intent = Intent(this, CollectionAlarmReceiver::class.java).apply {
            action = ACTION_STOP_COLLECTION
            putExtra(EXTRA_COMPLETION_ALARM, true)
            putExtra(EXTRA_REPEAT_AFTER_COMPLETE, repeatAfterComplete)
        }
        return PendingIntent.getBroadcast(
            this,
            COMPLETE_REQUEST_CODE,
            intent,
            flags or PendingIntent.FLAG_IMMUTABLE
        )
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
    }

    private fun startAsForegroundService() {
        val notification = buildNotification()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startNotificationRefresh() {
        handler.removeCallbacks(notificationRefreshRunnable)
        updateCollectionNotification()
        handler.postDelayed(notificationRefreshRunnable, 1000L)
    }

    private fun updateCollectionNotification() {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val remainingText = if (started && expectedEndMs > 0L && !finished) {
            "남은 시간: ${formatRemainingTime(expectedEndMs - System.currentTimeMillis())}"
        } else {
            "10분 동안 Galaxy Watch 센서 데이터를 수집합니다."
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
        val totalSeconds = (remainingMs.coerceAtLeast(0L) + 999L) / 1000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return "${minutes}분 ${seconds.toString().padStart(2, '0')}초"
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

    private fun createEpochId(): String {
        val time = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val shortUuid = UUID.randomUUID().toString().take(8)
        return "${time}_$shortUuid"
    }

    private fun <T> DataPoint.safeGet(key: ValueKey<T>): T? {
        return try {
            getValue(key)
        } catch (_: Throwable) {
            null
        }
    }
}
