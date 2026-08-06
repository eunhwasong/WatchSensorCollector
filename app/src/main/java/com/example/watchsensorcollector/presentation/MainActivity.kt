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
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.time.LocalDate

class MainActivity : Activity() {

    private companion object {
        const val READ_ADDITIONAL_HEALTH_DATA =
            "com.samsung.android.hardware.sensormanager.permission.READ_ADDITIONAL_HEALTH_DATA"
        const val READ_HEALTH_DATA_IN_BACKGROUND =
            "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
        const val READ_HEART_RATE =
            "android.permission.health.READ_HEART_RATE"
        const val STATUS_REFRESH_MS = 60 * 1000L
    }

    private lateinit var statusText: TextView
    private lateinit var currentParticipantIdText: TextView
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
            uiHandler.postDelayed(this, STATUS_REFRESH_MS)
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
        PowerOffSlotStore.recordDeviceState(this)
        PendingUploadScheduler.scheduleIfPending(this)

        if (!CollectionScheduler.isDailyScheduleEnabled(this)) {
            CollectionScheduler.cancelPendingAlarm(this, "main_activity_created_schedule_disabled")
        }

        statusText = TextView(this).apply {
            text = CollectionStateStore.statusText(this@MainActivity)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(16, 8, 16, 12)
        }

        currentParticipantIdText = TextView(this).apply {
            text = participantIdDisplayText()
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(16, 0, 16, 12)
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
            addView(currentParticipantIdText)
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
        recoverAndUploadPendingFilesIfNeeded()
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

        showParticipantIdDialog(
            title = "테스트 참가자 ID",
            includeDates = false
        ) { participantId, _, _ ->
            CollectionScheduler.saveParticipantId(this, participantId)
            startTestCollectionWithParticipant(participantId)
        }
    }

    private fun startTestCollectionWithParticipant(participantId: String) {
        val intent = Intent(this, SensorCollectionService::class.java).apply {
            putExtra(SensorCollectionService.EXTRA_FORCE_TEST, true)
            putExtra(SensorCollectionService.EXTRA_PARTICIPANT_ID, participantId)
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

        showParticipantIdDialog(
            title = "실험 설정",
            includeDates = true
        ) { participantId, startDate, endDate ->
            if (startDate == null || endDate == null) {
                statusText.text = "실험 기간 필요"
                return@showParticipantIdDialog
            }
            if (endDate.isBefore(startDate)) {
                statusText.text = "종료일은 시작일 이후여야 합니다."
                return@showParticipantIdDialog
            }

            val triggerAtMillis = CollectionScheduler.scheduleNextAt8amOrNow(
                context = this,
                participantId = participantId,
                startDate = startDate,
                endDate = endDate
            )
            val message = CollectionScheduler.formattedStartMessage(triggerAtMillis)
            CollectionStateStore.setStatus(this, message)
            statusText.text = message
            CollectionAlertNotifier.notify(this, "실험 예약", message)
            refreshCollectionButtons()
        }
    }

    private fun showParticipantIdDialog(
        title: String,
        includeDates: Boolean,
        onConfirmed: (participantId: String, startDate: LocalDate?, endDate: LocalDate?) -> Unit
    ) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "참가자 ID"
            setSingleLine(true)
            setText(CollectionScheduler.participantId(this@MainActivity))
            selectAll()
        }

        val startDate = CollectionScheduler.configuredStartDate(this)
            ?: CollectionScheduler.defaultStartDate()
        val endDate = CollectionScheduler.configuredEndDate(this)
            ?: CollectionScheduler.defaultEndDate(startDate)
        val startInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_DATETIME
            hint = "시작일: yyyy-MM-dd"
            setSingleLine(true)
            setText(CollectionScheduler.formatDate(startDate))
        }
        val endInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_DATETIME
            hint = "종료일: yyyy-MM-dd"
            setSingleLine(true)
            setText(CollectionScheduler.formatDate(endDate))
        }
        startInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(s: Editable?) {
                val parsedStartDate = CollectionScheduler.parseDate(s?.toString().orEmpty())
                    ?: return
                val calculatedEndDate = CollectionScheduler.defaultEndDate(parsedStartDate)
                endInput.setText(CollectionScheduler.formatDate(calculatedEndDate))
                endInput.setSelection(endInput.text.length)
            }
        })
        listOf(input, startInput, endInput).forEach { editText ->
            editText.imeOptions = EditorInfo.IME_ACTION_DONE
            editText.setOnEditorActionListener { view, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    hideKeyboard(view)
                    true
                } else {
                    false
                }
            }
        }

        val dialogLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 8, 36, 0)
            addView(input)
            if (includeDates) {
                addView(TextView(this@MainActivity).apply {
                    text = "평일 15일 기준 기간 동안 9시부터 19시까지 하루 6번, 2시간마다 10분씩 수집합니다. 파일럿 중에는 주말도 허용됩니다."
                    textSize = 12f
                    setPadding(0, 16, 0, 0)
                })
                addView(startInput)
                addView(endInput)
            }
        }

        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(dialogLayout)
            .setPositiveButton("시작") { _, _ ->
                val participantId = input.text.toString().trim()
                if (participantId.isEmpty()) {
                    statusText.text = "참가자 ID 필요"
                    return@setPositiveButton
                }

                val parsedStartDate = if (includeDates) {
                    CollectionScheduler.parseDate(startInput.text.toString())
                } else {
                    null
                }
                val parsedEndDate = if (includeDates) {
                    CollectionScheduler.parseDate(endInput.text.toString())
                } else {
                    null
                }
                if (includeDates && (parsedStartDate == null || parsedEndDate == null)) {
                    statusText.text = "날짜 형식은 yyyy-MM-dd 입니다."
                    return@setPositiveButton
                }

                onConfirmed(participantId, parsedStartDate, parsedEndDate)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun hideKeyboard(view: android.view.View) {
        val inputMethodManager =
            getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        inputMethodManager?.hideSoftInputFromWindow(view.windowToken, 0)
        view.clearFocus()
    }

    private fun stopExperimentSchedule() {
        CollectionScheduler.stopDailySchedule(this, "user_stop_experiment")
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
        if (::currentParticipantIdText.isInitialized) {
            currentParticipantIdText.text = participantIdDisplayText()
        }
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

    private fun participantIdDisplayText(): String {
        val participantId = CollectionScheduler.participantId(this).ifBlank { "none" }
        return "Current participant ID: $participantId"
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
            "✓ 5. 실험 시작 (예약됨)"
        } else {
            "5. 실험 시작"
        }
    }

    private fun permissionButtonText(label: String, handled: Boolean): String {
        return if (handled) "✓ $label" else "✗ $label"
    }

    private fun formatRemainingTime(remainingMs: Long): String {
        val totalMinutes = (remainingMs.coerceAtLeast(0L) + 59_999L) / 60_000L
        return if (totalMinutes <= 0L) {
            "1분 미만"
        } else {
            "${totalMinutes}분"
        }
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
            val recoveredFiles = CsvEpochWriter.finalizeStaleRawTempFiles(this)
            val recoveredStatus = CsvEpochWriter.latestCompletedStatusFor(recoveredFiles)
                ?: "다음 수집 예약됨"
            CollectionStateStore.finishCollecting(this, recoveredStatus)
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

        val expectedEndMs = CollectionStateStore.expectedEndMs(this)
        if (expectedEndMs > System.currentTimeMillis()) {
            collectionRecoveryAttempted = true
            val intent = Intent(this, SensorCollectionService::class.java).apply {
                putExtra(SensorCollectionService.EXTRA_REPEAT_AFTER_COMPLETE, true)
                putExtra(SensorCollectionService.EXTRA_RECOVERY_RESTART, true)
                putExtra(SensorCollectionService.EXTRA_RECOVERY_EXPECTED_END_MS, expectedEndMs)
                putExtra(
                    SensorCollectionService.EXTRA_PARTICIPANT_ID,
                    CollectionScheduler.participantId(this@MainActivity)
                )
            }
            ContextCompat.startForegroundService(this, intent)
            return
        }

        collectionRecoveryAttempted = true
        recoverOrStopStaleCollection()
    }

    private fun recoverAndUploadPendingFilesIfNeeded() {
        if (CollectionStateStore.isCollecting(this)) return

        val recoveredFiles = CsvEpochWriter.finalizeStaleRawTempFiles(this)
        val recoveredStatus = CsvEpochWriter.latestCompletedStatusFor(recoveredFiles)
        val currentStatus = CollectionStateStore.statusText(this)
        val completedStatus = if (isSavingStatus(currentStatus)) {
            recoveredStatus ?: CsvEpochWriter.latestCompletedStatus(this)
        } else {
            recoveredStatus
        }
        completedStatus?.let { status ->
            CollectionStateStore.setStatus(this, status)
            statusText.text = currentDisplayStatus()
        }
        PendingUploadScheduler.scheduleIfPending(this)
    }

    private fun isSavingStatus(status: String): Boolean {
        return status == "저장 처리 중" || status == "저장 재시도 중"
    }
}


