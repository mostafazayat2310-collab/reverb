package com.sadacam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.*
import android.os.*
import android.util.Size
import android.view.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var textureView: TextureView
    private lateinit var timerText: TextView
    private lateinit var meterBar: View
    private lateinit var recordBtn: View
    private lateinit var cinemaBtn: TextView
    private lateinit var reverbLabel: TextView
    private lateinit var reverbSeek: SeekBar
    private val modeButtons = mutableMapOf<AudioMode, TextView>()

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var isFrontCamera = true

    private var glPipeline: GlPipeline? = null
    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var previewWidth = 1080
    private var previewHeight = 1920
    private val dsp = VocalDspProcessor(44100)
    private var recorder: StudioRecorder? = null
    private var isRecording = false
    private var recordStartMs = 0L

    private val uiHandler = Handler(Looper.getMainLooper())
    private val timerRunnable = object : Runnable {
        override fun run() {
            if (isRecording) {
                val sec = ((System.currentTimeMillis() - recordStartMs) / 1000).toInt()
                timerText.text = String.format("%02d:%02d", sec / 60, sec % 60)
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

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(32, 48, 32, 16)
        }

        val switchBtn = createPill("تبديل الكاميرا", false) {
            if (!isRecording) {
                isFrontCamera = !isFrontCamera
                reopenCamera()
            }
        }

        timerText = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        cinemaBtn = createPill("سينما: شغال", true) {
            val next = !(glPipeline?.cinematicEnabled ?: true)
            glPipeline?.cinematicEnabled = next
            stylePill(cinemaBtn, if (next) "سينما: شغال" else "سينما: مقفول", next)
        }

        topBar.addView(switchBtn)
        topBar.addView(timerText)
        topBar.addView(cinemaBtn)
        root.addView(topBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ))

        val bottomBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(28, 20, 28, 52)
            setBackgroundColor(Color.parseColor("#880E0E0E"))
        }

        // Audio Mode Pills
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        AudioMode.values().forEach { mode ->
            val btn = createPill(mode.labelAr, mode == dsp.mode) {
                dsp.mode = mode
                dsp.reverbMix = mode.defaultReverb
                reverbSeek.progress = (mode.defaultReverb * 100 / 0.65f).toInt().coerceIn(0, 100)
                reverbLabel.text = "الصدى: ${reverbSeek.progress}%"
                updateModePills()
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(12, 0, 12, 12) }
            modeRow.addView(btn, lp)
            modeButtons[mode] = btn
        }
        bottomBox.addView(modeRow)

        // Reverb Mix Slider
        val revRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(24, 4, 24, 14) }
        }
        reverbLabel = TextView(this).apply {
            text = "الصدى: 52%"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(0, 0, 16, 0)
        }
        reverbSeek = SeekBar(this).apply {
            max = 100
            progress = (dsp.reverbMix * 100 / 0.65f).toInt().coerceIn(0, 100)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) {
                        dsp.reverbMix = (p / 100f) * 0.65f
                    }
                    reverbLabel.text = "الصدى: $p%"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        revRow.addView(reverbSeek)
        revRow.addView(reverbLabel)
        bottomBox.addView(revRow)

        // Live Audio Level Meter
        val meterTrack = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#33FFFFFF"))
            layoutParams = LinearLayout.LayoutParams(360, 8).apply {
                bottomMargin = 24
            }
        }
        meterBar = View(this).apply {
            setBackgroundColor(Color.parseColor("#4ADE80"))
            layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        meterTrack.addView(meterBar)
        bottomBox.addView(meterTrack)

        // Record Button
        recordBtn = View(this).apply {
            val size = 166
            layoutParams = LinearLayout.LayoutParams(size, size)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#EF4444"))
                setStroke(10, Color.WHITE)
            }
            setOnClickListener { toggleRecording() }
        }
        bottomBox.addView(recordBtn)

        root.addView(bottomBox, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ))

        setContentView(root)
    }

    private fun createPill(label: String, active: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            textSize = 14f
            setPadding(36, 16, 36, 16)
            stylePill(this, label, active)
            setOnClickListener { onClick() }
        }
    }

    private fun stylePill(tv: TextView, label: String, active: Boolean) {
        tv.text = label
        tv.setTextColor(if (active) Color.BLACK else Color.WHITE)
        tv.background = GradientDrawable().apply {
            cornerRadius = 50f
            setColor(if (active) Color.parseColor("#FBBF24") else Color.parseColor("#55000000"))
            setStroke(2, Color.parseColor("#55FFFFFF"))
        }
    }

    private fun updateModePills() {
        modeButtons.forEach { (mode, tv) ->
            stylePill(tv, mode.labelAr, mode == dsp.mode)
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
                        lp.width = (360 * (level * 3.5f).coerceIn(0f, 1f)).toInt()
                        meterBar.layoutParams = lp
                    }
                },
                onSaved = { name ->
                    uiHandler.post {
                        Toast.makeText(this, "تم حفظ الفيديو: $name", Toast.LENGTH_LONG).show()
                    }
                }
            )
            val encSurface = rec.start()
            cameraHandler?.post { glPipeline?.setEncoderSurface(encSurface) }
            recorder = rec
            isRecording = true
            recordStartMs = System.currentTimeMillis()
            uiHandler.post(timerRunnable)
            (recordBtn.background as? GradientDrawable)?.apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 32f
            }
        } else {
            isRecording = false
            cameraHandler?.post { glPipeline?.setEncoderSurface(null) }
            Thread {
                recorder?.stop()
                recorder = null
            }.start()
            timerText.text = "00:00"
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
            cameraThread = HandlerThread("SadaCamThread").apply { start() }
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
                            val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(targetSurface)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            }
                            session.setRepeatingRequest(req.build(), null, cameraHandler)
                        }
                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            uiHandler.post {
                                Toast.makeText(this@MainActivity, "فشل تشغيل الكاميرا", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }, cameraHandler)
                }
                override fun onDisconnected(cam: CameraDevice) { cam.close() }
                override fun onError(cam: CameraDevice, error: Int) {
                    cam.close()
                    uiHandler.post {
                        Toast.makeText(this@MainActivity, "خطأ في الكاميرا: $error", Toast.LENGTH_SHORT).show()
                    }
                }
            }, cameraHandler)
        } catch (e: Exception) {
            uiHandler.post {
                Toast.makeText(this, "تعذر فتح الكاميرا: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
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
