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
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.*

class LockscreenFaceAuthService :
    AccessibilityService(),
    FaceAuthServiceCallbacks,
    SensorEventListener,
    SmartFaceEngine.VerificationFeedbackListener {

    private var windowManager: WindowManager? = null

    // 1. Night Fill Light Panel (strictly pitch-dark rooms only, latched per session, zero flicker)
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

    // 2. 260fps-Feel Liquid Waterdrop Bezel Capsule (Monochrome #000000 AMOLED + Living #FFFFFF Glyph)
    private var notchView: LiquidWaterdropFaceIdCapsuleView? = null
    private var notchAdded: Boolean = false
    private var currentNotchEdge: CameraEdge = CameraEdge.RIGHT
    private val notchTokenGen = AtomicLong(0L)
    @Volatile private var activeNotchToken: Long = 0L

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
    private var proximitySensor: Sensor? = null
    private var vibrator: Vibrator? = null
    private var handler: Handler? = null

    private var showStartTimeMs: Long = 0L
    private var latestLuxReading: Float = -1f
    private var isProximityNear: Boolean = false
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

    private val screenOnSafetyFallback = Runnable {
        if (!active && !isPreviewRunning) {
            doubleCheckLockscreenState()
        }
    }

    private val ambientDarknessMonitor = object : Runnable {
        override fun run() {
            if (!active || fillLightLatchedOn) return
            evaluateNightFillLightNeed()
            if (active && !fillLightLatchedOn) {
                handler?.postDelayed(this, 180L)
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
        proximitySensor = sensorManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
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
        val token = showWaterdropNotch()
        val view = notchView ?: run {
            isPreviewRunning = false
            return
        }
        // Let the user watch the graceful liquid emergence first, then living face engagement
        handler?.postDelayed({
            if (!isPreviewRunning || activeNotchToken != token) return@postDelayed
            view.setScanningEngagement(true, 0.50f)
        }, 720L)
        handler?.postDelayed({
            if (!isPreviewRunning || activeNotchToken != token) return@postDelayed
            view.setScanningEngagement(true, 0.94f)
        }, 1450L)

        if (mode == "reject") {
            handler?.postDelayed({
                if (!isPreviewRunning || activeNotchToken != token) return@postDelayed
                playHaptic(isSuccess = false)
                view.triggerRefinedWhiteLockRejectOnce()
            }, 2050L)
            handler?.postDelayed({
                if (!isPreviewRunning || activeNotchToken != token) return@postDelayed
                view.retractIntoBezel {
                    if (activeNotchToken == token) {
                        isPreviewRunning = false
                        removeNotchOverlay(token)
                    }
                }
            }, 3550L)
        } else {
            handler?.postDelayed({
                if (!isPreviewRunning || activeNotchToken != token) return@postDelayed
                val smartPrefs = getSharedPreferences(SmartFaceEngine.PREFS_NAME, Context.MODE_PRIVATE)
                val chimeType = smartPrefs.getString(SmartFaceEngine.KEY_UNLOCK_CHIME_TYPE, "apple_glass") ?: "apple_glass"
                if (chimeType != "none") AppleAcousticChimePlayer.play(chimeType)
                playHaptic(isSuccess = true)
                view.morphGlyphToUnlockedPadlockAndRetract {
                    if (activeNotchToken == token) {
                        isPreviewRunning = false
                        removeNotchOverlay(token)
                    }
                }
            }, 2050L)
        }
    }

    private fun setupUnlockReceiver() {
        val intentFilter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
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
                        handler?.removeCallbacks(screenOnSafetyFallback)
                        forceImmediateCleanup()
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        handler?.removeCallbacks(screenOnSafetyFallback)
                        forceImmediateCleanup()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        // Safety net for rapid lock/unlock cycles: if earlyUnlockHook broadcast was missed,
                        // start Face ID automatically after 140ms if keyguard is still locked.
                        if (booted && !active) {
                            handler?.removeCallbacks(screenOnSafetyFallback)
                            handler?.postDelayed(screenOnSafetyFallback, 140L)
                        }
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
                    handler?.removeCallbacks(screenOnSafetyFallback)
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

        val smartPrefs = getSharedPreferences(SmartFaceEngine.PREFS_NAME, Context.MODE_PRIVATE)
        if (smartPrefs.getBoolean(SmartFaceEngine.KEY_POCKET_PROTECTION, true) && isProximityNear) {
            Log.d(TAG, "Pocket/cover proximity detected — skipping Face ID wake")
            return
        }

        isPreviewRunning = false
        active = true
        showStartTimeMs = System.currentTimeMillis()
        latestLuxReading = -1f
        darkConfirmTicks = 0
        fillLightLatchedOn = false
        SmartFaceEngine.lastFrameLuma = -1f
        SmartFaceEngine.lastFrameP85Luma = -1f
        SmartFaceEngine.sessionFrameCount = 0

        lightSensor?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        proximitySensor?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }

        if (smartPrefs.getBoolean(SmartFaceEngine.KEY_CAPSULE_ANIM, true)) {
            showWaterdropNotch()
        }

        handler?.removeCallbacks(autoTimeoutRunnable)
        handler?.postDelayed(autoTimeoutRunnable, 5800L)

        // Wait 650ms for camera Auto-Exposure to settle before evaluating night fill light!
        handler?.removeCallbacks(ambientDarknessMonitor)
        handler?.postDelayed(ambientDarknessMonitor, 650L)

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

        val token = activeNotchToken
        if (animated && notchAdded && notchView != null) {
            notchView?.retractIntoBezel {
                removeNotchOverlay(token)
            }
        } else {
            removeNotchOverlay(token)
        }
    }

    private fun forceImmediateCleanup() {
        isPreviewRunning = false
        handler?.removeCallbacks(autoTimeoutRunnable)
        handler?.removeCallbacks(ambientDarknessMonitor)
        handler?.removeCallbacks(screenOnSafetyFallback)
        sensorManager?.unregisterListener(this)
        fillLightLatchedOn = false
        if (active) {
            active = false
            controller?.stop()
        }
        hideFillLightPanel(animated = false)
        removeNotchOverlay(activeNotchToken)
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

    private fun showWaterdropNotch(): Long {
        removeNotchOverlay(activeNotchToken)
        val token = notchTokenGen.incrementAndGet()
        activeNotchToken = token
        try {
            val edge = getCameraEdgeForRotation(getCurrentDisplayRotation())
            applyGravityForEdge(edge)

            val smartPrefs = getSharedPreferences(SmartFaceEngine.PREFS_NAME, Context.MODE_PRIVATE)
            val speedMode = smartPrefs.getInt(SmartFaceEngine.KEY_CAPSULE_SPEED, SmartFaceEngine.CAPSULE_SPEED_GRACEFUL)

            val view = LiquidWaterdropFaceIdCapsuleView(this, edge, speedMode)
            notchView = view
            windowManager?.addView(view, notchParams)
            notchAdded = true
            view.pullFromBezelSpring()
        } catch (_: Exception) {
        }
        return token
    }

    private fun removeNotchOverlay(expectedToken: Long) {
        if (expectedToken != 0L && expectedToken != activeNotchToken) {
            // Stale retract callback from a previous session — do NOT remove the new session's capsule!
            return
        }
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

    /**
     * Strict pitch-darkness evaluator (NEVER triggers in lit or dim-lit rooms!):
     * 1. Waits >= 650ms AND >= 4 real camera frames so Auto-Exposure has completely settled.
     * 2. Hard-blocks if ambient light sensor reports >= 5.0 lux.
     * 3. Requires BOTH mean frame luma < 28 AND 85th-percentile bright luma < 48
     *    sustained across 3 consecutive timer ticks (540ms) before latching on.
     */
    private fun evaluateNightFillLightNeed() {
        if (!active || fillLightLatchedOn) return
        if (System.currentTimeMillis() - showStartTimeMs < 650L) return
        if (SmartFaceEngine.sessionFrameCount < 4) return

        val smartPrefs = getSharedPreferences(SmartFaceEngine.PREFS_NAME, Context.MODE_PRIVATE)
        if (!smartPrefs.getBoolean(SmartFaceEngine.KEY_NIGHT_LIGHT, true)) return

        // Hard block if physical light sensor sees room light (>= 5 lux)
        if (lightSensor != null && latestLuxReading >= 5.0f) {
            darkConfirmTicks = 0
            return
        }

        val meanLuma = SmartFaceEngine.lastFrameLuma
        val p85Luma = SmartFaceEngine.lastFrameP85Luma
        if (meanLuma < 0f || p85Luma < 0f) return

        // In any lit room, either mean luma >= 28 or the bright 15% of the scene (p85) >= 48
        if (meanLuma < 28f && p85Luma < 48f) {
            darkConfirmTicks++
            if (darkConfirmTicks >= 3) {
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
        val sensorType = event?.sensor?.type ?: return
        if (sensorType == Sensor.TYPE_LIGHT) {
            latestLuxReading = event.values.firstOrNull() ?: -1f
            // Never increment darkConfirmTicks directly from rapid sensor events!
        } else if (sensorType == Sensor.TYPE_PROXIMITY) {
            val dist = event.values.firstOrNull() ?: return
            val maxRange = event.sensor.maximumRange
            isProximityNear = dist < min(maxRange, 3.0f)
        }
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

            val token = activeNotchToken
            if (notchAdded && notchView != null) {
                notchView?.morphGlyphToUnlockedPadlockAndRetract {
                    removeNotchOverlay(token)
                }
            } else {
                removeNotchOverlay(token)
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
     * 480Hz Sub-Stepped Symplectic Spring-Damper for 260fps-grade liquid motion.
     */
    private class SpringDamper(
        var value: Float = 0f,
        var target: Float = 0f,
        var stiffness: Float = 96f,
        var damping: Float = 15.2f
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
    }

    /**
     * Ultra-Fluid 260fps-Feel Liquid Waterdrop Face ID Bezel Capsule:
     * - 480Hz sub-stepped coupled spring physics synced to hardware VSync (Choreographer)
     * - Graceful, deliberate liquid emergence so you clearly watch the droplet swell & pull out of the bezel
     * - C2-continuous organic liquid waterdrop geometry fused -4px into the screen bezel
     * - Modern, ALIVE monochrome Apple Face ID Living Glyph (blinking eyes, organic gaze sway, responsive smile,
     *   silky luminous orbital wave) — zero robotic wireframe!
     * - Seamless elastic morph into a sculpted minimalist white padlock on unlock/reject
     */
    private class LiquidWaterdropFaceIdCapsuleView(
        ctx: Context,
        private var edge: CameraEdge,
        private val speedMode: Int
    ) : View(ctx), Choreographer.FrameCallback {

        private val density = ctx.resources.displayMetrics.density
        private val baseSpanPx = (196f * density).toInt()
        private val baseDepthPx = (58f * density).toInt()

        // Pre-allocated Paints (ZERO heap allocations inside onDraw)
        private val amoledBlackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }
        private val specularRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.05f * density
        }
        private val glyphStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val glyphFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val orbitalRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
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

        // Pre-allocated Geometry & Shader Matrix
        private val dropletPath = Path()
        private val shacklePath = Path()
        private val tempRect = RectF()
        private val tempPath = Path()
        private val sweepMatrix = Matrix()
        private val orbitalSweep = SweepGradient(
            0f, 0f,
            intArrayOf(
                Color.argb(0, 255, 255, 255),
                Color.argb(30, 255, 255, 255),
                Color.argb(150, 255, 255, 255),
                Color.argb(255, 255, 255, 255),
                Color.argb(0, 255, 255, 255)
            ),
            floatArrayOf(0.0f, 0.35f, 0.72f, 0.92f, 1.0f)
        )

        // Coupled Multi-DOF Spring System (tuned for velvety, clearly visible liquid emergence!)
        private val pullSpring = SpringDamper(value = 0f, target = 0f, stiffness = 86f, damping = 14.5f)
        private val neckStretchSpring = SpringDamper(value = 0f, target = 0f, stiffness = 135f, damping = 14.0f)
        private val engageSpring = SpringDamper(value = 0f, target = 0f, stiffness = 115f, damping = 17.0f)
        private val glideSpring = SpringDamper(value = 0f, target = 0f, stiffness = 240f, damping = 14.0f)
        private val morphSpring = SpringDamper(value = 0f, target = 0f, stiffness = 170f, damping = 18.0f)
        private val shackleSpring = SpringDamper(value = 0f, target = 0f, stiffness = 250f, damping = 14.5f)
        private val iconScaleSpring = SpringDamper(value = 0.78f, target = 1f, stiffness = 190f, damping = 16.5f)
        private val haloSpring = SpringDamper(value = 0f, target = 0f, stiffness = 135f, damping = 19.0f)
        private val gazeXSpring = SpringDamper(value = 0f, target = 0f, stiffness = 90f, damping = 14f)
        private val gazeYSpring = SpringDamper(value = 0f, target = 0f, stiffness = 90f, damping = 14f)

        // Continuous organic life simulation
        private var simTimeSec = 0f
        private var orbitalAngleDeg = 0f
        private var blinkCycleTimer = 1.15f
        private var blinkOpenness = 1f // 1 = open, 0.12 = blinked
        private var lastFrameNanos = 0L
        private var choreographerRunning = false

        private var faceEngaged = false
        private var confidenceLevel = 0f
        private var isUnlockedState = false
        private var isRejectAnimRunning = false
        private var isRetracting = false
        private var retractDoneCallback: (() -> Unit)? = null
        private var rejectStageTimer = 0f
        private var rejectSubStage = 0
        private var unlockRetractTimer = -1f

        init {
            setLayerType(LAYER_TYPE_HARDWARE, null)
            orbitalRingPaint.shader = orbitalSweep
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

        /**
         * Deliberate, velvety liquid emergence from the screen bezel:
         * Zero sudden snap — you visibly watch the surface tension swell, stretch, and bloom!
         */
        fun pullFromBezelSpring() {
            isRetracting = false
            isUnlockedState = false
            isRejectAnimRunning = false
            rejectSubStage = 0
            unlockRetractTimer = -1f

            when (speedMode) {
                SmartFaceEngine.CAPSULE_SPEED_CINEMATIC -> {
                    pullSpring.stiffness = 56f
                    pullSpring.damping = 11.8f
                    pullSpring.impulse(0.22f)
                }
                SmartFaceEngine.CAPSULE_SPEED_SNAPPY -> {
                    pullSpring.stiffness = 148f
                    pullSpring.damping = 18.2f
                    pullSpring.impulse(0.65f)
                }
                else -> {
                    // Graceful (default): visibly smooth ~600ms liquid waterdrop pull with juicy organic bloom
                    pullSpring.stiffness = 86f
                    pullSpring.damping = 14.2f
                    pullSpring.impulse(0.35f)
                }
            }
            pullSpring.target = 1f

            neckStretchSpring.target = 0f
            neckStretchSpring.impulse(1.65f)

            iconScaleSpring.value = 0.62f
            iconScaleSpring.target = 1f
            startChoreographer()
        }

        fun setScanningEngagement(engaged: Boolean, confidence: Float) {
            if (isUnlockedState || isRejectAnimRunning || isRetracting) return
            val wasEngaged = faceEngaged
            faceEngaged = engaged
            confidenceLevel = confidence.coerceIn(0f, 1f)
            engageSpring.target = if (engaged) (0.50f + 0.50f * confidenceLevel) else 0f
            if (engaged && !wasEngaged) {
                iconScaleSpring.impulse(0.65f)
                neckStretchSpring.impulse(0.55f)
            }
        }

        fun morphGlyphToUnlockedPadlockAndRetract(onDone: () -> Unit) {
            if (isUnlockedState) return
            isUnlockedState = true
            isRejectAnimRunning = false
            rejectSubStage = 0
            retractDoneCallback = onDone

            glideSpring.target = 0f
            morphSpring.stiffness = 195f
            morphSpring.damping = 18.5f
            morphSpring.target = 1f

            // Joyous elastic padlock shackle lift & open swing
            shackleSpring.stiffness = 260f
            shackleSpring.damping = 13.8f
            shackleSpring.target = 1f
            shackleSpring.impulse(1.55f)

            iconScaleSpring.impulse(1.7f)
            neckStretchSpring.impulse(1.35f)
            engageSpring.target = 1.12f

            haloSpring.value = 0f
            haloSpring.target = 1f
            haloSpring.impulse(1.8f)

            unlockRetractTimer = 0.72f
        }

        fun triggerRefinedWhiteLockRejectOnce() {
            if (isUnlockedState || isRejectAnimRunning || isRetracting) return
            isRejectAnimRunning = true
            rejectSubStage = 1
            rejectStageTimer = 0f

            morphSpring.stiffness = 210f
            morphSpring.damping = 19.5f
            morphSpring.target = 1f
            shackleSpring.target = 0f
            iconScaleSpring.impulse(0.65f)
        }

        fun retractIntoBezel(onDone: () -> Unit) {
            retractDoneCallback = onDone
            isRetracting = true
            unlockRetractTimer = -1f

            when (speedMode) {
                SmartFaceEngine.CAPSULE_SPEED_CINEMATIC -> {
                    pullSpring.stiffness = 82f
                    pullSpring.damping = 16.5f
                    pullSpring.impulse(-0.6f)
                }
                SmartFaceEngine.CAPSULE_SPEED_SNAPPY -> {
                    pullSpring.stiffness = 210f
                    pullSpring.damping = 24f
                    pullSpring.impulse(-1.4f)
                }
                else -> {
                    pullSpring.stiffness = 122f
                    pullSpring.damping = 20.5f
                    pullSpring.impulse(-0.85f)
                }
            }
            pullSpring.target = 0f
            neckStretchSpring.impulse(-1.45f)
            engageSpring.target = 0f
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!choreographerRunning) return

            val rawDt = if (lastFrameNanos == 0L) {
                1f / 120f
            } else {
                ((frameTimeNanos - lastFrameNanos) * 1e-9f).coerceIn(0.0008f, 0.045f)
            }
            lastFrameNanos = frameTimeNanos

            // 480Hz sub-stepped physics integration for butter-smooth 260fps-grade fluidity
            val maxSubStep = 1f / 480f
            var remaining = rawDt
            while (remaining > 0f) {
                val stepDt = min(remaining, maxSubStep)
                stepPhysics(stepDt)
                remaining -= stepDt
            }

            invalidate()

            if (isRetracting && pullSpring.value <= 0.005f && abs(pullSpring.velocity) < 0.05f) {
                val cb = retractDoneCallback
                stopAllPhysics()
                cb?.invoke()
                return
            }

            Choreographer.getInstance().postFrameCallback(this)
        }

        private fun stepPhysics(dt: Float) {
            simTimeSec += dt

            val engage = engageSpring.value.coerceIn(0f, 1.2f)
            // Silky luminous orbital ring rotation (accelerates gracefully when face locks on)
            val rotDegPerSec = 145f + 165f * engage
            orbitalAngleDeg = (orbitalAngleDeg + rotDegPerSec * dt) % 360f

            // Organic living eye blink every ~2.5s (quick natural close, soft open)
            blinkCycleTimer -= dt
            if (blinkCycleTimer <= 0f) {
                blinkCycleTimer = 2.55f
            }
            blinkOpenness = if (blinkCycleTimer > 2.38f) {
                val p = (2.55f - blinkCycleTimer) / 0.17f // 0..1 blink window
                val closeWave = sin(p * PI.toFloat()).pow(1.4f)
                (1f - 0.86f * closeWave).coerceIn(0.14f, 1f)
            } else {
                1f
            }

            // Organic living gaze micro-sway (centers attentively when face is engaged!)
            if (faceEngaged || isUnlockedState) {
                gazeXSpring.target = 0f
                gazeYSpring.target = 0f
            } else {
                gazeXSpring.target = (sin(simTimeSec * 1.45f) * 0.72f + sin(simTimeSec * 2.3f) * 0.28f) * 1.6f * density
                gazeYSpring.target = (cos(simTimeSec * 1.15f) * 0.85f) * 0.95f * density
            }

            // Unlock hold -> graceful retract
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
                        if (rejectStageTimer >= 0.20f) {
                            rejectSubStage = 2
                            rejectStageTimer = 0f
                            shackleSpring.stiffness = 220f
                            shackleSpring.damping = 16.5f
                            shackleSpring.target = 0.28f
                            shackleSpring.impulse(0.95f)
                        }
                    }
                    2 -> {
                        if (rejectStageTimer >= 0.22f) {
                            rejectSubStage = 3
                            rejectStageTimer = 0f
                            shackleSpring.stiffness = 460f
                            shackleSpring.damping = 18.5f
                            shackleSpring.target = 0f
                            shackleSpring.impulse(-2.5f)
                            glideSpring.impulse(5.4f * density)
                            iconScaleSpring.impulse(-1.2f)
                        }
                    }
                    3 -> {
                        if (rejectStageTimer >= 0.38f) {
                            rejectSubStage = 4
                            rejectStageTimer = 0f
                            morphSpring.target = 0f
                            glideSpring.target = 0f
                        }
                    }
                    4 -> {
                        if (rejectStageTimer >= 0.28f && morphSpring.value < 0.04f) {
                            isRejectAnimRunning = false
                            rejectSubStage = 0
                        }
                    }
                }
            }

            // Couple droplet velocity directly into liquid surface-tension neck elasticity
            val velocityStretch = (pullSpring.velocity * 0.085f).coerceIn(-0.24f, 0.28f)
            neckStretchSpring.target = velocityStretch

            pullSpring.step(dt)
            neckStretchSpring.step(dt)
            engageSpring.step(dt)
            glideSpring.step(dt)
            morphSpring.step(dt)
            shackleSpring.step(dt)
            iconScaleSpring.step(dt)
            haloSpring.step(dt)
            gazeXSpring.step(dt)
            gazeYSpring.step(dt)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val pull = pullSpring.value.coerceIn(0f, 1.18f)
            if (pull <= 0.005f) return

            val w = width.toFloat()
            val h = height.toFloat()

            // Organic liquid breathing + engagement bloom
            val breathWave = sin(simTimeSec * 2.2f)
            val engage = engageSpring.value.coerceIn(0f, 1.2f)
            val stretch = neckStretchSpring.value.coerceIn(-0.26f, 0.30f)

            // Smooth surface-tension easing curve at the bezel meniscus for luxurious emergence
            val meniscus = pull.coerceIn(0f, 1f)
            val smoothPull = if (pull <= 1f) (meniscus * meniscus * (3f - 2f * meniscus) * 0.35f + pull * 0.65f) else pull

            val depthBreath = 1f + 0.016f * breathWave + 0.042f * engage + stretch * 0.16f
            val spanBreath = 1f + 0.012f * breathWave + 0.055f * engage - stretch * 0.09f

            val isHorizontalEdge = (edge == CameraEdge.TOP || edge == CameraEdge.BOTTOM)
            val viewDepth = if (isHorizontalEdge) h else w
            val viewSpan = if (isHorizontalEdge) w else h

            val maxDepth = viewDepth * 0.90f
            val depth = (maxDepth * 0.84f * smoothPull * depthBreath).coerceIn(0f, maxDepth)
            val halfSpan = ((viewSpan * (0.52f + 0.40f * smoothPull.coerceAtMost(1.06f)) * spanBreath) * 0.48f)
                .coerceIn(10f * density, viewSpan * 0.49f)

            // Liquid neck tension: pulls out as a silky stretched teardrop neck, then blooms organically
            val neckPinch = (0.19f + 0.07f * stretch.coerceIn(-0.2f, 0.28f)).coerceIn(0.15f, 0.29f)
            val domeShoulder = (0.28f - 0.05f * stretch.coerceIn(-0.2f, 0.28f)).coerceIn(0.22f, 0.32f)
            val glide = glideSpring.value.coerceIn(-5.8f * density, 5.8f * density)

            buildLiquidDropletPath(w, h, depth, halfSpan, neckPinch, domeShoulder, glide)

            // 1. Pure AMOLED Black (#000000) Liquid Droplet Body
            canvas.drawPath(dropletPath, amoledBlackPaint)

            // 2. Whisper-thin liquid-glass monochrome specular rim
            val rimAlpha = ((24f + 16f * breathWave + 16f * engage) * pull.coerceIn(0f, 1f)).toInt().coerceIn(0, 66)
            specularRimPaint.alpha = rimAlpha
            canvas.drawPath(dropletPath, specularRimPaint)

            // Optical center inside the liquid droplet dome
            val iconOffsetFromEdge = depth * 0.48f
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

            // 3. Draw Living Apple Face ID Glyph <-> Sculpted Monochrome Padlock
            if (pull > 0.24f) {
                val contentAlpha = (((pull - 0.24f) / 0.58f).coerceIn(0f, 1f) * 255f).toInt()
                val baseIconSize = 23.5f * density * iconScaleSpring.value.coerceIn(0.60f, 1.25f)
                drawLivingFaceIdToPadlockMorph(canvas, iconCx, iconCy, baseIconSize, contentAlpha, engage)
            }
        }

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
                    dropletPath.cubicTo(x0 + span * neckPinch, yBase, x0 + span * domeShoulder, yTip, cx, yTip)
                    dropletPath.cubicTo(x1 - span * domeShoulder, yTip, x1 - span * neckPinch, yBase, x1, yBase)
                    dropletPath.close()
                }
                CameraEdge.BOTTOM -> {
                    val cx = w * 0.5f + glide
                    val x0 = cx - halfSpan
                    val x1 = cx + halfSpan
                    val yBase = h + anchorPad
                    val yTip = h - depth
                    dropletPath.moveTo(x0, yBase)
                    dropletPath.cubicTo(x0 + span * neckPinch, yBase, x0 + span * domeShoulder, yTip, cx, yTip)
                    dropletPath.cubicTo(x1 - span * domeShoulder, yTip, x1 - span * neckPinch, yBase, x1, yBase)
                    dropletPath.close()
                }
                CameraEdge.RIGHT -> {
                    val cy = h * 0.5f + glide
                    val y0 = cy - halfSpan
                    val y1 = cy + halfSpan
                    val xBase = w + anchorPad
                    val xTip = w - depth
                    dropletPath.moveTo(xBase, y0)
                    dropletPath.cubicTo(xBase, y0 + span * neckPinch, xTip, y0 + span * domeShoulder, xTip, cy)
                    dropletPath.cubicTo(xTip, y1 - span * domeShoulder, xBase, y1 - span * neckPinch, xBase, y1)
                    dropletPath.close()
                }
                CameraEdge.LEFT -> {
                    val cy = h * 0.5f + glide
                    val y0 = cy - halfSpan
                    val y1 = cy + halfSpan
                    val xBase = -anchorPad
                    val xTip = depth
                    dropletPath.moveTo(xBase, y0)
                    dropletPath.cubicTo(xBase, y0 + span * neckPinch, xTip, y0 + span * domeShoulder, xTip, cy)
                    dropletPath.cubicTo(xTip, y1 - span * domeShoulder, xBase, y1 - span * neckPinch, xBase, y1)
                    dropletPath.close()
                }
            }
        }

        /**
         * Modern, Alive Apple Face ID Living Glyph + Liquid Orbital Light Aura
         * morphing fluidly into the sculpted monochrome white Apple Padlock.
         */
        private fun drawLivingFaceIdToPadlockMorph(
            canvas: Canvas,
            cx: Float,
            cy: Float,
            size: Float,
            alpha: Int,
            engage: Float
        ) {
            val m = morphSpring.value.coerceIn(0f, 1.06f)
            val mClamped = m.coerceIn(0f, 1f)

            // Celebratory subtle expanding white halo on unlock
            val haloP = haloSpring.value.coerceIn(0f, 1.1f)
            if (isUnlockedState && haloP > 0.02f && haloP < 1.05f) {
                val haloAlpha = ((1f - haloP).coerceIn(0f, 1f) * 0.58f * alpha).toInt()
                val haloR = size * (0.44f + 0.48f * haloP)
                haloPaint.alpha = haloAlpha
                canvas.drawCircle(cx, cy, haloR, haloPaint)
            }

            // PART 1: Living Apple Face ID Glyph + Liquid Orbital Light Wave
            if (mClamped < 0.97f) {
                val glyphFade = (1f - mClamped).pow(1.25f)
                val glyphAlpha = (glyphFade * alpha).toInt().coerceIn(0, 255)
                val s = size * (1f - 0.22f * mClamped) * (1f + 0.04f * engage)
                val half = s * 0.44f

                // 1A. Silky Liquid-Light Orbital Aura surrounding the living Face ID glyph
                val auraR = half * (1.30f - 0.06f * engage.coerceIn(0f, 1f))
                sweepMatrix.reset()
                sweepMatrix.postRotate(orbitalAngleDeg)
                sweepMatrix.postTranslate(cx, cy)
                orbitalSweep.setLocalMatrix(sweepMatrix)
                orbitalRingPaint.strokeWidth = (1.35f + 0.55f * engage.coerceIn(0f, 1f)) * density
                orbitalRingPaint.alpha = (glyphAlpha * (0.58f + 0.34f * engage.coerceIn(0f, 1f))).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, auraR, orbitalRingPaint)

                // 1B. Four Sleek Breathing Face ID Corner Brackets (tighten softly when face locks on)
                val br = half * (1.03f - 0.05f * engage.coerceIn(0f, 1f) + 0.02f * sin(simTimeSec * 2.4f))
                val arm = half * 0.46f
                val cornerR = half * 0.26f
                glyphStrokePaint.strokeWidth = 1.85f * density
                glyphStrokePaint.alpha = glyphAlpha

                drawSmoothBracket(canvas, cx - br, cy - br, arm, cornerR, 1f, 1f)
                drawSmoothBracket(canvas, cx + br, cy - br, arm, cornerR, -1f, 1f)
                drawSmoothBracket(canvas, cx - br, cy + br, arm, cornerR, 1f, -1f)
                drawSmoothBracket(canvas, cx + br, cy + br, arm, cornerR, -1f, -1f)

                // 1C. Living Expressive Face Features inside (subtle parallax gaze + natural eye blink + responsive smile)
                val gx = gazeXSpring.value * (1f - 0.55f * engage.coerceIn(0f, 1f))
                val gy = gazeYSpring.value * (1f - 0.55f * engage.coerceIn(0f, 1f))
                val fcx = cx + gx
                val fcy = cy + gy

                // Living Pill Eyes (blink naturally & focus warmly when engaged)
                val eyeOffsetX = half * 0.36f
                val eyeY = fcy - half * 0.14f
                val eyeHalfH = max(0.85f * density, half * 0.16f * blinkOpenness)
                val eyeW = 1.85f * density
                glyphFillPaint.alpha = glyphAlpha

                tempRect.set(fcx - eyeOffsetX - eyeW * 0.5f, eyeY - eyeHalfH, fcx - eyeOffsetX + eyeW * 0.5f, eyeY + eyeHalfH)
                canvas.drawRoundRect(tempRect, eyeW * 0.5f, eyeW * 0.5f, glyphFillPaint)

                tempRect.set(fcx + eyeOffsetX - eyeW * 0.5f, eyeY - eyeHalfH, fcx + eyeOffsetX + eyeW * 0.5f, eyeY + eyeHalfH)
                canvas.drawRoundRect(tempRect, eyeW * 0.5f, eyeW * 0.5f, glyphFillPaint)

                // Minimalist Curved Nose (smooth organic hook)
                glyphStrokePaint.strokeWidth = 1.65f * density
                tempPath.reset()
                tempPath.moveTo(fcx + half * 0.02f, fcy - half * 0.14f)
                tempPath.lineTo(fcx + half * 0.02f, fcy + half * 0.13f)
                tempPath.quadTo(fcx + half * 0.02f, fcy + half * 0.21f, fcx - half * 0.09f, fcy + half * 0.20f)
                canvas.drawPath(tempPath, glyphStrokePaint)

                // Living Responsive Smile (gently lifts & widens when face is recognized!)
                val smileLift = engage.coerceIn(0f, 1f) * (half * 0.06f)
                val smileW = half * (0.40f + 0.06f * engage.coerceIn(0f, 1f))
                val smileTop = fcy + half * 0.24f - smileLift
                val smileBottom = fcy + half * 0.44f + smileLift * 0.4f
                tempPath.reset()
                tempPath.moveTo(fcx - smileW, smileTop)
                tempPath.quadTo(fcx, smileBottom, fcx + smileW, smileTop)
                canvas.drawPath(tempPath, glyphStrokePaint)
            }

            // PART 2: Sculpted Minimalist Monochrome Apple Padlock
            if (mClamped > 0.03f) {
                val lockFade = mClamped.pow(0.85f)
                val lockAlpha = (lockFade * alpha).toInt().coerceIn(0, 255)
                val lockScale = 0.72f + 0.28f * m
                val bw = size * 0.65f * lockScale
                val bh = size * 0.49f * lockScale
                val bodyTop = cy - bh * 0.08f
                val cornerR = 3.5f * density * lockScale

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

                // Physically-driven Shackle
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

        private fun drawSmoothBracket(
            canvas: Canvas,
            x: Float,
            y: Float,
            arm: Float,
            cornerR: Float,
            dirX: Float,
            dirY: Float
        ) {
            tempPath.reset()
            tempPath.moveTo(x + dirX * arm, y)
            tempPath.lineTo(x + dirX * cornerR, y)
            tempPath.quadTo(x, y, x, y + dirY * cornerR)
            tempPath.lineTo(x, y + dirY * arm)
            canvas.drawPath(tempPath, glyphStrokePaint)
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
