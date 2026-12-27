package com.shareaudio.offline

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executor
import kotlin.math.abs

class QrScannerActivity : Activity() {

    companion object {
        const val EXTRA_QR = "qr"
    }

    private lateinit var preview: TextureView
    private lateinit var btnTorch: Button
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var reader: ImageReader? = null
    private var camThread: HandlerThread? = null
    private var camHandler: Handler? = null
    private val camLock = Any()
    private val qrReader = QRCodeReader()
    private val hints = mapOf<DecodeHintType, Any>(DecodeHintType.TRY_HARDER to true)

    private var camW = 640
    private var camH = 480
    private var sensorOrientation = 90
    private var availableAfModes: IntArray = IntArray(0)
    private var hasFlash = false
    private var torchOn = false
    private var yDataReusable = ByteArray(0)
    @Volatile private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 30) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        } else if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT < 35) {
            @Suppress("DEPRECATION")
            window.statusBarColor = AltairTheme.BG
            @Suppress("DEPRECATION")
            window.navigationBarColor = AltairTheme.BG
        }

        val root = FrameLayout(this).apply { setBackgroundColor(AltairTheme.BG) }

        preview = TextureView(this)
        root.addView(
            preview,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )

        val overlay = ViewfinderOverlay(this)
        root.addView(
            overlay,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )

        val hint = TextView(this).apply {
            text = "Escanea el código QR de WingBeat"
            setTextColor(AltairTheme.TXT)
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        root.addView(
            hint,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP
            ).apply { topMargin = AltairTheme.dp(this@QrScannerActivity, 56) }
        )

        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        btnTorch = Button(this).apply {
            text = "Linterna"
            setTextColor(AltairTheme.LAV)
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            background = AltairTheme.pill(this@QrScannerActivity, 0xCC141022.toInt(), AltairTheme.STROKE_IN, 16)
            visibility = View.GONE
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                toggleTorch()
            }
        }
        bottomBar.addView(
            btnTorch,
            LinearLayout.LayoutParams(
                AltairTheme.dp(this, 124), AltairTheme.dp(this, 48)
            ).apply { rightMargin = AltairTheme.dp(this@QrScannerActivity, 12) }
        )

        val cancel = Button(this).apply {
            text = "Cancelar"
            setTextColor(AltairTheme.LAV)
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            background = AltairTheme.pill(this@QrScannerActivity, 0xCC141022.toInt(), AltairTheme.STROKE_IN, 16)
            setOnClickListener { finish() }
        }
        bottomBar.addView(
            cancel,
            LinearLayout.LayoutParams(AltairTheme.dp(this, 148), AltairTheme.dp(this, 48))
        )

        root.addView(
            bottomBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = AltairTheme.dp(this@QrScannerActivity, 40) }
        )

        val hintBaseTop = AltairTheme.dp(this, 24)
        val bottomBaseBot = AltairTheme.dp(this, 24)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val topInset: Int
            val botInset: Int
            val leftInset: Int
            val rightInset: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                topInset = bars.top
                botInset = bars.bottom
                leftInset = bars.left
                rightInset = bars.right
            } else {
                @Suppress("DEPRECATION")
                val l = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                val t = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                val r = insets.systemWindowInsetRight
                @Suppress("DEPRECATION")
                val b = insets.systemWindowInsetBottom
                if (Build.VERSION.SDK_INT >= 28) {
                    val cut = insets.displayCutout
                    topInset = maxOf(t, cut?.safeInsetTop ?: 0)
                    botInset = maxOf(b, cut?.safeInsetBottom ?: 0)
                    leftInset = maxOf(l, cut?.safeInsetLeft ?: 0)
                    rightInset = maxOf(r, cut?.safeInsetRight ?: 0)
                } else {
                    topInset = t
                    botInset = b
                    leftInset = l
                    rightInset = r
                }
            }
            (hint.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.topMargin = hintBaseTop + topInset
                lp.leftMargin = leftInset + AltairTheme.dp(this, 16)
                lp.rightMargin = rightInset + AltairTheme.dp(this, 16)
                hint.layoutParams = lp
            }
            (bottomBar.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.bottomMargin = bottomBaseBot + botInset
                lp.leftMargin = leftInset + AltairTheme.dp(this, 16)
                lp.rightMargin = rightInset + AltairTheme.dp(this, 16)
                bottomBar.layoutParams = lp
            }
            insets
        }

        setContentView(root)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyPreviewTransform(preview.width, preview.height)
    }

    override fun onResume() {
        super.onResume()
        done = false
        camThread = HandlerThread("WB-Cam").also {
            it.start()
            camHandler = Handler(it.looper)
        }
        if (preview.isAvailable) {
            openCamera()
        } else {
            preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    applyPreviewTransform(w, h)
                    openCamera()
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    applyPreviewTransform(w, h)
                }
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
    }

    override fun onPause() {
        closeCamera()
        camThread?.quitSafely()
        camThread = null
        camHandler = null
        super.onPause()
    }

    private fun toggleTorch() {
        synchronized(camLock) {
            val s = session ?: return
            val b = previewBuilder ?: return
            if (!hasFlash) return
            torchOn = !torchOn
            b.set(
                CaptureRequest.FLASH_MODE,
                if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
            try {
                s.setRepeatingRequest(b.build(), null, camHandler)
            } catch (_: Exception) {
            }
            btnTorch.text = if (torchOn) "Apagar" else "Linterna"
            btnTorch.background = AltairTheme.pill(
                this,
                if (torchOn) AltairTheme.VIOLET_DK else 0xCC141022.toInt(),
                if (torchOn) AltairTheme.LAV else AltairTheme.STROKE_IN,
                16
            )
        }
    }

    private fun currentDisplayRotation(): Int = if (Build.VERSION.SDK_INT >= 30) {
        display?.rotation ?: Surface.ROTATION_0
    } else {
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.rotation
    }

    private fun applyPreviewTransform(viewW: Int, viewH: Int) {
        if (viewW <= 0 || viewH <= 0 || camW <= 0 || camH <= 0) return
        val rotation = currentDisplayRotation()
        val m = Matrix()
        val viewRect = RectF(0f, 0f, viewW.toFloat(), viewH.toFloat())
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()

        // Natural buffer orientation works for both portrait-native phones (90/270) and landscape tablets/Chromebooks (0/180)
        val sensorIsPortrait = sensorOrientation == 90 || sensorOrientation == 270
        val natW = if (sensorIsPortrait) camH.toFloat() else camW.toFloat()
        val natH = if (sensorIsPortrait) camW.toFloat() else camH.toFloat()

        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            val bufferRect = RectF(0f, 0f, natW, natH)
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
            m.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = maxOf(viewW.toFloat() / natH, viewH.toFloat() / natW)
            m.postScale(scale, scale, centerX, centerY)
            m.postRotate((90 * (rotation - 2)).toFloat(), centerX, centerY)
        } else {
            val bufRatio = natW / natH
            val viewRatio = viewW.toFloat() / viewH.toFloat()
            val scaleX = if (viewRatio > bufRatio) 1f else bufRatio / viewRatio
            val scaleY = if (viewRatio > bufRatio) viewRatio / bufRatio else 1f
            m.setScale(scaleX, scaleY, centerX, centerY)
            if (rotation == Surface.ROTATION_180) {
                m.postRotate(180f, centerX, centerY)
            }
        }
        preview.setTransform(m)
    }

    private fun openCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            finish()
            return
        }
        val cm = getSystemService(CAMERA_SERVICE) as? CameraManager ?: run {
            finish()
            return
        }
        try {
            var camId: String? = null
            for (id in cm.cameraIdList) {
                val facing = cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                    camId = id
                    break
                }
            }
            if (camId == null && cm.cameraIdList.isNotEmpty()) camId = cm.cameraIdList[0]
            val selectedId = camId ?: run { finish(); return }

            val chars = cm.getCameraCharacteristics(selectedId)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            availableAfModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
            hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            runOnUiThread { btnTorch.visibility = if (hasFlash) View.VISIBLE else View.GONE }

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
            if (sizes != null) {
                var bestDiff = Int.MAX_VALUE
                for (sz in sizes) {
                    if (sz.width in 480..1280) {
                        val diff = abs(sz.width - 960)
                        if (diff < bestDiff) {
                            bestDiff = diff
                            camW = sz.width
                            camH = sz.height
                        }
                    }
                }
            }
            runOnUiThread { applyPreviewTransform(preview.width, preview.height) }

            synchronized(camLock) {
                reader = ImageReader.newInstance(camW, camH, ImageFormat.YUV_420_888, 2).apply {
                    setOnImageAvailableListener(::onFrame, camHandler)
                }
            }
            cm.openCamera(selectedId, object : CameraDevice.StateCallback() {
                override fun onOpened(c: CameraDevice) {
                    synchronized(camLock) { camera = c }
                    startPreview()
                }
                override fun onDisconnected(c: CameraDevice) {
                    c.close()
                    synchronized(camLock) { camera = null }
                }
                override fun onError(c: CameraDevice, e: Int) {
                    c.close()
                    synchronized(camLock) { camera = null }
                }
            }, camHandler)
        } catch (_: Throwable) {
            finish()
        }
    }

    private fun startPreview() {
        synchronized(camLock) {
            val cam = camera ?: return
            val ir = reader ?: return
            if (!preview.isAvailable) return
            try {
                val st = preview.surfaceTexture ?: return
                st.setDefaultBufferSize(camW, camH)
                val s1 = Surface(st)
                previewSurface = s1
                val s2 = ir.surface
                val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(s1)
                    addTarget(s2)
                    when {
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in availableAfModes ->
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        CaptureRequest.CONTROL_AF_MODE_AUTO in availableAfModes ->
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                    }
                    if (torchOn && hasFlash) set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                }
                previewBuilder = b
                val stateCb = object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        synchronized(camLock) {
                            if (camera == null) return
                            session = s
                            try { s.setRepeatingRequest(b.build(), null, camHandler) } catch (_: Exception) {}
                        }
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {}
                }
                if (Build.VERSION.SDK_INT >= 28) {
                    val outputs = listOf(OutputConfiguration(s1), OutputConfiguration(s2))
                    val executor = Executor { r -> camHandler?.post(r) }
                    val sessionCfg = SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR,
                        outputs,
                        executor,
                        stateCb
                    )
                    cam.createCaptureSession(sessionCfg)
                } else {
                    @Suppress("DEPRECATION")
                    cam.createCaptureSession(listOf(s1, s2), stateCb, camHandler)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun onFrame(ir: ImageReader) {
        synchronized(camLock) {
            if (done || reader == null) return
            try {
                ir.acquireLatestImage()?.use { img ->
                    val yPlane = img.planes[0]
                    val buf = yPlane.buffer
                    buf.rewind()
                    val w = img.width
                    val h = img.height
                    val stride = yPlane.rowStride
                    val needed = w * h
                    if (yDataReusable.size != needed) {
                        yDataReusable = ByteArray(needed)
                    }
                    val yData = yDataReusable
                    if (stride == w) {
                        buf.get(yData, 0, minOf(needed, buf.remaining()))
                    } else {
                        for (r in 0 until h) {
                            val pos = r * stride
                            if (pos >= buf.limit()) break
                            buf.position(pos)
                            buf.get(yData, r * w, minOf(w, buf.remaining()))
                        }
                    }
                    val src = PlanarYUVLuminanceSource(yData, w, h, 0, 0, w, h, false)
                    val bmp = BinaryBitmap(HybridBinarizer(src))
                    val res = qrReader.decode(bmp, hints)
                    val txt = res?.text
                    if (txt != null && NetworkUtils.isSupportedQrPrefix(txt)) {
                        done = true
                        runOnUiThread {
                            if (!isFinishing) {
                                preview.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                setResult(RESULT_OK, Intent().putExtra(EXTRA_QR, txt))
                                finish()
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                qrReader.reset()
            }
        }
    }

    private fun closeCamera() {
        synchronized(camLock) {
            done = true
            torchOn = false
            previewBuilder = null
            session?.let { try { it.close() } catch (_: Exception) {} }
            session = null
            camera?.let { try { it.close() } catch (_: Exception) {} }
            camera = null
            previewSurface?.let { try { it.release() } catch (_: Exception) {} }
            previewSurface = null
            reader?.let { try { it.close() } catch (_: Exception) {} }
            reader = null
        }
    }

    private class ViewfinderOverlay(ctx: android.content.Context) : View(ctx) {
        private val dimPaint = Paint().apply { color = Color.argb(140, 11, 8, 20) }
        private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }
        private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = AltairTheme.LAV
            strokeWidth = AltairTheme.dpf(ctx, 2.5f)
        }
        private val rect = RectF()
        private val maxBoxSz = AltairTheme.dp(ctx, 240).toFloat()
        private val cornerR = AltairTheme.dp(ctx, 24).toFloat()

        init {
            setLayerType(LAYER_TYPE_HARDWARE, null)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            val boxSz = minOf(maxBoxSz, minOf(w, h) * 0.60f).coerceAtLeast(120f)
            val left = (w - boxSz) / 2f
            val top = (h - boxSz) / 2f
            rect.set(left, top, left + boxSz, top + boxSz)
        }

        override fun onDraw(c: Canvas) {
            c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)
            c.drawRoundRect(rect, cornerR, cornerR, clearPaint)
            c.drawRoundRect(rect, cornerR, cornerR, framePaint)
        }
    }
}
