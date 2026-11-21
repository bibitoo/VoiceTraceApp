package cn.jetool.teleprompter

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.Camera
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * 台风训练（镜头感）：摄像头实时预览 + 逐帧上传，服务端用 MediaPipe 分析。
 *
 * 这一页最容易被当成「视频播放器」——它其实是**摄像头实时预览**。所以：
 * - 预览区永远有明确状态（未开始 / 等待画面 / 出错原因），不会再停在"一张假图片"上：
 *   以前后台不可用时会话启动失败会 closeCamera()，SurfaceView 保留最后一帧，
 *   看起来就是"点播放晃一下变成图片"；
 * - 开始前先探测后台，后台不可用就退化成「仅预览当镜子」，照样有画面；
 * - 会话/上传失败只停分析、不关预览，随时能看到自己。
 *
 * 采样策略（与后台约定一致）：每 frameIntervalMs 取一帧，JPEG 质量 60，宽度缩到 targetWidth。
 */
class PostureActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        private const val PREVIEW_HEIGHT_DP = 300
    }

    private lateinit var screen: Screen
    private lateinit var previewHost: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var overlay: TextView
    private lateinit var metricsBox: LinearLayout
    private lateinit var resultBox: LinearLayout
    private lateinit var toggleBtn: Button
    private lateinit var retryBtn: Button

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val ui = Handler(Looper.getMainLooper())
    // 从练声计划进入时带上的任务 id；完成一次练习后回调打卡（只报一次）
    private val planTaskId by lazy { TaskReporter.from(intent) }
    private var taskReported = false

    private fun reportTask(score: Double? = null, duration: Double? = null, note: String = "") {
        if (taskReported) return
        taskReported = true
        TaskReporter.finish(this, planTaskId, score = score, duration = duration, note = note)
    }

    private val uploader = Executors.newSingleThreadExecutor()

    private var camera: Camera? = null
    private var cameraId = 0
    private var frontFacing = true
    private var previewWidth = 640
    private var previewHeight = 480
    private var rotationDegrees = 0
    private var surfaceReady = false
    private var starting = false

    private var sessionToken: String? = null
    private var frames = 0
    private var tick = 0
    private var lastFrameAt = 0L
    private val sending = AtomicBoolean(false)

    private var frameIntervalMs = 1000
    private var targetWidth = 240
    private val importantEvery = 5

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startTraining() else toast(getString(R.string.posture_need_camera))
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        screen = UiKit.build(this, getString(R.string.posture_title)) { finish() }
        buildUi()
        surfaceView.holder.addCallback(this)
        checkBackend()
    }

    private fun backendUrl(): String = prefs.getString("analysisBaseUrl", "").orEmpty().trim()
    private fun backendToken(): String = prefs.getString("analysisToken", "").orEmpty().trim()

    // ---------------- UI ----------------

    private fun buildUi() {
        screen.content.addView(UiKit.hint(this, getString(R.string.posture_howto)))

        previewHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                UiKit.dp(this@PostureActivity, PREVIEW_HEIGHT_DP)
            ).also { it.topMargin = UiKit.dp(this@PostureActivity, 8) }
            setBackgroundColor(0xFF101014.toInt())
        }
        surfaceView = SurfaceView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        overlay = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            setBackgroundColor(0xCC000000.toInt())
            setPadding(
                UiKit.dp(this@PostureActivity, 18), 0,
                UiKit.dp(this@PostureActivity, 18), 0
            )
            text = getString(R.string.posture_preview_idle)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        previewHost.addView(surfaceView)
        previewHost.addView(overlay)
        screen.content.addView(previewHost)

        toggleBtn = UiKit.button(this, getString(R.string.posture_btn_start)) { toggle() }
        screen.content.addView(toggleBtn)

        retryBtn = UiKit.smallButton(this, getString(R.string.posture_btn_recheck)) { checkBackend() }
        screen.content.addView(retryBtn)

        screen.content.addView(UiKit.sectionTitle(this, getString(R.string.posture_section_metrics)))
        metricsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        screen.content.addView(metricsBox)

        screen.content.addView(UiKit.sectionTitle(this, getString(R.string.posture_section_result)))
        resultBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        screen.content.addView(resultBox)

        screen.status.text = getString(R.string.posture_status_checking)
    }

    private fun showOverlay(text: String) {
        overlay.text = text
        overlay.visibility = View.VISIBLE
    }

    private fun hideOverlay() {
        overlay.visibility = View.GONE
    }

    // ---------------- 后台能力 ----------------

    private fun checkBackend() {
        if (backendUrl().isEmpty()) {
            // 没配后台也能预览（当镜子练镜头感），只是不评分
            screen.status.text = getString(R.string.posture_idle_no_backend)
            toggleBtn.isEnabled = true
            showOverlay(getString(R.string.posture_preview_idle))
            return
        }
        screen.status.text = getString(R.string.posture_status_checking)
        val base = backendUrl()
        val token = backendToken()
        thread(name = "posture-status") {
            val r = AnalysisClient.postureStatus(base, token)
            ui.post {
                if (!r.ok) {
                    screen.status.text = getString(R.string.posture_status_backend_down, r.error ?: "")
                    toggleBtn.isEnabled = true
                    return@post
                }
                val o = r.value!!
                if (!o.optBoolean("available", false)) {
                    screen.status.text = getString(
                        R.string.posture_status_backend_off, o.optString("hint")
                    )
                    toggleBtn.isEnabled = true
                    return@post
                }
                frameIntervalMs = o.optInt("frame_interval_ms", 1000)
                targetWidth = o.optInt("frame_width", 240)
                toggleBtn.isEnabled = true
                screen.status.text = getString(
                    R.string.posture_status_ready, targetWidth, frameIntervalMs
                )
            }
        }
    }

    // ---------------- 状态机 ----------------

    private fun toggle() {
        when {
            sessionToken != null -> stopTraining()
            camera != null -> stopPreview()
            else -> startTraining()
        }
    }

    private fun startTraining() {
        if (starting || camera != null) return
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }

        if (backendUrl().isEmpty()) {
            // 没有后台：只开预览
            if (openPreview()) {
                toggleBtn.text = getString(R.string.posture_btn_stop_preview)
                screen.status.text = getString(R.string.posture_status_no_backend)
            }
            return
        }

        starting = true
        toggleBtn.isEnabled = false
        screen.status.text = getString(R.string.posture_status_checking)

        val base = backendUrl()
        val token = backendToken()
        thread(name = "posture-start") {
            // 先探测后台：不可用就退化成"只开预览"，不要开了相机又立刻关（会留一张冻帧）
            val st = AnalysisClient.postureStatus(base, token)
            val available = st.ok && st.value?.optBoolean("available", false) == true
            if (available) {
                st.value?.let {
                    frameIntervalMs = it.optInt("frame_interval_ms", 1000)
                    targetWidth = it.optInt("frame_width", 240)
                }
            }
            ui.post {
                starting = false
                toggleBtn.isEnabled = true
                if (!openPreview()) return@post

                if (!available) {
                    val why = if (!st.ok) st.error ?: "" else st.value?.optString("hint").orEmpty()
                    toggleBtn.text = getString(R.string.posture_btn_stop_preview)
                    screen.status.text = getString(R.string.posture_status_preview_only, why)
                    return@post
                }
                startSession(base, token)
            }
        }
    }

    /** 只开会话：失败**不关预览**，避免冻帧 */
    private fun startSession(base: String, token: String) {
        toggleBtn.isEnabled = false
        screen.status.text = getString(R.string.posture_status_starting_session)
        thread(name = "posture-session") {
            val r = AnalysisClient.postureStart(base, token, "sitting")
            ui.post {
                toggleBtn.isEnabled = true
                if (r.ok) {
                    sessionToken = r.value!!.optString("token", "")
                    frames = 0
                    tick = 0
                    lastFrameAt = 0
                    metricsBox.removeAllViews()
                    resultBox.removeAllViews()
                    toggleBtn.text = getString(R.string.posture_btn_stop_scoring)
                    screen.status.text = getString(
                        R.string.posture_status_training, frameIntervalMs
                    )
                    attachPreviewCallback()
                } else {
                    toggleBtn.text = getString(R.string.posture_btn_stop_preview)
                    screen.status.text = getString(
                        R.string.posture_status_session_failed, r.error ?: ""
                    )
                }
            }
        }
    }

    private fun stopPreview() {
        closeCamera()
        toggleBtn.text = getString(R.string.posture_btn_start)
        showOverlay(getString(R.string.posture_preview_idle))
        screen.status.text = getString(R.string.posture_status_preview_closed)
    }

    private fun stopTraining() {
        val token = sessionToken ?: return
        sessionToken = null
        camera?.setPreviewCallback(null)
        toggleBtn.isEnabled = false
        toggleBtn.text = getString(R.string.posture_btn_start)
        closeCamera()
        showOverlay(getString(R.string.posture_preview_done))
        screen.status.text = getString(R.string.posture_status_summarizing)

        val base = backendUrl()
        val apiToken = backendToken()
        thread(name = "posture-finish") {
            val r = AnalysisClient.postureFinish(base, apiToken, token)
            ui.post {
                toggleBtn.isEnabled = true
                if (r.ok) {
                    screen.status.text = getString(
                        R.string.posture_status_scored, r.value!!.optInt("frames")
                    )
                    renderResult(r.value!!)
                    reportTask(
                        score = r.value!!.optDouble("overall_score", 0.0).takeIf { it > 0 },
                        note = "台风训练完成"
                    )
                } else {
                    screen.status.text = getString(
                        R.string.posture_status_summary_failed, r.error ?: ""
                    )
                }
            }
        }
    }

    // ---------------- 相机 ----------------

    /** 打开摄像头预览；失败时把原因画在预览区，返回 false（调用方不再建立会话） */
    private fun openPreview(): Boolean {
        if (camera != null) return true
        return try {
            cameraId = pickCamera()
            val cam = Camera.open(cameraId)
            camera = cam
            val info = Camera.CameraInfo()
            Camera.getCameraInfo(cameraId, info)
            frontFacing = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT
            rotationDegrees = if (frontFacing) (360 - info.orientation) % 360 else info.orientation

            val params = cam.parameters
            val size = params.supportedPreviewSizes
                .filter { it.width <= 1280 && it.height <= 960 }
                .minByOrNull { abs(it.width - 640) + abs(it.height - 480) }
            if (size != null) {
                previewWidth = size.width
                previewHeight = size.height
                params.setPreviewSize(previewWidth, previewHeight)
            }
            cam.parameters = params

            if (!attachSurface(cam)) {
                // surface 还没就绪：先留着相机，surfaceCreated 里接着开
                showOverlay(getString(R.string.posture_preview_waiting))
                return true
            }
            hideOverlay()
            true
        } catch (e: SecurityException) {
            closeCamera()
            val msg = getString(R.string.posture_preview_no_permission)
            showOverlay(msg)
            screen.status.text = msg
            false
        } catch (e: Exception) {
            closeCamera()
            val msg = getString(R.string.posture_preview_failed, e.message ?: "")
            showOverlay(msg)
            screen.status.text = msg
            false
        }
    }

    private fun attachSurface(cam: Camera): Boolean {
        val holder = surfaceView.holder
        if (!surfaceReady || holder.surface == null) return false
        return try {
            cam.setPreviewDisplay(holder)
            cam.setDisplayOrientation(rotationDegrees)
            cam.startPreview()
            true
        } catch (e: Exception) {
            screen.status.text = getString(R.string.posture_preview_failed, e.message ?: "")
            false
        }
    }

    private fun attachPreviewCallback() {
        camera?.setPreviewCallback { data, _ -> onPreviewFrame(data) }
    }

    private fun pickCamera(): Int {
        for (i in 0 until Camera.getNumberOfCameras()) {
            val info = Camera.CameraInfo()
            Camera.getCameraInfo(i, info)
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) return i
        }
        return 0
    }

    private fun closeCamera() {
        try {
            camera?.setPreviewCallback(null)
            camera?.stopPreview()
            camera?.release()
        } catch (_: Exception) {
        }
        camera = null
    }

    // ---------------- 抓帧上传 ----------------

    private fun onPreviewFrame(nv21: ByteArray) {
        val token = sessionToken ?: return
        val now = System.currentTimeMillis()
        if (now - lastFrameAt < frameIntervalMs) return
        if (sending.get()) return
        lastFrameAt = now
        sending.set(true)
        tick += 1
        val important = tick % importantEvery == 0
        val width = previewWidth
        val height = previewHeight
        val rotation = rotationDegrees
        val target = targetWidth
        // 相机会复用这块 buffer：必须立刻拷贝，否则上传线程拿到的是"正在被覆盖"的数据
        val frame = nv21.copyOf()

        uploader.execute {
            try {
                val jpeg = buildScaledJpeg(frame, width, height, rotation, target)
                val r = AnalysisClient.postureFrame(
                    backendUrl(), backendToken(), token, jpeg, important
                )
                ui.post {
                    if (r.ok) {
                        frames = r.value!!.optInt("frame", frames)
                        renderMetrics(r.value!!)
                    } else {
                        screen.status.text = getString(
                            R.string.posture_status_frame_failed, r.error ?: ""
                        )
                    }
                }
            } catch (e: Exception) {
                ui.post {
                    screen.status.text = getString(
                        R.string.posture_status_frame_error, e.message ?: ""
                    )
                }
            } finally {
                sending.set(false)
            }
        }
    }

    private fun buildScaledJpeg(
        nv21: ByteArray, width: Int, height: Int, rotation: Int, targetWidth: Int
    ): ByteArray {
        val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val raw = ByteArrayOutputStream()
        yuv.compressToJpeg(Rect(0, 0, width, height), 65, raw)
        var bmp = BitmapFactory.decodeByteArray(raw.toByteArray(), 0, raw.size())
        if (rotation != 0) {
            val m = Matrix()
            m.postRotate(rotation.toFloat())
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }
        val scale = targetWidth.toFloat() / bmp.width
        if (scale < 1f) {
            bmp = Bitmap.createScaledBitmap(
                bmp, targetWidth, (bmp.height * scale).toInt().coerceAtLeast(1), true
            )
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 60, out)
        return out.toByteArray()
    }

    // ---------------- 指标与结果 ----------------

    private fun renderMetrics(o: JSONObject) {
        metricsBox.removeAllViews()
        val face = o.optJSONObject("face")
        val pose = o.optJSONObject("pose")
        screen.status.text = getString(
            R.string.posture_status_training_frames,
            o.optInt("frame"),
            if (o.optBoolean("throttled", false)) getString(R.string.posture_throttled) else ""
        )

        if (face != null) {
            val detected = face.optBoolean("detected", false)
            metricsBox.addView(
                UiKit.metricRow(
                    this, getString(R.string.posture_metric_face),
                    if (detected) getString(R.string.posture_face_detected)
                    else getString(R.string.posture_face_missing),
                    if (detected) UiKit.ok() else UiKit.warn()
                )
            )
            if (detected) {
                metricsBox.addView(
                    UiKit.metricRow(
                        this, getString(R.string.posture_metric_eye),
                        String.format(Locale.US, "%.2f", face.optDouble("eye_contact"))
                    )
                )
                metricsBox.addView(
                    UiKit.metricRow(
                        this, getString(R.string.posture_metric_smile),
                        String.format(Locale.US, "%.2f", face.optDouble("smile"))
                    )
                )
                metricsBox.addView(
                    UiKit.metricRow(
                        this, getString(R.string.posture_metric_tension),
                        String.format(Locale.US, "%.2f", face.optDouble("tension"))
                    )
                )
                metricsBox.addView(
                    UiKit.metricRow(
                        this, getString(R.string.posture_metric_head),
                        String.format(
                            Locale.US, "yaw %.0f° / pitch %.0f°",
                            face.optDouble("head_yaw"), face.optDouble("head_pitch")
                        )
                    )
                )
            }
        }
        if (pose != null && pose.optBoolean("detected", false)) {
            metricsBox.addView(
                UiKit.metricRow(
                    this, getString(R.string.posture_metric_shoulder),
                    String.format(Locale.US, "%.1f°", pose.optDouble("shoulder_tilt"))
                )
            )
            metricsBox.addView(
                UiKit.metricRow(
                    this, getString(R.string.posture_metric_lean),
                    String.format(Locale.US, "%.1f°", pose.optDouble("body_lean"))
                )
            )
        }
    }

    private fun renderResult(o: JSONObject) {
        resultBox.removeAllViews()
        val overall = o.optDouble("overall_score", 0.0)
        val scoreView = UiKit.body(
            this, getString(R.string.posture_result_score, overall), 30f
        )
        scoreView.setTextColor(
            if (overall >= 70) UiKit.ok() else if (overall >= 55) UiKit.warn() else UiKit.danger()
        )
        resultBox.addView(scoreView)

        val face = o.optJSONObject("face")
        val pose = o.optJSONObject("pose")
        val dims = listOf(
            getString(R.string.posture_dim_eye) to (face?.optDouble("eye_contact_score") ?: Double.NaN),
            getString(R.string.posture_dim_expression) to (face?.optDouble("expression_score") ?: Double.NaN),
            getString(R.string.posture_dim_head) to (face?.optDouble("head_pose_score") ?: Double.NaN),
            getString(R.string.posture_dim_posture) to (pose?.optDouble("posture_score") ?: Double.NaN),
            getString(R.string.posture_dim_gesture) to (pose?.optDouble("gesture_score") ?: Double.NaN),
            getString(R.string.posture_dim_stability) to (pose?.optDouble("stability_score") ?: Double.NaN)
        )
        for ((label, value) in dims) {
            resultBox.addView(
                UiKit.metricRow(
                    this, label,
                    if (value.isNaN()) "—" else String.format(Locale.US, "%.0f", value),
                    if (value.isNaN()) UiKit.secondary(this)
                    else if (value >= 60) UiKit.ok() else UiKit.warn()
                )
            )
        }

        val tips = o.optJSONArray("tips")
        if (tips != null && tips.length() > 0) {
            resultBox.addView(UiKit.sectionTitle(this, getString(R.string.posture_section_tips)))
            for (i in 0 until tips.length()) {
                resultBox.addView(UiKit.body(this, "· ${tips.optString(i)}", 14f))
            }
        }

        val aiBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        resultBox.addView(aiBox)
        aiBox.addView(
            UiKit.button(this, getString(R.string.posture_btn_ai)) {
                aiBox.removeAllViews()
                aiBox.addView(UiKit.hint(this, getString(R.string.posture_ai_running)))
                val base = backendUrl()
                val token = backendToken()
                thread(name = "posture-ai") {
                    val r = AnalysisClient.postureComment(base, token, o.toString())
                    ui.post {
                        aiBox.removeAllViews()
                        if (r.ok) {
                            val source = if (r.value!!.optString("source") == "llm")
                                getString(R.string.posture_ai_source_llm)
                            else getString(R.string.posture_ai_source_rule)
                            aiBox.addView(UiKit.hint(this, source))
                            aiBox.addView(UiKit.body(this, r.value!!.optString("text"), 14f))
                        } else {
                            aiBox.addView(
                                UiKit.body(
                                    this, getString(R.string.posture_ai_failed, r.error ?: ""),
                                    14f, UiKit.danger()
                                )
                            )
                        }
                    }
                }
            }
        )
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ---------------- 生命周期 / Surface ----------------

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        val cam = camera ?: return
        if (!attachSurface(cam)) return
        hideOverlay()
        if (sessionToken == null) {
            toggleBtn.text = getString(R.string.posture_btn_stop_preview)
            if (overlay.text.toString() == getString(R.string.posture_preview_waiting)) {
                screen.status.text = getString(R.string.posture_status_preview_on)
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        closeCamera()
    }

    override fun onResume() {
        super.onResume()
        // 从设置页回来：后台地址可能刚填好，重新探测一次
        if (camera == null && sessionToken == null) {
            showOverlay(getString(R.string.posture_preview_idle))
            checkBackend()
        }
    }

    override fun onPause() {
        super.onPause()
        if (sessionToken != null) stopTraining() else if (camera != null) stopPreview()
    }

    override fun onDestroy() {
        super.onDestroy()
        closeCamera()
        uploader.shutdown()
    }
}
