package cam.zoom

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.RggbChannelVector
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Rational
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.*
import androidx.camera.core.Camera
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.media3.effect.Media3Effect
import androidx.camera.video.*
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.media3.common.util.Size
import androidx.media3.effect.MatrixTransformation
import kotlin.math.*

enum class Mode(val label: String) {
    PHOTO("Фото"), VIDEO("Видео"), PRO("Pro"),
    NIGHT("Ночь"), PORTRAIT("Портрет"), PANORAMA("Панорама")
}
enum class FlashM { OFF, AUTO, ON }

class MainActivity : ComponentActivity(), SensorEventListener {

    private var mode = Mode.PHOTO
    private var flashM = FlashM.OFF
    private var timerSec = 0
    private var zoom = 1f
    private var digital = 1f
    private var fps = 30
    private var stabilization = true
    private var hdr = false
    private var grid = false
    private var levelOn = false
    private var rawEnabled = false
    private var recording = false
    private var record: Recording? = null
    private var roll = 0f

    private var proIso = 100
    private var proExposure = 1_000_000_000L / 30
    private var proFocus = 0f
    private var proWbR = 1f
    private var proWbB = 1f
    private var proPanel: LinearLayout? = null

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var effect: Media3Effect? = null
    private var currentInfo: CameraInfo? = null
    private var allBackCams: List<CameraInfo> = emptyList()

    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var zoomRow: LinearLayout
    private lateinit var modeRow: LinearLayout
    private lateinit var shutterInner: View
    private lateinit var flashBtn: TextView
    private lateinit var timerBtn: TextView
    private lateinit var gridBtn: TextView
    private lateinit var levelBtn: TextView
    private lateinit var stabBtn: TextView
    private lateinit var hdrBtn: TextView
    private lateinit var fpsBtn: TextView
    private lateinit var rawBtn: TextView

    private lateinit var sensorManager: SensorManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val zoomStops = listOf(0.5f, 1f, 3f, 10f, 30f, 50f)

    private var imageCaptureRef: ImageCapture? = null
    private var videoCaptureRef: VideoCapture<Recorder>? = null

    private val askPerm = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (it[Manifest.permission.CAMERA] == true) startCamera() else finish()
    }

    private val transform = object : MatrixTransformation {
        private var aspect = 4f / 3f
        override fun configure(w: Int, h: Int): Size {
            aspect = w.toFloat() / h
            return Size(w, h)
        }
        override fun getMatrix(t: Long): Matrix {
            val s = digital
            return Matrix().apply {
                postScale(aspect, 1f)
                if (levelOn) postRotate(-roll)
                postScale(s / aspect, s)
            }
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    buildUi()
    sensorManager = getSystemService(SensorManager::class.java)
    askPerm.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
}

override fun onResume() {
    super.onResume()
    val g = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
        ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    sensorManager.registerListener(this, g, SensorManager.SENSOR_DELAY_GAME)
}

override fun onPause() {
    sensorManager.unregisterListener(this)
    super.onPause()
}

override fun onStop() {
    record?.stop()
    super.onStop()
}

override fun onDestroy() {
    effect?.close()
    super.onDestroy()
}

override fun onSensorChanged(e: SensorEvent) {
    val x = e.values[0]; val y = e.values[1]
    if (hypot(x, y) < 2f) return
    val a = Math.toDegrees(atan2(x, y).toDouble()).toFloat()
    val d = (a - roll + 540f) % 360f - 180f
    roll = (roll + d * 0.3f + 540f) % 360f - 180f
    if (levelOn) overlay.invalidate()
}

override fun onAccuracyChanged(s: Sensor?, a: Int) {}

private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
private fun shape(fill: Int, r: Int) = GradientDrawable().apply {
    setColor(fill); cornerRadius = dp(r).toFloat()
}
private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

private fun buildUi() {
    val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
    previewView = PreviewView(this).apply {
        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        scaleType = PreviewView.ScaleType.FILL_CENTER
    }
    root.addView(previewView, FrameLayout.LayoutParams(-1, -1))
    overlay = OverlayView()
    root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

    val topBar = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(0x66000000)
        setPadding(dp(8), dp(8), dp(8), dp(8))
    }
    flashBtn = mkBtn("⚡") { cycleFlash() }
    timerBtn = mkBtn("⏱") { cycleTimer() }
    hdrBtn = mkBtn("HDR") { hdr = !hdr; styleBtn(hdrBtn, hdr); applyHdr() }
    gridBtn = mkBtn("⊞") { grid = !grid; styleBtn(gridBtn, grid); overlay.invalidate() }
    levelBtn = mkBtn("≡") { levelOn = !levelOn; styleBtn(levelBtn, levelOn); overlay.invalidate() }
    stabBtn = mkBtn("OIS") { stabilization = !stabilization; styleBtn(stabBtn, stabilization); applyStab() }
    fpsBtn = mkBtn("${fps}fps") { cycleFps() }
    rawBtn = mkBtn("RAW") { rawEnabled = !rawEnabled; styleBtn(rawBtn, rawEnabled); rebuild() }
    topBar.addView(flashBtn); topBar.addView(timerBtn); topBar.addView(hdrBtn)
    topBar.addView(gridBtn); topBar.addView(levelBtn); topBar.addView(stabBtn)
    topBar.addView(fpsBtn); topBar.addView(rawBtn)
    root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

    val bottom = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(0, 0, 0, dp(20))
    }
    proPanel = buildProPanel().apply { visibility = View.GONE }
    bottom.addView(proPanel)

    zoomRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
    }
    for (z in zoomStops) zoomRow.addView(mkZoomBtn(z) { glideTo(z) })
    bottom.addView(zoomRow)

    modeRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        setPadding(0, dp(8), 0, dp(8))
    }
    for (m in Mode.values()) modeRow.addView(mkModeBtn(m) { setMode(m) })
    bottom.addView(modeRow)

    val shutterRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        setPadding(dp(20), 0, dp(20), 0)
    }
    val gallery = TextView(this).apply {
        text = "📷"; textSize = 22f; setTextColor(Color.WHITE)
        gravity = Gravity.CENTER; background = shape(0x66FFFFFF, 12)
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { setMargins(dp(8), 0, dp(8), 0) }
    }
    shutterRow.addView(gallery)

    val shutter = FrameLayout(this).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL; setStroke(dp(4), Color.WHITE)
        }
        layoutParams = LinearLayout.LayoutParams(dp(72), dp(72)).apply { setMargins(dp(8), 0, dp(8), 0) }
        setOnClickListener { onShutter() }
    }
    shutterInner = View(this).apply {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
    }
    shutter.addView(shutterInner, FrameLayout.LayoutParams(dp(58), dp(58), Gravity.CENTER))
    shutterRow.addView(shutter)

    val switchCam = TextView(this).apply {
        text = "🔄"; textSize = 22f; setTextColor(Color.WHITE)
        gravity = Gravity.CENTER; background = shape(0x66FFFFFF, 12)
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { setMargins(dp(8), 0, dp(8), 0) }
        setOnClickListener { toast("Смена камеры — заглушка") }
    }
    shutterRow.addView(switchCam)

    bottom.addView(shutterRow)
    root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

    setContentView(root)
    refreshUi()
}
    private fun buildProPanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0x88000000)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val isoLabel = TextView(this).apply { text = "ISO $proIso"; setTextColor(Color.WHITE); textSize = 12f; width = dp(80) }
        row1.addView(isoLabel)
        val isoBar = SeekBar(this).apply {
            max = 6300; progress = 0
            setOnSeekBarChangeListener(simpleListener { p ->
                proIso = p + 100; isoLabel.text = "ISO $proIso"; applyPro()
            })
        }
        row1.addView(isoBar, LinearLayout.LayoutParams(0, -2, 1f))

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row2.addView(TextView(this).apply { text = "EXP"; setTextColor(Color.WHITE); textSize = 12f; width = dp(80) })
        val expBar = SeekBar(this).apply {
            max = 100; progress = 50
            setOnSeekBarChangeListener(simpleListener { p ->
                proExposure = (1_000_000_000L / (p + 1)).coerceIn(1_000_000L, 1_000_000_000L)
                applyPro()
            })
        }
        row2.addView(expBar, LinearLayout.LayoutParams(0, -2, 1f))

        val row3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row3.addView(TextView(this).apply { text = "FOCUS"; setTextColor(Color.WHITE); textSize = 12f; width = dp(80) })
        val focBar = SeekBar(this).apply {
            max = 100; progress = 0
            setOnSeekBarChangeListener(simpleListener { p -> proFocus = p / 100f; applyPro() })
        }
        row3.addView(focBar, LinearLayout.LayoutParams(0, -2, 1f))

        panel.addView(row1); panel.addView(row2); panel.addView(row3)
        return panel
    }

    private fun simpleListener(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { onChange(p) }
        override fun onStartTrackingTouch(sb: SeekBar?) {}
        override fun onStopTrackingTouch(sb: SeekBar?) {}
    }

    private fun mkBtn(t: String, click: () -> Unit) = TextView(this).apply {
        text = t; textSize = 11f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        setPadding(dp(10), dp(6), dp(10), dp(6))
        setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(3), 0, dp(3), 0) }
        background = shape(0x66000000, 8)
    }
    private fun mkZoomBtn(z: Float, click: () -> Unit) = TextView(this).apply {
        text = if (z < 1) "0.5" else z.toInt().toString()
        textSize = 13f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6))
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(3), 0, dp(3), 0) }
        background = shape(0x66000000, 18)
        setOnClickListener { click() }
    }
    private fun mkModeBtn(m: Mode, click: () -> Unit) = TextView(this).apply {
        text = m.label; textSize = 14f
        setTextColor(if (m == mode) 0xFFFFD60A.toInt() else Color.WHITE)
        gravity = Gravity.CENTER; setPadding(dp(14), dp(6), dp(14), dp(6))
        setOnClickListener { click() }
    }
    private fun styleBtn(b: TextView, active: Boolean) {
        b.setTextColor(if (active) 0xFFFFD60A.toInt() else Color.WHITE)
    }

    private fun cycleFlash() {
        flashM = when (flashM) { FlashM.OFF -> FlashM.AUTO; FlashM.AUTO -> FlashM.ON; else -> FlashM.OFF }
        flashBtn.text = when (flashM) { FlashM.OFF -> "⚡"; FlashM.AUTO -> "⚡A"; else -> "⚡ON" }
        styleBtn(flashBtn, flashM != FlashM.OFF)
        camera?.cameraControl?.enableTorch(flashM == FlashM.ON && mode == Mode.VIDEO)
    }
    private fun cycleTimer() {
        timerSec = when (timerSec) { 0 -> 3; 3 -> 10; else -> 0 }
        timerBtn.text = if (timerSec == 0) "⏱" else "${timerSec}s"
        styleBtn(timerBtn, timerSec > 0)
    }
    private fun cycleFps() {
        if (mode != Mode.VIDEO) { toast("FPS только в режиме Видео"); return }
        val next = when (fps) { 24 -> 30; 30 -> 60; else -> 24 }
        if (!checkFpsSupported(next)) {
            toast("$next FPS 4K недоступно — остаёмся на $fps"); return
        }
        fps = next; fpsBtn.text = "${fps}fps"; rebuild()
    }
    private fun checkFpsSupported(rate: Int): Boolean {
    val info = currentInfo ?: return false
    return try {
        val caps = Recorder.getVideoCapabilities(info)
        // getSupportedFrameRateRanges() без аргумента — возвращает список Range<Int> для всех профилей
        val ranges = caps.getSupportedFrameRateRanges()
        ranges.any { it.contains(rate) }
    } catch (e: Throwable) { Log.w("Camera", "fps: ${e.message}"); false }
    }

    private fun refreshUi() {
        for (i in 0 until zoomRow.childCount) {
            val v = zoomRow.getChildAt(i) as TextView
            val active = abs(zoomStops[i] - zoom) < 0.5f
            v.background = shape(if (active) 0xCC000000.toInt() else 0x66000000, 18)
            v.setTextColor(if (active) 0xFFFFD60A.toInt() else Color.WHITE)
        }
        for (i in 0 until modeRow.childCount) {
            val v = modeRow.getChildAt(i) as TextView
            v.setTextColor(if (i == mode.ordinal) 0xFFFFD60A.toInt() else Color.WHITE)
        }
        if (recording) {
            shutterInner.background = shape(Color.RED, 6)
            shutterInner.layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)
        } else {
            shutterInner.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
            shutterInner.layoutParams = FrameLayout.LayoutParams(dp(58), dp(58), Gravity.CENTER)
        }
        proPanel?.visibility = if (mode == Mode.PRO) View.VISIBLE else View.GONE
        overlay.invalidate()
    }

    private fun startCamera() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            provider = f.get()
            effect = Media3Effect(this, CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE,
                ContextCompat.getMainExecutor(this)) { toast("Effect: ${it.message}") }
            effect?.setEffects(listOf(transform))

            allBackCams = provider!!.availableCameraInfos
                .filter { it.lensFacing == CameraSelector.LENS_FACING_BACK }
                .sortedBy { it.intrinsicZoomRatio }
            Log.d("Camera", "Back cameras: ${allBackCams.map { it.intrinsicZoomRatio }}")
            if (allBackCams.isEmpty()) { toast("Нет задней камеры"); return@addListener }

            bindCamera(pickSensor(1f))
            setZoom(1f)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun pickSensor(z: Float): CameraInfo {
        if (allBackCams.isEmpty()) error("no cameras")
        val wide = allBackCams.find { it.intrinsicZoomRatio < 0.75f }
        val main = allBackCams.find { it.intrinsicZoomRatio in 0.75f..1.5f } ?: allBackCams.first()
        val tele = allBackCams.filter { it.intrinsicZoomRatio > 1.5f }.minByOrNull { it.intrinsicZoomRatio }
        return when {
            z < 1f && wide != null -> wide
            z >= 3f && tele != null -> tele
            else -> main
        }
    }

    private fun bindCamera(info: CameraInfo) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { bindCamera(info) }
            return
        }
        val p = provider ?: return
        currentInfo = info

        val selector = CameraSelector.Builder()
            .addCameraFilter { list -> list.filter { it.intrinsicZoomRatio == info.intrinsicZoomRatio } }
            .build()

        val prev = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }

        val recBuilder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(Quality.UHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.UHD)))
        val vcBuilder = VideoCapture.Builder(recBuilder.build())
        if (mode == Mode.VIDEO) {
            val rate = if (checkFpsSupported(fps)) fps else 30
            vcBuilder.setTargetFrameRate(Range(rate, rate))
        }
        val videoUseCase = vcBuilder.build()

        val imgBuilder = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
        if (rawEnabled && mode == Mode.PRO) {
            try { imgBuilder.setOutputFormat(ImageCapture.OUTPUT_FORMAT_RAW) }
            catch (e: Throwable) { Log.w("Camera", "RAW: ${e.message}") }
        }
        val img = imgBuilder.build()

        imageCaptureRef = img
        videoCaptureRef = videoUseCase

        val group = UseCaseGroup.Builder()
            .addUseCase(prev)
            .addUseCase(videoUseCase)
            .addUseCase(img)
            .setViewPort(ViewPort.Builder(Rational(3, 4), Surface.ROTATION_0).build())

        if (!(mode == Mode.VIDEO && fps >= 60)) effect?.let { group.addEffect(it) }

        try {
            p.unbindAll()
            camera = p.bindToLifecycle(this, selector, group.build())
            applyStab(); applyHdr()
        } catch (e: Exception) {
            Log.e("Camera", "bind: ${e.message}"); toast("Камера: ${e.message}")
        }
    }

    private fun applyStab() {
        val c = camera ?: return
        try {
            val o = CaptureRequestOptions.Builder()
                .setCaptureRequestOption(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    if (stabilization) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                ).build()
            Camera2CameraControl.from(c.cameraControl).setCaptureRequestOptions(o)
        } catch (e: Exception) { Log.w("Camera", "stab: ${e.message}") }
    }

    private fun applyHdr() {
        val c = camera ?: return
        try {
            val o = CaptureRequestOptions.Builder()
                .setCaptureRequestOption(
                    CaptureRequest.CONTROL_SCENE_MODE,
                    if (hdr) CaptureRequest.CONTROL_SCENE_MODE_HDR
                    else CaptureRequest.CONTROL_SCENE_MODE_DISABLED
                ).build()
            Camera2CameraControl.from(c.cameraControl).setCaptureRequestOptions(o)
        } catch (e: Exception) { Log.w("Camera", "hdr: ${e.message}") }
    }

    private fun applyPro() {
        val c = camera ?: return
        if (mode != Mode.PRO) return
        try {
            val o = CaptureRequestOptions.Builder()
                .setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                .setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, proIso)
                .setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, proExposure.toLong())
                .setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, proFocus.toFloat())
                .setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_MANUAL)
                .setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_GAINS,
                    RggbChannelVector(proWbR, 1f, proWbB, 1f)
                ).build()
            Camera2CameraControl.from(c.cameraControl).setCaptureRequestOptions(o)
        } catch (e: Exception) { Log.w("Camera", "pro: ${e.message}") }
    }

    private fun glideTo(target: Float) {
        val from = zoom; val steps = 15
        for (i in 1..steps) {
            mainHandler.postDelayed({ setZoom(from + (target - from) * i / steps) }, 20L * i)
        }
    }

    private fun setZoom(z: Float) {
        zoom = z.coerceIn(0.5f, 50f)
        val target = pickSensor(zoom)
        if (target.intrinsicZoomRatio != currentInfo?.intrinsicZoomRatio && !recording) {
            bindCamera(target)
        }
        val c = camera ?: return
        val info = c.cameraInfo
        val st = info.zoomState.value ?: return
        val base = info.intrinsicZoomRatio
        val want = zoom / base
        val hw = want.coerceIn(st.minZoomRatio, st.maxZoomRatio)
        c.cameraControl.setZoomRatio(hw)
        digital = max(1f, want / hw)
        refreshUi()
    }

    private fun setMode(m: Mode) {
        if (m == mode || recording) return
        mode = m
        rebuild()
    }

    private fun rebuild() {
        currentInfo?.let { bindCamera(it) }
        setZoom(zoom)
        refreshUi()
    }

    private fun onShutter() {
        if (mode == Mode.VIDEO) toggleRecord() else takePhoto()
    }

    private fun takePhoto() {
        val img = imageCaptureRef ?: return
        mainHandler.postDelayed({
            val isRaw = rawEnabled && mode == Mode.PRO
            val name = "img_${System.currentTimeMillis()}.${if (isRaw) "dng" else "jpg"}"
            val mime = if (isRaw) "image/x-adobe-dng" else "image/jpeg"
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera")
            }
            val out = ImageCapture.OutputFileOptions.Builder(contentResolver,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv).build()
            img.takePicture(out, ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(res: ImageCapture.OutputFileResults) {
                        toast("Сохранено: $name")
                    }
                    override fun onError(e: ImageCaptureException) {
                        toast("Ошибка: ${e.message}")
                    }
                })
        }, timerSec * 1000L)
    }

    private fun toggleRecord() {
        if (recording) { record?.stop(); return }
        val vc = videoCaptureRef ?: return
        val name = "vid_${System.currentTimeMillis()}.mp4"
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera")
        }
        val out = MediaStoreOutputOptions.Builder(contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI).setContentValues(cv).build()
        var pending = vc.output.prepareRecording(this, out).asPersistentRecording()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pending = pending.withAudioEnabled()
        }
        record = pending.start(ContextCompat.getMainExecutor(this)) { e ->
            if (e is VideoRecordEvent.Finalize) {
                recording = false; record = null; refreshUi()
                if (e.hasError()) toast("Ошибка: ${e.error}") else toast("Видео: $name")
            }
        }
        recording = true
        refreshUi()
    }

    private inner class OverlayView : View(this@MainActivity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; strokeWidth = dp(1).toFloat()
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (grid) {
                paint.color = 0x80FFFFFF.toInt()
                val w = width.toFloat(); val h = height.toFloat()
                canvas.drawLine(w / 3, 0f, w / 3, h, paint)
                canvas.drawLine(2 * w / 3, 0f, 2 * w / 3, h, paint)
                canvas.drawLine(0f, h / 3, w, h / 3, paint)
                canvas.drawLine(0f, 2 * h / 3, w, 2 * h / 3, paint)
            }
            if (levelOn) {
                paint.color = 0xFFFFD60A.toInt()
                paint.strokeWidth = dp(2).toFloat()
                val cx = width / 2f; val cy = height / 2f
                canvas.save()
                canvas.rotate(-roll, cx, cy)
                canvas.drawLine(cx - dp(80), cy, cx - dp(15), cy, paint)
                canvas.drawLine(cx + dp(15), cy, cx + dp(80), cy, paint)
                canvas.restore()
            }
        }
    }
}
    
