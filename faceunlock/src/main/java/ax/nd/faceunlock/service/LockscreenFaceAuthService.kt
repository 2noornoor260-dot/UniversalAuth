package ax.nd.faceunlock.service

import android.accessibilityservice.AccessibilityService
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.*
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.view.Choreographer
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.animation.DecelerateInterpolator
import androidx.core.content.getSystemService
import ax.nd.faceunlock.FaceApplication
import ax.nd.faceunlock.LibManager
import ax.nd.faceunlock.backend.SmartFaceEngine
import ax.nd.faceunlock.pref.Prefs
import ax.nd.faceunlock.util.Util
import ax.nd.universalauth.xposed.common.XposedConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.*

class LockscreenFaceAuthService :
    AccessibilityService(),
    FaceAuthServiceCallbacks,
    SensorEventListener,
    SmartFaceEngine.VerificationFeedbackListener {

    private var windowManager: WindowManager? = null

    // 1. Night Fill Light Panel (latched per session to prevent flicker, adjustable brightness)
    private var fillLightView: NightFillLightPanelView? = null
    private var fillLightAdded: Boolean = false
    private var fillLightLatchedOn: Boolean = false
    private var fillLightAnimator: ValueAnimator? = null
    private val fillLightParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.CENTER
        screenBrightness = -1.0f
    }

    // 2. 120fps Liquid Waterdrop Bezel Capsule (Monochrome #000000 AMOLED + #FFFFFF crisp symbols)
    private var notchView: LiquidWaterdropFaceIdCapsuleView? = null
    private var notchAdded: Boolean = false
    private var currentNotchEdge: CameraEdge = CameraEdge.RIGHT
    private val notchParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.RIGHT or Gravity.CENTER_VERTICAL
        x = 0
        y = 0
        screenBrightness = -1.0f
    }

    private var active: Boolean = false
    private var isPreviewRunning: Boolean = false
    private var lockStateReceiver: BroadcastReceiver? = null
    private var unlockReceiver: BroadcastReceiver? = null
    private var previewReceiver: BroadcastReceiver? = null
    private var controller: FaceAuthServiceController? = null
    private var keyguardManager: KeyguardManager? = null
    private var displayManager: DisplayManager? = null
    private var sensorManager: SensorManager? = null
    private var lightSensor: Sensor? = null
    private var vibrator: Vibrator? = null
    private var handler: Handler? = null

    private var showStartTimeMs: Long = 0L
    private var latestLuxReading: Float = -1f
    private var darkConfirmTicks: Int = 0

    private lateinit var serviceJob: Job
    private lateinit var serviceScope: CoroutineScope
    private lateinit var prefs: Prefs
    private var booted = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && notchAdded && (active || isPreviewRunning)) {
                val newEdge = getCameraEdgeForRotation(getCurrentDisplayRotation())
                if (newEdge != currentNotchEdge) {
                    handler?.post { relocateCapsuleToEdge(newEdge) }
                }
            }
        }
    }

    private val autoTimeoutRunnable = Runnable {
        if (active) {
            hide(animated = true)
        }
    }

    private val ambientDarknessMonitor = object : Runnable {
        override fun run() {
            if (!active || fillLightLatchedOn) return
            evaluateNightFillLightNeed()
            if (active && !fillLightLatchedOn) {
                handler?.postDelayed(this, 150L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        serviceJob = Job()
        serviceScope = CoroutineScope(Dispatchers.Main + serviceJob)

        prefs = FaceApplication.getApp().prefs
        controller = FaceAuthServiceController(this, prefs, this)
        SmartFaceEngine.setFeedbackListener(this)

        windowManager = getSystemService()
        keyguardManager = getSystemService()
        displayManager = getSystemService()
        sensorManager = getSystemService()
        vibrator = getSystemService()
        lightSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT)
        handler = Handler(Looper.getMainLooper())

        displayManager?.registerDisplayListener(displayListener, handler)

        booted = !prefs.requirePinOnBoot.get()
        if (booted) {
            reconfigureUnlockHook()
        }
        setupUnlockReceiver()
        setupPreviewReceiver()
    }

    private fun registerCompatReceiver(receiver: BroadcastReceiver, filter: IntentFilter, exported: Boolean = true) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, if (exported) RECEIVER_EXPORTED else RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
    }

    private fun setupPreviewReceiver() {
        val filter = IntentFilter(ACTION_PREVIEW_CAPSULE)
        previewReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val mode = intent?.getStringExtra(EXTRA_PREVIEW_MODE) ?: "unlock"
                handler?.post { runLiveCapsulePreview(mode) }
            }
        }
        registerCompatReceiver(previewReceiver!!, filter, exported = false)
    }

    private fun runLiveCapsulePreview(mode: String) {
        if (active) return
        isPreviewRunning = true
        showWaterdropNotch()
        val view = notchView ?: run {
            isPreviewRunning = false
            return
        }
        handler?.postDelayed({
            if (!isPreviewRunning) return@postDelayed
            view.setScanningEngagement(true, 0.55f)
        }, 420L)
        handler?.postDelayed({
            if (!isPreviewRunning) return@postDelayed
            view.setScanningEngagement(true, 0.92f)
        }, 900L)

        if (mode == "reject") {
            handler?.postDelayed({
                if (!isPreviewRunning) return@postDelayed
                playHaptic(isSuccess = false)
                view.triggerRefinedWhiteLockRejectOnce()
            }, 1350L)
            handler?.postDelayed({
                if (!isPreviewRunning) return@postDelayed
                view.retractIntoBezel {
                    isPreviewRunning = false
                    removeNotchOverlay()
                }
            }, 2650L)
        } else {
            handler?.postDelayed({
                if (!isPreviewRunning) return@postDelayed
                val smartPrefs = getSharedPreferences(SmartFaceEngine.PREFS_NAME, Context.MODE_PRIVATE)
                val chimeType = smartPrefs.getString(SmartFaceEngine.KEY_UNLOCK_CHIME_TYPE, "apple_glass") ?: "apple_glass"
                if (chimeType != "none") AppleAcousticChimePlayer.play(chimeType)
                playHaptic(isSuccess = true)
                view.morphSphereToUnlockedWhitePadlockAndRetract {
                    isPreviewRunning = false
                    removeNotchOverlay()
                }
            }, 1380L)
        }
    }

    private fun setupUnlockReceiver() {
        val intentFilter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        unlockReceiver = object : BroadcastReceiver() {
            override fun onReceive(p0: Context?, p1: Intent?) {
                when (p1?.action) {
                    Intent.ACTION_USER_PRESENT -> {
                        if (!booted) {
                            booted = true
                            reconfigureUnlockHook()
                        }
                        prefs.failedUnlockAttempts.set(0)
                        forceImmediateCleanup()
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        forceImmediateCleanup()
                    }
                }
            }
        }
        registerCompatReceiver(unlockReceiver!!, intentFilter, exported = true)
    }

    private fun unregisterUnlockReceiver() {
        unlockReceiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) {}
            unlockReceiver = null
        }
        previewReceiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) {}
            previewReceiver = null
        }
    }

    private fun reconfigureUnlockHook() {
        serviceScope.launch {
            prefs.earlyUnlockHook.asFlow().collect { earlyUnlock ->
                unregisterLockStateReceiver()
                if (earlyUnlock) {
                    registerEarlyUnlockReceiver()
                } else {
                    registerNormalReceiver()
                }
            }
        }
    }

    private fun registerNormalReceiver() {
        val intentFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        lockStateReceiver = object : BroadcastReceiver() {
            override fun onReceive(p0: Context?, p1: Intent?) {
                doubleCheckLockscreenState()
            }
        }
        registerCompatReceiver(lockStateReceiver!!, intentFilter, exported = true)
    }

    private fun registerEarlyUnlockReceiver() {
        val intentFilter = IntentFilter().apply {
            addAction(XposedConstants.ACTION_EARLY_UNLOCK)
        }
        lockStateReceiver = object : BroadcastReceiver() {
            override fun onReceive(p0: Context?, p1: Intent) {
                val mode = p1.getBooleanExtra(XposedConstants.EXTRA_EARLY_UNLOCK_MODE, false)
                if (mode) {
                    show()
                } else {
                    hide(animated = true)
                }
            }
        }
        registerCompatReceiver(lockStateReceiver!!, intentFilter, exported = true)
    }

    private fun unregisterLockStateReceiver() {
        lockStateReceiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) {}
            lockStateReceiver = null
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (!LibManager.libsLoaded.get()) {
            Log.w(TAG, "Libs not loaded, disabling self...")
            disableSelf()
            return
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        displayManager?.unregisterDisplayListener(displayListener)
        SmartFaceEngine.setFeedbackListener(null)
        unregisterLockStateReceiver()
        unregisterUnlockReceiver()
        forceImmediateCleanup()
        serviceJob.cancel()
    }

    private fun doubleCheckLockscreenState() {
        val mainDisplayOn = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_ON
        if (mainDisplayOn && keyguardManager?.isKeyguardLocked == true) {
            show()
        } else {
            forceImmediateCleanup()
        }
    }

    private fun getCurrentDisplayRotation(): Int {
        return try {
            displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        } catch (_: Exception) {
            Surface.ROTATION_0
        }
    }

    private fun getCameraEdgeForRotation(rotation: Int): CameraEdge {
        return when (rotation) {
            Surface.ROTATION_90 -> CameraEdge.TOP
            Surface.ROTATION_180 -> CameraEdge.LEFT
            Surface.ROTATION_270 -> CameraEdge.BOTTOM
            else -> CameraEdge.RIGHT
        }
    }

    private fun show() {
        if (active) return
        if (!Util.isFaceUnlockEnrolled(this)) return

        isPreviewRunning = false
        active = true
        showStartTimeMs = System.currentTimeMillis()
        latestLuxReading = -1f
        darkConfirmTicks = 0
        fillLightLatchedOn = false
        SmartFaceEngine.lastFrameLuma = -1f

        lightSensor?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }

        val smartPrefs = getSharedPreferences(SmartFaceEngine.PREFS_NAME, Context.MODE_PRIVATE)
        if (smartPrefs.getBoolean(SmartFaceEngine.KEY_CAPSULE_ANIM, true)) {
            showWaterdropNotch()
        }

        handler?.removeCallbacks(autoTimeoutRunnable)
        handler?.postDelayed(autoTimeoutRunnable, 5500L)

        handler?.removeCallbacks(ambientDarknessMonitor)
        handler?.postDelayed(ambientDarknessMonitor, 260L)

        controller?.start()
    }

    private fun hide(animated: Boolean) {
        handler?.removeCallbacks(autoTimeoutRunnable)
        handler?.removeCallbacks(ambientDarknessMonitor)
        sensorManager?.unregisterListener(this)
        fillLightLatchedOn = false
        hideFillLightPanel(animated)

        if (active) {
            active = false
            controller?.stop()
        }

        if (animated && notchAdded && notchView != null) {
            notchView?.retractIntoBezel {
                removeNotchOverlay()
            }
        } else {
            removeNotchOverlay()
        }
    }

    private fun forceImmediateCleanup() {
        isPreviewRunning = false
        handler?.removeCallbacks(autoTimeoutRunnable)
        handler?.removeCallbacks(ambientDarknessMonitor)
        sensorManager?.unregisterListener(this)
        fillLightLatchedOn = false
        if (active) {
            active = false
            controller?.stop()
        }
        hideFillLightPanel(animated = false)
        removeNotchOverlay()
    }

    private fun applyGravityForEdge(edge: CameraEdge) {
        currentNotchEdge = edge
        notchParams.gravity = when (edge) {
            CameraEdge.TOP -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
            CameraEdge.BOTTOM -> Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            CameraEdge.LEFT -> Gravity.LEFT or Gravity.CENTER_VERTICAL
            CameraEdge.RIGHT -> Gravity.RIGHT or Gravity.CENTER_VERTICAL
        }
        notchParams.x = 0
        notchParams.y = 0
    }

    private fun relocateCapsuleToEdge(newEdge: CameraEdge) {
        if (!notchAdded || notchView == null) return
        try {
            applyGravityForEdge(newEdge)
            notchView?.updateEdge(newEdge)
            windowManager?.updateViewLayout(notchView, notchParams)
        } catch (_: Exception) {
        }
    }

    private fun showWaterdropNotch() {
        removeNotchOverlay()
        try {
            val edge = getCameraEdgeForRotation(getCurrentDisplayRotation())
            applyGravityForEdge(edge)

            val view = LiquidWaterdropFaceIdCapsuleView(this, edge)
            notchView = view
            windowManager?.addView(view, notchParams)
            notchAdded = true
            view.pullFromBezelSpring()
        } catch (_: Exception) {
        }
    }

    private fun removeNotchOverlay() {
        if (notchAdded) {
            try {
                notchView?.stopAllPhysics()
                if (notchView?.isAttachedToWindow == true) {
                    windowManager?.removeView(notchView)
                }
            } catch (_: Exception) {
            }
            notchView = null
            notchAdded = false
        }
    }

    private fun playHaptic(isSuccess: Boolean) {
        val smartPrefs = getSharedPreferences(SmartFaceEngine.PREFS_NAME, Context.MODE_PRIVATE)
        if (!smartPrefs.getBoolean(SmartFaceEngine.KEY_HAPTIC_FEEDBACK, true)) return
        try {
            val vib = vibrator ?: return
            if (!vib.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val effect = if (isSuccess) {
                    VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
                } else {
                    VibrationEffect.createPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK)
                }
                vib.vibrate(effect)
            } else {
                val effect = if (isSuccess) {
                    VibrationEffect.createOneShot(18L, 120)
                } else {
                    VibrationEffect.createWaveform(longArrayOf(0L, 18L, 45L, 22L), intArrayOf(0, 140, 0, 160), -1)
                }
                vib.vibrate(effect)
            }
        } catch (_: Exception) {
        }
    }

    private fun evaluateNightFillLightNeed() {
        if (!active || fillLightLatchedOn) return
        if (System.currentTimeMillis() - showStartTimeMs < 260L) return

        val smartPrefs = getSharedPreferences(SmartFaceEngine.PREFS_NAME, Context.MODE_PRIVATE)
        if (!smartPrefs.getBoolean(SmartFaceEngine.KEY_NIGHT_LIGHT, true)) return

        val camLuma = SmartFaceEngine.lastFrameLuma
        if (camLuma < 0f) return

        if (camLuma > 58f) {
            darkConfirmTicks = 0
            return
        }

        if (lightSensor != null && latestLuxReading > 8.0f) {
            darkConfirmTicks = 0
            return
        }

        if (camLuma < 44f) {
            darkConfirmTicks++
            if (darkConfirmTicks >= 2) {
                fillLightLatchedOn = true
                showSmoothNightFillLight()
            }
        } else {
            darkConfirmTicks = 0
        }
    }

    private fun showSmoothNightFillLight() {
        if (fillLightAdded) return
        try {
            val smartPrefs = getSharedPreferences(SmartFaceEngine.PREFS_NAME, Context.MODE_PRIVATE)
            val targetBrightness = smartPrefs.getFloat(SmartFaceEngine.KEY_NIGHT_LIGHT_BRIGHTNESS, 0.85f).coerceIn(0.50f, 1.0f)
            val targetAlpha = (0.68f + 0.24f * targetBrightness).coerceIn(0.65f, 0.92f)

            val view = NightFillLightPanelView(this)
            fillLightView = view
            fillLightParams.screenBrightness = 0.08f
            view.alpha = 0f
            windowManager?.addView(view, fillLightParams)
            fillLightAdded = true

            fillLightAnimator?.cancel()
            fillLightAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 380L
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    if (fillLightAdded && fillLightView != null) {
                        fillLightView?.alpha = t * targetAlpha
                        fillLightParams.screenBrightness = 0.08f + ((targetBrightness - 0.08f) * t)
                        try {
                            windowManager?.updateViewLayout(fillLightView, fillLightParams)
                        } catch (_: Exception) {
                        }
                    }
                }
                start()
            }
        } catch (_: Exception) {
        }
    }

    private fun hideFillLightPanel(animated: Boolean) {
        fillLightAnimator?.cancel()
        if (!fillLightAdded) return

        if (animated && fillLightView != null) {
            val startAlpha = fillLightView?.alpha ?: 0.85f
            val startBright = fillLightParams.screenBrightness.coerceAtLeast(0.08f)
            fillLightAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
                duration = 220L
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    if (fillLightAdded && fillLightView != null) {
                        fillLightView?.alpha = startAlpha * t
                        fillLightParams.screenBrightness = if (t <= 0.05f) -1.0f else (startBright * t)
                        try {
                            windowManager?.updateViewLayout(fillLightView, fillLightParams)
                        } catch (_: Exception) {
                        }
                    }
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        removeFillLightImmediately()
                    }
                })
                start()
            }
        } else {
            removeFillLightImmediately()
        }
    }

    private fun removeFillLightImmediately() {
        if (fillLightAdded) {
            try {
                fillLightParams.screenBrightness = -1.0f
                if (fillLightView?.isAttachedToWindow == true) {
                    windowManager?.removeView(fillLightView)
                }
            } catch (_: Exception) {
            }
            fillLightView = null
            fillLightAdded = false
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!active || event?.sensor?.type != Sensor.TYPE_LIGHT) return
        latestLuxReading = event.values.firstOrNull() ?: -1f
        evaluateNightFillLightNeed()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    override fun onAccessibilityEvent(p0: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onScanningState(faceDetected: Boolean, confidence: Float) {
        handler?.post {
            notchView?.setScanningEngagement(faceDetected, confidence)
        }
    }

    override fun onVerifySuccess() {}

    override fun onVerifyRejected(reasonCode: Int) {
        handler?.post {
            playHaptic(isSuccess = false)
            notchView?.triggerRefinedWhiteLockRejectOnce()
        }
    }

    override fun onAuthed() {
        val smartPrefs = getSharedPreferences(SmartFaceEngine.PREFS_NAME, Context.MODE_PRIVATE)
        val chimeType = smartPrefs.getString(SmartFaceEngine.KEY_UNLOCK_CHIME_TYPE, "apple_glass") ?: "apple_glass"
        if (chimeType != "none") {
            AppleAcousticChimePlayer.play(chimeType)
        }
        playHaptic(isSuccess = true)

        val unlockAnimation = when (prefs.unlockAnimation.get()) {
            "mode_wake_and_unlock" -> XposedConstants.MODE_WAKE_AND_UNLOCK
            "mode_wake_and_unlock_pulsing" -> XposedConstants.MODE_WAKE_AND_UNLOCK_PULSING
            else -> XposedConstants.MODE_UNLOCK_FADING
        }
        sendBroadcast(Intent(XposedConstants.ACTION_UNLOCK_DEVICE).apply {
            putExtra(XposedConstants.EXTRA_UNLOCK_MODE, unlockAnimation)
            putExtra(XposedConstants.EXTRA_BYPASS_KEYGUARD, prefs.bypassKeyguard.get())
        })

        handler?.post {
            handler?.removeCallbacks(autoTimeoutRunnable)
            handler?.removeCallbacks(ambientDarknessMonitor)
            sensorManager?.unregisterListener(this)
            fillLightLatchedOn = false
            hideFillLightPanel(animated = true)
            active = false

            if (notchAdded && notchView != null) {
                notchView?.morphSphereToUnlockedWhitePadlockAndRetract {
                    removeNotchOverlay()
                }
            } else {
                removeNotchOverlay()
            }
        }
    }

    override fun onError(errId: Int, message: String) {
        handler?.post {
            hide(animated = true)
        }
    }

    private enum class CameraEdge {
        TOP, BOTTOM, LEFT, RIGHT
    }

    /**
     * Zero-allocation soft radial night fill-light panel (caches RadialGradient on size change).
     */
    private class NightFillLightPanelView(ctx: Context) : View(ctx) {
        private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w <= 0 || h <= 0) return
            val cx = w * 0.5f
            val cy = h * 0.5f
            val radius = maxOf(w, h) * 0.80f
            panelPaint.shader = RadialGradient(
                cx, cy, radius,
                intArrayOf(
                    Color.argb(148, 252, 253, 255),
                    Color.argb(206, 255, 255, 255),
                    Color.argb(238, 255, 255, 255)
                ),
                floatArrayOf(0.0f, 0.55f, 1.0f),
                Shader.TileMode.CLAMP
            )
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), panelPaint)
        }
    }

    /**
     * 240Hz Sub-Stepped Symplectic Spring-Damper (velocity-preserving, frame-rate independent).
     */
    private class SpringDamper(
        var value: Float = 0f,
        var target: Float = 0f,
        var stiffness: Float = 280f,
        var damping: Float = 24f
    ) {
        var velocity: Float = 0f

        fun impulse(deltaV: Float) {
            velocity += deltaV
        }

        fun step(dt: Float) {
            val force = -stiffness * (value - target)
            val damper = -damping * velocity
            velocity += (force + damper) * dt
            value += velocity * dt
        }

        fun isSettled(epsPos: Float = 0.0015f, epsVel: Float = 0.004f): Boolean {
            return abs(value - target) < epsPos && abs(velocity) < epsVel
        }
    }

    /**
     * Ultra-fluid 120fps Choreographer-driven Liquid Waterdrop Face ID Bezel Capsule:
     * - Zero per-frame heap allocations (all Path/RectF/Paint/projection arrays pre-allocated)
     * - 240Hz sub-stepped coupled spring physics synced directly to hardware VSync
     * - C2-continuous organic liquid waterdrop geometry fused -4px into the screen bezel
     * - Viscous neck-stretching & volume-preserving bloom as it pulls from and retracts into the edge
     * - True 3D perspective wireframe Face ID sphere with back-face depth dimming & curved scan ring
     * - Seamless liquid morph into a sculpted monochrome Apple padlock with spring-overshoot shackle
     */
    private class LiquidWaterdropFaceIdCapsuleView(ctx: Context, private var edge: CameraEdge) :
        View(ctx), Choreographer.FrameCallback {

        private val density = ctx.resources.displayMetrics.density
        private val baseSpanPx = (184f * density).toInt()
        private val baseDepthPx = (54f * density).toInt()

        // Pre-allocated Paints (zero allocation in onDraw)
        private val amoledBlackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }
        private val specularRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.05f * density
        }
        private val innerSheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 1.4f * density
        }
        private val sphereStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val scanGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val lockFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val lockHolePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }
        private val shackleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * density
        }

        // Pre-allocated Geometry Objects
        private val dropletPath = Path()
        private val shacklePath = Path()
        private val tempRect = RectF()
        private val tempPath = Path()

        // Coupled Multi-DOF Spring System
        private val pullSpring = SpringDamper(value = 0f, target = 0f, stiffness = 275f, damping = 20.5f)
        private val neckStretchSpring = SpringDamper(value = 0f, target = 0f, stiffness = 320f, damping = 18f)
        private val engageSpring = SpringDamper(value = 0f, target = 0f, stiffness = 170f, damping = 20f)
        private val glideSpring = SpringDamper(value = 0f, target = 0f, stiffness = 340f, damping = 15.5f)
        private val morphSpring = SpringDamper(value = 0f, target = 0f, stiffness = 260f, damping = 21f)
        private val shackleSpring = SpringDamper(value = 0f, target = 0f, stiffness = 330f, damping = 16.5f)
        private val iconScaleSpring = SpringDamper(value = 1f, target = 1f, stiffness = 360f, damping = 18f)
        private val haloSpring = SpringDamper(value = 0f, target = 0f, stiffness = 180f, damping = 22f)

        // Continuous simulation state
        private var simTimeSec = 0f
        private var sphereYaw = 0f
        private var scanWavePhase = 0f
        private var lastFrameNanos = 0L
        private var choreographerRunning = false

        private var faceEngaged = false
        private var confidenceLevel = 0f
        private var isUnlockedState = false
        private var isRejectAnimRunning = false
        private var isRetracting = false
        private var retractDoneCallback: (() -> Unit)? = null
        private var rejectStageTimer = 0f
        private var rejectSubStage = 0 // 0=none, 1=morph->lock, 2=attempt_open, 3=snap_closed, 4=morph_back
        private var unlockRetractTimer = -1f

        init {
            setLayerType(LAYER_TYPE_HARDWARE, null)
            startChoreographer()
        }

        fun updateEdge(newEdge: CameraEdge) {
            if (edge != newEdge) {
                edge = newEdge
                requestLayout()
                invalidate()
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            if (edge == CameraEdge.TOP || edge == CameraEdge.BOTTOM) {
                setMeasuredDimension(baseSpanPx, baseDepthPx)
            } else {
                setMeasuredDimension(baseDepthPx, baseSpanPx)
            }
        }

        private fun startChoreographer() {
            if (choreographerRunning) return
            choreographerRunning = true
            lastFrameNanos = 0L
            Choreographer.getInstance().postFrameCallback(this)
        }

        fun stopAllPhysics() {
            choreographerRunning = false
            retractDoneCallback = null
            Choreographer.getInstance().removeFrameCallback(this)
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            stopAllPhysics()
        }

        fun pullFromBezelSpring() {
            isRetracting = false
            isUnlockedState = false
            isRejectAnimRunning = false
            rejectSubStage = 0
            unlockRetractTimer = -1f

            pullSpring.stiffness = 275f
            pullSpring.damping = 19.5f
            pullSpring.target = 1f
            pullSpring.impulse(2.8f) // Initial liquid launch velocity from bezel

            neckStretchSpring.target = 0f
            neckStretchSpring.impulse(3.6f) // Viscous liquid neck stretch on launch

            iconScaleSpring.value = 0.65f
            iconScaleSpring.target = 1f
            startChoreographer()
        }

        fun setScanningEngagement(engaged: Boolean, confidence: Float) {
            if (isUnlockedState || isRejectAnimRunning || isRetracting) return
            val wasEngaged = faceEngaged
            faceEngaged = engaged
            confidenceLevel = confidence.coerceIn(0f, 1f)
            engageSpring.target = if (engaged) (0.55f + 0.45f * confidenceLevel) else 0f
            if (engaged && !wasEngaged) {
                iconScaleSpring.impulse(0.9f)
                neckStretchSpring.impulse(0.8f)
            }
        }

        fun morphSphereToUnlockedWhitePadlockAndRetract(onDone: () -> Unit) {
            if (isUnlockedState) return
            isUnlockedState = true
            isRejectAnimRunning = false
            rejectSubStage = 0
            retractDoneCallback = onDone

            glideSpring.target = 0f
            morphSpring.stiffness = 290f
            morphSpring.damping = 21f
            morphSpring.target = 1f

            // Joyful liquid pop + shackle lift with crisp spring overshoot
            shackleSpring.stiffness = 340f
            shackleSpring.damping = 15.5f
            shackleSpring.target = 1f
            shackleSpring.impulse(1.8f)

            iconScaleSpring.impulse(2.2f)
            neckStretchSpring.impulse(1.9f)
            engageSpring.target = 1.15f

            haloSpring.value = 0f
            haloSpring.target = 1f
            haloSpring.impulse(2.4f)

            unlockRetractTimer = 0.66f // Hold open padlock long enough to admire before liquid retract
        }

        fun triggerRefinedWhiteLockRejectOnce() {
            if (isUnlockedState || isRejectAnimRunning || isRetracting) return
            isRejectAnimRunning = true
            rejectSubStage = 1
            rejectStageTimer = 0f

            morphSpring.stiffness = 300f
            morphSpring.damping = 23f
            morphSpring.target = 1f
            shackleSpring.target = 0f
            iconScaleSpring.impulse(0.8f)
        }

        fun retractIntoBezel(onDone: () -> Unit) {
            retractDoneCallback = onDone
            isRetracting = true
            unlockRetractTimer = -1f

            pullSpring.stiffness = 360f
            pullSpring.damping = 30f
            pullSpring.target = 0f
            pullSpring.impulse(-2.2f) // Suction pull back into screen bezel

            neckStretchSpring.impulse(-2.8f) // Surface-tension recoil
            engageSpring.target = 0f
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!choreographerRunning) return

            val rawDt = if (lastFrameNanos == 0L) {
                1f / 120f
            } else {
                ((frameTimeNanos - lastFrameNanos) * 1e-9f).coerceIn(0.001f, 0.045f)
            }
            lastFrameNanos = frameTimeNanos

            // Fixed 240Hz physics sub-stepping for razor-sharp, frame-rate-independent 120fps+ fluidity
            val maxSubStep = 1f / 240f
            var remaining = rawDt
            while (remaining > 0f) {
                val stepDt = min(remaining, maxSubStep)
                stepPhysics(stepDt)
                remaining -= stepDt
            }

            invalidate()

            // Finish cleanly once fully swallowed back into the bezel
            if (isRetracting && pullSpring.value <= 0.006f && abs(pullSpring.velocity) < 0.06f) {
                val cb = retractDoneCallback
                stopAllPhysics()
                cb?.invoke()
                return
            }

            Choreographer.getInstance().postFrameCallback(this)
        }

        private fun stepPhysics(dt: Float) {
            simTimeSec += dt

            // Speed up 3D sphere rotation & biometric scan wave smoothly as face locks on
            val engage = engageSpring.value.coerceIn(0f, 1.2f)
            val rotSpeed = 1.65f + 1.35f * engage
            val scanSpeed = 3.1f + 1.9f * engage
            sphereYaw = (sphereYaw + rotSpeed * dt) % (2f * PI.toFloat())
            scanWavePhase = (scanWavePhase + scanSpeed * dt) % (2f * PI.toFloat())

            // Unlock -> hold -> retract state machine
            if (isUnlockedState && !isRetracting && unlockRetractTimer > 0f) {
                unlockRetractTimer -= dt
                if (unlockRetractTimer <= 0f) {
                    val cb = retractDoneCallback ?: {}
                    retractIntoBezel(cb)
                }
            }

            // Reject choreography (purely spring-driven — zero snapping!)
            if (isRejectAnimRunning) {
                rejectStageTimer += dt
                when (rejectSubStage) {
                    1 -> {
                        // Morph sphere -> padlock
                        if (rejectStageTimer >= 0.16f) {
                            rejectSubStage = 2
                            rejectStageTimer = 0f
                            // Shackle tries to lift ~28% against lock tension
                            shackleSpring.stiffness = 260f
                            shackleSpring.damping = 18f
                            shackleSpring.target = 0.28f
                            shackleSpring.impulse(1.1f)
                        }
                    }
                    2 -> {
                        // Mechanical catch -> snap shut with damped bezel-parallel liquid wobble
                        if (rejectStageTimer >= 0.20f) {
                            rejectSubStage = 3
                            rejectStageTimer = 0f
                            shackleSpring.stiffness = 520f
                            shackleSpring.damping = 20f
                            shackleSpring.target = 0f
                            shackleSpring.impulse(-2.8f)

                            // Gentle bezel-parallel liquid recoil (never breaks bezel seal!)
                            glideSpring.impulse(5.8f * density)
                            iconScaleSpring.impulse(-1.4f)
                        }
                    }
                    3 -> {
                        // Hold briefly then fluidly morph back into 3D scanning sphere
                        if (rejectStageTimer >= 0.34f) {
                            rejectSubStage = 4
                            rejectStageTimer = 0f
                            morphSpring.target = 0f
                            glideSpring.target = 0f
                        }
                    }
                    4 -> {
                        if (rejectStageTimer >= 0.24f && morphSpring.value < 0.04f) {
                            isRejectAnimRunning = false
                            rejectSubStage = 0
                        }
                    }
                }
            }

            // Couple droplet velocity gently into liquid neck tension
            val velocityStretch = (pullSpring.velocity * 0.045f).coerceIn(-0.22f, 0.26f)
            neckStretchSpring.target = velocityStretch

            pullSpring.step(dt)
            neckStretchSpring.step(dt)
            engageSpring.step(dt)
            glideSpring.step(dt)
            morphSpring.step(dt)
            shackleSpring.step(dt)
            iconScaleSpring.step(dt)
            haloSpring.step(dt)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val pull = pullSpring.value.coerceIn(0f, 1.18f)
            if (pull <= 0.008f) return

            val w = width.toFloat()
            val h = height.toFloat()

            // Subtle organic liquid breathing + engagement bloom
            val breathWave = sin(simTimeSec * 2.5f)
            val engage = engageSpring.value.coerceIn(0f, 1.2f)
            val stretch = neckStretchSpring.value.coerceIn(-0.25f, 0.30f)

            val depthBreath = 1f + 0.015f * breathWave + 0.045f * engage + stretch * 0.14f
            val spanBreath = 1f + 0.010f * breathWave + 0.055f * engage - stretch * 0.08f

            val isHorizontalEdge = (edge == CameraEdge.TOP || edge == CameraEdge.BOTTOM)
            val viewDepth = if (isHorizontalEdge) h else w
            val viewSpan = if (isHorizontalEdge) w else h

            val maxDepth = viewDepth * 0.90f
            val depth = (maxDepth * 0.84f * pull * depthBreath).coerceIn(0f, maxDepth)
            val halfSpan = ((viewSpan * (0.58f + 0.34f * pull.coerceAtMost(1.06f)) * spanBreath) * 0.48f)
                .coerceIn(10f * density, viewSpan * 0.49f)

            // Liquid neck tension factor: narrower neck while pulling out, fuller dome when settled
            val neckPinch = (0.20f + 0.06f * stretch.coerceIn(-0.2f, 0.25f)).coerceIn(0.16f, 0.28f)
            val domeShoulder = (0.27f - 0.04f * stretch.coerceIn(-0.2f, 0.25f)).coerceIn(0.22f, 0.31f)
            val glide = glideSpring.value.coerceIn(-5.5f * density, 5.5f * density)

            buildLiquidDropletPath(w, h, depth, halfSpan, neckPinch, domeShoulder, glide)

            // 1. Pure AMOLED Black (#000000) Liquid Droplet Body
            canvas.drawPath(dropletPath, amoledBlackPaint)

            // 2. Whisper-thin liquid-glass monochrome specular rim
            val rimAlpha = ((26f + 16f * breathWave + 14f * engage) * pull.coerceIn(0f, 1f)).toInt().coerceIn(0, 68)
            specularRimPaint.alpha = rimAlpha
            canvas.drawPath(dropletPath, specularRimPaint)

            // Compute optical icon center inside the droplet dome
            val iconOffsetFromEdge = depth * 0.47f
            val iconCx: Float
            val iconCy: Float
            when (edge) {
                CameraEdge.TOP -> {
                    iconCx = w * 0.5f + glide
                    iconCy = iconOffsetFromEdge
                }
                CameraEdge.BOTTOM -> {
                    iconCx = w * 0.5f + glide
                    iconCy = h - iconOffsetFromEdge
                }
                CameraEdge.RIGHT -> {
                    iconCx = w - iconOffsetFromEdge
                    iconCy = h * 0.5f + glide
                }
                CameraEdge.LEFT -> {
                    iconCx = iconOffsetFromEdge
                    iconCy = h * 0.5f + glide
                }
            }

            // 3. Draw 3D Face ID Sphere <-> Sculpted White Padlock inside the droplet
            if (pull > 0.28f) {
                val contentAlpha = (((pull - 0.28f) / 0.58f).coerceIn(0f, 1f) * 255f).toInt()
                val baseIconSize = 22.5f * density * iconScaleSpring.value.coerceIn(0.65f, 1.25f)
                drawMonochromeBiometricSymbol(canvas, iconCx, iconCy, baseIconSize, contentAlpha, engage)
            }
        }

        /**
         * Builds a C2-continuous organic liquid waterdrop path anchored -4px behind the bezel edge,
         * with viscous root fillets and a smooth, tension-responsive rounded droplet dome.
         */
        private fun buildLiquidDropletPath(
            w: Float,
            h: Float,
            depth: Float,
            halfSpan: Float,
            neckPinch: Float,
            domeShoulder: Float,
            glide: Float
        ) {
            dropletPath.reset()
            val span = halfSpan * 2f
            val anchorPad = 4f

            when (edge) {
                CameraEdge.TOP -> {
                    val cx = w * 0.5f + glide
                    val x0 = cx - halfSpan
                    val x1 = cx + halfSpan
                    val yBase = -anchorPad
                    val yTip = depth
                    dropletPath.moveTo(x0, yBase)
                    dropletPath.cubicTo(
                        x0 + span * neckPinch, yBase,
                        x0 + span * domeShoulder, yTip,
                        cx, yTip
                    )
                    dropletPath.cubicTo(
                        x1 - span * domeShoulder, yTip,
                        x1 - span * neckPinch, yBase,
                        x1, yBase
                    )
                    dropletPath.close()
                }
                CameraEdge.BOTTOM -> {
                    val cx = w * 0.5f + glide
                    val x0 = cx - halfSpan
                    val x1 = cx + halfSpan
                    val yBase = h + anchorPad
                    val yTip = h - depth
                    dropletPath.moveTo(x0, yBase)
                    dropletPath.cubicTo(
                        x0 + span * neckPinch, yBase,
                        x0 + span * domeShoulder, yTip,
                        cx, yTip
                    )
                    dropletPath.cubicTo(
                        x1 - span * domeShoulder, yTip,
                        x1 - span * neckPinch, yBase,
                        x1, yBase
                    )
                    dropletPath.close()
                }
                CameraEdge.RIGHT -> {
                    val cy = h * 0.5f + glide
                    val y0 = cy - halfSpan
                    val y1 = cy + halfSpan
                    val xBase = w + anchorPad
                    val xTip = w - depth
                    dropletPath.moveTo(xBase, y0)
                    dropletPath.cubicTo(
                        xBase, y0 + span * neckPinch,
                        xTip, y0 + span * domeShoulder,
                        xTip, cy
                    )
                    dropletPath.cubicTo(
                        xTip, y1 - span * domeShoulder,
                        xBase, y1 - span * neckPinch,
                        xBase, y1
                    )
                    dropletPath.close()
                }
                CameraEdge.LEFT -> {
                    val cy = h * 0.5f + glide
                    val y0 = cy - halfSpan
                    val y1 = cy + halfSpan
                    val xBase = -anchorPad
                    val xTip = depth
                    dropletPath.moveTo(xBase, y0)
                    dropletPath.cubicTo(
                        xBase, y0 + span * neckPinch,
                        xTip, y0 + span * domeShoulder,
                        xTip, cy
                    )
                    dropletPath.cubicTo(
                        xTip, y1 - span * domeShoulder,
                        xBase, y1 - span * neckPinch,
                        xBase, y1
                    )
                    dropletPath.close()
                }
            }
        }

        /**
         * Renders the monochrome white 3D Face ID wireframe sphere (with true perspective & depth dimming)
         * morphing fluidly into the sculpted Apple-style white padlock.
         */
        private fun drawMonochromeBiometricSymbol(
            canvas: Canvas,
            cx: Float,
            cy: Float,
            size: Float,
            alpha: Int,
            engage: Float
        ) {
            val m = morphSpring.value.coerceIn(0f, 1.06f)
            val mClamped = m.coerceIn(0f, 1f)

            // Subtle celebratory monochrome expanding halo on unlock
            val haloP = haloSpring.value.coerceIn(0f, 1.1f)
            if (isUnlockedState && haloP > 0.02f && haloP < 1.05f) {
                val haloAlpha = ((1f - haloP).coerceIn(0f, 1f) * 0.55f * alpha).toInt()
                val haloR = size * (0.42f + 0.45f * haloP)
                haloPaint.alpha = haloAlpha
                canvas.drawCircle(cx, cy, haloR, haloPaint)
            }

            // PART 1: True 3D Perspective Wireframe Sphere + Curved Volumetric Scan Wave
            if (mClamped < 0.97f) {
                val sphereFade = (1f - mClamped).pow(1.25f)
                val sphereAlpha = (sphereFade * alpha).toInt().coerceIn(0, 255)
                val radius = (size * 0.49f) * (1f - 0.24f * mClamped) * (1f + 0.04f * engage)
                val tiltRad = 0.24f + 0.06f * sin(simTimeSec * 1.4f) // Subtle 3D gimbal tilt

                // Soft Face Lock-on Corner Brackets when face is engaged
                if (engage > 0.08f) {
                    val bracketAlpha = (sphereAlpha * engage.coerceIn(0f, 1f) * 0.72f).toInt()
                    val br = radius * (1.28f - 0.10f * engage.coerceIn(0f, 1f))
                    val arm = radius * 0.30f
                    sphereStrokePaint.strokeWidth = 1.35f * density
                    sphereStrokePaint.alpha = bracketAlpha
                    drawCornerBracket(canvas, cx - br, cy - br, arm, 1f, 1f)
                    drawCornerBracket(canvas, cx + br, cy - br, arm, -1f, 1f)
                    drawCornerBracket(canvas, cx - br, cy + br, arm, 1f, -1f)
                    drawCornerBracket(canvas, cx + br, cy + br, arm, -1f, -1f)
                }

                // Crisp Outer Sphere Rim
                sphereStrokePaint.strokeWidth = 1.55f * density
                sphereStrokePaint.alpha = sphereAlpha
                canvas.drawCircle(cx, cy, radius, sphereStrokePaint)

                // 3D Rotating Meridians (4 ellipses with back-face depth modulation)
                for (k in 0 until 4) {
                    val theta = sphereYaw + k * (PI.toFloat() / 4f)
                    val cosT = cos(theta)
                    val sinT = sin(theta)
                    val rx = abs(cosT) * radius
                    // Front-facing meridians are brighter and crisper than edge-on ones
                    val depthFactor = 0.34f + 0.60f * abs(sinT)
                    sphereStrokePaint.strokeWidth = (0.95f + 0.35f * abs(sinT)) * density
                    sphereStrokePaint.alpha = (sphereAlpha * depthFactor).toInt().coerceIn(0, 255)
                    tempRect.set(cx - rx, cy - radius, cx + rx, cy + radius)
                    canvas.drawOval(tempRect, sphereStrokePaint)
                }

                // 3D Tilted Latitude Rings (Equator + Upper + Lower)
                val sinTilt = sin(tiltRad)
                val latLevels = floatArrayOf(-0.48f, 0f, 0.48f)
                for (lat in latLevels) {
                    val latY = cy + lat * radius
                    val latRx = sqrt(max(0f, radius * radius - (lat * radius).pow(2)))
                    val latRy = latRx * sinTilt
                    val isEquator = (lat == 0f)
                    sphereStrokePaint.strokeWidth = (if (isEquator) 1.15f else 0.95f) * density

                    // Back half (dimmed for authentic 3D depth)
                    sphereStrokePaint.alpha = (sphereAlpha * (if (isEquator) 0.28f else 0.22f)).toInt()
                    tempRect.set(cx - latRx, latY - latRy, cx + latRx, latY + latRy)
                    canvas.drawArc(tempRect, 180f, 180f, false, sphereStrokePaint)

                    // Front half (crisp bright white)
                    sphereStrokePaint.alpha = (sphereAlpha * (if (isEquator) 0.72f else 0.56f)).toInt()
                    canvas.drawArc(tempRect, 0f, 180f, false, sphereStrokePaint)
                }

                // Curved Volumetric Biometric Scan Wave sweeping along the 3D sphere's front contour
                val scanNorm = sin(scanWavePhase) // -1 .. +1
                val scanY = cy + scanNorm * (radius * 0.82f)
                val scanRx = sqrt(max(0f, radius * radius - (scanY - cy).pow(2)))
                val scanRy = scanRx * sinTilt * 1.15f
                val pulse = 0.70f + 0.30f * abs(cos(scanWavePhase))

                // Soft glowing wake behind the scan ring
                scanGlowPaint.strokeWidth = (3.6f + 1.2f * engage) * density
                scanGlowPaint.alpha = (sphereAlpha * 0.24f * pulse).toInt().coerceIn(0, 255)
                tempRect.set(cx - scanRx, scanY - scanRy, cx + scanRx, scanY + scanRy)
                canvas.drawArc(tempRect, 0f, 180f, false, scanGlowPaint)

                // Razor-crisp white core scan arc
                scanGlowPaint.strokeWidth = (1.75f + 0.55f * engage) * density
                scanGlowPaint.alpha = (sphereAlpha * (0.85f + 0.15f * pulse)).toInt().coerceIn(0, 255)
                canvas.drawArc(tempRect, 0f, 180f, false, scanGlowPaint)
            }

            // PART 2: Sculpted Apple Monochrome White Padlock
            if (mClamped > 0.03f) {
                val lockFade = mClamped.pow(0.85f)
                val lockAlpha = (lockFade * alpha).toInt().coerceIn(0, 255)
                val lockScale = 0.72f + 0.28f * m
                val bw = size * 0.65f * lockScale
                val bh = size * 0.49f * lockScale
                val bodyTop = cy - bh * 0.08f
                val cornerR = 3.3f * density * lockScale

                // White Padlock Body
                lockFillPaint.alpha = lockAlpha
                tempRect.set(cx - bw * 0.5f, bodyTop, cx + bw * 0.5f, bodyTop + bh)
                canvas.drawRoundRect(tempRect, cornerR, cornerR, lockFillPaint)

                // Crisp AMOLED Black Keyhole (circle + micro-slot)
                lockHolePaint.alpha = lockAlpha
                val holeCy = bodyTop + bh * 0.42f
                val holeR = 1.45f * density * lockScale
                canvas.drawCircle(cx, holeCy, holeR, lockHolePaint)
                tempRect.set(
                    cx - holeR * 0.42f,
                    holeCy,
                    cx + holeR * 0.42f,
                    holeCy + bh * 0.24f
                )
                canvas.drawRoundRect(tempRect, holeR * 0.35f, holeR * 0.35f, lockHolePaint)

                // Physically-driven Shackle (lifts & swings open on unlock, catches & bounces on reject)
                val shackleProg = shackleSpring.value.coerceIn(-0.08f, 1.25f)
                val shackleR = bw * 0.305f
                val liftY = shackleProg * (bh * 0.46f)
                val swingDeg = if (isUnlockedState) (-shackleProg * 30f) else (-shackleProg * 7f)

                shackleStrokePaint.alpha = lockAlpha
                shackleStrokePaint.strokeWidth = 2.15f * density * lockScale

                canvas.save()
                val pivotX = cx + shackleR
                val pivotY = bodyTop - liftY
                canvas.rotate(swingDeg, pivotX, pivotY)

                shacklePath.reset()
                shacklePath.moveTo(cx - shackleR, bodyTop + 1.1f * density - liftY * 0.28f)
                shacklePath.lineTo(cx - shackleR, bodyTop - shackleR * 0.82f - liftY)
                tempRect.set(
                    cx - shackleR,
                    bodyTop - shackleR * 1.82f - liftY,
                    cx + shackleR,
                    bodyTop + shackleR * 0.18f - liftY
                )
                shacklePath.arcTo(tempRect, 180f, 180f, false)
                shacklePath.lineTo(cx + shackleR, bodyTop + 1.1f * density - liftY)

                canvas.drawPath(shacklePath, shackleStrokePaint)
                canvas.restore()
            }
        }

        private fun drawCornerBracket(
            canvas: Canvas,
            x: Float,
            y: Float,
            arm: Float,
            dirX: Float,
            dirY: Float
        ) {
            tempPath.reset()
            tempPath.moveTo(x + dirX * arm, y)
            tempPath.quadTo(x, y, x, y + dirY * arm)
            canvas.drawPath(tempPath, sphereStrokePaint)
        }
    }

    object AppleAcousticChimePlayer {
        fun play(type: String) {
            Thread {
                try {
                    val sampleRate = 44100
                    val durationSec = when (type) {
                        "crystal" -> 0.22
                        "titanium" -> 0.26
                        "silk" -> 0.42
                        else -> 0.36
                    }
                    val numSamples = (sampleRate * durationSec).toInt()
                    val pcm = ShortArray(numSamples)

                    for (i in 0 until numSamples) {
                        val t = i.toDouble() / sampleRate.toDouble()
                        val sample = when (type) {
                            "crystal" -> {
                                val env = exp(-t * 22.0) * min(1.0, t / 0.004)
                                (0.45 * sin(2.0 * PI * 523.25 * t)
                                        + 0.30 * sin(2.0 * PI * 783.99 * t)
                                        + 0.25 * sin(2.0 * PI * 261.63 * t)) * env
                            }
                            "titanium" -> {
                                val env1 = exp(-t * 26.0) * min(1.0, t / 0.003)
                                val t2 = (t - 0.055).coerceAtLeast(0.0)
                                val env2 = if (t >= 0.055) exp(-t2 * 18.0) * min(1.0, t2 / 0.004) else 0.0
                                (0.40 * sin(2.0 * PI * 440.0 * t) * env1
                                        + 0.45 * sin(2.0 * PI * 659.25 * t2) * env2
                                        + 0.20 * sin(2.0 * PI * 220.0 * t) * env1)
                            }
                            "silk" -> {
                                val env = exp(-t * 9.5) * min(1.0, t / 0.015)
                                (0.38 * sin(2.0 * PI * 587.33 * t)
                                        + 0.32 * sin(2.0 * PI * 739.99 * t)
                                        + 0.30 * sin(2.0 * PI * 880.00 * t)) * env
                            }
                            else -> {
                                val env1 = exp(-t * 14.0) * min(1.0, t / 0.006)
                                val t2 = (t - 0.085).coerceAtLeast(0.0)
                                val env2 = if (t >= 0.085) exp(-t2 * 11.0) * min(1.0, t2 / 0.006) else 0.0
                                (0.42 * sin(2.0 * PI * 698.46 * t) * env1
                                        + 0.16 * sin(2.0 * PI * 1396.91 * t) * env1
                                        + 0.48 * sin(2.0 * PI * 1046.50 * t2) * env2
                                        + 0.14 * sin(2.0 * PI * 523.25 * t2) * env2)
                            }
                        }
                        pcm[i] = (sample.coerceIn(-1.0, 1.0) * 18000.0).toInt().toShort()
                    }

                    val track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(pcm.size * 2)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build()

                    track.write(pcm, 0, pcm.size)
                    track.play()
                    Thread.sleep((durationSec * 1000).toLong() + 80L)
                    track.release()
                } catch (_: Exception) {
                }
            }.start()
        }
    }

    companion object {
        private val TAG = LockscreenFaceAuthService::class.simpleName
        const val ACTION_PREVIEW_CAPSULE = "ax.nd.faceunlock.ACTION_PREVIEW_CAPSULE"
        const val EXTRA_PREVIEW_MODE = "preview_mode"
    }
}
