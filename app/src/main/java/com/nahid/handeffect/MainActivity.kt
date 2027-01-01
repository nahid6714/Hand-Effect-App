package com.nahid.handeffect

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class MainActivity : ComponentActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var meterText: TextView
    private lateinit var hintText: TextView
    private val modeButtons = mutableListOf<Pair<EffectMode, Button>>()

    private var cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var handLandmarker: HandLandmarker? = null
    private var faceLandmarker: FaceLandmarker? = null
    @Volatile private var maskModeActive = false
    private var usingGpu = true
    private var lensFacing = CameraSelector.LENS_FACING_FRONT

    private val lastTimestamp = AtomicLong(0)
    private val frameInFlight = AtomicBoolean(false)

    // Reused every frame (no per-frame bitmap/array allocation = less GC lag).
    private var frameBitmap: Bitmap? = null
    private var rowBuffer: ByteArray? = null
    private val handArrays = arrayOf(FloatArray(21 * 2), FloatArray(21 * 2))
    private var faceArray: FloatArray? = null

    // Meter state
    private var resultCount = 0
    private var meterWindowStart = SystemClock.uptimeMillis()
    private var latencyEma = 0.0

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startPipeline()
            } else {
                Toast.makeText(this, "ক্যামেরার অনুমতি ছাড়া এফেক্ট চলবে না", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        UpdateChecker.check(this)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startPipeline()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        handLandmarker?.close()
        faceLandmarker?.close()
    }

    // ---------- UI ----------

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        previewView = PreviewView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
            // PERFORMANCE mode keeps the preview on the GPU surface path.
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
        }
        root.addView(previewView)

        overlay = OverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(overlay)

        // Top meter bar: FPS + latency so smoothness can be verified on screen.
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(28, 36, 28, 12)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP
            )
        }
        val title = TextView(this).apply {
            text = "হ্যান্ড এফেক্ট"
            setTextColor(Color.WHITE)
            textSize = 20f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        meterText = TextView(this).apply {
            text = "FPS — · লেটেন্সি —"
            setTextColor(Color.rgb(125, 249, 255))
            textSize = 15f
        }
        topBar.addView(title)
        topBar.addView(meterText)
        root.addView(topBar)

        hintText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(32, 8, 32, 8)
            background = pillBackground(Color.argb(140, 0, 0, 0))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = 150 }
        }
        root.addView(hintText)

        // Bottom controls
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 10, 20, 44)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
            )
        }
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        addModeButton(modeRow, EffectMode.XRAY, "এক্স-রে হাত")
        addModeButton(modeRow, EffectMode.DRAW, "লাইন আঁকো")
        addModeButton(modeRow, EffectMode.GUITAR, "গিটার তার")
        addModeButton(modeRow, EffectMode.MASK, "মাস্ক")
        bottom.addView(modeRow)

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 14, 0, 0)
        }
        actionRow.addView(actionButton("ক্যামেরা বদলাও") {
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
                CameraSelector.LENS_FACING_BACK
            } else {
                CameraSelector.LENS_FACING_FRONT
            }
            overlay.mirrorX = lensFacing == CameraSelector.LENS_FACING_FRONT
            overlay.clearStrings()
            startCamera()
        })
        actionRow.addView(actionButton("লাইন মুছো") { overlay.clearStrings() })
        actionRow.addView(actionButton("AR আঁকো") {
            startActivity(Intent(this, ArDrawActivity::class.java))
        })
        actionRow.addView(actionButton("মাস্ক বদলাও") {
            val styles = MaskStyle.values()
            val next = styles[(overlay.maskStyle.ordinal + 1) % styles.size]
            overlay.maskStyle = next
            if (overlay.mode != EffectMode.MASK) setMode(EffectMode.MASK)
            hintText.text = "মাস্ক: ${next.label} — মুখ দেখালেই বসবে"
        })
        bottom.addView(actionRow)
        root.addView(bottom)

        setContentView(root)
        setMode(EffectMode.XRAY)
    }

    private fun pillBackground(color: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = 48f
        }

    private fun addModeButton(row: LinearLayout, mode: EffectMode, label: String) {
        val button = Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 16f
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { setMargins(8, 0, 8, 0) }
            setOnClickListener { setMode(mode) }
        }
        modeButtons.add(mode to button)
        row.addView(button)
    }

    private fun actionButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 15f
            isAllCaps = false
            background = pillBackground(Color.argb(170, 30, 40, 56))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(10, 0, 10, 0) }
            setOnClickListener { onClick() }
        }

    private fun setMode(mode: EffectMode) {
        overlay.mode = mode
        maskModeActive = mode == EffectMode.MASK
        if (maskModeActive) ensureFaceLandmarker()
        for ((m, button) in modeButtons) {
            button.background = pillBackground(
                if (m == mode) Color.rgb(214, 51, 132) else Color.argb(170, 30, 40, 56)
            )
        }
        hintText.text = when (mode) {
            EffectMode.XRAY -> "হাত তুললেই এক্স-রে স্ক্যান বক্স আসবে"
            EffectMode.DRAW -> "বুড়ো আঙুল-তর্জনী জোড়া লাগিয়ে লাইন আঁকো, ছাড়লেই তার — অন্য হাত ছুঁলে বাজবে"
            EffectMode.GUITAR -> "দুই হাতের আঙুলের মাঝে তার — আঙুল দ্রুত নাড়ালেই বাজবে"
            EffectMode.MASK -> "মাস্ক: ${overlay.maskStyle.label} — মুখ দেখালেই বসবে, বদলাতে মাস্ক বদলাও চাপো"
        }
    }

    // ---------- MediaPipe + CameraX pipeline ----------

    private fun startPipeline() {
        cameraExecutor.execute {
            if (handLandmarker == null) {
                handLandmarker = createLandmarker(Delegate.GPU)
                usingGpu = handLandmarker != null
                if (handLandmarker == null) {
                    handLandmarker = createLandmarker(Delegate.CPU)
                }
            }
            runOnUiThread { startCamera() }
        }
    }

    private fun createLandmarker(delegate: Delegate): HandLandmarker? {
        return try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath("hand_landmarker.task")
                .setDelegate(delegate)
                .build()
            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumHands(2)
                .setMinHandDetectionConfidence(0.5f)
                .setMinHandPresenceConfidence(0.5f)
                .setMinTrackingConfidence(0.5f)
                .setResultListener { result, _ -> onResult(result) }
                .setErrorListener { error ->
                    frameInFlight.set(false)
                    // GPU delegate can fail at runtime on some devices:
                    // rebuild once on CPU instead of dying.
                    if (usingGpu) {
                        usingGpu = false
                        cameraExecutor.execute {
                            try { handLandmarker?.close() } catch (_: Exception) {}
                            handLandmarker = createLandmarker(Delegate.CPU)
                        }
                    } else {
                        runOnUiThread {
                            Toast.makeText(
                                this, "হাত ট্র্যাকিংয়ে সমস্যা: ${error.message}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
                .build()
            HandLandmarker.createFromOptions(this, options)
        } catch (_: Exception) {
            null
        }
    }

    private fun ensureFaceLandmarker() {
        if (faceLandmarker != null) return
        cameraExecutor.execute {
            if (faceLandmarker == null) {
                faceLandmarker = createFaceLandmarker(Delegate.GPU)
                    ?: createFaceLandmarker(Delegate.CPU)
            }
        }
    }

    private fun createFaceLandmarker(delegate: Delegate): FaceLandmarker? {
        return try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath("face_landmarker.task")
                .setDelegate(delegate)
                .build()
            val options = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumFaces(1)
                .setMinFaceDetectionConfidence(0.5f)
                .setMinFacePresenceConfidence(0.5f)
                .setMinTrackingConfidence(0.5f)
                .setResultListener { result, _ -> onFaceResult(result) }
                .setErrorListener { frameInFlight.set(false) }
                .build()
            FaceLandmarker.createFromOptions(this, options)
        } catch (_: Exception) {
            null
        }
    }

    private fun onFaceResult(result: FaceLandmarkerResult) {
        frameInFlight.set(false)
        val now = SystemClock.uptimeMillis()
        val latency = (now - result.timestampMs()).coerceAtLeast(0)
        latencyEma = if (latencyEma == 0.0) latency.toDouble()
        else latencyEma * 0.85 + latency * 0.15
        resultCount++
        val windowMs = now - meterWindowStart
        var fpsText: String? = null
        if (windowMs >= 500) {
            val fps = resultCount * 1000.0 / windowMs
            fpsText = "FPS ${fps.toInt()} · লেটেন্সি ${latencyEma.toInt()}ms" +
                if (usingGpu) " · GPU" else " · CPU"
            resultCount = 0
            meterWindowStart = now
        }
        val face = result.faceLandmarks().firstOrNull()?.let { landmarks ->
            var arr = faceArray
            if (arr == null || arr.size != landmarks.size * 2) {
                arr = FloatArray(landmarks.size * 2)
                faceArray = arr
            }
            landmarks.forEachIndexed { i, lm ->
                arr[i * 2] = lm.x()
                arr[i * 2 + 1] = lm.y()
            }
            arr
        }
        runOnUiThread {
            overlay.updateFace(face)
            if (fpsText != null) meterText.text = fpsText
        }
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            // Cap preview at 720p: full-res preview + MediaPipe GPU work
            // compete for the same GPU and that showed up as lag.
            val preview = Preview.Builder()
                .setTargetResolution(Size(1280, 720))
                .build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            // Small analysis frame + keep-only-latest: the analyzer never
            // builds a queue, so results always describe the newest frame.
            val analysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(1280, 720))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
            analysis.setAnalyzer(cameraExecutor) { proxy -> analyze(proxy) }

            val selector = CameraSelector.Builder()
                .requireLensFacing(lensFacing)
                .build()
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, selector, preview, analysis)
            } catch (e: Exception) {
                Toast.makeText(this, "ক্যামেরা চালু হয়নি: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyze(proxy: ImageProxy) {
        try {
            val useFace = maskModeActive
            val handLm = handLandmarker
            val faceLm = faceLandmarker
            if (useFace && faceLm == null) return
            if (!useFace && handLm == null) return
            // One frame in flight until its RESULT comes back. Before, the
            // flag was released right after detectAsync(), so frames queued
            // up inside MediaPipe and every result described an old frame —
            // the main "laggy, trailing behind my hand" feeling.
            if (!frameInFlight.compareAndSet(false, true)) return
            try {
                val bitmap = copyProxyToReusableBitmap(proxy)
                val rotation = proxy.imageInfo.rotationDegrees
                if (rotation == 90 || rotation == 270) {
                    overlay.imageWidth = bitmap.height
                    overlay.imageHeight = bitmap.width
                } else {
                    overlay.imageWidth = bitmap.width
                    overlay.imageHeight = bitmap.height
                }
                var ts = SystemClock.uptimeMillis()
                val prev = lastTimestamp.get()
                if (ts <= prev) ts = prev + 1
                lastTimestamp.set(ts)
                // Rotation is handed to MediaPipe instead of rotating a
                // copied bitmap ourselves (that was a full extra copy of
                // every frame). Landmarks come back in rotated-image space.
                val mpImage = BitmapImageBuilder(bitmap).build()
                val processing = ImageProcessingOptions.builder()
                    .setRotationDegrees(rotation)
                    .build()
                if (useFace) faceLm!!.detectAsync(mpImage, processing, ts)
                else handLm!!.detectAsync(mpImage, processing, ts)
            } catch (_: Exception) {
                frameInFlight.set(false)
            }
        } catch (_: Exception) {
            frameInFlight.set(false)
        } finally {
            proxy.close()
        }
    }

    /**
     * Copies the RGBA_8888 analysis frame into one reused Bitmap.
     * proxy.toBitmap() allocated a fresh bitmap every frame; together with
     * the old rotate-copy that churned ~2 MB/frame through the GC.
     */
    private fun copyProxyToReusableBitmap(proxy: ImageProxy): Bitmap {
        val plane = proxy.planes[0]
        val width = proxy.width
        val height = proxy.height
        var bitmap = frameBitmap
        if (bitmap == null || bitmap.width != width || bitmap.height != height) {
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            frameBitmap = bitmap
        }
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        if (rowStride == width * 4) {
            buffer.rewind()
            bitmap.copyPixelsFromBuffer(buffer)
        } else {
            // Padded rows: copy row by row into a reused tight buffer.
            var rows = rowBuffer
            if (rows == null || rows.size < width * height * 4) {
                rows = ByteArray(width * height * 4)
                rowBuffer = rows
            }
            for (y in 0 until height) {
                buffer.position(y * rowStride)
                buffer.get(rows, y * width * 4, width * 4)
            }
            bitmap.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(rows))
        }
        return bitmap
    }

    private fun onResult(result: HandLandmarkerResult) {
        frameInFlight.set(false)
        val now = SystemClock.uptimeMillis()
        val latency = (now - result.timestampMs()).coerceAtLeast(0)
        latencyEma = if (latencyEma == 0.0) latency.toDouble()
        else latencyEma * 0.85 + latency * 0.15

        resultCount++
        val windowMs = now - meterWindowStart
        var fpsText: String? = null
        if (windowMs >= 500) {
            val fps = resultCount * 1000.0 / windowMs
            fpsText = "FPS ${fps.toInt()} · লেটেন্সি ${latencyEma.toInt()}ms" +
                if (usingGpu) " · GPU" else " · CPU"
            resultCount = 0
            meterWindowStart = now
        }

        val landmarksList = result.landmarks()
        val hands = ArrayList<FloatArray>(landmarksList.size)
        for ((hi, landmarks) in landmarksList.withIndex()) {
            val arr = if (hi < handArrays.size) handArrays[hi]
            else FloatArray(landmarks.size * 2)
            landmarks.forEachIndexed { i, lm ->
                arr[i * 2] = lm.x()
                arr[i * 2 + 1] = lm.y()
            }
            hands.add(arr)
        }
        runOnUiThread {
            overlay.updateHands(hands)
            if (fpsText != null) meterText.text = fpsText
        }
    }

    companion object {
        private const val REQ_CAMERA = 1001
    }
}
