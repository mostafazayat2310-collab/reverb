package com.sadacam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.*
import android.os.*
import android.util.Range
import android.util.Size
import android.view.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var textureView: TextureView
    private lateinit var gridOverlay: View
    private lateinit var timerText: TextView
    private lateinit var meterBar: View
    private lateinit var recordBtn: View
    private lateinit var studioPanel: LinearLayout
    private lateinit var cinemaPanel: LinearLayout

    private lateinit var reverbSeek: SeekBar
    private lateinit var denoiseSeek: SeekBar
    private lateinit var doublerSeek: SeekBar
    private lateinit var warmthSeek: SeekBar
    private lateinit var skinSeek: SeekBar
    private lateinit var exposureSeek: SeekBar

    private lateinit var reverbVal: TextView
    private lateinit var denoiseVal: TextView
    private lateinit var doublerVal: TextView
    private lateinit var warmthVal: TextView
    private lateinit var skinVal: TextView
    private lateinit var exposureVal: TextView

    private val modeButtons = mutableMapOf<AudioMode, TextView>()
    private val lutButtons = mutableMapOf<CinemaLut, TextView>()

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var isFrontCamera = true
    private var flashOn = false
    private var exposureRange: Range<Int> = Range(-6, 6)

    private var glPipeline: GlPipeline? = null
    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var previewWidth = 1080
    private var previewHeight = 1920
    private val dsp = VocalDspProcessor(44100)
    private var recorder: StudioRecorder? = null
    private var isRecording = false
    private var monitorOn = false
    private var recordStartMs = 0L

    private val uiHandler = Handler(Looper.getMainLooper())
    private val timerRunnable = object : Runnable {
        override fun run() {
            if (isRecording) {
                val sec = ((System.currentTimeMillis() - recordStartMs) / 1000).toInt()
                timerText.text = String.format("● %02d:%02d", sec / 60, sec % 60)
                uiHandler.postDelayed(this, 500)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        if (hasPermissions()) {
            setupTextureListener()
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                101
            )
        }
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        textureView = TextureView(this)
        root.addView(textureView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // Rule-of-thirds studio framing grid
        gridOverlay = object : View(this) {
            private val p = Paint().apply {
                color = Color.parseColor("#44FFFFFF")
                strokeWidth = 2f
            }
            override fun onDraw(canvas: Canvas) {
                val w = width.toFloat()
                val h = height.toFloat()
                canvas.drawLine(w / 3f, 0f, w / 3f, h, p)
                canvas.drawLine(2f * w / 3f, 0f, 2f * w / 3f, h, p)
                canvas.drawLine(0f, h / 3f, w, h / 3f, p)
                canvas.drawLine(0f, 2f * h / 3f, w, 2f * h / 3f, p)
            }
        }.apply { visibility = View.GONE }
        root.addView(gridOverlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // Top Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 44, 24, 16)
            setBackgroundColor(Color.parseColor("#66000000"))
        }

        val switchBtn = createPill("تبديل", false) {
            if (!isRecording) {
                isFrontCamera = !isFrontCamera
                flashOn = false
                reopenCamera()
            }
        }

        val gridBtn = createPill("شبكة", false) {
            val show = gridOverlay.visibility != View.VISIBLE
            gridOverlay.visibility = if (show) View.VISIBLE else View.GONE
        }

        timerText = TextView(this).apply {
            text = "1080p • 44.1k"
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val flashBtn = createPill("فلاش", false) {
            if (!isFrontCamera) {
                flashOn = !flashOn
                updateRepeatingRequest()
            } else {
                Toast.makeText(this, "الفلاش للكاميرا الخلفية", Toast.LENGTH_SHORT).show()
            }
        }

        topBar.addView(switchBtn)
        topBar.addView(gridBtn)
        topBar.addView(timerText)
        topBar.addView(flashBtn)
        root.addView(topBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ))

        // Bottom Studio Dock
        val bottomDock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(20, 14, 20, 44)
            setBackgroundColor(Color.parseColor("#AA0B0B0E"))
        }

        // Collapsible Audio Studio Mixer Panel
        studioPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(20, 14, 20, 14)
            background = GradientDrawable().apply {
                cornerRadius = 28f
                setColor(Color.parseColor("#CC18181D"))
                setStroke(2, Color.parseColor("#33FFFFFF"))
            }
        }
        val r1 = makeSliderRow("الصدى (Reverb)", 55) { p ->
            dsp.reverbMix = (p / 100f) * 0.65f
            reverbVal.text = "$p%"
        }
        reverbSeek = r1.second; reverbVal = r1.third
        studioPanel.addView(r1.first)

        val r2 = makeSliderRow("عزل الضوضاء", 80) { p ->
            dsp.denoiseStrength = p / 100f
            denoiseVal.text = "$p%"
        }
        denoiseSeek = r2.second; denoiseVal = r2.third
        studioPanel.addView(r2.first)

        val r3 = makeSliderRow("امتلاء الصوت", 55) { p ->
            dsp.doublerMix = (p / 100f) * 0.40f
            doublerVal.text = "$p%"
        }
        doublerSeek = r3.second; doublerVal = r3.third
        studioPanel.addView(r3.first)

        val r4 = makeSliderRow("دفء الصوت", 50) { p ->
            dsp.warmthDb = (p - 25) / 10f
            warmthVal.text = String.format("%+.1fdB", dsp.warmthDb)
        }
        warmthSeek = r4.second; warmthVal = r4.third
        studioPanel.addView(r4.first)

        val monitorBtn = createPill("سماع لايف (سماعة): مقفول", false) {
            monitorOn = !monitorOn
            recorder?.monitorEnabled = monitorOn
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 8 }
            gravity = Gravity.CENTER
            setOnClickListener {
                monitorOn = !monitorOn
                recorder?.monitorEnabled = monitorOn
                stylePill(this, if (monitorOn) "سماع لايف (سماعة): شغال" else "سماع لايف (سماعة): مقفول", monitorOn)
            }
        }
        studioPanel.addView(monitorBtn)
        bottomDock.addView(studioPanel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = 12 })

        // Collapsible Cinema & Skin Panel
        cinemaPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(20, 14, 20, 14)
            background = GradientDrawable().apply {
                cornerRadius = 28f
                setColor(Color.parseColor("#CC18181D"))
                setStroke(2, Color.parseColor("#33FFFFFF"))
            }
        }
        val lutRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        CinemaLut.values().forEach { lut ->
            val btn = createPill(lut.labelAr, lut == CinemaLut.WARM_FILM) {
                glPipeline?.lutMode = lut.id
                updateLutPills(lut)
            }
            lutRow.addView(btn, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(6, 0, 6, 10) })
            lutButtons[lut] = btn
        }
        cinemaPanel.addView(lutRow)

        val rSkin = makeSliderRow("تنعيم البشرة", 35) { p ->
            glPipeline?.skinSmooth = p / 100f
            skinVal.text = "$p%"
        }
        skinSeek = rSkin.second; skinVal = rSkin.third
        cinemaPanel.addView(rSkin.first)

        val rExp = makeSliderRow("الإضاءة", 50) { p ->
            val min = exposureRange.lower
            val max = exposureRange.upper
            val ae = min + ((p / 100f) * (max - min)).toInt()
            previewRequestBuilder?.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ae)
            updateRepeatingRequest()
            exposureVal.text = if (ae >= 0) "+$ae" else "$ae"
        }
        exposureSeek = rExp.second; exposureVal = rExp.third
        cinemaPanel.addView(rExp.first)

        bottomDock.addView(cinemaPanel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = 12 })

        // Audio Mode Presets Row
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        AudioMode.values().forEach { mode ->
            val btn = createPill(mode.labelAr, mode == dsp.mode) {
                applyAudioMode(mode)
            }
            modeRow.addView(btn, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(8, 0, 8, 12) })
            modeButtons[mode] = btn
        }
        bottomDock.addView(modeRow)

        // Live Audio Level Meter
        val meterTrack = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#33FFFFFF"))
            layoutParams = LinearLayout.LayoutParams(420, 8).apply { bottomMargin = 18 }
        }
        meterBar = View(this).apply {
            setBackgroundColor(Color.parseColor("#4ADE80"))
            layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        meterTrack.addView(meterBar)
        bottomDock.addView(meterTrack)

        // Action Row: [Audio Studio] [Record] [Cinema]
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val audioDrawerBtn = createPill("استوديو الصوت", false) {
            cinemaPanel.visibility = View.GONE
            studioPanel.visibility = if (studioPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        recordBtn = View(this).apply {
            val size = 164
            layoutParams = LinearLayout.LayoutParams(size, size).apply { setMargins(48, 0, 48, 0) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#EF4444"))
                setStroke(10, Color.WHITE)
            }
            setOnClickListener { toggleRecording() }
        }

        val cinemaDrawerBtn = createPill("الفلاتر والإضاءة", false) {
            studioPanel.visibility = View.GONE
            cinemaPanel.visibility = if (cinemaPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        actionRow.addView(audioDrawerBtn)
        actionRow.addView(recordBtn)
        actionRow.addView(cinemaDrawerBtn)
        bottomDock.addView(actionRow)

        root.addView(bottomDock, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ))

        setContentView(root)
    }

    private fun makeSliderRow(
        title: String,
        initialPct: Int,
        onChange: (Int) -> Unit
    ): Triple<LinearLayout, SeekBar, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 6, 0, 6)
        }
        val label = TextView(this).apply {
            text = title
            setTextColor(Color.LTGRAY)
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(220, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val valTv = TextView(this).apply {
            text = "$initialPct%"
            setTextColor(Color.parseColor("#FBBF24"))
            textSize = 12f
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(110, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val seek = SeekBar(this).apply {
            max = 100
            progress = initialPct
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) onChange(p)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        row.addView(valTv)
        row.addView(seek)
        row.addView(label)
        return Triple(row, seek, valTv)
    }

    private fun applyAudioMode(mode: AudioMode) {
        dsp.mode = mode
        dsp.reverbMix = mode.defaultReverb
        dsp.denoiseStrength = mode.defaultDenoise
        dsp.doublerMix = mode.defaultDoubler

        val revP = (mode.defaultReverb * 100 / 0.65f).toInt().coerceIn(0, 100)
        val denP = (mode.defaultDenoise * 100).toInt().coerceIn(0, 100)
        val dblP = (mode.defaultDoubler * 100 / 0.40f).toInt().coerceIn(0, 100)

        reverbSeek.progress = revP; reverbVal.text = "$revP%"
        denoiseSeek.progress = denP; denoiseVal.text = "$denP%"
        doublerSeek.progress = dblP; doublerVal.text = "$dblP%"

        modeButtons.forEach { (m, tv) -> stylePill(tv, m.labelAr, m == mode) }
    }

    private fun updateLutPills(active: CinemaLut) {
        lutButtons.forEach { (lut, tv) -> stylePill(tv, lut.labelAr, lut == active) }
    }

    private fun createPill(label: String, active: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            textSize = 13f
            setPadding(28, 14, 28, 14)
            stylePill(this, label, active)
            setOnClickListener { onClick() }
        }
    }

    private fun stylePill(tv: TextView, label: String, active: Boolean) {
        tv.text = label
        tv.setTextColor(if (active) Color.BLACK else Color.WHITE)
        tv.background = GradientDrawable().apply {
            cornerRadius = 50f
            setColor(if (active) Color.parseColor("#FBBF24") else Color.parseColor("#44FFFFFF"))
        }
    }

    private fun toggleRecording() {
        if (!isRecording) {
            val rec = StudioRecorder(
                context = this,
                dsp = dsp,
                width = 1080,
                height = 1920,
                onMeterUpdate = { level ->
                    uiHandler.post {
                        val lp = meterBar.layoutParams
                        lp.width = (420 * (level * 3.5f).coerceIn(0f, 1f)).toInt()
                        meterBar.layoutParams = lp
                    }
                },
                onSaved = { name ->
                    uiHandler.post {
                        Toast.makeText(this, "تم حفظ الفيديو في Movies/SadaStudio: $name", Toast.LENGTH_LONG).show()
                    }
                }
            ).apply { monitorEnabled = this@MainActivity.monitorOn }

            val encSurface = rec.start()
            cameraHandler?.post { glPipeline?.setEncoderSurface(encSurface) }
            recorder = rec
            isRecording = true
            recordStartMs = System.currentTimeMillis()
            uiHandler.post(timerRunnable)
            (recordBtn.background as? GradientDrawable)?.apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 34f
            }
        } else {
            isRecording = false
            cameraHandler?.post { glPipeline?.setEncoderSurface(null) }
            Thread {
                recorder?.stop()
                recorder = null
            }.start()
            timerText.text = "1080p • 44.1k"
            (recordBtn.background as? GradientDrawable)?.apply {
                shape = GradientDrawable.OVAL
            }
            val lp = meterBar.layoutParams
            lp.width = 0
            meterBar.layoutParams = lp
        }
    }

    private fun setupTextureListener() {
        if (textureView.isAvailable) {
            startPipelineAndCamera(textureView.surfaceTexture!!, textureView.width, textureView.height)
            return
        }
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
                startPipelineAndCamera(surface, w, h)
            }
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) {
                previewWidth = w
                previewHeight = h
            }
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }
    }

    private fun startPipelineAndCamera(surface: SurfaceTexture, w: Int, h: Int) {
        previewWidth = w
        previewHeight = h
        if (cameraThread == null) {
            cameraThread = HandlerThread("SadaStudioThread").apply { start() }
            cameraHandler = Handler(cameraThread!!.looper)
        }
        cameraHandler?.post {
            if (glPipeline == null) {
                glPipeline = GlPipeline(Surface(surface))
                cameraSurfaceTexture = SurfaceTexture(glPipeline!!.getOesTextureId()).apply {
                    setOnFrameAvailableListener({ st ->
                        glPipeline?.drawFrame(st, previewWidth, previewHeight, 1080, 1920)
                    }, cameraHandler)
                }
            }
            openCamera()
        }
    }

    private fun chooseBestSize(mgr: CameraManager, camId: String): Size {
        val chars = mgr.getCameraCharacteristics(camId)
        exposureRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(-6, 6)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: return Size(1280, 720)
        return sizes
            .filter { it.width <= 1920 && it.height <= 1080 }
            .minByOrNull { abs((it.width.toFloat() / it.height) - (16f / 9f)) * 1000f - it.width }
            ?: sizes.first()
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        try {
            val mgr = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val targetFacing = if (isFrontCamera) CameraCharacteristics.LENS_FACING_FRONT
            else CameraCharacteristics.LENS_FACING_BACK

            val camId = mgr.cameraIdList.firstOrNull { id ->
                mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
            } ?: mgr.cameraIdList.first()

            val bestSize = chooseBestSize(mgr, camId)
            cameraSurfaceTexture?.setDefaultBufferSize(bestSize.width, bestSize.height)

            mgr.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    cameraDevice = cam
                    val st = cameraSurfaceTexture ?: return
                    val targetSurface = Surface(st)
                    cam.createCaptureSession(listOf(targetSurface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            captureSession = session
                            previewRequestBuilder = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(targetSurface)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            }
                            updateRepeatingRequest()
                        }
                        override fun onConfigureFailed(session: CameraCaptureSession) {}
                    }, cameraHandler)
                }
                override fun onDisconnected(cam: CameraDevice) { cam.close() }
                override fun onError(cam: CameraDevice, error: Int) { cam.close() }
            }, cameraHandler)
        } catch (_: Exception) {}
    }

    private fun updateRepeatingRequest() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        try {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (flashOn && !isFrontCamera) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (_: Exception) {}
    }

    private fun reopenCamera() {
        cameraHandler?.post {
            try { captureSession?.close() } catch (_: Exception) {}
            try { cameraDevice?.close() } catch (_: Exception) {}
            captureSession = null
            cameraDevice = null
            openCamera()
        }
    }

    private fun hasPermissions(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (hasPermissions()) setupTextureListener()
        else Toast.makeText(this, "التطبيق يحتاج إذن الكاميرا والمايك", Toast.LENGTH_LONG).show()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isRecording) recorder?.stop()
        try { captureSession?.close() } catch (_: Exception) {}
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraHandler?.post { glPipeline?.release() }
        cameraThread?.quitSafely()
    }
}
