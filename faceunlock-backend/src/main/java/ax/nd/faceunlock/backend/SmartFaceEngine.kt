package ax.nd.faceunlock.backend

import android.content.Context
import android.content.SharedPreferences
import android.graphics.*
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.*
import com.google.mlkit.vision.facemesh.FaceMeshDetection
import com.google.mlkit.vision.facemesh.FaceMeshDetectorOptions
import com.megvii.facepp.sdk.UnlockEncryptor
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.common.FileUtil
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.*

class SmartFaceEngine(context: Context) {

    interface VerificationFeedbackListener {
        fun onScanningState(faceDetected: Boolean, confidence: Float)
        fun onVerifySuccess()
        fun onVerifyRejected(reasonCode: Int)
    }

    private enum class AntiSpoofModelType {
        NONE,
        FEATHER_LEAF_2OUT,   // FaceAntiSpoofing.tflite: [1,256,256,3] RGB [0..1] -> 2 outputs [1,8] clss_pred + [1,8] leaf_node_mask
        MINIFASNET_3CLASS,   // MiniFASNet: [1,80,80,3] BGR [0..255] -> 1 output [1,3] (index 1 = real)
        BINARY_2CLASS,       // 1 output [1,2] softmax
        SCALAR_1OUT          // 1 output [1,1] sigmoid
    }

    companion object {
        private const val TAG = "SmartFaceEngine"
        private const val MAX_TEMPLATES = 18
        private const val DB_FILE_NAME = "smart_face_templates_v6.enc"
        const val PREFS_NAME = "smart_face_prefs"
        private const val KEY_CACHED_ROTATION = "cached_camera_rotation"

        const val KEY_REQUIRE_EYES = "req_eyes_open"
        const val KEY_ADAPTIVE = "adaptive_learning"
        const val KEY_NIGHT_LIGHT = "night_fill_light"
        const val KEY_NIGHT_LIGHT_BRIGHTNESS = "night_fill_light_brightness"
        const val KEY_UNLOCK_CHIME_TYPE = "unlock_chime_type"
        const val KEY_CAPSULE_ANIM = "dynamic_capsule_anim"
        const val KEY_CAPSULE_SPEED = "capsule_anim_speed" // 0=Cinematic, 1=Graceful (default), 2=Snappy
        const val KEY_HAPTIC_FEEDBACK = "haptic_feedback"
        const val KEY_POCKET_PROTECTION = "pocket_protection"
        const val KEY_SECURITY_LEVEL = "security_level" // 0=Balanced, 1=High (default), 2=Maximum

        const val CAPSULE_SPEED_CINEMATIC = 0
        const val CAPSULE_SPEED_GRACEFUL = 1
        const val CAPSULE_SPEED_SNAPPY = 2

        const val SECURITY_BALANCED = 0
        const val SECURITY_HIGH = 1
        const val SECURITY_MAXIMUM = 2

        private const val POSE_ADAPTIVE = 5
        private const val OPTIMAL_MAX_HEAD_ANGLE = 38f

        @JvmField var currentEnrollHint: String = "حرّك رأسك ببطء نحو اليمين"
        @JvmField var currentEnrollPercent: Float = 0f
        @JvmField var currentEnrollStage: Int = 0
        @JvmField var lastFrameLuma: Float = -1f
        @JvmField var lastFrameP85Luma: Float = -1f
        @JvmField var sessionFrameCount: Int = 0
        @JvmField var lastUnlockDurationMs: Long = 0L
        @JvmField var isRecognizerModelReady: Boolean = false
        @JvmField var isAntiSpoofModelReady: Boolean = false

        @Volatile
        private var feedbackListener: VerificationFeedbackListener? = null

        @JvmStatic
        fun setFeedbackListener(listener: VerificationFeedbackListener?) {
            feedbackListener = listener
        }

        const val CODE_SUCCESS = 0
        const val CODE_NO_FACE = 5
        const val CODE_TOO_SMALL = 6
        const val CODE_TOO_LARGE = 7
        const val CODE_MISMATCH = 12
        const val CODE_SPOOF_WARNING = 13
        const val CODE_ROTATED_LEFT = 15
        const val CODE_ROTATED_RIGHT = 17
        const val CODE_KEEP_STILL = 19
        const val CODE_EYES_CLOSED = 22
        const val CODE_MULTI_FACE = 27
    }

    private data class EnrolledPoseTemplate(
        val poseId: Int, // 0=Right, 1=Left, 2=Up, 3=Down, 4=Frontal/Centroid, 5=Adaptive
        val embedding: FloatArray,
        val noseProtrusion3D: Float
    )

    private data class SecurityThresholds(
        val matchCombined: Float,
        val matchSingleMax: Float,
        val spoofRealThreshold: Float,
        val min3DNoseRatio: Float,
        val min3DVerticalRatio: Float,
        val min3DEyeSocketRatio: Float,
        val baseSkinSharpness: Float,
        val baseChromaStd: Float,
        val requireTwoFrameTemporal: Boolean
    )

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val aiExecutor = Executors.newFixedThreadPool(3)
    private val recLock = Any()
    private val spoofLock = Any()
    private val templateLock = Any()

    private val faceDetector: FaceDetector
    private val meshDetector = FaceMeshDetection.getClient(
        FaceMeshDetectorOptions.Builder()
            .setUseCase(FaceMeshDetectorOptions.FACE_MESH)
            .build()
    )

    private var recognizerInterpreter: Interpreter? = null
    private var antiSpoofInterpreter: Interpreter? = null
    private var antiSpoofModelType = AntiSpoofModelType.NONE

    private var recInputSize = 112
    private var recOutputSize = 192
    private var spoofInputSize = 80
    private var spoofOutputSize = 3
    private var spoofSecondOutputSize = 0

    // Reusable native direct buffers to eliminate per-frame native allocations & GC pauses
    private var recInputBuffer: ByteBuffer? = null
    private var recPixelScratch: IntArray? = null
    private var spoofInputBuffer: ByteBuffer? = null
    private var spoofPixelScratch: IntArray? = null

    private val enrolledTemplates = mutableListOf<EnrolledPoseTemplate>()
    private var storageDir: File? = null
    private var encryptor: UnlockEncryptor? = null
    @Volatile private var lastWorkingRotation: Int? = null

    // Enrollment state (4 directional poses + automatic frontal capture)
    private var enrollStage = 0
    private var frontalCapturedInSession = false
    private var stage0YawSign = 1f
    private var lastEnrollCaptureTimeMs = 0L

    // Verification session state (CRITICAL: lastVerifyCallTimeMs is separate from prevFrameTimeMs!)
    private var verifySessionStartMs: Long = 0L
    private var lastVerifyCallTimeMs: Long = 0L
    private var prevFrameEmbedding: FloatArray? = null
    private var prevFrameNoseZ: Float = 0f
    private var prevFrameYaw: Float = 0f
    private var prevFramePitch: Float = 0f
    private var prevFrameTimeMs: Long = 0L

    private var continuousFailStartMs: Long = 0L
    private var rejectionCycleCount: Int = 0

    init {
        val savedRot = prefs.getInt(KEY_CACHED_ROTATION, -1)
        if (savedRot != -1) {
            lastWorkingRotation = savedRot
        }

        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
            .setMinFaceSize(0.15f)
            .build()
        faceDetector = FaceDetection.getClient(options)

        val tfliteOpts = Interpreter.Options().apply {
            setNumThreads(4)
            setUseXNNPACK(true)
        }

        try {
            val recModel = FileUtil.loadMappedFile(appContext, "face_recognition.tflite")
            recognizerInterpreter = Interpreter(recModel, tfliteOpts).also { interp ->
                val inShape = interp.getInputTensor(0).shape()
                recInputSize = if (inShape.size >= 3) inShape[1] else 112
                recOutputSize = interp.getOutputTensor(0).shape().last()
                recInputBuffer = ByteBuffer.allocateDirect(4 * recInputSize * recInputSize * 3)
                    .order(ByteOrder.nativeOrder())
                recPixelScratch = IntArray(recInputSize * recInputSize)
                isRecognizerModelReady = true
                Log.i(TAG, "Loaded face_recognition.tflite: input=${inShape.contentToString()}, outDim=$recOutputSize")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load face_recognition.tflite", e)
        }

        try {
            val spoofModel = FileUtil.loadMappedFile(appContext, "minifasnet.tflite")
            antiSpoofInterpreter = Interpreter(spoofModel, tfliteOpts).also { interp ->
                val inShape = interp.getInputTensor(0).shape()
                spoofInputSize = if (inShape.size >= 3) inShape[1] else 80
                val outCount = interp.outputTensorCount
                spoofOutputSize = interp.getOutputTensor(0).shape().last()
                spoofSecondOutputSize = if (outCount >= 2) interp.getOutputTensor(1).shape().last() else 0

                antiSpoofModelType = when {
                    outCount >= 2 && spoofOutputSize == 8 && spoofSecondOutputSize == 8 ->
                        AntiSpoofModelType.FEATHER_LEAF_2OUT
                    outCount == 1 && spoofOutputSize >= 3 ->
                        AntiSpoofModelType.MINIFASNET_3CLASS
                    outCount == 1 && spoofOutputSize == 2 ->
                        AntiSpoofModelType.BINARY_2CLASS
                    outCount == 1 && spoofOutputSize == 1 ->
                        AntiSpoofModelType.SCALAR_1OUT
                    outCount >= 2 ->
                        AntiSpoofModelType.FEATHER_LEAF_2OUT
                    else ->
                        AntiSpoofModelType.MINIFASNET_3CLASS
                }

                spoofInputBuffer = ByteBuffer.allocateDirect(4 * spoofInputSize * spoofInputSize * 3)
                    .order(ByteOrder.nativeOrder())
                spoofPixelScratch = IntArray(spoofInputSize * spoofInputSize)
                Log.i(
                    TAG,
                    "Loaded minifasnet.tflite: type=$antiSpoofModelType, in=${inShape.contentToString()}, " +
                            "outCount=$outCount, out0=$spoofOutputSize, out1=$spoofSecondOutputSize"
                )
                isAntiSpoofModelReady = (antiSpoofModelType != AntiSpoofModelType.NONE)
                Log.d(TAG, "AntiSpoof ready=$isAntiSpoofModelReady"
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load minifasnet.tflite", e)
            antiSpoofModelType = AntiSpoofModelType.NONE
        }
    }

    private fun getSecurityThresholds(): SecurityThresholds {
        val level = prefs.getInt(KEY_SECURITY_LEVEL, SECURITY_HIGH)
        return when (level) {
            SECURITY_BALANCED -> SecurityThresholds(
                matchCombined = 0.54f,
                matchSingleMax = 0.57f,
                spoofRealThreshold = 0.48f,
                min3DNoseRatio = 0.020f,
                min3DVerticalRatio = 0.010f,
                min3DEyeSocketRatio = 0.008f,
                baseSkinSharpness = 2.0f,
                baseChromaStd = 1.8f,
                requireTwoFrameTemporal = false
            )
            SECURITY_MAXIMUM -> SecurityThresholds(
                matchCombined = 0.62f,
                matchSingleMax = 0.65f,
                spoofRealThreshold = 0.64f,
                min3DNoseRatio = 0.028f,
                min3DVerticalRatio = 0.015f,
                min3DEyeSocketRatio = 0.011f,
                baseSkinSharpness = 2.8f,
                baseChromaStd = 2.4f,
                requireTwoFrameTemporal = true
            )
            else -> SecurityThresholds(
                matchCombined = 0.57f,
                matchSingleMax = 0.60f,
                spoofRealThreshold = 0.55f,
                min3DNoseRatio = 0.023f,
                min3DVerticalRatio = 0.012f,
                min3DEyeSocketRatio = 0.009f,
                baseSkinSharpness = 2.3f,
                baseChromaStd = 2.0f,
                requireTwoFrameTemporal = true
            )
        }
    }

    fun initStorage(path: String?, customEncryptor: UnlockEncryptor?) {
        if (path != null) {
            storageDir = File(path).apply { if (!exists()) mkdirs() }
        }
        encryptor = customEncryptor ?: CustomUnlockEncryptor()
        loadTemplates()
    }

    fun hasEnrolledFace(): Boolean = synchronized(templateLock) { enrolledTemplates.isNotEmpty() }

    fun resetSessionState() {
        verifySessionStartMs = 0L
        sessionFrameCount = 0
        lastFrameLuma = -1f
        lastFrameP85Luma = -1f
        lastVerifyCallTimeMs = 0L
        prevFrameEmbedding = null
        prevFrameTimeMs = 0L
        prevFrameNoseZ = 0f
        prevFrameYaw = 0f
        prevFramePitch = 0f
        continuousFailStartMs = 0L
        rejectionCycleCount = 0
    }

    fun resetEnrollProgress() {
        enrollStage = 0
        frontalCapturedInSession = false
        stage0YawSign = 1f
        lastEnrollCaptureTimeMs = 0L
        currentEnrollStage = 0
        currentEnrollPercent = 0f
        currentEnrollHint = "حرّك رأسك ببطء نحو اليمين"
    }

    fun deleteAllTemplates() {
        synchronized(templateLock) {
            enrolledTemplates.clear()
        }
        resetSessionState()
        resetEnrollProgress()
        storageDir?.let {
            File(it, DB_FILE_NAME).delete()
            File(it, "$DB_FILE_NAME.tmp").delete()
        }
    }

    /**
     * Multi-angle 3D enrollment: 4 directional angles (Right, Left, Up, Down)
     * plus automatic frontal reference & centroid calculation for first-attempt unlock.
     */
    fun enrollFrame(nv21: ByteArray, width: Int, height: Int, rotation: Int): Int {
        updateSceneLuma(nv21, width, height)

        if (enrollStage == 0 && !frontalCapturedInSession) {
            synchronized(templateLock) {
                if (enrolledTemplates.isNotEmpty()) {
                    enrolledTemplates.clear()
                }
            }
        }

        val detected = detectFastNV21(nv21, width, height, rotation) ?: run {
            currentEnrollHint = "ضع وجهك داخل الدائرة"
            return CODE_NO_FACE
        }

        try {
            if (detected.allFacesCount > 1) {
                currentEnrollHint = "يوجد أكثر من وجه في الكادر"
                return CODE_MULTI_FACE
            }

            val faceRatio = detected.scaledBox.width().toFloat() / max(1f, detected.bitmap.width.toFloat())
            if (faceRatio < 0.15f) {
                currentEnrollHint = "اقترب قليلاً من الكاميرا"
                return CODE_TOO_SMALL
            }
            if (faceRatio > 0.92f) {
                currentEnrollHint = "ابتعد قليلاً عن الكاميرا"
                return CODE_TOO_LARGE
            }

            val thresholds = getSecurityThresholds()
            val yaw = detected.yaw
            val pitch = detected.pitch
            currentEnrollStage = enrollStage

            // Automatic frontal reference capture when looking straight at the camera
            if (!frontalCapturedInSession && abs(yaw) <= 14f && abs(pitch) <= 14f) {
                val depth3D = measureTrue3DFacialDepth(detected.bitmap, detected.scaledBox, thresholds)
                if (depth3D != null && depth3D.isTrue3DFace) {
                    val aligned = alignAndCropAffine(
                        detected.bitmap, detected.scaledBox, detected.leftEye, detected.rightEye, recInputSize
                    )
                    try {
                        extractEmbedding(aligned)?.let { frontEmb ->
                            synchronized(templateLock) {
                                enrolledTemplates.add(EnrolledPoseTemplate(4, frontEmb, depth3D.nosePlaneRatio))
                            }
                            frontalCapturedInSession = true
                        }
                    } finally {
                        aligned.recycle()
                    }
                }
            }

            val now = System.currentTimeMillis()
            if (now - lastEnrollCaptureTimeMs < 360L) {
                return CODE_KEEP_STILL
            }

            val angleMatched = when (enrollStage) {
                0 -> {
                    currentEnrollHint = "حرّك رأسك ببطء نحو اليمين"
                    if (abs(yaw) in 11f..45f && abs(pitch) <= 24f) {
                        stage0YawSign = if (yaw >= 0f) 1f else -1f
                        true
                    } else false
                }
                1 -> {
                    currentEnrollHint = "حرّك رأسك ببطء نحو اليسار"
                    (yaw * -stage0YawSign) in 11f..45f && abs(pitch) <= 24f
                }
                2 -> {
                    currentEnrollHint = "ارفع رأسك ببطء للأعلى"
                    pitch in 8f..38f && abs(yaw) <= 24f
                }
                3 -> {
                    currentEnrollHint = "اخفض رأسك ببطء للأسفل"
                    pitch in -38f..-8f && abs(yaw) <= 24f
                }
                else -> true
            }

            if (!angleMatched) {
                return CODE_KEEP_STILL
            }

            val depth3D = measureTrue3DFacialDepth(detected.bitmap, detected.scaledBox, thresholds)
            if (depth3D == null || !depth3D.isTrue3DFace) {
                currentEnrollHint = "تأكد من وضوح الإضاءة وتوجّه وجهك للكاميرا"
                return CODE_KEEP_STILL
            }

            val aligned = alignAndCropAffine(
                detected.bitmap, detected.scaledBox, detected.leftEye, detected.rightEye, recInputSize
            )
            val embedding = try {
                extractEmbedding(aligned)
            } finally {
                aligned.recycle()
            } ?: return CODE_KEEP_STILL

            synchronized(templateLock) {
                enrolledTemplates.add(
                    EnrolledPoseTemplate(
                        poseId = enrollStage,
                        embedding = embedding,
                        noseProtrusion3D = depth3D.nosePlaneRatio
                    )
                )
            }

            lastEnrollCaptureTimeMs = now
            enrollStage++
            currentEnrollStage = enrollStage
            currentEnrollPercent = ((enrollStage / 4f) * 100f).coerceIn(0f, 100f)

            return if (enrollStage >= 4) {
                synchronized(templateLock) {
                    computeCentroidEmbedding()?.let { centroid ->
                        val avgNose3D = enrolledTemplates.map { it.noseProtrusion3D }.average().toFloat()
                        enrolledTemplates.add(0, EnrolledPoseTemplate(4, centroid, avgNose3D))
                    }
                }
                currentEnrollPercent = 100f
                currentEnrollHint = "اكتمل إعداد التعرّف ثلاثي الأبعاد"
                saveTemplates()
                enrollStage = 0
                frontalCapturedInSession = false
                CODE_SUCCESS
            } else {
                currentEnrollHint = when (enrollStage) {
                    1 -> "حرّك رأسك ببطء نحو اليسار"
                    2 -> "ارفع رأسك ببطء للأعلى"
                    3 -> "اخفض رأسك ببطء للأسفل"
                    else -> currentEnrollHint
                }
                CODE_KEEP_STILL
            }
        } finally {
            detected.bitmap.recycle()
        }
    }

    /**
     * High-speed, Fail-Closed multi-layer verification engine:
     * Layer 1: Luma-aware skin & screen-glare forensics
     * Layer 2: Fast cropped 468-point 3D FaceMesh depth geometry
     * Layer 3: Neural Anti-Spoofing (auto-adapting to FaceAntiSpoofing.tflite 2-out OR MiniFASNet 3-class)
     * Layer 4: Multi-pose Neural Cosine Similarity (L2-normalized embeddings)
     * Layer 5: Temporal micro-liveness check (rejects frozen/mounted photos)
     */
    fun verifyFrame(nv21: ByteArray, width: Int, height: Int, rotation: Int): Int {
        updateSceneLuma(nv21, width, height)

        val now = System.currentTimeMillis()
        // CRITICAL FIX: Detect new session using lastVerifyCallTimeMs (NOT prevFrameTimeMs!)
        if (verifySessionStartMs == 0L || (now - lastVerifyCallTimeMs) > 2500L) {
            verifySessionStartMs = now
            sessionFrameCount = 0
            continuousFailStartMs = 0L
            prevFrameEmbedding = null
            prevFrameTimeMs = 0L
        }
        sessionFrameCount++
        lastVerifyCallTimeMs = now

        val templatesSnapshot = synchronized(templateLock) { enrolledTemplates.toList() }
        if (templatesSnapshot.isEmpty()) return CODE_MISMATCH

        val thresholds = getSecurityThresholds()
        val requireEyesOpen = prefs.getBoolean(KEY_REQUIRE_EYES, true)
        val adaptiveLearning = prefs.getBoolean(KEY_ADAPTIVE, true)

        val detected = detectFastNV21(nv21, width, height, rotation) ?: run {
            feedbackListener?.onScanningState(faceDetected = false, confidence = 0f)
            return CODE_NO_FACE
        }

        try {
            feedbackListener?.onScanningState(faceDetected = true, confidence = 0.35f)

            // Brief exposure settle window ONLY in very dim scenes (skip immediately in normal light!)
            if (lastFrameLuma in 0f..44f && (now - verifySessionStartMs) < 130L) {
                return CODE_KEEP_STILL
            }

            if (abs(detected.yaw) > OPTIMAL_MAX_HEAD_ANGLE || abs(detected.roll) > OPTIMAL_MAX_HEAD_ANGLE) {
                return if (detected.yaw > 0f) CODE_ROTATED_LEFT else CODE_ROTATED_RIGHT
            }

            if (requireEyesOpen) {
                if (detected.leftEyeOpen < 0.42f || detected.rightEyeOpen < 0.42f) {
                    return CODE_EYES_CLOSED
                }
            }

            val alignedFace = alignAndCropAffine(
                detected.bitmap, detected.scaledBox, detected.leftEye, detected.rightEye, recInputSize
            )

            try {
                // Layer 1: Luma-aware skin texture, chroma & screen-glare forensics
                if (!passesSkinForensics(alignedFace, thresholds)) {
                    prevFrameEmbedding = null
                    return handleDebouncedRejection(now, CODE_SPOOF_WARNING)
                }

                // Parallel execution of 3D FaceMesh, Neural Anti-Spoofing, and Face Recognition
                val meshFuture = aiExecutor.submit(Callable {
                    measureTrue3DFacialDepth(detected.bitmap, detected.scaledBox, thresholds)
                })

                val spoofFuture = aiExecutor.submit(Callable {
                    if (antiSpoofInterpreter == null || antiSpoofModelType == AntiSpoofModelType.NONE) {
                        return@Callable -1.0f
                    }
                    val cropScale = if (antiSpoofModelType == AntiSpoofModelType.FEATHER_LEAF_2OUT) 1.6f else 2.2f
                    val wideContext = cropExpanded(detected.bitmap, detected.scaledBox, scale = cropScale, targetSize = spoofInputSize)
                    try {
                        runAntiSpoofing(wideContext)
                    } finally {
                        wideContext.recycle()
                    }
                })

                val embedFuture = aiExecutor.submit(Callable {
                    extractEmbedding(alignedFace)
                })

                val depth3D = runCatching { meshFuture.get(340, TimeUnit.MILLISECONDS) }.getOrNull()
                val realScore = runCatching { spoofFuture.get(340, TimeUnit.MILLISECONDS) }.getOrDefault(-1.0f)
                val currentEmbedding = runCatching { embedFuture.get(340, TimeUnit.MILLISECONDS) }.getOrNull()
                    ?: return CODE_KEEP_STILL

                // Layer 2: Fail-Closed 3D FaceMesh geometry verification
                if (depth3D == null) {
                    return CODE_KEEP_STILL
                }
                if (!depth3D.isTrue3DFace) {
                    prevFrameEmbedding = null
                    return handleDebouncedRejection(now, CODE_SPOOF_WARNING)
                }

                // Layer 3: Fail-Closed Neural Anti-Spoofing
                if (antiSpoofInterpreter != null && antiSpoofModelType != AntiSpoofModelType.NONE) {
                    if (realScore < 0f) {
                        return CODE_KEEP_STILL
                    }
                    if (realScore < thresholds.spoofRealThreshold) {
                        prevFrameEmbedding = null
                        return handleDebouncedRejection(now, CODE_SPOOF_WARNING)
                    }
                }

                // Layer 4: Multi-pose neural cosine similarity matching
                val targetPose = inferPoseBucket(detected.yaw, detected.pitch)
                val poseMatchedScore = templatesSnapshot
                    .filter { it.poseId == targetPose || it.poseId == 4 }
                    .maxOfOrNull { cosineSimilarity(currentEmbedding, it.embedding) } ?: 0f

                val allScores = templatesSnapshot.map { cosineSimilarity(currentEmbedding, it.embedding) }
                val maxScore = allScores.maxOrNull() ?: 0f
                val top2Avg = allScores.sortedDescending().take(2).average().toFloat()
                val combinedScore = maxScore * 0.50f + poseMatchedScore * 0.30f + top2Avg * 0.20f

                val liveConfidence = ((combinedScore - 0.30f) / 0.45f).coerceIn(0.35f, 0.96f)
                feedbackListener?.onScanningState(faceDetected = true, confidence = liveConfidence)

                if (combinedScore < thresholds.matchCombined || maxScore < thresholds.matchSingleMax) {
                    prevFrameEmbedding = null
                    return handleDebouncedRejection(now, CODE_MISMATCH)
                }

                // Layer 5: Fast temporal micro-liveness check (in High/Maximum security modes)
                if (thresholds.requireTwoFrameTemporal) {
                    val prevEmb = prevFrameEmbedding
                    if (prevEmb == null || (now - prevFrameTimeMs) > 1400L) {
                        prevFrameEmbedding = currentEmbedding
                        prevFrameNoseZ = depth3D.nosePlaneRatio
                        prevFrameYaw = detected.yaw
                        prevFramePitch = detected.pitch
                        prevFrameTimeMs = now
                        feedbackListener?.onScanningState(faceDetected = true, confidence = 0.92f)
                        return CODE_KEEP_STILL
                    }

                    val temporalSim = cosineSimilarity(currentEmbedding, prevEmb)
                    if (temporalSim < 0.76f) {
                        prevFrameEmbedding = currentEmbedding
                        prevFrameNoseZ = depth3D.nosePlaneRatio
                        prevFrameYaw = detected.yaw
                        prevFramePitch = detected.pitch
                        prevFrameTimeMs = now
                        return CODE_KEEP_STILL
                    }

                    // Reject frozen/identical injected frame or perfectly rigid mounted photo
                    val poseDelta = abs(detected.yaw - prevFrameYaw) + abs(detected.pitch - prevFramePitch)
                    if (temporalSim > 0.9999f && abs(depth3D.nosePlaneRatio - prevFrameNoseZ) < 0.00003f && poseDelta < 0.02f) {
                        prevFrameEmbedding = null
                        return handleDebouncedRejection(now, CODE_SPOOF_WARNING)
                    }
                }

                // Verified! Record latency & reset transient state
                if (verifySessionStartMs > 0L) {
                    lastUnlockDurationMs = (now - verifySessionStartMs).coerceAtLeast(1L)
                }
                resetSessionState()

                // Safe adaptive learning: update only under strong match & good lighting
                if (adaptiveLearning && maxScore in 0.68f..0.88f && lastFrameLuma >= 40f) {
                    synchronized(templateLock) {
                        if (enrolledTemplates.size >= MAX_TEMPLATES) {
                            val oldestAdaptiveIdx = enrolledTemplates.indexOfFirst { it.poseId == POSE_ADAPTIVE }
                            if (oldestAdaptiveIdx >= 0) {
                                enrolledTemplates.removeAt(oldestAdaptiveIdx)
                            }
                        }
                        if (enrolledTemplates.size < MAX_TEMPLATES) {
                            enrolledTemplates.add(
                                EnrolledPoseTemplate(POSE_ADAPTIVE, currentEmbedding, depth3D.nosePlaneRatio)
                            )
                            saveTemplates()
                        }
                    }
                }

                feedbackListener?.onVerifySuccess()
                return CODE_SUCCESS
            } finally {
                alignedFace.recycle()
            }
        } finally {
            detected.bitmap.recycle()
        }
    }

    /**
     * Debounces continuous failures and emits a calm rejection signal once every 2 rejection cycles.
     */
    private fun handleDebouncedRejection(now: Long, reasonCode: Int): Int {
        if (continuousFailStartMs == 0L) {
            continuousFailStartMs = now
            return reasonCode
        }
        if (now - continuousFailStartMs >= 1350L) {
            continuousFailStartMs = now
            rejectionCycleCount++
            if (rejectionCycleCount % 2 == 0) {
                feedbackListener?.onVerifyRejected(reasonCode)
            }
        }
        return reasonCode
    }

    private fun inferPoseBucket(yaw: Float, pitch: Float): Int {
        return when {
            abs(yaw) >= abs(pitch) && abs(yaw) > 11f -> if (yaw * stage0YawSign >= 0f) 0 else 1
            abs(pitch) > 9f -> if (pitch > 0f) 2 else 3
            else -> 4
        }
    }

    private data class Depth3DMetrics(
        val nosePlaneRatio: Float,
        val verticalCurveRatio: Float,
        val isTrue3DFace: Boolean
    )

    /**
     * Runs 468-point 3D FaceMesh on a tight 1.6x expanded face crop (~3x faster than full frame).
     */
    private fun measureTrue3DFacialDepth(
        bitmap: Bitmap,
        box: Rect,
        thresholds: SecurityThresholds
    ): Depth3DMetrics? {
        val cx = box.centerX()
        val cy = box.centerY()
        val cropDim = (max(box.width(), box.height()) * 1.65f).toInt().coerceAtLeast(64)
        val left = max(0, cx - cropDim / 2)
        val top = max(0, cy - cropDim / 2)
        val w = min(bitmap.width - left, cropDim).coerceAtLeast(1)
        val h = min(bitmap.height - top, cropDim).coerceAtLeast(1)

        val faceCrop = Bitmap.createBitmap(bitmap, left, top, w, h)
        return try {
            val meshes = runCatching {
                Tasks.await(meshDetector.process(InputImage.fromBitmap(faceCrop, 0)), 300, TimeUnit.MILLISECONDS)
            }.getOrNull() ?: return null

            if (meshes.isEmpty()) return null
            val pts = meshes[0].allPoints
            if (pts.size < 468) return null

            val faceWidth = max(1f, box.width().toFloat())
            val noseTipZ = pts[1].position.z
            val leftCheekZ = pts[234].position.z
            val rightCheekZ = pts[454].position.z
            val foreheadZ = pts[10].position.z
            val chinZ = pts[152].position.z
            val leftEyeZ = pts[33].position.z
            val rightEyeZ = pts[263].position.z

            val horizontalPlaneZ = (leftCheekZ + rightCheekZ) * 0.5f
            val horizontalRatio = (horizontalPlaneZ - noseTipZ) / faceWidth

            val verticalPlaneZ = (foreheadZ + chinZ) * 0.5f
            val verticalRatio = (verticalPlaneZ - noseTipZ) / faceWidth

            val eyeSocketRatio = (((leftEyeZ + rightEyeZ) * 0.5f) - noseTipZ) / faceWidth

            val isTrue3D = horizontalRatio >= thresholds.min3DNoseRatio
                    && verticalRatio >= thresholds.min3DVerticalRatio
                    && eyeSocketRatio >= thresholds.min3DEyeSocketRatio

            Depth3DMetrics(horizontalRatio, verticalRatio, isTrue3D)
        } finally {
            faceCrop.recycle()
        }
    }

    /**
     * Luma-aware skin texture, chrominance diversity, and screen-glare forensic filter.
     * Adapts smoothly to low-light / night-fill-light denoising while rejecting flat prints & screens.
     */
    private fun passesSkinForensics(bitmap: Bitmap, thresholds: SecurityThresholds): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        var laplacianSum = 0.0
        var count = 0
        var cbSum = 0.0
        var cbSqSum = 0.0
        var crSum = 0.0
        var crSqSum = 0.0
        var clippedBrightCount = 0

        val startX = (w * 0.18f).toInt().coerceAtLeast(1)
        val endX = (w * 0.82f).toInt().coerceAtMost(w - 1)
        val startY = (h * 0.18f).toInt().coerceAtLeast(1)
        val endY = (h * 0.82f).toInt().coerceAtMost(h - 1)

        for (y in startY until endY step 2) {
            val rowOff = y * w
            for (x in startX until endX step 2) {
                val p = pixels[rowOff + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF

                if (r > 250 && g > 250 && b > 250) {
                    clippedBrightCount++
                }

                val l = (pixels[rowOff + (x - 1)] shr 8) and 0xFF
                val ri = (pixels[rowOff + (x + 1)] shr 8) and 0xFF
                val t = (pixels[(y - 1) * w + x] shr 8) and 0xFF
                val bo = (pixels[(y + 1) * w + x] shr 8) and 0xFF
                laplacianSum += abs(4 * g - l - ri - t - bo)

                val cb = 128.0 - 0.168736 * r - 0.331264 * g + 0.5 * b
                val cr = 128.0 + 0.5 * r - 0.418688 * g - 0.081312 * b
                cbSum += cb
                cbSqSum += cb * cb
                crSum += cr
                crSqSum += cr * cr
                count++
            }
        }

        if (count == 0) return false
        val sharpness = (laplacianSum / count).toFloat()
        val cbVar = max(0.0, (cbSqSum / count) - (cbSum / count).pow(2))
        val crVar = max(0.0, (crSqSum / count) - (crSum / count).pow(2))
        val chromaStd = sqrt((cbVar + crVar) * 0.5).toFloat()
        val glareRatio = clippedBrightCount.toFloat() / count.toFloat()

        // Smoothly scale sharpness/chroma floor in low light (sensors apply heavy denoising when dark)
        val lumaFactor = when {
            lastFrameLuma < 0f -> 1.0f
            lastFrameLuma < 35f -> 0.58f
            lastFrameLuma < 55f -> 0.75f
            else -> 1.0f
        }
        val minSharpness = thresholds.baseSkinSharpness * lumaFactor
        val minChroma = thresholds.baseChromaStd * lumaFactor

        // Reject overly saturated/blown-out screen glare (> 28% clipped pure white pixels on face)
        if (glareRatio > 0.28f) return false

        return sharpness >= minSharpness && chromaStd >= minChroma
    }

    private fun updateSceneLuma(nv21: ByteArray, width: Int, height: Int) {
        val frameSize = width * height
        if (nv21.size < frameSize || frameSize <= 0) return
        val hist = IntArray(256)
        var sum = 0L
        var samples = 0
        var i = 0
        while (i < frameSize) {
            val y = nv21[i].toInt() and 0xFF
            sum += y
            hist[y]++
            samples++
            i += 16
        }
        if (samples > 0) {
            lastFrameLuma = sum.toFloat() / samples.toFloat()
            val targetCount = (samples * 85) / 100
            var acc = 0
            var p85 = 0
            for (bin in 0..255) {
                acc += hist[bin]
                if (acc >= targetCount) {
                    p85 = bin
                    break
                }
            }
            lastFrameP85Luma = p85.toFloat()
        }
    }

    private data class DetectedFrame(
        val bitmap: Bitmap,
        val scaledBox: Rect,
        val leftEye: PointF?,
        val rightEye: PointF?,
        val yaw: Float,
        val pitch: Float,
        val roll: Float,
        val leftEyeOpen: Float,
        val rightEyeOpen: Float,
        val allFacesCount: Int
    )

    private fun detectFastNV21(nv21: ByteArray, width: Int, height: Int, requestedRotation: Int): DetectedFrame? {
        val normalizedReq = ((requestedRotation % 360) + 360) % 360
        // Prioritize the live hardware rotation first, then cached working rotation, then fallbacks
        val candidates = listOfNotNull(
            normalizedReq.takeIf { it in setOf(0, 90, 180, 270) },
            lastWorkingRotation,
            270, 90, 0, 180
        ).distinct()

        for (rot in candidates) {
            val inputImage = InputImage.fromByteArray(nv21, width, height, rot, InputImage.IMAGE_FORMAT_NV21)
            val faces = runCatching {
                Tasks.await(faceDetector.process(inputImage), 220, TimeUnit.MILLISECONDS)
            }.getOrNull()

            if (!faces.isNullOrEmpty()) {
                if (lastWorkingRotation != rot) {
                    lastWorkingRotation = rot
                    prefs.edit().putInt(KEY_CACHED_ROTATION, rot).apply()
                }
                val primaryFace = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() } ?: continue
                val step = if (width >= 480) 2 else 1
                val raw = fastNv21ToDownsampledBitmap(nv21, width, height, step) ?: return null
                val rotated = if (rot == 0) {
                    raw
                } else {
                    val r = rotateBitmap(raw, rot)
                    raw.recycle()
                    r
                }
                val invScale = 1f / step.toFloat()

                val b = primaryFace.boundingBox
                val scaledBox = Rect(
                    (b.left * invScale).toInt().coerceIn(0, rotated.width - 1),
                    (b.top * invScale).toInt().coerceIn(0, rotated.height - 1),
                    (b.right * invScale).toInt().coerceIn(1, rotated.width),
                    (b.bottom * invScale).toInt().coerceIn(1, rotated.height)
                )
                val lEye = primaryFace.getLandmark(FaceLandmark.LEFT_EYE)?.position?.let {
                    PointF(it.x * invScale, it.y * invScale)
                }
                val rEye = primaryFace.getLandmark(FaceLandmark.RIGHT_EYE)?.position?.let {
                    PointF(it.x * invScale, it.y * invScale)
                }

                return DetectedFrame(
                    bitmap = rotated,
                    scaledBox = scaledBox,
                    leftEye = lEye,
                    rightEye = rEye,
                    yaw = primaryFace.headEulerAngleY,
                    pitch = primaryFace.headEulerAngleX,
                    roll = primaryFace.headEulerAngleZ,
                    leftEyeOpen = primaryFace.leftEyeOpenProbability ?: 1f,
                    rightEyeOpen = primaryFace.rightEyeOpenProbability ?: 1f,
                    allFacesCount = faces.size
                )
            }
        }
        return null
    }

    private fun computeCentroidEmbedding(): FloatArray? {
        if (enrolledTemplates.isEmpty()) return null
        val dim = enrolledTemplates[0].embedding.size
        val sum = FloatArray(dim)
        for (tpl in enrolledTemplates) {
            if (tpl.embedding.size == dim) {
                for (i in 0 until dim) sum[i] += tpl.embedding[i]
            }
        }
        return l2Normalize(sum)
    }

    /**
     * Thread-safe, model-aware Neural Anti-Spoofing inference:
     * - FEATHER_LEAF_2OUT (FaceAntiSpoofing.tflite): RGB [0..1], 2 outputs (clss_pred [1,8] + leaf_node_mask [1,8])
     * - MINIFASNET_3CLASS (MiniFASNet): BGR [0..255], 1 output [1,3] softmax index 1 = real
     * - BINARY_2CLASS / SCALAR_1OUT: automatic softmax / sigmoid handling
     */
    private fun runAntiSpoofing(bitmap: Bitmap): Float {
        val interpreter = antiSpoofInterpreter ?: return -1.0f
        synchronized(spoofLock) {
            return try {
                val inputBuffer = spoofInputBuffer ?: return -1.0f
                val pixels = spoofPixelScratch ?: return -1.0f
                val mode = when (antiSpoofModelType) {
                    AntiSpoofModelType.FEATHER_LEAF_2OUT -> 1 // RGB [0..1]
                    AntiSpoofModelType.MINIFASNET_3CLASS -> 0 // BGR [0..255]
                    else -> 1
                }
                fillFloatBuffer(bitmap, inputBuffer, pixels, mode)

                when (antiSpoofModelType) {
                    AntiSpoofModelType.FEATHER_LEAF_2OUT -> {
                        val clssPred = Array(1) { FloatArray(spoofOutputSize) }
                        val leafMask = Array(1) { FloatArray(max(1, spoofSecondOutputSize)) }
                        val outputs = hashMapOf<Int, Any>(
                            0 to clssPred,
                            1 to leafMask
                        )
                        interpreter.runForMultipleInputsOutputs(arrayOf(inputBuffer), outputs)
                        val count = min(clssPred[0].size, leafMask[0].size)
                        var spoofScore = 0f
                        for (i in 0 until count) {
                            spoofScore += abs(clssPred[0][i]) * leafMask[0][i]
                        }
                        // FaceAntiSpoofing.tflite outputs ~0.0 for genuine live face and >0.25..1.0 for spoof
                        (1.0f - spoofScore).coerceIn(0f, 1f)
                    }
                    AntiSpoofModelType.MINIFASNET_3CLASS -> {
                        val output = Array(1) { FloatArray(spoofOutputSize) }
                        interpreter.run(inputBuffer, output)
                        val logits = output[0]
                        val maxLogit = logits.maxOrNull() ?: 0f
                        val expReal = exp((logits[1] - maxLogit).toDouble())
                        val sumExp = logits.sumOf { exp((it - maxLogit).toDouble()) }
                        (expReal / sumExp).toFloat().coerceIn(0f, 1f)
                    }
                    AntiSpoofModelType.SCALAR_1OUT -> {
                        val output = Array(1) { FloatArray(1) }
                        interpreter.run(inputBuffer, output)
                        (1.0f - output[0][0].coerceIn(0f, 1f))
                    }
                    AntiSpoofModelType.BINARY_2CLASS -> {
                        val output = Array(1) { FloatArray(2) }
                        interpreter.run(inputBuffer, output)
                        val logits = output[0]
                        val maxLogit = max(logits[0], logits[1])
                        val expReal = exp((logits[0] - maxLogit).toDouble())
                        val sumExp = exp((logits[0] - maxLogit).toDouble()) + exp((logits[1] - maxLogit).toDouble())
                        (expReal / sumExp).toFloat().coerceIn(0f, 1f)
                    }
                    AntiSpoofModelType.NONE -> -1.0f
                }
            } catch (e: Exception) {
                Log.e(TAG, "Anti-spoofing inference error", e)
                -1.0f
            }
        }
    }

    private fun extractEmbedding(bitmap: Bitmap): FloatArray? {
        val interpreter = recognizerInterpreter ?: return null
        synchronized(recLock) {
            return try {
                val inputBuffer = recInputBuffer ?: return null
                val pixels = recPixelScratch ?: return null
                fillFloatBuffer(bitmap, inputBuffer, pixels, mode = 2) // RGB [-1, 1]
                val output = Array(1) { FloatArray(recOutputSize) }
                interpreter.run(inputBuffer, output)
                l2Normalize(output[0])
            } catch (e: Exception) {
                Log.e(TAG, "Embedding extraction error", e)
                null
            }
        }
    }

    /**
     * Single-pass affine eye-alignment & square crop directly into targetSize x targetSize.
     * Fixes the rotated-bounding-box coordinate shift bug and eliminates intermediate bitmap allocations.
     */
    private fun alignAndCropAffine(
        source: Bitmap,
        box: Rect,
        leftEye: PointF?,
        rightEye: PointF?,
        targetSize: Int
    ): Bitmap {
        val out = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        val cx = box.exactCenterX()
        val cy = box.exactCenterY()
        val cropDim = max(1f, max(box.width(), box.height()) * 1.15f)
        val scale = targetSize.toFloat() / cropDim

        var angle = 0f
        if (leftEye != null && rightEye != null) {
            val dx = (rightEye.x - leftEye.x).toDouble()
            val dy = (rightEye.y - leftEye.y).toDouble()
            if (dx * dx + dy * dy > 16.0) {
                angle = Math.toDegrees(atan2(dy, dx)).toFloat().coerceIn(-45f, 45f)
            }
        }

        val matrix = Matrix().apply {
            postTranslate(-cx, -cy)
            if (abs(angle) > 0.5f) {
                postRotate(-angle)
            }
            postScale(scale, scale)
            postTranslate(targetSize * 0.5f, targetSize * 0.5f)
        }
        canvas.drawBitmap(source, matrix, paint)
        return out
    }

    private fun cropExpanded(bitmap: Bitmap, box: Rect, scale: Float, targetSize: Int): Bitmap {
        val out = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        val cx = box.exactCenterX()
        val cy = box.exactCenterY()
        val cropDim = max(1f, max(box.width(), box.height()) * scale)
        val s = targetSize.toFloat() / cropDim

        val matrix = Matrix().apply {
            postTranslate(-cx, -cy)
            postScale(s, s)
            postTranslate(targetSize * 0.5f, targetSize * 0.5f)
        }
        canvas.drawBitmap(bitmap, matrix, paint)
        return out
    }

    private fun fastNv21ToDownsampledBitmap(nv21: ByteArray, width: Int, height: Int, step: Int): Bitmap? {
        return try {
            val frameSize = width * height
            if (nv21.size < frameSize) return null
            val outW = width / step
            val outH = height / step
            val argb = IntArray(outW * outH)
            var outIdx = 0

            for (j in 0 until height step step) {
                if (outIdx >= argb.size) break
                val uvRow = frameSize + (j shr 1) * width
                for (i in 0 until width step step) {
                    if (outIdx >= argb.size) break
                    val yIdx = j * width + i
                    val uvIdx = uvRow + (i and 1.inv())
                    var y = (0xff and nv21[yIdx].toInt()) - 16
                    if (y < 0) y = 0
                    val v = if (uvIdx < nv21.size) (0xff and nv21[uvIdx].toInt()) - 128 else 0
                    val u = if (uvIdx + 1 < nv21.size) (0xff and nv21[uvIdx + 1].toInt()) - 128 else 0

                    val y1192 = 1192 * y
                    val r = (y1192 + 1634 * v).coerceIn(0, 262143)
                    val g = (y1192 - 833 * v - 400 * u).coerceIn(0, 262143)
                    val b = (y1192 + 2066 * u).coerceIn(0, 262143)
                    argb[outIdx++] = -0x1000000 or ((r shl 6) and 0xff0000) or ((g shr 2) and 0xff00) or ((b shr 10) and 0xff)
                }
            }
            Bitmap.createBitmap(argb, outW, outH, Bitmap.Config.ARGB_8888)
        } catch (e: Exception) {
            null
        }
    }

    private fun rotateBitmap(raw: Bitmap, rotation: Int): Bitmap {
        if (rotation == 0) return raw
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
    }

    /**
     * Fills a pre-allocated direct ByteBuffer:
     * mode 0 = BGR [0..255] (MiniFASNet)
     * mode 1 = RGB [0..1]   (FaceAntiSpoofing.tflite)
     * mode 2 = RGB [-1..1]  (MobileFaceNet / FaceNet)
     */
    private fun fillFloatBuffer(bitmap: Bitmap, buffer: ByteBuffer, pixels: IntArray, mode: Int) {
        val size = bitmap.width
        buffer.rewind()
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size)
        when (mode) {
            2 -> {
                for (p in pixels) {
                    buffer.putFloat((((p shr 16) and 0xFF) - 127.5f) / 128.0f)
                    buffer.putFloat((((p shr 8) and 0xFF) - 127.5f) / 128.0f)
                    buffer.putFloat(((p and 0xFF) - 127.5f) / 128.0f)
                }
            }
            1 -> {
                val inv255 = 1f / 255.0f
                for (p in pixels) {
                    buffer.putFloat(((p shr 16) and 0xFF) * inv255)
                    buffer.putFloat(((p shr 8) and 0xFF) * inv255)
                    buffer.putFloat((p and 0xFF) * inv255)
                }
            }
            else -> {
                for (p in pixels) {
                    buffer.putFloat((p and 0xFF).toFloat())
                    buffer.putFloat(((p shr 8) and 0xFF).toFloat())
                    buffer.putFloat(((p shr 16) and 0xFF).toFloat())
                }
            }
        }
        buffer.rewind()
    }

    private fun l2Normalize(vec: FloatArray): FloatArray {
        val norm = sqrt(vec.sumOf { (it * it).toDouble() }).toFloat()
        return if (norm > 0f) FloatArray(vec.size) { vec[it] / norm } else vec
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        return dot
    }

    private fun saveTemplates() {
        val dir = storageDir ?: return
        try {
            val baos = ByteArrayOutputStream()
            val dos = DataOutputStream(baos)
            synchronized(templateLock) {
                dos.writeInt(enrolledTemplates.size)
                for (tpl in enrolledTemplates) {
                    dos.writeInt(tpl.poseId)
                    dos.writeFloat(tpl.noseProtrusion3D)
                    dos.writeInt(tpl.embedding.size)
                    for (f in tpl.embedding) dos.writeFloat(f)
                }
            }
            dos.flush()
            val rawBytes = baos.toByteArray()
            val enc = encryptor ?: CustomUnlockEncryptor().also { encryptor = it }
            val encryptedBytes = enc.encrypt(rawBytes)
            // Fail-Closed security: NEVER persist unencrypted biometric templates to disk!
            if (encryptedBytes == null || encryptedBytes.isEmpty()) {
                Log.e(TAG, "Refusing to save templates: AES-GCM encryption returned empty payload")
                return
            }
            val tmpFile = File(dir, "$DB_FILE_NAME.tmp")
            val targetFile = File(dir, DB_FILE_NAME)
            tmpFile.writeBytes(encryptedBytes)
            if (!tmpFile.renameTo(targetFile)) {
                targetFile.writeBytes(encryptedBytes)
                tmpFile.delete()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save encrypted templates", e)
        }
    }

    private fun loadTemplates() {
        val dir = storageDir ?: return
        val file = File(dir, DB_FILE_NAME)
        if (!file.exists()) return
        try {
            val fileBytes = file.readBytes()
            val rawBytes = encryptor?.decrypt(fileBytes)?.takeIf { it.isNotEmpty() } ?: run {
                Log.e(TAG, "Failed to decrypt stored templates; ignoring corrupted/unencrypted DB")
                return
            }
            val dis = DataInputStream(rawBytes.inputStream())
            val count = dis.readInt()
            if (count !in 0..64) return
            val loaded = ArrayList<EnrolledPoseTemplate>(count)
            repeat(count) {
                val poseId = dis.readInt()
                val nose3D = dis.readFloat()
                val len = dis.readInt()
                if (len !in 1..2048) return
                val vec = FloatArray(len) { dis.readFloat() }
                loaded.add(EnrolledPoseTemplate(poseId, vec, nose3D))
            }
            synchronized(templateLock) {
                enrolledTemplates.clear()
                enrolledTemplates.addAll(loaded)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load encrypted templates", e)
        }
    }
}
