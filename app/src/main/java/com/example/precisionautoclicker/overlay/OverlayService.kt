package com.example.precisionautoclicker.overlay

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import com.example.precisionautoclicker.R
import com.example.precisionautoclicker.data.PresetRepository
import com.example.precisionautoclicker.engine.PixelWatchEngine
import com.example.precisionautoclicker.engine.ScreenCaptureManager
import com.example.precisionautoclicker.engine.SequenceExecutionEngine
import com.example.precisionautoclicker.model.ActionNode
import com.example.precisionautoclicker.model.ExecutionConfig
import com.example.precisionautoclicker.model.PixelWatchRule
import com.example.precisionautoclicker.model.WatchMode
import com.example.precisionautoclicker.service.AutoClickAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

class OverlayService : Service() {

    companion object {
        const val EXTRA_GLOBAL_CYCLES = "extra_global_cycles"
        const val EXTRA_MIN_COOLDOWN_MS = "extra_min_cooldown_ms"
        const val EXTRA_PAUSE_ON_EXT_TOUCH = "extra_pause_on_ext_touch"
        const val EXTRA_EXT_RESUME_DELAY_MS = "extra_ext_resume_delay_ms"
        const val EXTRA_ANTI_DETECTION = "extra_anti_detection"
        const val EXTRA_PROJECTION_RESULT_CODE = "extra_projection_result_code"
        const val EXTRA_PROJECTION_DATA = "extra_projection_data"
        private const val CHANNEL_ID = "auto_clicker_overlay_channel"
        private const val NOTIF_ID = 1001
    }

    private lateinit var windowManager: WindowManager
    private lateinit var engine: SequenceExecutionEngine
    private lateinit var captureManager: ScreenCaptureManager
    private lateinit var watchEngine: PixelWatchEngine
    private lateinit var presetRepo: PresetRepository
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var controlBarView: View? = null
    private var dragLineView: DragLineOverlayView? = null
    private var dragLineAttached = false

    private val nodes = mutableListOf<ActionNode>()
    private val markerViews = mutableMapOf<Long, MutableList<Pair<View, WindowManager.LayoutParams>>>()
    private var nextNodeId = 1L

    private val watchRules = mutableListOf<PixelWatchRule>()
    private val watchMarkerViews = mutableMapOf<Long, Pair<View, WindowManager.LayoutParams>>()
    private var nextWatchId = 1L

    private var executionConfig = ExecutionConfig()
    private var isRunning = false
    private var isWatchRunning = false
    private var isMarkersHidden = false
    private var isPickingColor = false

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF && (isRunning || isWatchRunning)) {
                val btnPlayStop = controlBarView?.findViewById<Button>(R.id.btnPlayStop)
                stopAllExecution(btnPlayStop)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        engine = SequenceExecutionEngine(this)
        captureManager = ScreenCaptureManager(this)
        watchEngine = PixelWatchEngine(this, captureManager)
        presetRepo = PresetRepository(this)
        startForegroundCompat(withMediaProjection = false)
        setupControlBar()
        observeEngineStatus()
        registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.let {
            executionConfig = ExecutionConfig(
                globalCycles = it.getIntExtra(EXTRA_GLOBAL_CYCLES, 0).coerceAtLeast(0),
                minSafeCooldownMs = it.getLongExtra(EXTRA_MIN_COOLDOWN_MS, 12L).coerceAtLeast(0L),
                pauseOnExternalTouch = it.getBooleanExtra(EXTRA_PAUSE_ON_EXT_TOUCH, true),
                externalTouchResumeDelayMs = it.getLongExtra(EXTRA_EXT_RESUME_DELAY_MS, 1500L).coerceAtLeast(200L),
                antiDetectionEnabled = it.getBooleanExtra(EXTRA_ANTI_DETECTION, true)
            )
            refreshAntiDetectButton()
            dragLineView?.updateNodes(nodes, executionConfig.antiDetectionEnabled, watchRules)

            val resultCode = it.getIntExtra(EXTRA_PROJECTION_RESULT_CODE, Activity.RESULT_CANCELED)
            @Suppress("DEPRECATION")
            val data: Intent? = it.getParcelableExtra(EXTRA_PROJECTION_DATA)
            if (resultCode == Activity.RESULT_OK && data != null) {
                startForegroundCompat(withMediaProjection = true)
                captureManager.startProjection(resultCode, data)
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun refreshAntiDetectButton() {
        val btn = controlBarView?.findViewById<Button>(R.id.btnAntiDetectToggle) ?: return
        btn.text = if (executionConfig.antiDetectionEnabled) "방지:ON" else "방지:OFF"
    }

    private fun observeEngineStatus() {
        uiScope.launch {
            engine.status.collect { st ->
                val tvState = controlBarView?.findViewById<TextView>(R.id.tvEngineState) ?: return@collect
                tvState.text = when {
                    st.isRunning && st.isPausedByExternalTouch -> "외부터치 정지"
                    st.isRunning && isWatchRunning -> "일반+감시"
                    st.isRunning -> "실행 #${st.currentNodeOrder}"
                    isWatchRunning -> "감시 중"
                    else -> "대기"
                }
            }
        }
    }

    private fun startForegroundCompat(withMediaProjection: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "오토마우스 플로팅 제어",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notif = builder
            .setContentTitle("정밀 오토마우스 실행 중")
            .setContentText("플로팅 제어가 활성화되어 있습니다.")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val type = if (withMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            startForeground(NOTIF_ID, notif, type)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun overlayWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun syncDragLineOverlay(bringToFront: Boolean = false) {
        val hasTimerRect = watchRules.any { it.mode == WatchMode.NUMBER_TIMER }
        val shouldShow = !isRunning && !isMarkersHidden && !isPickingColor && (nodes.isNotEmpty() || hasTimerRect)
        if (shouldShow) {
            if (bringToFront && dragLineAttached) {
                dragLineView?.let { runCatching { windowManager.removeView(it) } }
                dragLineAttached = false
            }
            if (!dragLineAttached) {
                val view = dragLineView ?: DragLineOverlayView(this).also { dragLineView = it }
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    overlayWindowType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                )
                runCatching {
                    windowManager.addView(view, params)
                    dragLineAttached = true
                }
            }
            dragLineView?.updateNodes(nodes, executionConfig.antiDetectionEnabled, watchRules)
        } else {
            if (dragLineAttached) {
                dragLineView?.let { runCatching { windowManager.removeView(it) } }
                dragLineAttached = false
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControlBar() {
        val view = LayoutInflater.from(this).inflate(R.layout.overlay_control_bar, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 220
        }

        val btnPlayStop = view.findViewById<Button>(R.id.btnPlayStop)
        val btnAntiDetectToggle = view.findViewById<Button>(R.id.btnAntiDetectToggle)
        val btnAddClick = view.findViewById<Button>(R.id.btnAddClick)
        val btnAddDrag = view.findViewById<Button>(R.id.btnAddDrag)
        val btnAddWatch = view.findViewById<Button>(R.id.btnAddWatch)
        val btnAddWatchClick = view.findViewById<Button>(R.id.btnAddWatchClick)
        val btnRemoveLast = view.findViewById<Button>(R.id.btnRemoveLast)
        val btnToggleHide = view.findViewById<Button>(R.id.btnToggleHide)
        val btnSavePreset = view.findViewById<Button>(R.id.btnSavePreset)
        val btnLoadPreset = view.findViewById<Button>(R.id.btnLoadPreset)
        val btnClose = view.findViewById<Button>(R.id.btnCloseOverlay)
        val dragHandle = view.findViewById<TextView>(R.id.tvDragHandle)

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        dragHandle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initX + (event.rawX - touchX).toInt()
                    params.y = initY + (event.rawY - touchY).toInt()
                    windowManager.updateViewLayout(view, params)
                    true
                }
                else -> false
            }
        }

        btnAntiDetectToggle.setOnClickListener {
            val next = !executionConfig.antiDetectionEnabled
            executionConfig = executionConfig.copy(antiDetectionEnabled = next)
            refreshAntiDetectButton()
            dragLineView?.updateNodes(nodes, next, watchRules)
            val msg = if (next) "탐지 방지 ON (랜덤·흔들림·곡선 적용)" else "탐지 방지 OFF (정확한 고정 좌표·시간)"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }

        btnAddClick.setOnClickListener {
            if (isRunning) return@setOnClickListener
            if (isMarkersHidden) toggleMarkersVisibility(btnToggleHide)
            addClickNode(isWatchOnly = false)
        }

        btnAddDrag.setOnClickListener {
            if (isRunning) return@setOnClickListener
            if (isMarkersHidden) toggleMarkersVisibility(btnToggleHide)
            addDragNode(isWatchOnly = false)
        }

        btnAddWatch.setOnClickListener {
            if (isRunning) {
                Toast.makeText(this, "실행을 먼저 정지해 주세요.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (isMarkersHidden) toggleMarkersVisibility(btnToggleHide)
            addWatchMarker()
        }

        btnAddWatchClick.setOnClickListener {
            if (isRunning) return@setOnClickListener
            if (isMarkersHidden) toggleMarkersVisibility(btnToggleHide)
            addClickNode(isWatchOnly = true)
        }

        btnRemoveLast.setOnClickListener {
            if (isRunning) return@setOnClickListener
            removeLastNodeOrWatch()
        }

        btnToggleHide.setOnClickListener {
            toggleMarkersVisibility(btnToggleHide)
        }

        btnSavePreset.setOnClickListener {
            if (isRunning) return@setOnClickListener
            showSavePresetDialog()
        }

        btnLoadPreset.setOnClickListener {
            if (isRunning) return@setOnClickListener
            showLoadPresetDialog()
        }

        btnPlayStop.setOnClickListener {
            if (!isRunning) {
                if (!AutoClickAccessibilityService.isServiceEnabled()) {
                    Toast.makeText(this, "접근성 서비스가 켜져 있지 않습니다.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (nodes.isEmpty() && watchRules.isEmpty()) {
                    Toast.makeText(this, "먼저 클릭·드래그 또는 감시 타겟을 추가해 주세요.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (watchRules.isNotEmpty() && !captureManager.isReady()) {
                    Toast.makeText(this, "메인 화면에서 '픽셀 감시(1픽셀 직접 읽기) 준비'를 체크해 주세요.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                startAllExecution(btnPlayStop)
            } else {
                stopAllExecution(btnPlayStop)
            }
        }

        btnClose.setOnClickListener {
            stopAllExecution(btnPlayStop)
            stopSelf()
        }

        windowManager.addView(view, params)
        controlBarView = view
        refreshAntiDetectButton()
    }

    private fun startAllExecution(btnPlayStop: Button) {
        val hasNormalNodes = nodes.any { !it.isWatchOnly }
        val hasWatch = watchRules.isNotEmpty()

        isRunning = true
        btnPlayStop.text = "정지"

        if (hasWatch) {
            isWatchRunning = true
            watchEngine.start(
                rulesProvider = { watchRules.toList() },
                nodesProvider = { nodes.toList() },
                configProvider = { executionConfig },
                onError = { msg ->
                    uiScope.launch {
                        Toast.makeText(this@OverlayService, msg, Toast.LENGTH_SHORT).show()
                        stopAllExecution(btnPlayStop)
                    }
                }
            )
        }

        syncMarkersAttachedState()
        syncWatchMarkersAttachedState()
        syncDragLineOverlay()

        if (hasNormalNodes) {
            engine.start(
                nodesProvider = { nodes.toList() },
                configProvider = { executionConfig },
                onFinished = {
                    if (!isWatchRunning) {
                        isRunning = false
                        btnPlayStop.text = "실행"
                        syncMarkersAttachedState()
                        syncWatchMarkersAttachedState()
                        syncDragLineOverlay(bringToFront = true)
                    }
                }
            )
        } else {
            controlBarView?.findViewById<TextView>(R.id.tvEngineState)?.text = "감시 중"
        }
    }

    private fun stopAllExecution(btnPlayStop: Button?) {
        engine.stop()
        watchEngine.stop()
        isRunning = false
        isWatchRunning = false
        btnPlayStop?.text = "실행"
        syncMarkersAttachedState()
        syncWatchMarkersAttachedState()
        syncDragLineOverlay(bringToFront = true)
        controlBarView?.findViewById<TextView>(R.id.tvEngineState)?.text = "대기"
    }

    private fun toggleMarkersVisibility(btnToggleHide: Button) {
        isMarkersHidden = !isMarkersHidden
        btnToggleHide.text = if (isMarkersHidden) "보이기" else "숨기기"
        syncMarkersAttachedState()
        syncWatchMarkersAttachedState()
        syncDragLineOverlay(bringToFront = true)
    }

    private fun syncMarkersAttachedState() {
        val shouldDetach = isRunning || isMarkersHidden || isPickingColor
        if (shouldDetach) {
            markerViews.keys.toList().forEach { removeNodeMarkers(it) }
        } else {
            nodes.forEach { renderNodeMarkers(it) }
        }
    }

    private fun syncWatchMarkersAttachedState() {
        val shouldDetach = isRunning || isWatchRunning || isMarkersHidden || isPickingColor
        if (shouldDetach) {
            watchMarkerViews.keys.toList().forEach { removeWatchMarkerView(it) }
        } else {
            watchRules.forEach { renderWatchMarker(it) }
        }
    }

    private fun addWatchMarker() {
        val (w, h) = getScreenCenter()
        val id = nextWatchId++
        val order = (watchRules.maxOfOrNull { it.orderIndex } ?: 0) + 1
        val offset = ((order - 1) % 4) * 70f
        val newRule = PixelWatchRule(
            id = id,
            orderIndex = order,
            watchX = w,
            watchY = (h - 140f + offset).coerceAtLeast(120f),
            targetNodeOrder = nodes.firstOrNull { !it.isWatchOnly }?.orderIndex ?: 1
        )
        watchRules.add(newRule)
        renderWatchMarker(newRule)
        syncDragLineOverlay(bringToFront = true)
        Toast.makeText(this, "감시$order 추가됨. 짧게 눌러 색상/숫자 타이머를 설정하세요.", Toast.LENGTH_SHORT).show()
    }

    private fun renderWatchMarker(rule: PixelWatchRule) {
        removeWatchMarkerView(rule.id)
        if (isRunning || isWatchRunning || isMarkersHidden || isPickingColor) return

        watchMarkerViews[rule.id] = createMarkerView(
            label = "감시${rule.orderIndex}",
            colorHex = "#D97706",
            sizeDp = 44,
            xPx = rule.watchX,
            yPx = rule.watchY,
            onMoved = { nx, ny ->
                updateWatchRule(rule.id) { it.copy(watchX = nx, watchY = ny) }
                dragLineView?.updateNodes(nodes, executionConfig.antiDetectionEnabled, watchRules)
            },
            onTapped = { openWatchConfig(rule.id) }
        )
    }

    private fun removeWatchMarkerView(watchId: Long) {
        watchMarkerViews.remove(watchId)?.let { (v, _) -> runCatching { windowManager.removeView(v) } }
    }

    private fun updateWatchRule(watchId: Long, transform: (PixelWatchRule) -> PixelWatchRule) {
        val idx = watchRules.indexOfFirst { it.id == watchId }
        if (idx >= 0) {
            watchRules[idx] = transform(watchRules[idx])
        }
    }

    private fun openWatchConfig(watchId: Long) {
        val current = watchRules.find { it.id == watchId } ?: return
        WatchConfigDialog.show(
            context = this,
            rule = current,
            captureManager = captureManager,
            onBeforePickColor = {
                isPickingColor = true
                syncMarkersAttachedState()
                syncWatchMarkersAttachedState()
                syncDragLineOverlay()
            },
            onAfterPickColor = {
                isPickingColor = false
                syncMarkersAttachedState()
                syncWatchMarkersAttachedState()
                syncDragLineOverlay(bringToFront = true)
            },
            onSave = { updated ->
                updateWatchRule(watchId) { updated }
                renderWatchMarker(updated)
                syncDragLineOverlay(bringToFront = true)
            },
            onDelete = {
                watchRules.removeAll { it.id == watchId }
                removeWatchMarkerView(watchId)
                syncDragLineOverlay(bringToFront = true)
            }
        )
    }

    private fun removeLastNodeOrWatch() {
        when {
            nodes.isNotEmpty() -> {
                val last = nodes.removeAt(nodes.lastIndex)
                removeNodeMarkers(last.id)
                syncDragLineOverlay(bringToFront = true)
            }
            watchRules.isNotEmpty() -> {
                val lastW = watchRules.removeAt(watchRules.lastIndex)
                removeWatchMarkerView(lastW.id)
                syncDragLineOverlay(bringToFront = true)
            }
            else -> {
                Toast.makeText(this, "제거할 타겟이 없습니다.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showSavePresetDialog() {
        if (nodes.isEmpty() && watchRules.isEmpty()) {
            Toast.makeText(this, "저장할 타겟 노드가 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this).apply {
            hint = "예: 보스 대기 매크로"
        }
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
            .setTitle("프리셋 저장")
            .setView(input)
            .setPositiveButton("저장") { _, _ ->
                val name = input.text.toString()
                presetRepo.savePreset(name, nodes.toList(), executionConfig, watchRules.toList())
                Toast.makeText(this, "프리셋이 저장되었습니다.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("취소", null)
            .create()
        dialog.window?.setType(overlayWindowType())
        dialog.show()
    }

    private fun showLoadPresetDialog() {
        val presets = presetRepo.getAllPresets()
        if (presets.isEmpty()) {
            Toast.makeText(this, "저장된 프리셋이 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        val names = presets.map { "${it.name} (${it.nodes.size}개 노드)" }.toTypedArray()
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
            .setTitle("프리셋 불러오기")
            .setItems(names) { _, which ->
                val selected = presets[which]
                val loadedWatches = selected.watchRules.ifEmpty { listOfNotNull(selected.watchRule) }
                applyLoadedPreset(selected.nodes, selected.config, loadedWatches)
                Toast.makeText(this, "'${selected.name}' 불러옴", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("닫기", null)
            .create()
        dialog.window?.setType(overlayWindowType())
        dialog.show()
    }

    private fun applyLoadedPreset(
        loadedNodes: List<ActionNode>,
        loadedConfig: ExecutionConfig,
        loadedWatchRules: List<PixelWatchRule>
    ) {
        markerViews.keys.toList().forEach { removeNodeMarkers(it) }
        nodes.clear()
        nodes.addAll(loadedNodes)
        nextNodeId = (loadedNodes.maxOfOrNull { it.id } ?: 0L) + 1L

        watchMarkerViews.keys.toList().forEach { removeWatchMarkerView(it) }
        watchRules.clear()
        watchRules.addAll(loadedWatchRules)
        nextWatchId = (loadedWatchRules.maxOfOrNull { it.id } ?: 0L) + 1L

        executionConfig = loadedConfig
        refreshAntiDetectButton()
        syncMarkersAttachedState()
        syncWatchMarkersAttachedState()
        syncDragLineOverlay(bringToFront = true)
    }

    private fun nextOrderFor(isWatchOnly: Boolean): Int {
        return (nodes.filter { it.isWatchOnly == isWatchOnly }.maxOfOrNull { it.orderIndex } ?: 0) + 1
    }

    private fun addClickNode(isWatchOnly: Boolean) {
        val (w, h) = getScreenCenter()
        val id = nextNodeId++
        val order = nextOrderFor(isWatchOnly)
        val node = ActionNode(
            id = id,
            orderIndex = order,
            isDrag = false,
            isWatchOnly = isWatchOnly,
            startX = w,
            startY = if (isWatchOnly) (h + 120f) else h
        )
        nodes.add(node)
        renderNodeMarkers(node)
        syncDragLineOverlay(bringToFront = true)
    }

    private fun addDragNode(isWatchOnly: Boolean) {
        val (w, h) = getScreenCenter()
        val id = nextNodeId++
        val order = nextOrderFor(isWatchOnly)
        val node = ActionNode(
            id = id,
            orderIndex = order,
            isDrag = true,
            isWatchOnly = isWatchOnly,
            startX = (w - 150f).coerceAtLeast(100f),
            startY = h,
            endX = w + 150f,
            endY = h,
            holdDurationMs = 350L
        )
        nodes.add(node)
        renderNodeMarkers(node)
        syncDragLineOverlay(bringToFront = true)
    }

    private fun renderNodeMarkers(node: ActionNode) {
        removeNodeMarkers(node.id)
        if (isRunning || isMarkersHidden || isPickingColor) return

        val created = mutableListOf<Pair<View, WindowManager.LayoutParams>>()
        val prefix = if (node.isWatchOnly) "감" else ""

        if (!node.isDrag) {
            created.add(
                createMarkerView(
                    label = "$prefix${node.orderIndex}",
                    colorHex = if (node.isWatchOnly) "#7C3AED" else "#0D9488",
                    sizeDp = node.markerSizeDp,
                    xPx = node.startX,
                    yPx = node.startY,
                    onMoved = { nx, ny ->
                        updateNode(node.id) { it.copy(startX = nx, startY = ny) }
                        dragLineView?.updateNodes(nodes, executionConfig.antiDetectionEnabled, watchRules)
                    },
                    onTapped = { openConfigFor(node.id) }
                )
            )
        } else {
            created.add(
                createMarkerView(
                    label = "$prefix${node.orderIndex}A",
                    colorHex = if (node.isWatchOnly) "#7C3AED" else "#2563EB",
                    sizeDp = node.markerSizeDp,
                    xPx = node.startX,
                    yPx = node.startY,
                    onMoved = { nx, ny ->
                        updateNode(node.id) { it.copy(startX = nx, startY = ny) }
                        dragLineView?.updateNodes(nodes, executionConfig.antiDetectionEnabled, watchRules)
                    },
                    onTapped = { openConfigFor(node.id) }
                )
            )
            created.add(
                createMarkerView(
                    label = "$prefix${node.orderIndex}B",
                    colorHex = if (node.isWatchOnly) "#5B21B6" else "#1E3A8A",
                    sizeDp = node.markerSizeDp,
                    xPx = node.endX,
                    yPx = node.endY,
                    onMoved = { nx, ny ->
                        updateNode(node.id) { it.copy(endX = nx, endY = ny) }
                        dragLineView?.updateNodes(nodes, executionConfig.antiDetectionEnabled, watchRules)
                    },
                    onTapped = { openConfigFor(node.id) }
                )
            )
        }
        markerViews[node.id] = created
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createMarkerView(
        label: String,
        colorHex: String,
        sizeDp: Int,
        xPx: Float,
        yPx: Float,
        onMoved: (Float, Float) -> Unit,
        onTapped: () -> Unit
    ): Pair<View, WindowManager.LayoutParams> {
        val clampedDp = sizeDp.coerceIn(24, 80)
        val sizePx = (clampedDp * resources.displayMetrics.density).toInt()
        val tv = TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = (clampedDp * 0.27f).coerceIn(9f, 15f)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(colorHex))
                setStroke(4, Color.WHITE)
            }
            alpha = 0.88f
        }

        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (xPx - sizePx / 2f).toInt()
            y = (yPx - sizePx / 2f).toInt()
        }

        var initX = 0
        var initY = 0
        var downX = 0f
        var downY = 0f
        var isDragging = false
        val loc = IntArray(2)

        tv.setOnTouchListener { _, event ->
            if (isRunning) return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    downX = event.rawX
                    downY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (abs(dx) > 8 || abs(dy) > 8) {
                        isDragging = true
                    }
                    params.x = initX + dx.toInt()
                    params.y = initY + dy.toInt()
                    windowManager.updateViewLayout(tv, params)
                    tv.getLocationOnScreen(loc)
                    onMoved(loc[0] + sizePx / 2f, loc[1] + sizePx / 2f)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        onTapped()
                    } else {
                        tv.getLocationOnScreen(loc)
                        onMoved(loc[0] + sizePx / 2f, loc[1] + sizePx / 2f)
                    }
                    true
                }
                else -> false
            }
        }

        windowManager.addView(tv, params)
        tv.post {
            tv.getLocationOnScreen(loc)
            if (loc[0] != 0 || loc[1] != 0) {
                onMoved(loc[0] + sizePx / 2f, loc[1] + sizePx / 2f)
            }
        }
        return tv to params
    }

    private fun openConfigFor(nodeId: Long) {
        val current = nodes.find { it.id == nodeId } ?: return
        NodeConfigDialog.show(
            context = this,
            node = current,
            onSave = { updated ->
                updateNode(nodeId) { updated }
                renderNodeMarkers(updated)
                syncDragLineOverlay(bringToFront = true)
            },
            onDelete = { toDelete ->
                nodes.removeAll { it.id == toDelete.id }
                removeNodeMarkers(toDelete.id)
                syncDragLineOverlay(bringToFront = true)
            }
        )
    }

    private fun updateNode(nodeId: Long, transform: (ActionNode) -> ActionNode) {
        val idx = nodes.indexOfFirst { it.id == nodeId }
        if (idx >= 0) {
            nodes[idx] = transform(nodes[idx])
        }
    }

    private fun removeNodeMarkers(nodeId: Long) {
        markerViews.remove(nodeId)?.forEach { (v, _) ->
            runCatching { windowManager.removeView(v) }
        }
    }

    private fun getScreenCenter(): Pair<Float, Float> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(dm)
        return dm.widthPixels / 2f to dm.heightPixels / 2f
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenOffReceiver) }
        engine.stop()
        watchEngine.stop()
        captureManager.stopProjection()
        uiScope.cancel()
        if (dragLineAttached) {
            dragLineView?.let { runCatching { windowManager.removeView(it) } }
            dragLineAttached = false
        }
        controlBarView?.let { runCatching { windowManager.removeView(it) } }
        watchMarkerViews.keys.toList().forEach { removeWatchMarkerView(it) }
        markerViews.keys.toList().forEach { removeNodeMarkers(it) }
        super.onDestroy()
    }
}
