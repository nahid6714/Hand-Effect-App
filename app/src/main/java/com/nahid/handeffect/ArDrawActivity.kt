package com.nahid.handeffect

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Point
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.UnavailableApkTooOldException
import com.google.ar.core.exceptions.UnavailableArcoreNotInstalledException
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableSdkTooOldException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.sqrt

/**
 * AR আঁকা: world-anchored drawing with ARCore.
 *
 * The user drags a finger; each touch point is hit-tested against the real
 * world (planes / feature points). The stroke is stored relative to an
 * ARCore [Anchor], so it stays glued to that physical spot when the camera
 * moves. If no surface is hit, the point is placed in the air ~0.6 m in
 * front of the camera, still anchored.
 *
 * AR is optional for the app: on a phone without ARCore support this screen
 * shows a clear Bangla message and the other modes keep working.
 */
class ArDrawActivity : ComponentActivity(), GLSurfaceView.Renderer {

    private lateinit var glView: GLSurfaceView
    private lateinit var statusText: TextView
    private val colorButtons = mutableListOf<Pair<Int, Button>>()

    private var session: Session? = null
    private var userRequestedInstall = true
    private var installAttempts = 0
    private var availabilityRetries = 0
    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var currentColor: Int = PALETTE[0]
    @Volatile private var surfaceWidth = 0
    @Volatile private var surfaceHeight = 0
    @Volatile private var displayRotation = Surface.ROTATION_0
    @Volatile private var geometryDirty = true

    // ---- GL state (GL thread only, except where noted) ----
    private var cameraTextureId = 0
    private var textureBoundSession: Session? = null
    private var bgProgram = 0
    private var bgPositionHandle = 0
    private var bgTexCoordHandle = 0
    private var bgTextureHandle = 0
    private var strokeProgram = 0
    private var strokePositionHandle = 0
    private var strokeMvpHandle = 0
    private var strokeColorHandle = 0

    private val quadCoords: FloatBuffer = floatBufferOf(
        -1f, -1f, +1f, -1f, -1f, +1f, +1f, +1f
    )
    private val quadTexCoords: FloatBuffer = floatBufferOf(
        0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f
    )
    private val transformedTexCoords: FloatBuffer =
        ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private class Stroke(val anchor: Anchor, val color: Int) {
        /** Points in anchor-local space (x,y,z triples). */
        val points = mutableListOf<FloatArray>()
    }

    private val strokes = mutableListOf<Stroke>()
    private var activeStroke: Stroke? = null

    private sealed class TouchEvent {
        class Down(val x: Float, val y: Float) : TouchEvent()
        class Move(val x: Float, val y: Float) : TouchEvent()
        object Up : TouchEvent()
        object Undo : TouchEvent()
        object ClearAll : TouchEvent()
    }

    private val touchQueue = ConcurrentLinkedQueue<TouchEvent>()

    private var vertexBuffer: FloatBuffer =
        ByteBuffer.allocateDirect(4096 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val projMatrix = FloatArray(16)
    private val viewMatrix = FloatArray(16)
    private val vpMatrix = FloatArray(16)
    private val anchorMatrix = FloatArray(16)
    private val invAnchorMatrix = FloatArray(16)
    private val tmpVec = FloatArray(4)
    private val tmpVec2 = FloatArray(4)

    @Volatile private var lastStatus: String = ""

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) resumeAr() else showUnsupported("ক্যামেরার অনুমতি ছাড়া AR আঁকা চলবে না।")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        glView = GLSurfaceView(this).apply {
            preserveEGLContextOnPause = true
            setEGLContextClientVersion(2)
            setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            setRenderer(this@ArDrawActivity)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN ->
                        touchQueue.add(TouchEvent.Down(event.x, event.y))
                    MotionEvent.ACTION_MOVE ->
                        touchQueue.add(TouchEvent.Move(event.x, event.y))
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        touchQueue.add(TouchEvent.Up)
                }
                true
            }
        }
        root.addView(glView)

        statusText = TextView(this).apply {
            text = "AR চালু হচ্ছে… ফোনটা আস্তে আস্তে চারদিকে নাড়াও, যাতে জায়গাটা চিনতে পারে।"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(36, 16, 36, 16)
            background = pill(Color.argb(150, 0, 0, 0))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = 120; leftMargin = 24; rightMargin = 24 }
        }
        root.addView(statusText)

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(20, 10, 20, 44)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }
        val colorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        for (color in PALETTE) {
            val b = Button(this).apply {
                text = ""
                layoutParams = LinearLayout.LayoutParams(96, 96).apply { setMargins(10, 0, 10, 0) }
                setOnClickListener { currentColor = color; refreshColorButtons() }
            }
            colorButtons.add(color to b)
            colorRow.addView(b)
        }
        bottom.addView(colorRow)

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 18, 0, 0)
        }
        actionRow.addView(actionButton("একটা মুছো") { touchQueue.add(TouchEvent.Undo) })
        actionRow.addView(actionButton("সব মুছো") { touchQueue.add(TouchEvent.ClearAll) })
        actionRow.addView(actionButton("ফিরে যাও") { finish() })
        bottom.addView(actionRow)
        root.addView(bottom)

        setContentView(root)
        refreshColorButtons()
    }

    private fun pill(color: Int): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = 48f }

    private fun refreshColorButtons() {
        for ((color, button) in colorButtons) {
            button.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
                if (color == currentColor) setStroke(8, Color.WHITE)
                else setStroke(3, Color.argb(160, 255, 255, 255))
            }
        }
    }

    private fun actionButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 15f
            isAllCaps = false
            background = pill(Color.argb(180, 30, 40, 56))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(10, 0, 10, 0) }
            setOnClickListener { onClick() }
        }

    private fun setStatus(text: String) {
        if (text == lastStatus) return
        lastStatus = text
        runOnUiThread { if (!isFinishing) statusText.text = text }
    }

    private fun showUnsupported(message: String) {
        runOnUiThread {
            if (!isFinishing) {
                statusText.text = message +
                    "\nবাকি মোডগুলো (এক্স-রে, লাইন, গিটার, মাস্ক) আগের মতোই চলবে — ফিরে যাও চাপো।"
            }
        }
    }

    // ---------- ARCore lifecycle ----------

    override fun onResume() {
        super.onResume()
        glView.onResume()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            resumeAr()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onPause() {
        super.onPause()
        try {
            session?.pause()
        } catch (_: Exception) {
        }
        glView.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
    }

    private fun resumeAr() {
        if (session == null) {
            when (ArCoreApk.getInstance().checkAvailability(this)) {
                ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE -> {
                    showUnsupported("এই ফোনে AR (Google Play Services for AR) সাপোর্ট নেই, তাই AR আঁকা চলবে না।")
                    return
                }
                ArCoreApk.Availability.UNKNOWN_CHECKING,
                ArCoreApk.Availability.UNKNOWN_TIMED_OUT,
                ArCoreApk.Availability.UNKNOWN_ERROR -> {
                    if (availabilityRetries < 5) {
                        availabilityRetries++
                        setStatus("AR চলবে কিনা যাচাই হচ্ছে…")
                        handler.postDelayed({ if (!isFinishing) resumeAr() }, 1000)
                    } else {
                        showUnsupported("AR চলবে কিনা যাচাই করা গেল না। ইন্টারনেট চালু করে আবার চেষ্টা করো।")
                    }
                    return
                }
                ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED,
                ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD -> {
                    if (installAttempts >= 2) {
                        showUnsupported("Google Play Services for AR ইনস্টল/আপডেট করা হয়নি, তাই AR আঁকা চলবে না। Play Store থেকে ওটা ইনস্টল করে আবার এসো।")
                        return
                    }
                    installAttempts++
                    try {
                        val status = ArCoreApk.getInstance()
                            .requestInstall(this, userRequestedInstall)
                        userRequestedInstall = false
                        if (status == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                            setStatus("Google Play Services for AR ইনস্টল হচ্ছে… শেষ হলে এই স্ক্রিনে ফিরে এসো।")
                            return
                        }
                    } catch (e: Exception) {
                        showUnsupported("AR সার্ভিস ইনস্টল করা গেল না (${e.message})।")
                        return
                    }
                }
                ArCoreApk.Availability.SUPPORTED_INSTALLED -> Unit
            }

            try {
                session = Session(this).apply {
                    configure(Config(this).apply {
                        updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                        planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                        lightEstimationMode = Config.LightEstimationMode.DISABLED
                        focusMode = Config.FocusMode.AUTO
                        depthMode = Config.DepthMode.DISABLED
                    })
                }
            } catch (e: UnavailableArcoreNotInstalledException) {
                showUnsupported("Google Play Services for AR ইনস্টল নেই, তাই AR আঁকা চলবে না।")
                return
            } catch (e: UnavailableDeviceNotCompatibleException) {
                showUnsupported("এই ফোনে AR সাপোর্ট নেই, তাই AR আঁকা চলবে না।")
                return
            } catch (e: UnavailableApkTooOldException) {
                showUnsupported("Google Play Services for AR পুরোনো — Play Store থেকে আপডেট করে আবার এসো।")
                return
            } catch (e: UnavailableSdkTooOldException) {
                showUnsupported("AR সার্ভিসের সংস্করণ মিলছে না, তাই AR আঁকা চলবে না।")
                return
            } catch (e: Exception) {
                showUnsupported("AR চালু করা গেল না (${e.message})।")
                return
            }
        }
        try {
            session?.resume()
        } catch (e: CameraNotAvailableException) {
            showUnsupported("ক্যামেরা পাওয়া যাচ্ছে না — অন্য অ্যাপ ক্যামেরা ধরে রেখেছে কিনা দেখো।")
        } catch (e: Exception) {
            showUnsupported("AR চালু করা গেল না (${e.message})।")
        }
    }

    // ---------- GL renderer ----------

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        cameraTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
        )
        textureBoundSession = null

        bgProgram = buildProgram(BG_VERTEX, BG_FRAGMENT)
        bgPositionHandle = GLES20.glGetAttribLocation(bgProgram, "a_Position")
        bgTexCoordHandle = GLES20.glGetAttribLocation(bgProgram, "a_TexCoord")
        bgTextureHandle = GLES20.glGetUniformLocation(bgProgram, "sTexture")

        strokeProgram = buildProgram(STROKE_VERTEX, STROKE_FRAGMENT)
        strokePositionHandle = GLES20.glGetAttribLocation(strokeProgram, "a_Position")
        strokeMvpHandle = GLES20.glGetUniformLocation(strokeProgram, "u_MvpMatrix")
        strokeColorHandle = GLES20.glGetUniformLocation(strokeProgram, "u_Color")
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        surfaceWidth = width
        surfaceHeight = height
        displayRotation = try {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        } catch (_: Exception) {
            Surface.ROTATION_0
        }
        geometryDirty = true
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        if (textureBoundSession !== s) {
            s.setCameraTextureName(cameraTextureId)
            textureBoundSession = s
        }
        if (geometryDirty && surfaceWidth > 0) {
            s.setDisplayGeometry(displayRotation, surfaceWidth, surfaceHeight)
            geometryDirty = false
        }

        val frame: Frame = try {
            s.update()
        } catch (_: Exception) {
            return
        }

        if (frame.hasDisplayGeometryChanged()) {
            quadTexCoords.rewind()
            transformedTexCoords.rewind()
            frame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, quadCoords,
                Coordinates2d.TEXTURE_NORMALIZED, transformedTexCoords
            )
        }

        drawBackground()

        val camera = frame.camera
        if (camera.trackingState != TrackingState.TRACKING) {
            setStatus("জায়গাটা চিনতে ফোনটা আস্তে আস্তে চারদিকে নাড়াও — আলো ভালো থাকলে তাড়াতাড়ি চিনবে।")
            drainQueueWithoutFrame()
            return
        }
        setStatus("আঙুল টেনে আঁকো — আঁকাটা ওই জায়গাতেই থাকবে, ক্যামেরা ঘোরালেও সরবে না।")

        processTouchQueue(frame)

        camera.getProjectionMatrix(projMatrix, 0, 0.05f, 30f)
        camera.getViewMatrix(viewMatrix, 0)
        Matrix.multiplyMM(vpMatrix, 0, projMatrix, 0, viewMatrix, 0)
        val camPose = camera.displayOrientedPose
        val camPos = camPose.translation

        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        for (stroke in strokes) drawStroke(stroke, camPos)
        activeStroke?.let { drawStroke(it, camPos) }
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
    }

    private fun drainQueueWithoutFrame() {
        // Keep undo/clear working even while tracking is lost; drop touches.
        while (true) {
            val e = touchQueue.poll() ?: break
            when (e) {
                is TouchEvent.Undo -> undoLast()
                is TouchEvent.ClearAll -> clearAll()
                else -> Unit
            }
        }
    }

    private fun undoLast() {
        val last = if (strokes.isNotEmpty()) strokes.removeAt(strokes.size - 1) else null
        try {
            last?.anchor?.detach()
        } catch (_: Exception) {
        }
    }

    private fun clearAll() {
        for (stroke in strokes) {
            try {
                stroke.anchor.detach()
            } catch (_: Exception) {
            }
        }
        strokes.clear()
        try {
            activeStroke?.anchor?.detach()
        } catch (_: Exception) {
        }
        activeStroke = null
    }

    private fun processTouchQueue(frame: Frame) {
        while (true) {
            val e = touchQueue.poll() ?: break
            when (e) {
                is TouchEvent.Down -> startStroke(frame, e.x, e.y)
                is TouchEvent.Move -> extendStroke(frame, e.x, e.y)
                is TouchEvent.Up -> finishStroke()
                is TouchEvent.Undo -> undoLast()
                is TouchEvent.ClearAll -> clearAll()
            }
        }
    }

    /** World point for a touch: hit surface if any, else air point ahead. */
    private fun worldPointFor(frame: Frame, x: Float, y: Float): Pair<Pose, Anchor?>? {
        val hits = try {
            frame.hitTest(x, y)
        } catch (_: Exception) {
            emptyList()
        }
        for (hit in hits) {
            val trackable = hit.trackable
            val acceptable = when (trackable) {
                is Plane -> trackable.isPoseInPolygon(hit.hitPose) &&
                    trackable.trackingState == TrackingState.TRACKING
                is Point -> trackable.orientationMode ==
                    Point.OrientationMode.ESTIMATED_SURFACE_NORMAL
                else -> false
            }
            if (acceptable && hit.distance in 0.05f..4f) {
                val anchor = try {
                    hit.createAnchor()
                } catch (_: Exception) {
                    null
                }
                return hit.hitPose to anchor
            }
        }
        // No surface: place in the air 0.6 m along the touch ray.
        val camera = frame.camera
        camera.getProjectionMatrix(projMatrix, 0, 0.05f, 30f)
        val w = surfaceWidth.coerceAtLeast(1).toFloat()
        val h = surfaceHeight.coerceAtLeast(1).toFloat()
        val ndcX = 2f * x / w - 1f
        val ndcY = 1f - 2f * y / h
        var dx = ndcX / projMatrix[0]
        var dy = ndcY / projMatrix[5]
        var dz = -1f
        val len = sqrt(dx * dx + dy * dy + dz * dz)
        dx = dx / len * AIR_DISTANCE
        dy = dy / len * AIR_DISTANCE
        dz = dz / len * AIR_DISTANCE
        val camPose = camera.displayOrientedPose
        val world = camPose.transformPoint(floatArrayOf(dx, dy, dz))
        val pose = Pose(world, camPose.rotationQuaternion)
        val anchor = try {
            session?.createAnchor(pose)
        } catch (_: Exception) {
            null
        }
        return pose to anchor
    }

    private fun startStroke(frame: Frame, x: Float, y: Float) {
        finishStroke()
        val (pose, anchor) = worldPointFor(frame, x, y) ?: return
        val a = anchor ?: return
        val stroke = Stroke(a, currentColor)
        stroke.points.add(localPoint(a, pose.translation))
        activeStroke = stroke
    }

    private fun extendStroke(frame: Frame, x: Float, y: Float) {
        val stroke = activeStroke ?: run {
            startStroke(frame, x, y)
            return
        }
        val (pose, anchor) = worldPointFor(frame, x, y) ?: return
        try {
            anchor?.detach()
        } catch (_: Exception) {
        }
        val local = localPoint(stroke.anchor, pose.translation)
        val last = stroke.points.lastOrNull()
        if (last == null || distance(local, last) > MIN_POINT_DISTANCE) {
            stroke.points.add(local)
        }
    }

    private fun finishStroke() {
        val stroke = activeStroke ?: return
        activeStroke = null
        if (stroke.points.size >= 2) {
            strokes.add(stroke)
        } else {
            try {
                stroke.anchor.detach()
            } catch (_: Exception) {
            }
        }
    }

    private fun localPoint(anchor: Anchor, world: FloatArray): FloatArray {
        anchor.pose.toMatrix(anchorMatrix, 0)
        Matrix.invertM(invAnchorMatrix, 0, anchorMatrix, 0)
        tmpVec[0] = world[0]; tmpVec[1] = world[1]; tmpVec[2] = world[2]; tmpVec[3] = 1f
        Matrix.multiplyMV(tmpVec2, 0, invAnchorMatrix, 0, tmpVec, 0)
        return floatArrayOf(tmpVec2[0], tmpVec2[1], tmpVec2[2])
    }

    private fun distance(a: FloatArray, b: FloatArray): Float {
        val dx = a[0] - b[0]; val dy = a[1] - b[1]; val dz = a[2] - b[2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    private fun drawBackground() {
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthMask(false)
        GLES20.glUseProgram(bgProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES20.glUniform1i(bgTextureHandle, 0)

        quadCoords.rewind()
        GLES20.glVertexAttribPointer(bgPositionHandle, 2, GLES20.GL_FLOAT, false, 0, quadCoords)
        GLES20.glEnableVertexAttribArray(bgPositionHandle)
        transformedTexCoords.rewind()
        GLES20.glVertexAttribPointer(
            bgTexCoordHandle, 2, GLES20.GL_FLOAT, false, 0, transformedTexCoords
        )
        GLES20.glEnableVertexAttribArray(bgTexCoordHandle)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(bgPositionHandle)
        GLES20.glDisableVertexAttribArray(bgTexCoordHandle)
        GLES20.glDepthMask(true)
    }

    /**
     * Draws a stroke as a camera-facing ribbon (triangle strip) so the line
     * has real thickness in the world. Points are anchor-local; the anchor
     * pose is re-read every frame, which is what keeps the drawing glued to
     * the physical spot.
     */
    private fun drawStroke(stroke: Stroke, camPos: FloatArray) {
        val pts = stroke.points
        if (pts.size < 2) return
        stroke.anchor.pose.toMatrix(anchorMatrix, 0)

        val needed = pts.size * 2 * 3
        if (vertexBuffer.capacity() < needed) {
            vertexBuffer = ByteBuffer.allocateDirect(needed * 2 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
        }
        vertexBuffer.clear()

        // World points, computed into a scratch array.
        val world = FloatArray(pts.size * 3)
        for ((i, p) in pts.withIndex()) {
            tmpVec[0] = p[0]; tmpVec[1] = p[1]; tmpVec[2] = p[2]; tmpVec[3] = 1f
            Matrix.multiplyMV(tmpVec2, 0, anchorMatrix, 0, tmpVec, 0)
            world[i * 3] = tmpVec2[0]
            world[i * 3 + 1] = tmpVec2[1]
            world[i * 3 + 2] = tmpVec2[2]
        }

        for (i in pts.indices) {
            val px = world[i * 3]; val py = world[i * 3 + 1]; val pz = world[i * 3 + 2]
            val prev = if (i > 0) i - 1 else i
            val next = if (i < pts.size - 1) i + 1 else i
            var dirX = world[next * 3] - world[prev * 3]
            var dirY = world[next * 3 + 1] - world[prev * 3 + 1]
            var dirZ = world[next * 3 + 2] - world[prev * 3 + 2]
            val dirLen = sqrt(dirX * dirX + dirY * dirY + dirZ * dirZ)
            if (dirLen < 1e-6f) {
                dirX = 1f; dirY = 0f; dirZ = 0f
            } else {
                dirX /= dirLen; dirY /= dirLen; dirZ /= dirLen
            }
            var viewX = px - camPos[0]
            var viewY = py - camPos[1]
            var viewZ = pz - camPos[2]
            val viewLen = sqrt(viewX * viewX + viewY * viewY + viewZ * viewZ)
            if (viewLen < 1e-6f) continue
            viewX /= viewLen; viewY /= viewLen; viewZ /= viewLen

            // perp = dir x view
            var perpX = dirY * viewZ - dirZ * viewY
            var perpY = dirZ * viewX - dirX * viewZ
            var perpZ = dirX * viewY - dirY * viewX
            val perpLen = sqrt(perpX * perpX + perpY * perpY + perpZ * perpZ)
            if (perpLen < 1e-6f) continue
            // Half-width grows a little with distance so far lines stay visible.
            val half = (0.004f + viewLen * 0.004f).coerceAtMost(0.02f) / perpLen
            perpX *= half; perpY *= half; perpZ *= half

            vertexBuffer.put(px + perpX); vertexBuffer.put(py + perpY); vertexBuffer.put(pz + perpZ)
            vertexBuffer.put(px - perpX); vertexBuffer.put(py - perpY); vertexBuffer.put(pz - perpZ)
        }
        val vertexCount = vertexBuffer.position() / 3
        if (vertexCount < 2) return
        vertexBuffer.rewind()

        GLES20.glUseProgram(strokeProgram)
        GLES20.glUniformMatrix4fv(strokeMvpHandle, 1, false, vpMatrix, 0)
        GLES20.glUniform4f(
            strokeColorHandle,
            Color.red(stroke.color) / 255f,
            Color.green(stroke.color) / 255f,
            Color.blue(stroke.color) / 255f,
            1f
        )
        GLES20.glVertexAttribPointer(
            strokePositionHandle, 3, GLES20.GL_FLOAT, false, 0, vertexBuffer
        )
        GLES20.glEnableVertexAttribArray(strokePositionHandle)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, vertexCount)
        GLES20.glDisableVertexAttribArray(strokePositionHandle)
    }

    private fun buildProgram(vertexShader: String, fragmentShader: String): Int {
        fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            return shader
        }
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, compile(GLES20.GL_VERTEX_SHADER, vertexShader))
        GLES20.glAttachShader(program, compile(GLES20.GL_FRAGMENT_SHADER, fragmentShader))
        GLES20.glLinkProgram(program)
        return program
    }

    companion object {
        private const val AIR_DISTANCE = 0.6f
        private const val MIN_POINT_DISTANCE = 0.004f
        private val PALETTE = intArrayOf(
            Color.rgb(255, 214, 64),   // হলুদ
            Color.rgb(255, 79, 216),   // গোলাপি
            Color.rgb(0, 230, 255),    // আকাশি
            Color.rgb(80, 255, 140),   // সবুজ
            Color.rgb(255, 70, 70),    // লাল
            Color.WHITE
        )

        private const val BG_VERTEX = """
            attribute vec4 a_Position;
            attribute vec2 a_TexCoord;
            varying vec2 v_TexCoord;
            void main() {
                gl_Position = a_Position;
                v_TexCoord = a_TexCoord;
            }
        """
        private const val BG_FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 v_TexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, v_TexCoord);
            }
        """
        private const val STROKE_VERTEX = """
            attribute vec4 a_Position;
            uniform mat4 u_MvpMatrix;
            void main() {
                gl_Position = u_MvpMatrix * a_Position;
            }
        """
        private const val STROKE_FRAGMENT = """
            precision mediump float;
            uniform vec4 u_Color;
            void main() {
                gl_FragColor = u_Color;
            }
        """

        private fun floatBufferOf(vararg values: Float): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                    put(values)
                    rewind()
                }
    }
}
