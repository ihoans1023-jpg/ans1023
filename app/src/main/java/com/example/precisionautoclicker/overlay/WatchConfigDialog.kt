package com.example.precisionautoclicker.overlay

import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import com.example.precisionautoclicker.R
import com.example.precisionautoclicker.engine.MagnifiedCapture
import com.example.precisionautoclicker.engine.NumberOcrHelper
import com.example.precisionautoclicker.engine.ScreenCaptureManager
import com.example.precisionautoclicker.model.PixelWatchRule
import com.example.precisionautoclicker.model.WatchMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

object WatchConfigDialog {

    private const val LOUPE_VIEW_RADIUS = 7

    fun show(
        context: Context,
        rule: PixelWatchRule,
        captureManager: ScreenCaptureManager,
        onBeforePickColor: () -> Unit,
        onAfterPickColor: () -> Unit,
        onSave: (PixelWatchRule) -> Unit,
        onDelete: () -> Unit
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_watch_config, null)

        val etWatchX = view.findViewById<EditText>(R.id.etWatchX)
        val etWatchY = view.findViewById<EditText>(R.id.etWatchY)
        val btnXMinus = view.findViewById<Button>(R.id.btnWatchXMinus)
        val btnXPlus = view.findViewById<Button>(R.id.btnWatchXPlus)
        val btnYMinus = view.findViewById<Button>(R.id.btnWatchYMinus)
        val btnYPlus = view.findViewById<Button>(R.id.btnWatchYPlus)

        val rgWatchMode = view.findViewById<RadioGroup>(R.id.rgWatchMode)
        val rbOnChange = view.findViewById<RadioButton>(R.id.rbOnChange)
        val rbOnMatch = view.findViewById<RadioButton>(R.id.rbOnMatch)
        val rbNumberTimer = view.findViewById<RadioButton>(R.id.rbNumberTimer)

        val ivMagnifier = view.findViewById<ImageView>(R.id.ivMagnifierPreview)
        val layoutColorSwatchRow = view.findViewById<LinearLayout>(R.id.layoutColorSwatchRow)
        val viewColorPreview = view.findViewById<View>(R.id.viewColorPreview)
        val tvColorHex = view.findViewById<TextView>(R.id.tvColorHex)
        val tvPreviewHint = view.findViewById<TextView>(R.id.tvPreviewHint)
        val btnPickColor = view.findViewById<Button>(R.id.btnPickColor)

        val layoutNumberTimerConfig = view.findViewById<LinearLayout>(R.id.layoutNumberTimerConfig)
        val layoutPixelOnlyConfig = view.findViewById<LinearLayout>(R.id.layoutPixelOnlyConfig)
        val etRectWidth = view.findViewById<EditText>(R.id.etRectWidth)
        val etRectHeight = view.findViewById<EditText>(R.id.etRectHeight)
        val etNumberRules = view.findViewById<EditText>(R.id.etNumberRules)
        val cbSkipOcr = view.findViewById<CheckBox>(R.id.cbSkipOcrIfUnchanged)
        val tvOcrTestResult = view.findViewById<TextView>(R.id.tvOcrTestResult)

        val etWatchCycles = view.findViewById<EditText>(R.id.etWatchCycles)
        val etTargetNodeOrder = view.findViewById<EditText>(R.id.etTargetNodeOrder)
        val etTolerance = view.findViewById<EditText>(R.id.etColorTolerance)
        val etInterval = view.findViewById<EditText>(R.id.etCheckIntervalMs)
        val etCooldown = view.findViewById<EditText>(R.id.etWatchCooldownMs)
        val cbVibrate = view.findViewById<CheckBox>(R.id.cbVibrateOnTrigger)

        var selectedColor = rule.targetColor
        var cachedCapture: MagnifiedCapture? = null
        var renderedPreviewBitmap: Bitmap? = null

        fun updateColorPreview(c: Int) {
            selectedColor = c
            viewColorPreview.setBackgroundColor(c)
            tvColorHex.text = String.format("#%06X", (0xFFFFFF and c))
        }

        fun syncModeVisibility() {
            val isTimer = rbNumberTimer.isChecked
            layoutNumberTimerConfig.visibility = if (isTimer) View.VISIBLE else View.GONE
            layoutPixelOnlyConfig.visibility = if (isTimer) View.GONE else View.VISIBLE
            layoutColorSwatchRow.visibility = if (isTimer) View.GONE else View.VISIBLE
            tvPreviewHint.text = if (isTimer) {
                "사각형 크기 안의 숫자를 읽어 규칙(예: 2=1, 1=2)에 따라 스킬을 실행합니다."
            } else {
                "-1/+1 버튼으로 1픽셀씩 이동하며 중앙 색상을 확인하세요."
            }
        }

        fun renderLoupeFromCache(px: Int, py: Int) {
            val cap = cachedCapture ?: return
            val srcBmp = cap.bitmap
            if (srcBmp.isRecycled) return

            val relX = px - cap.originX
            val relY = py - cap.originY
            if (relX !in 0 until srcBmp.width || relY !in 0 until srcBmp.height) return

            val outSize = 225
            val outBmp = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(outBmp)
            val cellSize = outSize / (LOUPE_VIEW_RADIUS * 2 + 1).toFloat()

            val pixelPaint = Paint().apply { isFilterBitmap = false }
            val patchSize = LOUPE_VIEW_RADIUS * 2 + 1
            val cellBmp = Bitmap.createBitmap(patchSize, patchSize, Bitmap.Config.ARGB_8888)
            for (dy in -LOUPE_VIEW_RADIUS..LOUPE_VIEW_RADIUS) {
                for (dx in -LOUPE_VIEW_RADIUS..LOUPE_VIEW_RADIUS) {
                    val sx = relX + dx
                    val sy = relY + dy
                    val col = if (sx in 0 until srcBmp.width && sy in 0 until srcBmp.height) {
                        srcBmp.getPixel(sx, sy)
                    } else {
                        Color.DKGRAY
                    }
                    cellBmp.setPixel(dx + LOUPE_VIEW_RADIUS, dy + LOUPE_VIEW_RADIUS, col)
                }
            }
            canvas.drawBitmap(
                cellBmp,
                Rect(0, 0, patchSize, patchSize),
                Rect(0, 0, outSize, outSize),
                pixelPaint
            )
            cellBmp.recycle()

            val centerStart = LOUPE_VIEW_RADIUS * cellSize
            val centerEnd = centerStart + cellSize
            val boxPaint = Paint().apply {
                style = Paint.Style.STROKE
                strokeWidth = 3f
                color = Color.WHITE
            }
            val innerBoxPaint = Paint().apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.5f
                color = Color.RED
            }
            canvas.drawRect(centerStart, centerStart, centerEnd, centerEnd, boxPaint)
            canvas.drawRect(centerStart + 2f, centerStart + 2f, centerEnd - 2f, centerEnd - 2f, innerBoxPaint)

            val prevOut = renderedPreviewBitmap
            renderedPreviewBitmap = outBmp
            ivMagnifier.setImageBitmap(outBmp)
            if (prevOut != null && !prevOut.isRecycled) prevOut.recycle()

            updateColorPreview(srcBmp.getPixel(relX, relY))
        }

        etWatchX.setText(rule.watchX.toInt().toString())
        etWatchY.setText(rule.watchY.toInt().toString())
        when (rule.mode) {
            WatchMode.ON_CHANGE -> rbOnChange.isChecked = true
            WatchMode.ON_MATCH -> rbOnMatch.isChecked = true
            WatchMode.NUMBER_TIMER -> rbNumberTimer.isChecked = true
        }
        syncModeVisibility()

        rgWatchMode.setOnCheckedChangeListener { _, _ ->
            syncModeVisibility()
        }

        updateColorPreview(selectedColor)
        etRectWidth.setText(rule.rectWidth.toString())
        etRectHeight.setText(rule.rectHeight.toString())
        etNumberRules.setText(rule.numberRulesText)
        cbSkipOcr.isChecked = rule.skipOcrIfUnchanged
        etWatchCycles.setText(rule.watchCycles.coerceAtLeast(1).toString())
        etTargetNodeOrder.setText(rule.targetNodeOrder.toString())
        etTolerance.setText(rule.colorTolerance.toString())
        etInterval.setText(rule.checkIntervalMs.toString())
        etCooldown.setText(rule.cooldownAfterTriggerMs.toString())
        cbVibrate.isChecked = rule.vibrateOnTrigger

        val dialog = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
            .setView(view)
            .setPositiveButton("저장") { _, _ ->
                val mode = when {
                    rbNumberTimer.isChecked -> WatchMode.NUMBER_TIMER
                    rbOnMatch.isChecked -> WatchMode.ON_MATCH
                    else -> WatchMode.ON_CHANGE
                }
                val updated = rule.copy(
                    watchX = (etWatchX.text.toString().toFloatOrNull() ?: rule.watchX).coerceAtLeast(1f),
                    watchY = (etWatchY.text.toString().toFloatOrNull() ?: rule.watchY).coerceAtLeast(1f),
                    mode = mode,
                    targetColor = selectedColor,
                    colorTolerance = (etTolerance.text.toString().toIntOrNull() ?: 35).coerceIn(1, 255),
                    targetNodeOrder = (etTargetNodeOrder.text.toString().toIntOrNull() ?: 1).coerceAtLeast(1),
                    watchCycles = (etWatchCycles.text.toString().toIntOrNull() ?: 1).coerceAtLeast(1),
                    rectWidth = (etRectWidth.text.toString().toIntOrNull() ?: 200).coerceIn(20, 800),
                    rectHeight = (etRectHeight.text.toString().toIntOrNull() ?: 70).coerceIn(20, 400),
                    numberRulesText = etNumberRules.text.toString(),
                    skipOcrIfUnchanged = cbSkipOcr.isChecked,
                    checkIntervalMs = (etInterval.text.toString().toLongOrNull() ?: 500L).coerceAtLeast(100L),
                    cooldownAfterTriggerMs = (etCooldown.text.toString().toLongOrNull() ?: 1500L).coerceAtLeast(100L),
                    vibrateOnTrigger = cbVibrate.isChecked
                )
                onSave(updated)
            }
            .setNeutralButton("삭제") { _, _ ->
                onDelete()
            }
            .setNegativeButton("취소", null)
            .create()

        dialog.setOnDismissListener {
            cachedCapture?.bitmap?.let { if (!it.isRecycled) it.recycle() }
            cachedCapture = null
            renderedPreviewBitmap?.let { if (!it.isRecycled) it.recycle() }
            renderedPreviewBitmap = null
        }

        fun captureAndPreview(userTriggered: Boolean) {
            if (!captureManager.isReady()) {
                Toast.makeText(context, "메인 화면에서 '픽셀 감시(1픽셀 직접 읽기) 준비'를 켜고 실행해 주세요.", Toast.LENGTH_SHORT).show()
                return
            }
            val px = etWatchX.text.toString().toIntOrNull() ?: rule.watchX.toInt()
            val py = etWatchY.text.toString().toIntOrNull() ?: rule.watchY.toInt()
            val rw = (etRectWidth.text.toString().toIntOrNull() ?: rule.rectWidth).coerceIn(20, 800)
            val rh = (etRectHeight.text.toString().toIntOrNull() ?: rule.rectHeight).coerceIn(20, 400)
            val isTimer = rbNumberTimer.isChecked

            dialog.hide()
            onBeforePickColor()
            CoroutineScope(Dispatchers.Main).launch {
                delay(180L)
                if (isTimer) {
                    val crop = captureManager.readCropBitmap(px, py, rw, rh)
                    onAfterPickColor()
                    dialog.show()
                    if (crop != null) {
                        val prevOut = renderedPreviewBitmap
                        renderedPreviewBitmap = crop
                        ivMagnifier.setImageBitmap(crop)
                        if (prevOut != null && !prevOut.isRecycled) prevOut.recycle()

                        val (num, raw) = NumberOcrHelper.recognizeNumber(crop)
                        tvOcrTestResult.text = "인식 결과: \"${raw.replace("\n", " ")}\" → 숫자: ${num ?: "없음"}"
                    } else {
                        Toast.makeText(context, "사각형 영역을 가져오지 못했습니다.", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    val cap = captureManager.readMagnifiedRegion(px, py, radiusPx = 25)
                    onAfterPickColor()
                    dialog.show()
                    if (cap != null) {
                        cachedCapture?.bitmap?.let { if (!it.isRecycled) it.recycle() }
                        cachedCapture = cap
                        renderLoupeFromCache(px, py)
                        if (userTriggered) {
                            rbOnMatch.isChecked = true
                            syncModeVisibility()
                            Toast.makeText(context, "주변 확대 및 색상 추출 완료!", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        Toast.makeText(context, "화면을 가져오지 못했습니다.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        fun nudgeCoord(edit: EditText, delta: Int) {
            val cur = edit.text.toString().toIntOrNull() ?: 1
            val next = (cur + delta).coerceAtLeast(1)
            edit.setText(next.toString())
            val px = etWatchX.text.toString().toIntOrNull() ?: rule.watchX.toInt()
            val py = etWatchY.text.toString().toIntOrNull() ?: rule.watchY.toInt()
            val cap = cachedCapture
            if (!rbNumberTimer.isChecked && cap != null &&
                (px - cap.originX) in 0 until cap.bitmap.width &&
                (py - cap.originY) in 0 until cap.bitmap.height
            ) {
                renderLoupeFromCache(px, py)
            } else if (captureManager.isReady()) {
                captureAndPreview(userTriggered = false)
            }
        }

        btnXMinus.setOnClickListener { nudgeCoord(etWatchX, -1) }
        btnXPlus.setOnClickListener { nudgeCoord(etWatchX, 1) }
        btnYMinus.setOnClickListener { nudgeCoord(etWatchY, -1) }
        btnYPlus.setOnClickListener { nudgeCoord(etWatchY, 1) }

        btnPickColor.setOnClickListener {
            captureAndPreview(userTriggered = true)
        }

        dialog.window?.setType(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
        )
        dialog.show()

        if (captureManager.isReady()) {
            captureAndPreview(userTriggered = false)
        }
    }
}
