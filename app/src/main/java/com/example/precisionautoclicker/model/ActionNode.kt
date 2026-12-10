package com.example.precisionautoclicker.model

import android.graphics.Color
import kotlinx.serialization.Serializable

@Serializable
data class ActionNode(
    val id: Long,
    val orderIndex: Int,
    val isDrag: Boolean = false,
    val isWatchOnly: Boolean = false,
    val startX: Float,
    val startY: Float,
    val endX: Float = startX,
    val endY: Float = startY,
    val holdDurationMs: Long = 50L,
    val holdRandomMs: Long = 0L,
    val nextDelayMs: Long = 200L,
    val nextDelayRandomMs: Long = 0L,
    val randomXRangePx: Int = 10,
    val randomYRangePx: Int = 10,
    val repeatCount: Int = 1,
    val triggerProbabilityPct: Int = 100,
    val retryOnCancel: Boolean = true,
    val markerSizeDp: Int = 44
)

@Serializable
enum class WatchMode {
    ON_CHANGE,
    ON_MATCH,
    NUMBER_TIMER
}

enum class NumberMatchMode {
    EQUALS,
    LTE
}

data class NumberActionRule(
    val targetValue: Int,
    val matchMode: NumberMatchMode = NumberMatchMode.EQUALS,
    val actionNodeOrder: Int
)

@Serializable
data class PixelWatchRule(
    val id: Long = 1L,
    val orderIndex: Int = 1,
    val watchX: Float,
    val watchY: Float,
    val mode: WatchMode = WatchMode.ON_CHANGE,
    val targetColor: Int = Color.RED,
    val colorTolerance: Int = 35,
    val targetNodeOrder: Int = 1,
    val watchCycles: Int = 1,
    val rectWidth: Int = 200,
    val rectHeight: Int = 70,
    val numberRulesText: String = "2=1, 1=2, 0=3",
    val skipOcrIfUnchanged: Boolean = true,
    // 기본 감시 주기를 1000ms(1초)로 설정해 발열 및 프레임 드랍 최소화
    val checkIntervalMs: Long = 1000L,
    val cooldownAfterTriggerMs: Long = 1500L,
    val vibrateOnTrigger: Boolean = true
)

@Serializable
data class ExecutionConfig(
    val globalCycles: Int = 0,
    val minSafeCooldownMs: Long = 12L,
    val pauseOnExternalTouch: Boolean = true,
    val externalTouchResumeDelayMs: Long = 1500L,
    val antiDetectionEnabled: Boolean = true
)

@Serializable
data class SavedPreset(
    val name: String,
    val nodes: List<ActionNode>,
    val config: ExecutionConfig,
    val watchRule: PixelWatchRule? = null,
    val watchRules: List<PixelWatchRule> = emptyList(),
    val updatedAtMs: Long = System.currentTimeMillis()
)
