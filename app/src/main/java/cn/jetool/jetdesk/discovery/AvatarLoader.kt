package cn.jetool.jetdesk.discovery

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 头像加载（社交登录里唯一需要联网取图的地方）。
 *
 * 为什么不引图片库：组件坚持**零第三方运行时依赖**，而这里只需要
 * 「下图片 → 裁成圆 → 放进 ImageView」，用 `HttpURLConnection` + `BitmapFactory` 足够。
 *
 * 三级兜底：内存缓存 → 网络下载 → 首字母圆形占位图（永远有东西可显示，不会闪空白）。
 */
internal object AvatarLoader {

    private val executor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "jetdesk-avatar").apply { isDaemon = true }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 8 张图足够一个登录页用；key 里带尺寸，避免复用到别处时糊掉。 */
    private val cache = LruCache<String, Bitmap>(8)

    /**
     * 加载头像。[name] 用于占位图的第一个字。
     *
     * 必须在主线程调用；回图也在主线程。
     */
    fun load(url: String?, name: String, sizePx: Int, into: ImageView) {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            into.setImageBitmap(placeholder(name, sizePx))
            return
        }
        val key = "$trimmed@$sizePx"
        cache.get(key)?.let {
            into.setImageBitmap(it)
            return
        }
        // 先占位，再等网络，避免登录后头像位置空一块
        into.setImageBitmap(placeholder(name, sizePx))
        executor.execute {
            val bitmap = try {
                download(trimmed, sizePx)
            } catch (error: Throwable) {
                JetDeskLog.d("头像加载失败：${error.javaClass.simpleName}")
                null
            }
            if (bitmap == null) return@execute
            cache.put(key, bitmap)
            mainHandler.post { into.setImageBitmap(bitmap) }
        }
    }

    private fun download(url: String, sizePx: Int): Bitmap? {
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Accept", "image/*")
            if (connection.responseCode !in 200..299) return null
            val raw = connection.inputStream.use { BitmapFactory.decodeStream(it) } ?: return null
            circle(raw, sizePx)
        } finally {
            connection.disconnect()
        }
    }

    /** 居中裁成正方形再裁成圆。 */
    fun circle(source: Bitmap, sizePx: Int): Bitmap {
        val side = minOf(source.width, source.height)
        val left = (source.width - side) / 2
        val top = (source.height - side) / 2
        val square = Bitmap.createBitmap(source, left, top, side, side)
        val output = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(
                if (square.width == sizePx && square.height == sizePx) {
                    square
                } else {
                    Bitmap.createScaledBitmap(square, sizePx, sizePx, true)
                },
                Shader.TileMode.CLAMP,
                Shader.TileMode.CLAMP,
            )
        }
        val radius = sizePx / 2f
        canvas.drawCircle(radius, radius, radius, paint)
        return output
    }

    /** 首字母圆形占位：底色取社区主题色，字用白色。 */
    fun placeholder(name: String, sizePx: Int): Bitmap {
        val output = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val radius = sizePx / 2f
        val background = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = PLACEHOLDER_COLOR }
        canvas.drawCircle(radius, radius, radius, background)

        val initial = name.trim().takeIf { it.isNotEmpty() }?.take(1)?.uppercase() ?: "?"
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = sizePx * 0.42f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val baseline = radius - (text.descent() + text.ascent()) / 2f
        canvas.drawText(initial, radius, baseline, text)
        return output
    }

    private const val PLACEHOLDER_COLOR = 0xFF2F6BFF.toInt()
}
