package com.example.precisionautoclicker.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.example.precisionautoclicker.model.ActionNode
import com.example.precisionautoclicker.model.PixelWatchRule
import com.example.precisionautoclicker.model.WatchMode
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * 드래그 화살표, 각 노드의 대비색 랜덤 범위, 그리고 여러 숫자/타이머 OCR 사각형 범위를 화면 위에 표시하는 오버레이 뷰.
 * 항상 FLAG_NOT_TOUCHABLE 상태로 동작하여 터치를 방해하지 않습니다.
 */
class DragLineOverlayView(context: Context) : View(context) {

    private var allNodes: List<ActionNode> = emptyList()
    private var antiDetectEnabled: Boolean = true
    private var watchRules: List<PixelWatchRule> = emptyList()

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2563EB")
        strokeWidth = 6f
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(16f, 10f), 0f)
    }

    private val watchLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#7C3AED")
        strokeWidth = 6f
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(16f, 10f), 0f)
    }

    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2563EB")
        strokeWidth = 6f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val rangeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 4f
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(10f, 6f), 0f)
    }

    private val rangeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val ocrRectStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22D3EE")
        strokeWidth = 5f
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(14f, 8f), 0f)
    }

    private val ocrRectFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(36, 34, 211, 238)
        style = Paint.Style.FILL
    }

    fun updateNodes(
        nodes: List<ActionNode>,
        antiDetectionEnabled: Boolean = true,
        currentWatchRules: List<PixelWatchRule> = emptyList()
    ) {
        allNodes = nodes.toList()
        antiDetectEnabled = antiDetectionEnabled
        watchRules = currentWatchRules.toList()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (node in allNodes) {
            if (node.isDrag) {
                val sx = node.startX
                val sy = node.startY
                val ex = node.endX
                val ey = node.endY
                val lp = if (node.isWatchOnly) watchLinePaint else linePaint
                arrowPaint.color = lp.color
                canvas.drawLine(sx, sy, ex, ey, lp)
                drawArrowHead(canvas, sx, sy, ex, ey)
            }

            if (antiDetectEnabled && (node.randomXRangePx > 0 || node.randomYRangePx > 0)) {
                val contrastColor = when {
                    node.isWatchOnly -> Color.parseColor("#A3E635")
                    node.isDrag -> Color.parseColor("#FACC15")
                    else -> Color.parseColor("#FF6D00")
                }
                drawRandomBox(canvas, node.startX, node.startY, node.randomXRangePx, node.randomYRangePx, contrastColor)
                if (node.isDrag) {
                    drawRandomBox(canvas, node.endX, node.endY, node.randomXRangePx, node.randomYRangePx, contrastColor)
                }
            }
        }

        for (rule in watchRules) {
            if (rule.mode == WatchMode.NUMBER_TIMER) {
                val halfW = rule.rectWidth / 2f
                val halfH = rule.rectHeight / 2f
                val rect = RectF(
                    rule.watchX - halfW,
                    rule.watchY - halfH,
                    rule.watchX + halfW,
                    rule.watchY + halfH
                )
                canvas.drawRect(rect, ocrRectFillPaint)
                canvas.drawRect(rect, ocrRectStrokePaint)
            }
        }
    }

    private fun drawRandomBox(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        rx: Int,
        ry: Int,
        strokeColor: Int
    ) {
        val rect = RectF(cx - rx, cy - ry, cx + rx, cy + ry)
        rangeFillPaint.color = Color.argb(
            48,
            Color.red(strokeColor),
            Color.green(strokeColor),
            Color.blue(strokeColor)
        )
        rangeStrokePaint.color = strokeColor
        canvas.drawRect(rect, rangeFillPaint)
        canvas.drawRect(rect, rangeStrokePaint)
    }

    private fun drawArrowHead(canvas: Canvas, sx: Float, sy: Float, ex: Float, ey: Float) {
        val angle = atan2((ey - sy).toDouble(), (ex - sx).toDouble())
        val arrowLen = 26f
        val rad = Math.toRadians(30.0)
        val x1 = ex - arrowLen * cos(angle - rad).toFloat()
        val y1 = ey - arrowLen * sin(angle - rad).toFloat()
        val x2 = ex - arrowLen * cos(angle + rad).toFloat()
        val y2 = ey - arrowLen * sin(angle + rad).toFloat()
        canvas.drawLine(ex, ey, x1, y1, arrowPaint)
        canvas.drawLine(ex, ey, x2, y2, arrowPaint)
    }
}
