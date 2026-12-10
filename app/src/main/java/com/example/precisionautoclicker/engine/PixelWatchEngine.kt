package com.example.precisionautoclicker.engine

import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.DisplayMetrics
import android.view.WindowManager
import com.example.precisionautoclicker.model.ActionNode
import com.example.precisionautoclicker.model.ExecutionConfig
import com.example.precisionautoclicker.model.NumberMatchMode
import com.example.precisionautoclicker.model.PixelWatchRule
import com.example.precisionautoclicker.model.WatchMode
import com.example.precisionautoclicker.service.AutoClickAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.sqrt

private sealed class SampledWatchData {
    data class PixelColor(val rule: PixelWatchRule, val color: Int) : SampledWatchData()
    data class OcrCrop(val rule: PixelWatchRule, val crop: CropResult) : SampledWatchData()
}

/**
 * 여러 개의 감시 영역(감시1, 감시2...)을 1프레임 캡처로 한꺼번에 읽고,
 * 변화가 있는 영역만 OCR을 돌려 렉을 최소화하며, 같은 감시 버튼(감1, 감2...)을 공유 실행하는 엔진.
 */
class PixelWatchEngine(
    private val context: Context,
    private val captureManager: ScreenCaptureManager
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var watchJob: Job? = null

    private val _isWatching = MutableStateFlow(false)
    val isWatching: StateFlow<Boolean> = _isWatching

    fun start(
        rulesProvider: () -> List<PixelWatchRule>,
        nodesProvider: () -> List<ActionNode>,
        configProvider: () -> ExecutionConfig,
        onError: (String) -> Unit
    ) {
        if (watchJob?.isActive == true) return
        val service = AutoClickAccessibilityService.instance.value ?: return
        if (!captureManager.isReady()) {
            onError("앱 메인 화면에서 '픽셀 감시(1픽셀 직접 읽기) 준비'를 체크해 주세요.")
            return
        }

        _isWatching.value = true
        watchJob = scope.launch {
            val (screenW, screenH) = getScreenSize()
            val baselineColors = mutableMapOf<Long, Int>()
            val lastTriggeredNumbers = mutableMapOf<Long, Int?>()
            val lastCropHashes = mutableMapOf<Long, Int>()
            val cooldownUntilMs = mutableMapOf<Long, Long>()

            try {
                while (isActive) {
                    val rules = rulesProvider()
                    if (rules.isEmpty()) break

                    val now = System.currentTimeMillis()
                    val activeRules = rules.filter { now >= (cooldownUntilMs[it.id] ?: 0L) }

                    if (activeRules.isNotEmpty()) {
                        val samples = captureManager.withSingleFrame { image ->
                            activeRules.mapNotNull { rule ->
                                if (rule.mode == WatchMode.NUMBER_TIMER) {
                                    captureManager.readCropFromImage(
                                        image,
                                        rule.watchX.toInt(),
                                        rule.watchY.toInt(),
                                        rule.rectWidth,
                                        rule.rectHeight
                                    )?.let { SampledWatchData.OcrCrop(rule, it) }
                                } else {
                                    captureManager.readPixelFromImage(
                                        image,
                                        rule.watchX.toInt(),
                                        rule.watchY.toInt()
                                    )?.let { SampledWatchData.PixelColor(rule, it) }
                                }
                            }
                        } ?: emptyList()

                        val allNodes = nodesProvider()
                        val liveConfig = configProvider()

                        for (sample in samples) {
                            if (!isActive) break
                            when (sample) {
                                is SampledWatchData.OcrCrop -> {
                                    val rule = sample.rule
                                    val crop = sample.crop
                                    val prevHash = lastCropHashes[rule.id]
                                    if (rule.skipOcrIfUnchanged && prevHash == crop.sampleHash) {
                                        // 화면 변화가 없으면 무거운 OCR 생략
                                        if (!crop.bitmap.isRecycled) crop.bitmap.recycle()
                                        continue
                                    }
                                    lastCropHashes[rule.id] = crop.sampleHash

                                    val (detectedNum, _) = try {
                                        NumberOcrHelper.recognizeNumber(crop.bitmap)
                                    } finally {
                                        if (!crop.bitmap.isRecycled) crop.bitmap.recycle()
                                    }

                                    if (detectedNum != null) {
                                        if (detectedNum != lastTriggeredNumbers[rule.id]) {
                                            val parsedRules = NumberOcrHelper.parseNumberRules(rule.numberRulesText)
                                            val matched = parsedRules.firstOrNull {
                                                it.matchMode == NumberMatchMode.EQUALS && it.targetValue == detectedNum
                                            } ?: parsedRules.firstOrNull {
                                                it.matchMode == NumberMatchMode.LTE && detectedNum <= it.targetValue
                                            }

                                            if (matched != null) {
                                                lastTriggeredNumbers[rule.id] = detectedNum
                                                if (rule.vibrateOnTrigger) triggerVibration()

                                                val targetNode = allNodes.find {
                                                    it.isWatchOnly && it.orderIndex == matched.actionNodeOrder
                                                } ?: allNodes.find { it.orderIndex == matched.actionNodeOrder }

                                                if (targetNode != null) {
                                                    executeSingleNode(service, targetNode, screenW, screenH, liveConfig)
                                                }
                                            } else {
                                                lastTriggeredNumbers[rule.id] = null
                                            }
                                        }
                                    } else {
                                        lastTriggeredNumbers[rule.id] = null
                                    }
                                }

                                is SampledWatchData.PixelColor -> {
                                    val rule = sample.rule
                                    val currentColor = sample.color
                                    var triggered = false
                                    when (rule.mode) {
                                        WatchMode.ON_CHANGE -> {
                                            val base = baselineColors[rule.id]
                                            if (base == null) {
                                                baselineColors[rule.id] = currentColor
                                            } else if (colorDistance(base, currentColor) > rule.colorTolerance) {
                                                triggered = true
                                                baselineColors.remove(rule.id)
                                            }
                                        }
                                        WatchMode.ON_MATCH -> {
                                            if (colorDistance(rule.targetColor, currentColor) <= rule.colorTolerance) {
                                                triggered = true
                                            }
                                        }
                                        WatchMode.NUMBER_TIMER -> Unit
                                    }

                                    if (triggered) {
                                        if (rule.vibrateOnTrigger) triggerVibration()
                                        val watchOnlyNodes = allNodes.filter { it.isWatchOnly }.sortedBy { it.orderIndex }
                                        val nodesToRun = if (watchOnlyNodes.isNotEmpty()) {
                                            watchOnlyNodes
                                        } else {
                                            listOfNotNull(allNodes.find { !it.isWatchOnly && it.orderIndex == rule.targetNodeOrder })
                                        }
                                        val cycles = if (watchOnlyNodes.isNotEmpty()) rule.watchCycles.coerceAtLeast(1) else 1
                                        for (c in 0 until cycles) {
                                            if (!isActive) break
                                            for (targetNode in nodesToRun) {
                                                if (!isActive) break
                                                executeSingleNode(service, targetNode, screenW, screenH, liveConfig)
                                            }
                                        }
                                        cooldownUntilMs[rule.id] =
                                            System.currentTimeMillis() + rule.cooldownAfterTriggerMs.coerceAtLeast(100L)
                                    }
                                }
                            }
                        }
                    }

                    val minInterval = rules.minOfOrNull { it.checkIntervalMs }?.coerceAtLeast(150L) ?: 500L
                    delay(minInterval)
                }
            } finally {
                _isWatching.value = false
            }
        }
    }

    private suspend fun executeSingleNode(
        service: AutoClickAccessibilityService,
        node: ActionNode,
        screenW: Int,
        screenH: Int,
        config: ExecutionConfig
    ) {
        val antiDetect = config.antiDetectionEnabled
        val repeats = node.repeatCount.coerceAtLeast(1)
        for (i in 0 until repeats) {
            if (AutoClickAccessibilityService.instance.value !== service) break
            if (GestureRandomizer.shouldTrigger(node.triggerProbabilityPct)) {
                val path = GestureRandomizer.buildStrokePath(
                    node = node,
                    screenWidth = screenW,
                    screenHeight = screenH,
                    antiDetectionEnabled = antiDetect
                )
                val holdMs = GestureRandomizer.resolveHoldDurationMs(node, antiDetect)
                service.dispatchGestureAccurate(
                    path = path,
                    durationMs = holdMs,
                    retryOnCancel = node.retryOnCancel
                )
            }
            val d = GestureRandomizer.resolveNextDelayMs(node, antiDetect)
            val waitMs = maxOf(d, config.minSafeCooldownMs)
            if (waitMs > 0L) delay(waitMs)
        }
    }

    fun stop() {
        watchJob?.cancel()
        watchJob = null
        _isWatching.value = false
    }

    private fun colorDistance(c1: Int, c2: Int): Double {
        val dr = (Color.red(c1) - Color.red(c2)).toDouble()
        val dg = (Color.green(c1) - Color.green(c2)).toDouble()
        val db = (Color.blue(c1) - Color.blue(c2)).toDouble()
        return sqrt(dr * dr + dg * dg + db * db)
    }

    private fun triggerVibration() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(
                    VibrationEffect.createOneShot(180L, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                val v = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createOneShot(180L, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v.vibrate(180L)
                }
            }
        }
    }

    private fun getScreenSize(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    }
}
