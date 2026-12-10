package com.example.precisionautoclicker.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.Executors
import kotlin.coroutines.resume

sealed class ExternalTouchSignal {
    object TouchStarted : ExternalTouchSignal()
    object TouchEnded : ExternalTouchSignal()
}

class AutoClickAccessibilityService : AccessibilityService() {

    companion object {
        private val _instance = MutableStateFlow<AutoClickAccessibilityService?>(null)
        val instance: StateFlow<AutoClickAccessibilityService?> = _instance

        private val _externalTouchEvents = MutableSharedFlow<ExternalTouchSignal>(extraBufferCapacity = 32)
        val externalTouchEvents: SharedFlow<ExternalTouchSignal> = _externalTouchEvents

        fun isServiceEnabled(): Boolean = _instance.value != null
    }

    private val gestureMutex = Mutex()
    // 픽셀 캡처 및 비트맵 처리를 메인 스레드에서 분리해 게임/UI 렉 방지
    private val screenshotExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    var isInjectingOwnGesture: Boolean = false
        private set

    @Volatile
    var lastOwnGestureEndedAtMs: Long = 0L
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        _instance.value = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        if (isInjectingOwnGesture || (System.currentTimeMillis() - lastOwnGestureEndedAtMs) < 80L) {
            return
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> {
                _externalTouchEvents.tryEmit(ExternalTouchSignal.TouchStarted)
            }
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_END -> {
                _externalTouchEvents.tryEmit(ExternalTouchSignal.TouchEnded)
            }
        }
    }

    override fun onInterrupt() {
    }

    override fun onDestroy() {
        super.onDestroy()
        screenshotExecutor.shutdownNow()
        if (_instance.value === this) {
            _instance.value = null
        }
    }

    /**
     * 백그라운드 전용 스레드(screenshotExecutor)에서 화면 캡처 및 픽셀을 읽어 UI 렉을 방지합니다.
     */
    suspend fun capturePixelColor(x: Int, y: Int): Int? =
        suspendCancellableCoroutine { cont ->
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                if (cont.isActive) cont.resume(null)
                return@suspendCancellableCoroutine
            }

            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    screenshotExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            var hwBitmap: Bitmap? = null
                            var softBitmap: Bitmap? = null
                            val buffer = screenshot.hardwareBuffer
                            try {
                                hwBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                if (hwBitmap != null) {
                                    softBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                    if (softBitmap != null) {
                                        val px = x.coerceIn(0, softBitmap.width - 1)
                                        val py = y.coerceIn(0, softBitmap.height - 1)
                                        val color = softBitmap.getPixel(px, py)
                                        if (cont.isActive) cont.resume(color)
                                        return
                                    }
                                }
                                if (cont.isActive) cont.resume(null)
                            } catch (_: Exception) {
                                if (cont.isActive) cont.resume(null)
                            } finally {
                                softBitmap?.recycle()
                                hwBitmap?.recycle()
                                buffer.close()
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }

    suspend fun dispatchGestureAccurate(
        path: Path,
        durationMs: Long,
        retryOnCancel: Boolean = true,
        maxRetries: Int = 2
    ): Boolean = gestureMutex.withLock {
        val safeDuration = durationMs.coerceIn(1L, 60_000L)
        var attempt = 0

        try {
            isInjectingOwnGesture = true
            while (attempt <= if (retryOnCancel) maxRetries else 0) {
                val dispatchedResult = executeSingleStroke(path, safeDuration)
                if (dispatchedResult) {
                    return@withLock true
                }
                attempt++
                if (attempt <= maxRetries && retryOnCancel) {
                    delay(15L)
                }
            }
            return@withLock false
        } finally {
            lastOwnGestureEndedAtMs = System.currentTimeMillis()
            isInjectingOwnGesture = false
        }
    }

    private suspend fun executeSingleStroke(path: Path, durationMs: Long): Boolean =
        suspendCancellableCoroutine { cont ->
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                if (cont.isActive) cont.resume(false)
                return@suspendCancellableCoroutine
            }

            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
            val gesture = GestureDescription.Builder()
                .addStroke(stroke)
                .build()

            val callback = object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            }

            val accepted = dispatchGesture(gesture, callback, null)
            if (!accepted && cont.isActive) {
                cont.resume(false)
            }
        }
}
