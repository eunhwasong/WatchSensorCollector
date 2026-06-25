package com.example.watchsensorcollector.presentation
import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : Activity() {

    private companion object {
        const val READ_ADDITIONAL_HEALTH_DATA =
            "com.samsung.android.hardware.sensormanager.permission.READ_ADDITIONAL_HEALTH_DATA"
        const val READ_HEALTH_DATA_IN_BACKGROUND =
            "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
        const val READ_HEART_RATE =
            "android.permission.health.READ_HEART_RATE"
    }

    private lateinit var statusText: TextView
    private lateinit var btnPermissions: Button
    private lateinit var btnBackgroundSensor: Button
    private lateinit var btnExactAlarm: Button
    private lateinit var btnTestNow: Button
    private lateinit var btnSchedule: Button
    private var collectionRecoveryAttempted = false
    private val uiHandler = Handler(Looper.getMainLooper())
    private val statusRefreshRunnable = object : Runnable {
        override fun run() {
            refreshStatusFromStore()
            uiHandler.postDelayed(this, 1000L)
        }
    }
    private val collectionStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == SensorCollectionService.ACTION_COLLECTION_STATUS) {
                refreshStatusFromStore()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!CollectionScheduler.isDailyScheduleEnabled(this)) {
            CollectionScheduler.cancelPendingAlarm(this)
        }

        statusText = TextView(this).apply {
            text = CollectionStateStore.statusText(this@MainActivity)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(16, 8, 16, 12)
        }

        btnPermissions = Button(this).apply {
            setOnClickListener { requestBasicPermissions() }
        }

        btnBackgroundSensor = Button(this).apply {
            setOnClickListener { requestBackgroundSensorPermission() }
        }

        btnExactAlarm = Button(this).apply {
            setOnClickListener { openExactAlarmSettingsIfNeeded() }
        }

        btnTestNow = Button(this).apply {
            setOnClickListener { startTestCollectionNow() }
        }

        btnSchedule = Button(this).apply {
            setOnClickListener { startExperimentSchedule() }
        }

        val btnStopExperiment = Button(this).apply {
            text = "6. 실험 중단"
            setOnClickListener { stopExperimentSchedule() }
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 42, 20, 20)
            addView(statusText)
            addView(btnPermissions)
            addView(btnBackgroundSensor)
            addView(btnExactAlarm)
            addView(btnTestNow)
            addView(btnSchedule)
            addView(btnStopExperiment)
        }

        refreshPermissionButtons()
        setContentView(ScrollView(this).apply { addView(layout) })
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(SensorCollectionService.ACTION_COLLECTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(collectionStatusReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(collectionStatusReceiver, filter)
        }
        refreshStatusFromStore()
        recoverActiveCollectionIfNeeded()
        uiHandler.post(statusRefreshRunnable)
    }

    override fun onStop() {
        uiHandler.removeCallbacks(statusRefreshRunnable)
        unregisterReceiver(collectionStatusReceiver)
        super.onStop()
    }

    private fun requestBasicPermissions() {
        val notGranted = basicPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (notGranted.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, notGranted.toTypedArray(), 100)
        }
        openAppPermissionSettingsDelayed()
        statusText.text = if (notGranted.isEmpty()) {
            "기본 권한 설정 확인"
        } else {
            "기본 권한 허용 필요"
        }
        refreshPermissionButtons()
    }

    private fun requestBackgroundSensorPermission() {
        val permissions = backgroundSensorPermissions()
        if (permissions.isEmpty()) {
            statusText.text = "백그라운드 권한 불필요"
            refreshPermissionButtons()
            return
        }

        val notGranted = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (notGranted.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, notGranted.toTypedArray(), 101)
        }

        openAppPermissionSettingsDelayed()
        statusText.text = if (notGranted.isEmpty()) {
            "백그라운드 권한 설정 확인"
        } else {
            "백그라운드 권한 허용 필요"
        }
        refreshPermissionButtons()
    }

    private fun openExactAlarmSettingsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM))
            statusText.text = if (isExactAlarmPermissionHandled()) {
                "알람 권한 설정 확인"
            } else {
                "알람 권한 허용 필요"
            }
        } else {
            statusText.text = "알람 권한 불필요"
        }
        refreshPermissionButtons()
    }

    private fun startTestCollectionNow() {
        if (CollectionStateStore.isCollecting(this)) {
            statusText.text = currentDisplayStatus()
            return
        }

        val intent = Intent(this, SensorCollectionService::class.java).apply {
            putExtra(SensorCollectionService.EXTRA_FORCE_TEST, true)
        }
        ContextCompat.startForegroundService(this, intent)
        statusText.text = "10분 테스트 수집 시작"
        CollectionStateStore.startCollecting(
            this,
            System.currentTimeMillis() + 10 * 60 * 1000L,
            CollectionStateStore.MODE_TEST
        )
        refreshCollectionButtons()
    }

    private fun startExperimentSchedule() {
        if (CollectionStateStore.isCollecting(this)) {
            statusText.text = currentDisplayStatus()
            return
        }

        showParticipantIdDialog()
    }

    private fun showParticipantIdDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "참가자 ID"
            setSingleLine(true)
            setText(CollectionScheduler.participantId(this@MainActivity))
            selectAll()
        }

        AlertDialog.Builder(this)
            .setTitle("참가자 ID")
            .setView(input)
            .setPositiveButton("시작") { _, _ ->
                val participantId = input.text.toString().trim()
                if (participantId.isEmpty()) {
                    statusText.text = "참가자 ID 필요"
                    return@setPositiveButton
                }
                CollectionScheduler.scheduleNextAt8amOrNow(this, participantId)
                statusText.text = "실험 시작"
                refreshCollectionButtons()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun stopExperimentSchedule() {
        CollectionScheduler.stopDailySchedule(this)
        if (CollectionStateStore.isCollecting(this)) {
            stopCurrentCollection()
        } else {
            CollectionStateStore.finishCollecting(this, "실험 중단")
        }
        statusText.text = "실험 중단"
    }

    private fun showStopCollectionDialog() {
        AlertDialog.Builder(this)
            .setMessage("지금 수집중을 중단할까요?")
            .setPositiveButton("예") { _, _ -> stopCurrentCollection() }
            .setNegativeButton("아니요", null)
            .show()
    }

    private fun stopCurrentCollection() {
        val intent = Intent(this, SensorCollectionService::class.java).apply {
            action = SensorCollectionService.ACTION_STOP_COLLECTION
        }
        ContextCompat.startForegroundService(this, intent)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshPermissionButtons()
    }

    private fun refreshStatusFromStore() {
        statusText.text = currentDisplayStatus()
        refreshPermissionButtons()
        refreshCollectionButtons()

        val expectedEndMs = CollectionStateStore.expectedEndMs(this)
        if (CollectionStateStore.isCollecting(this) &&
            expectedEndMs > 0L &&
            System.currentTimeMillis() > expectedEndMs + 10_000L
        ) {
            recoverOrStopStaleCollection()
        }
    }

    private fun currentDisplayStatus(): String {
        if (!CollectionStateStore.isCollecting(this)) {
            return CollectionStateStore.statusText(this)
        }

        val expectedEndMs = CollectionStateStore.expectedEndMs(this)
        if (expectedEndMs <= 0L) {
            return CollectionStateStore.statusText(this)
        }

        return "수집중\n남은 시간: ${formatRemainingTime(expectedEndMs - System.currentTimeMillis())}"
    }

    private fun refreshPermissionButtons() {
        if (!::btnPermissions.isInitialized) return

        btnPermissions.text = permissionButtonText(
            "1. 기본 권한 요청",
            areBasicPermissionsGranted()
        )
        btnBackgroundSensor.text = permissionButtonText(
            "2. 백그라운드 센서 권한 요청",
            isBackgroundSensorPermissionHandled()
        )
        btnExactAlarm.text = permissionButtonText(
            "3. 알람 권한 설정 열기",
            isExactAlarmPermissionHandled()
        )
    }

    private fun refreshCollectionButtons() {
        if (!::btnTestNow.isInitialized || !::btnSchedule.isInitialized) return

        val mode = CollectionStateStore.collectionMode(this)
        val isCollecting = CollectionStateStore.isCollecting(this)
        val experimentEnabled = CollectionScheduler.isDailyScheduleEnabled(this)

        btnTestNow.text = if (isCollecting && mode == CollectionStateStore.MODE_TEST) {
            "✓ 4. 10분 테스트 (수집중)"
        } else {
            "4. 10분 테스트"
        }

        btnSchedule.text = if (isCollecting && mode == CollectionStateStore.MODE_EXPERIMENT) {
            "✓ 5. 실험 시작 (수집중)"
        } else if (experimentEnabled) {
            "✓ 5. 실험 시작 (수집중)"
        } else {
            "5. 실험 시작"
        }
    }

    private fun permissionButtonText(label: String, handled: Boolean): String {
        return if (handled) "✓ $label" else "✗ $label"
    }

    private fun formatRemainingTime(remainingMs: Long): String {
        val totalSeconds = (remainingMs.coerceAtLeast(0L) + 999L) / 1000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return "${minutes}분 ${seconds.toString().padStart(2, '0')}초"
    }

    private fun areBasicPermissionsGranted(): Boolean {
        return basicPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun basicPermissions(): List<String> {
        val permissions = mutableListOf(
            Manifest.permission.ACTIVITY_RECOGNITION,
            Manifest.permission.BODY_SENSORS,
            READ_ADDITIONAL_HEALTH_DATA
        )

        if (Build.VERSION.SDK_INT >= 33) {
            permissions += Manifest.permission.POST_NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT >= 36) {
            permissions += READ_HEART_RATE
        }

        return permissions
    }

    private fun isBackgroundSensorPermissionHandled(): Boolean {
        val permissions = backgroundSensorPermissions()
        return permissions.isEmpty() || permissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun backgroundSensorPermissions(): List<String> {
        return when {
            Build.VERSION.SDK_INT >= 36 -> listOf(
                READ_HEALTH_DATA_IN_BACKGROUND,
                Manifest.permission.BODY_SENSORS_BACKGROUND
            )
            Build.VERSION.SDK_INT in 33..35 -> listOf(Manifest.permission.BODY_SENSORS_BACKGROUND)
            else -> emptyList()
        }
    }

    private fun openAppPermissionSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
        }
        startActivity(intent)
    }

    private fun openAppPermissionSettingsDelayed() {
        uiHandler.postDelayed({ openAppPermissionSettings() }, 500L)
    }

    private fun isExactAlarmPermissionHandled(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    }

    private fun recoverOrStopStaleCollection() {
        if (CollectionScheduler.isDailyScheduleEnabled(this)) {
            CollectionStateStore.finishCollecting(this, "수집 재시작 예약")
            CollectionAlertNotifier.notify(
                this,
                "예기치 않은 실험 중단 감지",
                "이전 수집 시간이 지나 다음 실험 수집을 자동 예약합니다."
            )
            CollectionAlertNotifier.notify(
                this,
                "자동 수집 재개",
                "다음 수집 시점에 실험을 자동으로 다시 시작합니다."
            )
            CollectionScheduler.scheduleNextAt8amOrNow(this)
        } else {
            stopCurrentCollection()
        }
    }

    private fun recoverActiveCollectionIfNeeded() {
        if (collectionRecoveryAttempted ||
            !CollectionScheduler.isDailyScheduleEnabled(this) ||
            !CollectionStateStore.isCollecting(this)
        ) {
            return
        }

        collectionRecoveryAttempted = true
        val expectedEndMs = CollectionStateStore.expectedEndMs(this)
        if (expectedEndMs > System.currentTimeMillis()) {
            val intent = Intent(this, SensorCollectionService::class.java).apply {
                putExtra(SensorCollectionService.EXTRA_REPEAT_AFTER_COMPLETE, true)
                putExtra(SensorCollectionService.EXTRA_RECOVERY_RESTART, true)
                putExtra(
                    SensorCollectionService.EXTRA_PARTICIPANT_ID,
                    CollectionScheduler.participantId(this@MainActivity)
                )
            }
            CollectionAlertNotifier.notify(
                this,
                "예기치 않은 실험 중단 감지",
                "앱이 다시 열려 실험 수집을 자동으로 재개합니다."
            )
            ContextCompat.startForegroundService(this, intent)
        } else {
            recoverOrStopStaleCollection()
        }
    }
}
