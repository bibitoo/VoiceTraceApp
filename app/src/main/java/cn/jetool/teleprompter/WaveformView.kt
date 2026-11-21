package cn.jetool.teleprompter

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * 极简波形视图：
 * - 录音中：[push] 实时电平（竖条滚动）
 * - 分析后：[setSamples] 展示服务端返回的波形（-1..1 折线）
 */
class WaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFD97757.toInt()
        strokeWidth = 2f
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE8946F.toInt()
        strokeWidth = 1.5f
        style = Paint.Style.STROKE
    }
    private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF2C313A.toInt()
        strokeWidth = 1f
    }

    private var mode: Int = MODE_LEVEL
    private val levels = FloatArray(120) { 0f }
    private var levelIndex = 0
    private var samples: FloatArray = FloatArray(0)

    fun push(level: Float) {
        mode = MODE_LEVEL
        levels[levelIndex] = level.coerceIn(0f, 1f)
        levelIndex = (levelIndex + 1) % levels.size
        invalidate()
    }

    fun setSamples(values: FloatArray) {
        mode = MODE_SAMPLES
        samples = values
        invalidate()
    }

    fun reset() {
        mode = MODE_LEVEL
        levels.fill(0f)
        levelIndex = 0
        samples = FloatArray(0)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val mid = h / 2f
        canvas.drawLine(0f, mid, w, mid, centerPaint)

        if (mode == MODE_SAMPLES && samples.isNotEmpty()) {
            val step = w / (samples.size - 1).coerceAtLeast(1)
            var prevX = 0f
            var prevY = mid - samples[0] * (mid - 4f)
            for (i in 1 until samples.size) {
                val x = i * step
                val y = mid - samples[i] * (mid - 4f)
                canvas.drawLine(prevX, prevY, x, y, linePaint)
                prevX = x
                prevY = y
            }
            return
        }

        val barWidth = w / levels.size
        for (i in 0 until levels.size) {
            val idx = (levelIndex + i) % levels.size
            val level = levels[idx]
            val half = level * (mid - 2f)
            if (half < 1f) continue
            val x = i * barWidth + barWidth / 2f
            canvas.drawLine(x, mid - half, x, mid + half, barPaint)
        }
    }

    private companion object {
        const val MODE_LEVEL = 0
        const val MODE_SAMPLES = 1
    }
}
