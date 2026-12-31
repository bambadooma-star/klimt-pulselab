package com.klimt.pulselab

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Low-level Camera2 LEVEL_3 engine tailored for Xiaomi 15T Pro (klimt).
 * - Serializes all open/close operations on bgHandler with an atomic generation token.
 * - Enumerates physical back lenses (2=Main, 3=Ultra-Wide, 4=Telephoto).
 * - Supports both direct physical camera ID open and logical-camera + setPhysicalCameraId fallback.
 * - Turns on torch, disables edge/NR/hot-pixel post-processing, applies linear tonemap curve,
 *   auto-calibrates exposure+ISO for Red mean ~162 with 0% clipping, then locks sensor settings manually.
 */
class PpgCameraEngine(
    context: Context,
    private val onFrame: (PpgFrame) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "PulseLabCam"
        private const val TARGET_RED_MEAN = 158f
        private const val TARGET_RED_MIN = 115f
        private const val TARGET_RED_MAX = 205f
        private const val HOLD_RED_MIN = 52f
        private const val HOLD_RED_MAX = 225f
        private const val MAX_EXP_60FPS_NS = 15_500_000L
        private const val MAX_EXP_30FPS_NS = 28_000_000L
        private const val MIN_EXP_NS = 200_000L
        private const val MAX_ANALOG_ISO_CAP = 3200 // klimt main maxAnalogSensitivity is 3200 (pure analog gain)
        private const val FRAME_DURATION_60FPS_NS = 16_666_667L
        private const val FRAME_DURATION_30FPS_NS = 33_333_333L
        private const val DEFAULT_EXP_NS = 14_000_000L // Proven sealed-finger baseline on klimt L2
        private const val DEFAULT_ISO = 420
        private const val FINGER_ON_DEBOUNCE = 4
        private const val FINGER_OFF_DEBOUNCE = 14
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val bgThread = HandlerThread("PpgCameraThread").apply { start() }
    private val bgHandler = Handler(bgThread.looper)
    private val sessionExecutor = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger(0)

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var activeLens: LensInfo? = null
    private var activeChars: CameraCharacteristics? = null
    private var usePhysicalRouting = false
    private var loggedFirstFrame = false

    @Volatile var isRunning: Boolean = false
        private set
    @Volatile var activeLensId: String? = null
        private set

    // Manual exposure & flash state
    @Volatile var manualModeEnabled: Boolean = true
    @Volatile var flashMode: FlashMode = FlashMode.SESSION
        private set
    @Volatile var sessionForceTorch: Boolean = false
        private set
    @Volatile var isTorchCurrentlyOn: Boolean = false
        private set
    @Volatile var isCalibrating: Boolean = true
    @Volatile private var lockedManual = false

    private var targetExposureNs = DEFAULT_EXP_NS
    private var targetIso = DEFAULT_ISO
    private var lastObservedExpNs = 0L
    private var lastObservedIso = 0
    private var calibStableFrames = 0
    private var calibStepCooldown = 0
    private var warmupFramesLeft = 0
    private var darkCoverStreak = 0
    private var lockedAtLimit = false
    private var autoTorchCooldownUntilMs = 0L
    private var fingerOnStreak = 0
    private var fingerOffStreak = 0
    private var lastFingerSeenMs = 0L
    private var torchTurnedOnMs = 0L
    private var fingerDebounced = false
    private var badExposureStreak = 0
    private var linearTonemapCurve: TonemapCurve? = null
    private var targetFpsRange: Range<Int> = Range(30, 30)

    // Frame timing stats
    private var prevTsNs = 0L
    private val dtRing = DoubleArray(30)
    private var dtHead = 0
    private var dtCount = 0

    // Double-buffered preview bitmap arrays (rotated portrait) to prevent torn reads on UI thread
    private var sensorOrientation = 90
    private var lastPreviewBuildMs = 0L
    private val previewW = 48
    private val previewH = 64
    private val previewBufA = IntArray(previewW * previewH)
    private val previewBufB = IntArray(previewW * previewH)
    private var usePreviewA = true

    init {
        val ramp = floatArrayOf(0f, 0f, 0.25f, 0.25f, 0.5f, 0.5f, 0.75f, 0.75f, 1f, 1f)
        linearTonemapCurve = TonemapCurve(ramp, ramp, ramp)
    }

    fun discoverBackLenses(): List<LensInfo> {
        val found = LinkedHashMap<String, LensInfo>()
        try {
            val ids = cameraManager.cameraIdList
            for (id in ids) {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
                if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

                val physicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    chars.physicalCameraIds
                } else emptySet()

                if (physicalIds.isNotEmpty()) {
                    for (pid in physicalIds.sorted()) {
                        if (!found.containsKey(pid)) {
                            try {
                                val pChars = cameraManager.getCameraCharacteristics(pid)
                                found[pid] = buildLensInfo(pid, pChars, isSub = true, parentLogical = id)
                            } catch (e: Exception) {
                                Log.w(TAG, "Cannot read physical camera $pid: ${e.message}")
                            }
                        }
                    }
                } else {
                    found[id] = buildLensInfo(id, chars, isSub = false, parentLogical = null)
                }
            }
            if (found.isEmpty()) {
                for (id in ids) {
                    val chars = cameraManager.getCameraCharacteristics(id)
                    if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                        found[id] = buildLensInfo(id, chars, isSub = false, parentLogical = null)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "discoverBackLenses failed: ${e.message}")
        }
        return found.values.sortedBy { it.focalLengthMm }
    }

    private fun buildLensInfo(
        id: String,
        chars: CameraCharacteristics,
        isSub: Boolean,
        parentLogical: String?
    ): LensInfo {
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
        val aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f
        val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: 0
        val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val shortName = when {
            focal < 3.0f -> "רחבה"
            focal in 3.0f..10.0f -> "ראשית"
            focal > 10.0f -> "טלה"
            else -> "עדשה"
        }
        return LensInfo(
            id = id,
            displayName = "$id · $shortName",
            focalLengthMm = focal,
            aperture = aperture,
            hardwareLevel = hwLevel,
            hasFlash = hasFlash,
            minExpNs = expRange?.lower ?: MIN_EXP_NS,
            maxExpNs = expRange?.upper ?: 100_000_000L,
            minIso = isoRange?.lower ?: 50,
            maxIso = isoRange?.upper ?: 3200,
            isPhysicalSubCamera = isSub,
            parentLogicalId = parentLogical
        )
    }

    fun hardwareLevelLabel(level: Int): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        else -> "LEGACY"
    }

    fun start(lens: LensInfo, forcePhysicalRouting: Boolean = false) {
        val gen = generation.incrementAndGet()
        isRunning = true
        activeLensId = lens.id
        bgHandler.post {
            if (gen != generation.get()) return@post
            closeInternal()
            openInternal(gen, lens, forcePhysicalRouting)
        }
    }

    /** Calibrated starting exposure/ISO per physical lens on Xiaomi 15T Pro (klimt). */
    private fun lensBaseline(lens: LensInfo?): Pair<Long, Int> {
        val maxExp = if (targetFpsRange.upper >= 60) MAX_EXP_60FPS_NS else MAX_EXP_30FPS_NS
        val (rawExp, rawIso) = when (lens?.id) {
            "3" -> 24_000_000L to 520   // Ultra-wide: closest to flash (measured 15-24 dB @ ISO ~520-1500)
            "2" -> 28_000_000L to 1200  // Main wide at 30fps (2x more light than 60fps -> much lower ISO)
            "4" -> 28_000_000L to 1800  // Telephoto fallback
            else -> DEFAULT_EXP_NS to DEFAULT_ISO
        }
        val minE = lens?.minExpNs ?: MIN_EXP_NS
        val minI = lens?.minIso ?: 50
        val maxI = min(lens?.maxIso ?: MAX_ANALOG_ISO_CAP, MAX_ANALOG_ISO_CAP)
        return rawExp.coerceIn(minE, maxExp) to rawIso.coerceIn(minI, maxI)
    }

    private fun openInternal(gen: Int, lens: LensInfo, forcePhysicalRouting: Boolean) {
        activeLens = lens
        usePhysicalRouting = forcePhysicalRouting
        lockedManual = false
        isCalibrating = manualModeEnabled
        calibStableFrames = 0
        calibStepCooldown = 3
        warmupFramesLeft = 8
        darkCoverStreak = 0
        lockedAtLimit = false
        autoTorchCooldownUntilMs = 0L
        lastObservedExpNs = 0L
        lastObservedIso = 0
        fingerOnStreak = 0
        fingerOffStreak = 0
        lastFingerSeenMs = 0L
        fingerDebounced = false
        badExposureStreak = 0
        isTorchCurrentlyOn = shouldTorchBeOnInitially()
        prevTsNs = 0L
        dtHead = 0
        dtCount = 0
        loggedFirstFrame = false

        try {
            val openId = if (forcePhysicalRouting && lens.parentLogicalId != null) {
                lens.parentLogicalId
            } else {
                lens.id
            }
            val chars = cameraManager.getCameraCharacteristics(lens.id)
            activeChars = chars
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            targetFpsRange = pickBestFpsRange(chars)
            val (baseExp, baseIso) = lensBaseline(lens)
            targetExposureNs = baseExp
            targetIso = baseIso
            val size = pickSmallYuvSize(chars)

            Log.i(TAG, "open[gen=$gen] lens=${lens.id} openId=$openId routing=$usePhysicalRouting size=${size.width}x${size.height} fps=$targetFpsRange")

            val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 4)
            reader.setOnImageAvailableListener({ r ->
                if (gen != generation.get()) return@setOnImageAvailableListener
                val img = try { r.acquireLatestImage() } catch (_: Exception) { null }
                if (img != null) {
                    try {
                        processImage(img)
                    } finally {
                        img.close()
                    }
                }
            }, bgHandler)
            imageReader = reader

            openCameraDevice(gen, openId, lens)
        } catch (e: Exception) {
            Log.e(TAG, "openInternal failed[gen=$gen]: ${e.message}", e)
            scheduleFallbackOrError(gen, lens, "לא ניתן לפתוח מצלמה ${lens.id}: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraDevice(gen: Int, openId: String, lens: LensInfo) {
        cameraManager.openCamera(openId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (gen != generation.get()) {
                    Log.i(TAG, "onOpened stale[gen=$gen], closing immediately")
                    camera.close()
                    return
                }
                Log.i(TAG, "onOpened[gen=$gen] openId=$openId lens=${lens.id}")
                cameraDevice = camera
                createCaptureSession(gen, camera, lens)
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                if (gen == generation.get()) {
                    Log.w(TAG, "onDisconnected[gen=$gen] openId=$openId")
                    cameraDevice = null
                }
            }

            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                if (gen != generation.get()) return
                cameraDevice = null
                Log.e(TAG, "onError[gen=$gen] openId=$openId error=$error")
                scheduleFallbackOrError(gen, lens, "שגיאת פתיחת מצלמה ${lens.id} (קוד $error)")
            }
        }, bgHandler)
    }

    private fun scheduleFallbackOrError(gen: Int, lens: LensInfo, errorMsg: String) {
        if (gen != generation.get()) return
        if (!usePhysicalRouting && lens.isPhysicalSubCamera && lens.parentLogicalId != null) {
            Log.w(TAG, "Retrying lens=${lens.id} via logical=${lens.parentLogicalId} in 180ms")
            val nextGen = generation.incrementAndGet()
            bgHandler.postDelayed({
                if (nextGen != generation.get()) return@postDelayed
                closeInternal()
                openInternal(nextGen, lens, forcePhysicalRouting = true)
            }, 180L)
        } else {
            isRunning = false
            onError(errorMsg)
        }
    }

    private fun shouldTorchBeOnInitially(): Boolean = when (flashMode) {
        FlashMode.ON -> true
        FlashMode.OFF -> false
        FlashMode.SESSION -> sessionForceTorch
        FlashMode.AUTO -> sessionForceTorch
    }

    fun setFlashMode(mode: FlashMode) {
        flashMode = mode
        bgHandler.post {
            val wantTorch = when (mode) {
                FlashMode.ON -> true
                FlashMode.OFF -> false
                FlashMode.SESSION -> sessionForceTorch
                FlashMode.AUTO -> sessionForceTorch || fingerDebounced
            }
            if (wantTorch != isTorchCurrentlyOn) {
                applyTorchState(wantTorch)
            }
        }
    }

    fun setSessionForceTorch(force: Boolean, turnOffImmediately: Boolean = false) {
        sessionForceTorch = force
        bgHandler.post {
            when (flashMode) {
                FlashMode.SESSION -> {
                    if (force) {
                        if (!isTorchCurrentlyOn) applyTorchState(true)
                    } else if (isTorchCurrentlyOn) {
                        applyTorchState(false)
                    }
                }
                FlashMode.AUTO -> {
                    if (force) {
                        if (!isTorchCurrentlyOn) applyTorchState(true)
                    } else if (turnOffImmediately || !fingerDebounced) {
                        if (turnOffImmediately) {
                            // Prevent immediate AUTO re-ignition while finger is still resting on lens after session end
                            autoTorchCooldownUntilMs = android.os.SystemClock.elapsedRealtime() + 3500L
                        }
                        if (isTorchCurrentlyOn) applyTorchState(false)
                    }
                }
                else -> {}
            }
        }
    }

    private fun applyTorchState(turnOn: Boolean) {
        isTorchCurrentlyOn = turnOn
        darkCoverStreak = 0
        lockedAtLimit = false
        if (turnOn) {
            torchTurnedOnMs = android.os.SystemClock.elapsedRealtime()
            lastFingerSeenMs = 0L
            val (baseExp, baseIso) = lensBaseline(activeLens)
            targetExposureNs = baseExp
            targetIso = baseIso
            calibStableFrames = 0
            calibStepCooldown = 3
            warmupFramesLeft = 0
            isCalibrating = manualModeEnabled
            lockedManual = false
            Log.i(TAG, "Torch ON (lens=${activeLens?.id} baseExp=${baseExp/1000}us baseIso=$baseIso)")
            pushRepeatingRequest(useManual = manualModeEnabled, torchOn = true)
        } else {
            torchTurnedOnMs = 0L
            lastFingerSeenMs = 0L
            lastObservedExpNs = 0L
            lastObservedIso = 0
            isCalibrating = false
            lockedManual = false
            fingerDebounced = false
            fingerOnStreak = 0
            fingerOffStreak = 0
            Log.i(TAG, "Torch OFF")
            pushRepeatingRequest(useManual = false, torchOn = false)
        }
    }

    private fun createCaptureSession(gen: Int, camera: CameraDevice, lens: LensInfo) {
        val surface = imageReader?.surface ?: return
        try {
            val outConfig = OutputConfiguration(surface)
            if (usePhysicalRouting && lens.isPhysicalSubCamera && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                outConfig.setPhysicalCameraId(lens.id)
            }
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(outConfig),
                sessionExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (gen != generation.get()) {
                            session.close()
                            return
                        }
                        Log.i(TAG, "onConfigured[gen=$gen] lens=${lens.id} routing=$usePhysicalRouting")
                        captureSession = session
                        bgHandler.post {
                            if (gen == generation.get()) {
                                // Start with torch OFF in AUTO mode until session starts or finger covers lens.
                                pushRepeatingRequest(useManual = false, torchOn = isTorchCurrentlyOn)
                            }
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (gen != generation.get()) return
                        Log.e(TAG, "onConfigureFailed[gen=$gen] lens=${lens.id}")
                        scheduleFallbackOrError(gen, lens, "הגדרת סשן המצלמה נכשלה עבור עדשה ${lens.id}")
                    }
                }
            )
            camera.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            Log.e(TAG, "createCaptureSession failed[gen=$gen]: ${e.message}", e)
            scheduleFallbackOrError(gen, lens, "שגיאת סשן מצלמה: ${e.message}")
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            if (exp != null) lastObservedExpNs = exp
            if (iso != null) lastObservedIso = iso
        }
    }

    private fun pushRepeatingRequest(useManual: Boolean, torchOn: Boolean = isTorchCurrentlyOn) {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val surface = imageReader?.surface ?: return
        val chars = activeChars ?: return

        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(surface)
                set(
                    CaptureRequest.FLASH_MODE,
                    if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                )

                if (supportsMode(chars, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, CaptureRequest.EDGE_MODE_OFF)) {
                    set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                }
                if (supportsMode(chars, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, CaptureRequest.NOISE_REDUCTION_MODE_OFF)) {
                    set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                }
                if (supportsMode(chars, CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES, CaptureRequest.HOT_PIXEL_MODE_OFF)) {
                    set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_OFF)
                }
                if (supportsMode(chars, CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_OFF)) {
                    set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_OFF)
                }

                if (supportsMode(chars, CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)) {
                    linearTonemapCurve?.let {
                        set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                        set(CaptureRequest.TONEMAP_CURVE, it)
                    }
                }

                val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                if (minFocusDist > 0f) {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    set(CaptureRequest.LENS_FOCUS_DISTANCE, 0.0f)
                }

                if (useManual) {
                    val fd = if (targetFpsRange.upper >= 60) FRAME_DURATION_60FPS_NS else FRAME_DURATION_30FPS_NS
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange)
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExposureNs)
                    set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)
                    set(CaptureRequest.SENSOR_FRAME_DURATION, fd)
                } else {
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange)
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AE_LOCK, false)
                    set(CaptureRequest.CONTROL_AWB_LOCK, false)
                }
            }
            session.setRepeatingRequest(builder.build(), captureCallback, bgHandler)
            lockedManual = useManual
            isTorchCurrentlyOn = torchOn
            Log.i(TAG, "RepeatingRequest set manual=$useManual torch=$torchOn exp=${targetExposureNs/1000}us iso=$targetIso fps=$targetFpsRange")
        } catch (e: Exception) {
            Log.e(TAG, "pushRepeatingRequest(manual=$useManual) failed: ${e.message}")
            if (useManual) {
                lockedManual = false
                isCalibrating = false
            }
        }
    }

    fun triggerRecalibrate() {
        bgHandler.post {
            val allowTorch = flashMode == FlashMode.ON ||
                flashMode == FlashMode.AUTO ||
                (flashMode == FlashMode.SESSION && sessionForceTorch)
            if (!isTorchCurrentlyOn && allowTorch) {
                applyTorchState(true)
                return@post
            }
            if (manualModeEnabled && isTorchCurrentlyOn) {
                val (baseExp, baseIso) = lensBaseline(activeLens)
                targetExposureNs = baseExp
                targetIso = baseIso
                warmupFramesLeft = 0
                calibStableFrames = 0
                calibStepCooldown = 2
                badExposureStreak = 0
                lockedAtLimit = false
                isCalibrating = true
                lockedManual = false
                pushRepeatingRequest(useManual = true, torchOn = true)
            } else {
                isCalibrating = false
                lockedManual = false
                pushRepeatingRequest(useManual = false, torchOn = isTorchCurrentlyOn)
            }
        }
    }

    fun setManualMode(enabled: Boolean) {
        manualModeEnabled = enabled
        bgHandler.post {
            if (!enabled) {
                isCalibrating = false
                lockedManual = false
                pushRepeatingRequest(useManual = false, torchOn = isTorchCurrentlyOn)
            } else if (isTorchCurrentlyOn) {
                val maxExp = if (targetFpsRange.upper >= 60) MAX_EXP_60FPS_NS else MAX_EXP_30FPS_NS
                targetExposureNs = lastObservedExpNs.coerceIn(activeLens?.minExpNs ?: MIN_EXP_NS, maxExp)
                targetIso = lastObservedIso.coerceIn(activeLens?.minIso ?: 50, activeLens?.maxIso ?: 1200)
                calibStableFrames = 0
                calibStepCooldown = 2
                isCalibrating = true
                pushRepeatingRequest(useManual = true, torchOn = true)
            }
        }
    }

    private fun processImage(image: Image) {
        val tsNs = image.timestamp
        if (prevTsNs > 0L && tsNs > prevTsNs) {
            val dtMs = (tsNs - prevTsNs) / 1e6
            if (dtMs in 2.0..250.0) {
                dtRing[dtHead] = dtMs
                dtHead = (dtHead + 1) % dtRing.size
                if (dtCount < dtRing.size) dtCount++
            }
        }
        prevTsNs = tsNs

        var meanDt = 16.7
        var jitterMs = 0f
        if (dtCount >= 3) {
            var sum = 0.0
            for (i in 0 until dtCount) sum += dtRing[i]
            meanDt = sum / dtCount
            var vSum = 0.0
            for (i in 0 until dtCount) {
                val d = dtRing[i] - meanDt
                vSum += d * d
            }
            jitterMs = sqrt(vSum / dtCount).toFloat()
        }
        val fpsMeasured = if (meanDt > 0.1) (1000.0 / meanDt).toFloat() else 0f

        val planes = image.planes
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixStride = vPlane.pixelStride

        val w = image.width
        val h = image.height
        val x0 = w / 4
        val x1 = (w * 3) / 4
        val y0 = h / 4
        val y1 = (h * 3) / 4

        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var sumY = 0.0
        var clipCount = 0
        var total = 0

        val step = if (w >= 480) 4 else 2
        var row = y0
        while (row < y1) {
            val yRowOff = row * yRowStride
            val uvRow = row shr 1
            val uRowOff = uvRow * uRowStride
            val vRowOff = uvRow * vRowStride
            var col = x0
            while (col < x1) {
                val yIdx = yRowOff + col * yPixStride
                val uvCol = col shr 1
                val uIdx = uRowOff + uvCol * uPixStride
                val vIdx = vRowOff + uvCol * vPixStride

                val yVal = (yBuf.get(yIdx).toInt() and 0xFF).toFloat()
                val uVal = (uBuf.get(uIdx).toInt() and 0xFF) - 128f
                val vVal = (vBuf.get(vIdx).toInt() and 0xFF) - 128f

                val r = (yVal + 1.402f * vVal).coerceIn(0f, 255f)
                val g = (yVal - 0.344136f * uVal - 0.714136f * vVal).coerceIn(0f, 255f)
                val b = (yVal + 1.772f * uVal).coerceIn(0f, 255f)

                sumR += r
                sumG += g
                sumB += b
                sumY += yVal
                if (r >= 250f) clipCount++
                total++
                col += step
            }
            row += step
        }

        if (total == 0) return
        val rMean = (sumR / total).toFloat()
        val gMean = (sumG / total).toFloat()
        val bMean = (sumB / total).toFloat()
        val yMean = (sumY / total).toFloat()
        val clipPct = (clipCount * 100f) / total

        if (!loggedFirstFrame) {
            loggedFirstFrame = true
            Log.i(TAG, "FIRST FRAME ${w}x${h}: R=$rMean G=$gMean B=$bMean clip=$clipPct% exp=${lastObservedExpNs/1000}us iso=$lastObservedIso")
        }

        val nowCheckMs = android.os.SystemClock.elapsedRealtime()

        // When torch is OFF in AUTO mode, detect finger covering the lens either by darkness (Y < 35)
        // OR by AE spiking to very high gain/exposure (only from fresh CaptureResult values > 0).
        if (!isTorchCurrentlyOn) {
            if (flashMode == FlashMode.AUTO) {
                val cooldownActive = nowCheckMs < autoTorchCooldownUntilMs
                val hasFreshAe = lastObservedIso > 0 && lastObservedExpNs > 0L
                val aeDarkCover = hasFreshAe && lastObservedIso >= 2200 && lastObservedExpNs >= 18_000_000L
                val rawDark = yMean < 35f && clipPct < 2f
                if (sessionForceTorch) {
                    autoTorchCooldownUntilMs = 0L
                    applyTorchState(true)
                } else if (!cooldownActive && (rawDark || aeDarkCover)) {
                    darkCoverStreak++
                    if (darkCoverStreak >= 5) {
                        Log.i(TAG, "AUTO flash ON (cover detected: Y=$yMean iso=$lastObservedIso exp=${lastObservedExpNs/1000}us)")
                        applyTorchState(true)
                    }
                } else {
                    darkCoverStreak = 0
                }
            }
            fingerDebounced = false
            fingerOnStreak = 0
            fingerOffStreak = 0
            warmupFramesLeft = 0
        } else {
            // Torch is ON — normal PPG pipeline
            if (manualModeEnabled && warmupFramesLeft > 0) {
                warmupFramesLeft--
                if (warmupFramesLeft == 0) {
                    isCalibrating = true
                    calibStableFrames = 0
                    calibStepCooldown = 3
                    pushRepeatingRequest(useManual = true, torchOn = true)
                }
            }

            val redOverGreen = rMean / max(1f, gMean)
            val redOverBlue = rMean / max(1f, bMean)
            val rawFinger = (rMean >= 9f && redOverGreen >= 2.15f && redOverBlue >= 2.0f) ||
                (rMean >= 45f && redOverGreen >= 1.50f && redOverBlue >= 1.40f) ||
                (clipPct > 15f && rMean >= 200f && rMean >= gMean * 1.15f)
            if (rawFinger) {
                lastFingerSeenMs = nowCheckMs
                fingerOnStreak++
                fingerOffStreak = 0
                if (fingerOnStreak >= FINGER_ON_DEBOUNCE) {
                    fingerDebounced = true
                }
            } else {
                fingerOffStreak++
                fingerOnStreak = 0
                if (fingerOffStreak >= FINGER_OFF_DEBOUNCE) {
                    fingerDebounced = false
                    // Auto-turn torch OFF 3 seconds after lifting finger or after torch turned on with no finger!
                    val lastActivityMs = max(lastFingerSeenMs, torchTurnedOnMs)
                    if (flashMode == FlashMode.AUTO && !sessionForceTorch && lastActivityMs > 0L && (nowCheckMs - lastActivityMs) > 3000L) {
                        Log.i(TAG, "AUTO flash OFF (idle >3s since last finger/torchOn)")
                        applyTorchState(false)
                    }
                }
            }

            if (isTorchCurrentlyOn && manualModeEnabled && warmupFramesLeft == 0 && fingerDebounced) {
                if (isCalibrating) {
                    if (calibStepCooldown > 0) {
                        calibStepCooldown--
                    } else {
                        if (rMean in TARGET_RED_MIN..TARGET_RED_MAX && clipPct < 1.0f) {
                            calibStableFrames++
                            if (calibStableFrames >= 6) {
                                isCalibrating = false
                                lockedAtLimit = false
                                badExposureStreak = 0
                                Log.i(TAG, "Manual calibration LOCKED: exp=${targetExposureNs/1000}us iso=$targetIso R=$rMean G=$gMean B=$bMean clip=$clipPct%")
                            }
                        } else {
                            calibStableFrames = 0
                            val prevExp = targetExposureNs
                            val prevIso = targetIso
                            adjustManualExposure(rMean, clipPct)
                            if (targetExposureNs != prevExp || targetIso != prevIso) {
                                lockedAtLimit = false
                                pushRepeatingRequest(useManual = true, torchOn = true)
                                calibStepCooldown = 4
                            } else {
                                isCalibrating = false
                                lockedAtLimit = true
                                badExposureStreak = 0
                                Log.i(TAG, "Manual calibration LOCKED (at limit): exp=${targetExposureNs/1000}us iso=$targetIso R=$rMean G=$gMean B=$bMean clip=$clipPct%")
                            }
                        }
                    }
                } else if (clipPct > 3.0f || (!lockedAtLimit && (rMean < HOLD_RED_MIN || rMean > HOLD_RED_MAX)) || (lockedAtLimit && rMean > HOLD_RED_MAX)) {
                    badExposureStreak++
                    if (badExposureStreak >= 10) {
                        badExposureStreak = 0
                        lockedAtLimit = false
                        isCalibrating = true
                        calibStableFrames = 0
                        calibStepCooldown = 2
                    }
                } else {
                    badExposureStreak = 0
                }
            } else if (manualModeEnabled && warmupFramesLeft == 0 && !fingerDebounced) {
                isCalibrating = true
                calibStableFrames = 0
                badExposureStreak = 0
            }
        }

        // Throttled double-buffered preview (~15 Hz) rotated upright for HeartPreviewView
        var outPreview: IntArray? = null
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (nowMs - lastPreviewBuildMs >= 65L) {
            lastPreviewBuildMs = nowMs
            val targetBuf = if (usePreviewA) previewBufA else previewBufB
            usePreviewA = !usePreviewA
            val rotate90 = sensorOrientation == 90
            val rotate270 = sensorOrientation == 270
            for (py in 0 until previewH) {
                for (px in 0 until previewW) {
                    val sx: Int
                    val sy: Int
                    when {
                        rotate90 -> {
                            sx = ((py.toFloat() / previewH) * w).toInt().coerceIn(0, w - 1)
                            sy = (((previewW - 1 - px).toFloat() / previewW) * h).toInt().coerceIn(0, h - 1)
                        }
                        rotate270 -> {
                            sx = (((previewH - 1 - py).toFloat() / previewH) * w).toInt().coerceIn(0, w - 1)
                            sy = ((px.toFloat() / previewW) * h).toInt().coerceIn(0, h - 1)
                        }
                        else -> {
                            sx = ((px.toFloat() / previewW) * w).toInt().coerceIn(0, w - 1)
                            sy = ((py.toFloat() / previewH) * h).toInt().coerceIn(0, h - 1)
                        }
                    }
                    val yIdx = sy * yRowStride + sx * yPixStride
                    val uvRow = sy shr 1
                    val uvCol = sx shr 1
                    val uIdx = uvRow * uRowStride + uvCol * uPixStride
                    val vIdx = uvRow * vRowStride + uvCol * vPixStride
                    val yVal = (yBuf.get(yIdx).toInt() and 0xFF).toFloat()
                    val uVal = (uBuf.get(uIdx).toInt() and 0xFF) - 128f
                    val vVal = (vBuf.get(vIdx).toInt() and 0xFF) - 128f
                    val ri = (yVal + 1.402f * vVal).toInt().coerceIn(0, 255)
                    val gi = (yVal - 0.344136f * uVal - 0.714136f * vVal).toInt().coerceIn(0, 255)
                    val bi = (yVal + 1.772f * uVal).toInt().coerceIn(0, 255)
                    targetBuf[py * previewW + px] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
                }
            }
            outPreview = targetBuf
        }

        onFrame(
            PpgFrame(
                timestampNs = tsNs,
                r = rMean,
                g = gMean,
                b = bMean,
                y = yMean,
                clipPct = clipPct,
                exposureNs = if (lockedManual) targetExposureNs else lastObservedExpNs,
                iso = if (lockedManual) targetIso else lastObservedIso,
                fpsMeasured = fpsMeasured,
                jitterMs = jitterMs,
                manualLocked = lockedManual && !isCalibrating,
                fingerDetected = fingerDebounced,
                previewPixels = outPreview,
                previewWidth = if (outPreview != null) previewW else 0,
                previewHeight = if (outPreview != null) previewH else 0
            )
        )
    }

    private fun adjustManualExposure(rMean: Float, clipPct: Float) {
        val lens = activeLens ?: return
        val maxExp = if (targetFpsRange.upper >= 60) MAX_EXP_60FPS_NS else MAX_EXP_30FPS_NS
        val ratio = when {
            clipPct > 20f -> 0.45f
            clipPct > 5f -> 0.65f
            rMean > 5f -> (TARGET_RED_MEAN / rMean).coerceIn(0.45f, 3.0f)
            else -> 2.5f
        }
        val step = 1f + (ratio - 1f) * 0.80f
        val newExp = (targetExposureNs * step).toLong()
        if (newExp in lens.minExpNs..maxExp) {
            targetExposureNs = newExp
        } else if (newExp > maxExp) {
            targetExposureNs = maxExp
            val neededIso = (targetIso * (newExp.toFloat() / maxExp)).toInt()
            targetIso = neededIso.coerceIn(lens.minIso, min(lens.maxIso, MAX_ANALOG_ISO_CAP))
        } else {
            targetExposureNs = lens.minExpNs
            targetIso = max(lens.minIso, (targetIso * step).toInt())
        }
        if (targetIso > 160 && targetExposureNs < maxExp * 0.6f) {
            val newIso = max(lens.minIso, targetIso / 2)
            val compExp = (targetExposureNs * (targetIso.toFloat() / newIso)).toLong()
            if (compExp <= maxExp) {
                targetIso = newIso
                targetExposureNs = compExp
            }
        }
    }

    private fun pickBestFpsRange(chars: CameraCharacteristics): Range<Int> {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return Range(30, 30)
        // Prefer fixed 30 fps (28ms exposure = ~2x more light and much lower ISO than 60 fps; 9x Nyquist for HR)
        return ranges.firstOrNull { it.lower == 30 && it.upper == 30 }
            ?: ranges.filter { it.upper == 30 }.maxByOrNull { it.lower }
            ?: ranges.firstOrNull { it.lower == 60 && it.upper == 60 }
            ?: ranges.maxByOrNull { it.upper }
            ?: Range(30, 30)
    }

    private fun pickSmallYuvSize(chars: CameraCharacteristics): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return Size(320, 240)
        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888) ?: return Size(320, 240)
        return sizes.firstOrNull { it.width == 320 && it.height == 240 }
            ?: sizes.filter { it.width in 176..640 && it.height in 144..480 }.minByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { it.width * it.height }
            ?: Size(320, 240)
    }

    private fun supportsMode(chars: CameraCharacteristics, key: CameraCharacteristics.Key<IntArray>, mode: Int): Boolean {
        val arr = chars.get(key) ?: return false
        return arr.contains(mode)
    }

    private fun closeInternal() {
        lockedManual = false
        try { captureSession?.stopRepeating() } catch (_: Exception) {}
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
    }

    fun stop() {
        generation.incrementAndGet()
        isRunning = false
        bgHandler.post { closeInternal() }
    }

    fun release() {
        generation.incrementAndGet()
        isRunning = false
        bgHandler.post {
            closeInternal()
            try { bgThread.quitSafely() } catch (_: Exception) {}
        }
        try { sessionExecutor.shutdownNow() } catch (_: Exception) {}
    }
}
