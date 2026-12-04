package cn.jetool.teleprompter

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * 「数字人」播报形象（纯本机绘制，不依赖任何视频/模型服务）。
 *
 * 画的是一个半身主播：头、发型、五官、西装领带、耳麦，播报时口型跟着音频响度开合、
 * 眼睛会眨、身体随呼吸轻微起伏，右上角有音量条，左上角是「播报中」灯牌。
 *
 * 口型数据由 [SpeechWave] 从合成出来的 WAV 里算，[setMouth] 传 0~1 的响度即可，
 * 本 View 内部再做平滑，避免逐帧抖动。
 */
class DigitalHumanView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    // ---------------- 状态 ----------------

    /** 目标口型（0~1），由播放侧按音频响度实时写入 */
    private var mouthTarget = 0f

    /** 平滑后的口型 */
    private var mouth = 0f

    /** 音量（0~1），驱动右上角电平条；和口型分开是因为柱子反应要更"跳"一点 */
    private var level = 0f

    private var speaking = false

    /** 眨眼进度：0 = 睁眼，1 = 闭眼 */
    private var blink = 0f
    private var nextBlinkAt = 0L
    private var blinkStartAt = 0L

    private var lastFrameAt = 0L
    private val startAt = SystemClock.uptimeMillis()

    private val ticker = object : Runnable {
        override fun run() {
            step()
            invalidate()
            postOnAnimationDelayed(this, 33L) // 约 30fps，够顺滑也不费电
        }
    }

    // ---------------- 画笔 ----------------

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
    }
    private val thinTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT
    }
    private val path = Path()
    private val rect = RectF()

    private val stageRect = RectF()

    // ---------------- 调色 ----------------

    private val colorBgTop = 0xFF15112F.toInt()
    private val colorBgBottom = 0xFF2A1F55.toInt()
    private val colorSkin = 0xFFF3C9A2.toInt()
    private val colorSkinShade = 0xFFE0AE84.toInt()
    private val colorHair = 0xFF2B2118.toInt()
    private val colorHairLight = 0xFF3D2F22.toInt()
    private val colorSuit = 0xFF2B3554.toInt()
    private val colorSuitLight = 0xFF3A4569.toInt()
    private val colorShirt = 0xFFF2F3F7.toInt()
    private val colorTie = 0xFFD97757.toInt()
    private val colorLips = 0xFFC0615C.toInt()
    private val colorMouthInner = 0xFF5A2024.toInt()
    private val colorEyeWhite = 0xFFFBFBFD.toInt()
    private val colorIris = 0xFF3B2A1E.toInt()
    private val colorOnAir = 0xFFE5484D.toInt()

    fun setMouth(value: Float) {
        mouthTarget = value.coerceIn(0f, 1f)
        level = mouthTarget
    }

    fun setSpeaking(on: Boolean) {
        speaking = on
        if (!on) {
            mouthTarget = 0f
            level = 0f
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        removeCallbacks(ticker)
        post(ticker)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }

    private fun step() {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrameAt == 0L) 16f else (now - lastFrameAt).toFloat()
        lastFrameAt = now

        // 张嘴快、闭嘴稍慢，读起来更像在说话
        val k = if (mouthTarget > mouth) 0.55f else 0.30f
        mouth += (mouthTarget - mouth) * k
        level += (mouthTarget - level) * 0.45f

        // 眨眼：每 2.5~5 秒眨一次，每次 160ms
        if (blinkStartAt == 0L && now >= nextBlinkAt) {
            blinkStartAt = now
        }
        if (blinkStartAt != 0L) {
            val p = (now - blinkStartAt) / 160f
            blink = if (p >= 1f) {
                blinkStartAt = 0L
                nextBlinkAt = now + Random.nextLong(2500, 5000)
                0f
            } else if (p < 0.5f) p * 2f else (1f - p) * 2f
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val inset = dp(6f)
        stageRect.set(inset, inset, w - inset, h - inset)
        bgPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            colorBgTop, colorBgBottom, Shader.TileMode.CLAMP
        )
        glowPaint.shader = RadialGradient(
            w / 2f, h * 0.42f, min(w, h) * 0.55f,
            intArrayOf(0x33A88BFF, 0x14A88BFF, 0x00000000),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 舞台背景
        canvas.drawRoundRect(stageRect, dp(20f), dp(20f), bgPaint)
        canvas.drawRoundRect(stageRect, dp(20f), dp(20f), glowPaint)

        // 顶部聚光 + 地面光圈，营造"演播室"
        canvas.save()
        canvas.clipRect(stageRect)
        fill.style = Paint.Style.FILL
        fill.color = 0x14FFFFFF
        canvas.drawOval(
            RectF(w * 0.18f, -h * 0.22f, w * 0.82f, h * 0.34f), fill
        )
        fill.color = 0x1A7C5CFF
        canvas.drawOval(
            RectF(w * 0.12f, h * 0.82f, w * 0.88f, h * 1.06f), fill
        )
        canvas.restore()

        val t = (SystemClock.uptimeMillis() - startAt) / 1000f
        // 呼吸起伏：说话时略快一点
        val bob = sin(t * if (speaking) 1.9f else 1.2f) * dp(1.6f)
        val sway = sin(t * 0.8f) * dp(1.2f)

        drawFigure(canvas, w, h, bob, sway)
        drawHud(canvas, w, h)
    }

    // ---------------- 人物 ----------------

    private fun drawFigure(canvas: Canvas, w: Float, h: Float, bob: Float, sway: Float) {
        val cx = w / 2f + sway * 0.4f
        val headR = min(w * 0.152f, h * 0.185f)
        val headCy = h * 0.40f + bob
        val faceCx = cx

        val shoulderY = headCy + headR * 1.62f
        val bodyW = min(w * 0.72f, headR * 4.5f)

        // ---- 躯干（西装）----
        rect.set(cx - bodyW / 2f, shoulderY, cx + bodyW / 2f, h + dp(10f))
        fill.style = Paint.Style.FILL
        fill.shader = null
        fill.color = colorSuit
        canvas.drawRoundRect(rect, bodyW * 0.26f, bodyW * 0.26f, fill)

        // 肩线高光
        fill.color = colorSuitLight
        rect.set(cx - bodyW * 0.5f + dp(2f), shoulderY + dp(1f), cx + bodyW * 0.5f - dp(2f), shoulderY + dp(16f))
        canvas.drawRoundRect(rect, dp(10f), dp(10f), fill)

        // ---- 衬衫 V 领 ----
        path.reset()
        val collarW = headR * 0.92f
        path.moveTo(faceCx - collarW, shoulderY - dp(3f))
        path.lineTo(faceCx, shoulderY + headR * 1.25f)
        path.lineTo(faceCx + collarW, shoulderY - dp(3f))
        path.close()
        fill.color = colorShirt
        canvas.drawPath(path, fill)

        // 领带
        path.reset()
        val tieTopY = shoulderY + dp(4f)
        path.moveTo(faceCx - headR * 0.16f, tieTopY)
        path.lineTo(faceCx + headR * 0.16f, tieTopY)
        path.lineTo(faceCx + headR * 0.24f, tieTopY + headR * 1.15f)
        path.lineTo(faceCx, tieTopY + headR * 1.45f)
        path.lineTo(faceCx - headR * 0.24f, tieTopY + headR * 1.15f)
        path.close()
        fill.color = colorTie
        canvas.drawPath(path, fill)

        // 西装翻领（两条斜线压住衬衫边）
        stroke.color = 0xFF1E2742.toInt()
        stroke.strokeWidth = dp(2.2f)
        canvas.drawLine(
            faceCx - collarW, shoulderY - dp(3f),
            faceCx - collarW * 1.35f, shoulderY + headR * 1.7f, stroke
        )
        canvas.drawLine(
            faceCx + collarW, shoulderY - dp(3f),
            faceCx + collarW * 1.35f, shoulderY + headR * 1.7f, stroke
        )

        // ---- 脖子 ----
        rect.set(faceCx - headR * 0.34f, headCy + headR * 0.85f, faceCx + headR * 0.34f, shoulderY + dp(2f))
        fill.color = colorSkinShade
        canvas.drawRoundRect(rect, headR * 0.2f, headR * 0.2f, fill)

        // ---- 头发（后层）----
        fill.color = colorHair
        canvas.drawCircle(faceCx, headCy - headR * 0.06f, headR * 1.06f, fill)

        // ---- 耳朵 ----
        fill.color = colorSkinShade
        canvas.drawCircle(faceCx - headR * 0.97f, headCy + headR * 0.16f, headR * 0.17f, fill)
        canvas.drawCircle(faceCx + headR * 0.97f, headCy + headR * 0.16f, headR * 0.17f, fill)

        // ---- 脸 ----
        rect.set(
            faceCx - headR * 0.92f, headCy - headR * 0.95f,
            faceCx + headR * 0.92f, headCy + headR * 1.08f
        )
        fill.color = colorSkin
        canvas.drawRoundRect(rect, headR * 0.62f, headR * 0.72f, fill)

        // 脸颊的红润
        fill.color = 0x22D97757
        canvas.drawCircle(faceCx - headR * 0.55f, headCy + headR * 0.36f, headR * 0.22f, fill)
        canvas.drawCircle(faceCx + headR * 0.55f, headCy + headR * 0.36f, headR * 0.22f, fill)

        // ---- 刘海 / 发型 ----
        path.reset()
        path.moveTo(faceCx - headR * 0.98f, headCy - headR * 0.12f)
        path.cubicTo(
            faceCx - headR * 0.95f, headCy - headR * 1.08f,
            faceCx + headR * 0.55f, headCy - headR * 1.20f,
            faceCx + headR * 0.98f, headCy - headR * 0.30f
        )
        path.cubicTo(
            faceCx + headR * 0.72f, headCy - headR * 0.86f,
            faceCx + headR * 0.18f, headCy - headR * 0.72f,
            faceCx - headR * 0.06f, headCy - headR * 0.44f
        )
        path.cubicTo(
            faceCx - headR * 0.30f, headCy - headR * 0.78f,
            faceCx - headR * 0.72f, headCy - headR * 0.74f,
            faceCx - headR * 0.98f, headCy - headR * 0.12f
        )
        path.close()
        fill.color = colorHairLight
        canvas.drawPath(path, fill)

        // ---- 眉毛 ----
        stroke.color = colorHair
        stroke.strokeWidth = headR * 0.09f
        val browY = headCy - headR * 0.34f
        canvas.drawLine(
            faceCx - headR * 0.54f, browY,
            faceCx - headR * 0.16f, browY - headR * 0.05f, stroke
        )
        canvas.drawLine(
            faceCx + headR * 0.16f, browY - headR * 0.05f,
            faceCx + headR * 0.54f, browY, stroke
        )

        // ---- 眼睛（眨眼时压扁）----
        val eyeOpen = 1f - blink
        val eyeW = headR * 0.34f
        val eyeH = headR * 0.25f * eyeOpen
        val eyeY = headCy - headR * 0.02f
        val eyeDx = headR * 0.36f
        if (eyeH > dp(0.8f)) {
            fill.color = colorEyeWhite
            rect.set(faceCx - eyeDx - eyeW / 2f, eyeY - eyeH / 2f, faceCx - eyeDx + eyeW / 2f, eyeY + eyeH / 2f)
            canvas.drawOval(rect, fill)
            rect.set(faceCx + eyeDx - eyeW / 2f, eyeY - eyeH / 2f, faceCx + eyeDx + eyeW / 2f, eyeY + eyeH / 2f)
            canvas.drawOval(rect, fill)

            val irisR = min(headR * 0.115f, eyeH * 0.62f)
            // 说话时眼球微微左右看，显得更像在"播"
            val look = sin((SystemClock.uptimeMillis() % 4200L) / 4200f * 6.2832f) * headR * 0.035f
            fill.color = colorIris
            canvas.drawCircle(faceCx - eyeDx + look, eyeY + eyeH * 0.06f, irisR, fill)
            canvas.drawCircle(faceCx + eyeDx + look, eyeY + eyeH * 0.06f, irisR, fill)
            fill.color = Color.WHITE
            canvas.drawCircle(faceCx - eyeDx + look + irisR * 0.32f, eyeY - irisR * 0.22f, irisR * 0.26f, fill)
            canvas.drawCircle(faceCx + eyeDx + look + irisR * 0.32f, eyeY - irisR * 0.22f, irisR * 0.26f, fill)
        } else {
            stroke.color = colorHair
            stroke.strokeWidth = headR * 0.06f
            canvas.drawLine(
                faceCx - eyeDx - eyeW / 2f, eyeY, faceCx - eyeDx + eyeW / 2f, eyeY, stroke
            )
            canvas.drawLine(
                faceCx + eyeDx - eyeW / 2f, eyeY, faceCx + eyeDx + eyeW / 2f, eyeY, stroke
            )
        }

        // ---- 鼻子 ----
        stroke.color = colorSkinShade
        stroke.strokeWidth = headR * 0.055f
        path.reset()
        path.moveTo(faceCx - headR * 0.03f, headCy + headR * 0.14f)
        path.quadTo(
            faceCx - headR * 0.09f, headCy + headR * 0.36f,
            faceCx + headR * 0.02f, headCy + headR * 0.38f
        )
        canvas.drawPath(path, stroke)

        // ---- 嘴（口型）----
        val mouthW = headR * 0.60f
        val mouthY = headCy + headR * 0.62f
        val openH = headR * (0.05f + 0.38f * mouth.coerceIn(0f, 1f))
        rect.set(faceCx - mouthW / 2f, mouthY - openH / 2f, faceCx + mouthW / 2f, mouthY + openH / 2f)
        // 张到一定幅度才露出口腔，否则就是一条闭合的唇线
        if (mouth > 0.16f) {
            fill.color = colorMouthInner
            canvas.drawRoundRect(rect, openH * 0.5f, openH * 0.5f, fill)
            // 上牙
            fill.color = 0xFFF7F4F2.toInt()
            rect.set(
                faceCx - mouthW * 0.36f, mouthY - openH / 2f,
                faceCx + mouthW * 0.36f, mouthY - openH * 0.16f
            )
            canvas.drawRoundRect(rect, openH * 0.18f, openH * 0.18f, fill)
        }
        stroke.color = colorLips
        stroke.strokeWidth = headR * 0.075f
        rect.set(faceCx - mouthW / 2f, mouthY - openH / 2f, faceCx + mouthW / 2f, mouthY + openH / 2f)
        canvas.drawRoundRect(rect, openH / 2f, openH / 2f, stroke)

        // ---- 耳麦 ----
        stroke.color = 0xFF1B2136.toInt()
        stroke.strokeWidth = headR * 0.10f
        path.reset()
        path.moveTo(faceCx - headR * 1.04f, headCy + headR * 0.12f)
        path.cubicTo(
            faceCx - headR * 1.12f, headCy - headR * 1.35f,
            faceCx + headR * 1.12f, headCy - headR * 1.35f,
            faceCx + headR * 1.04f, headCy + headR * 0.12f
        )
        canvas.drawPath(path, stroke)

        fill.color = 0xFF232A42.toInt()
        canvas.drawCircle(faceCx + headR * 1.02f, headCy + headR * 0.17f, headR * 0.24f, fill)
        fill.color = 0xFF12172A.toInt()
        canvas.drawCircle(faceCx + headR * 1.02f, headCy + headR * 0.17f, headR * 0.14f, fill)

        // 麦克风杆
        stroke.color = 0xFF232A42.toInt()
        stroke.strokeWidth = headR * 0.075f
        path.reset()
        path.moveTo(faceCx + headR * 1.00f, headCy + headR * 0.28f)
        path.quadTo(
            faceCx + headR * 0.86f, headCy + headR * 0.78f,
            faceCx + headR * 0.56f, headCy + headR * 0.74f
        )
        canvas.drawPath(path, stroke)
        fill.color = 0xFF232A42.toInt()
        canvas.drawCircle(faceCx + headR * 0.52f, headCy + headR * 0.74f, headR * 0.11f, fill)
    }

    // ---------------- 角标 ----------------

    private fun drawHud(canvas: Canvas, w: Float, h: Float) {
        // 左上角：播报灯 + 文字
        val chipX = stageRect.left + dp(12f)
        val chipY = stageRect.top + dp(12f)
        val chipW = dp(76f)
        val chipH = dp(24f)
        rect.set(chipX, chipY, chipX + chipW, chipY + chipH)
        fill.style = Paint.Style.FILL
        fill.color = 0x59000000
        canvas.drawRoundRect(rect, chipH / 2f, chipH / 2f, fill)

        val dotR = dp(4f)
        val dotX = chipX + dp(13f)
        val dotY = chipY + chipH / 2f
        fill.color = if (speaking) colorOnAir else 0xFF6B7280.toInt()
        canvas.drawCircle(dotX, dotY, dotR, fill)
        if (speaking) {
            // 呼吸红晕
            val pulse = (sin((SystemClock.uptimeMillis() % 1200L) / 1200f * 6.2832f) + 1f) / 2f
            fill.color = ((0.10f + 0.22f * pulse) * 255).toInt() shl 24 or 0x00E5484D
            canvas.drawCircle(dotX, dotY, dotR * (1.6f + pulse * 0.8f), fill)
        }

        thinTextPaint.textSize = dp(10.5f)
        thinTextPaint.color = 0xFFFFFFFF.toInt()
        val label = if (speaking) "播报中" else "待机"
        canvas.drawText(label, dotX + dp(8f), dotY + dp(3.6f), thinTextPaint)

        // 右上角：音量条
        val bars = 5
        val barW = dp(3f)
        val gap = dp(3.5f)
        val maxBarH = dp(22f)
        val rightX = stageRect.right - dp(14f)
        val baseY = stageRect.top + dp(44f)
        for (i in 0 until bars) {
            val phase = (SystemClock.uptimeMillis() % 900L) / 900f
            val wobble = abs(sin((phase + i * 0.17f) * 6.2832f))
            val v = (level * (0.45f + 0.55f * wobble)).coerceIn(0.02f, 1f)
            val bh = maxBarH * v
            val x = rightX - (bars - 1 - i) * (barW + gap)
            fill.color = if (speaking) 0xFFB79BFF.toInt() else 0x4DFFFFFF
            rect.set(x - barW / 2f, baseY - bh, x + barW / 2f, baseY)
            canvas.drawRoundRect(rect, barW / 2f, barW / 2f, fill)
        }

        // 底部：名字牌
        val nameY = stageRect.bottom - dp(14f)
        thinTextPaint.textSize = dp(11f)
        thinTextPaint.color = 0x99FFFFFF.toInt()
        canvas.drawText("AI 数字人 · 口播播报", stageRect.left + dp(14f), nameY, thinTextPaint)
    }
}
