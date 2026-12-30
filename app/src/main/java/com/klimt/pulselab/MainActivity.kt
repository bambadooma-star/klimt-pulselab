package com.klimt.pulselab

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private enum class AppTab(val label: String) {
        MEASURE("מדידה"),
        MANUAL("ידני"),
        INSIGHTS("תובנות"),
        HISTORY("היסטוריה"),
        PROFILE("פרופיל")
    }

    private enum class HistoryFilter(val label: String) {
        ALL("הכל"),
        CONSISTENT("עקבי בלבד"),
        REST("ללא פעילות"),
        POST("אחרי פעילות")
    }

    companion object {
        private const val REQ_CAMERA = 1001
        private const val PREFS = "pulselab_prefs"
        private const val KEY_HISTORY = "sessions_v2_json"
        private const val KEY_REF_BPM = "ref_bpm"
        private const val KEY_PROFILE = "user_profile_json"
        private const val KEY_AUTO_UPDATE = "auto_update_check"
        private const val KEY_LAST_UPDATE_CHECK = "last_update_check_ms"
        private const val UPDATE_CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L
        private const val SESSION_CLEAN_TARGET_SEC = 20f
        private const val MAX_HISTORY = 100
        private const val MIN_DIAG_ROWS_TO_KEEP = 60
    }

    private lateinit var cameraEngine: PpgCameraEngine
    private val processor = PpgSignalProcessor()

    private var lenses: List<LensInfo> = emptyList()
    private var selectedLens: LensInfo? = null
    private var selectedChannel: SignalChannel = SignalChannel.AUTO
    private var selectedActivity: ActivityContext = ActivityContext.REST
    private val selectedTags: MutableSet<ContextTag> = mutableSetOf()
    private var activeTab: AppTab = AppTab.MEASURE
    private var insightsActivityFilter: ActivityContext? = ActivityContext.REST
    private var insightsIncludePartial = false
    private var trendDays: Int = 7
    private var historyFilter: HistoryFilter = HistoryFilter.ALL
    private var isPaused = false
    private var hapticEnabled = true
    private var showAdvanced = false
    private var profile: UserProfile = UserProfile()

    private var lastUiUpdateMs = 0L
    private var lastAnalyzeMs = 0L
    private var lastBeatTsNs = 0L
    private var lastPreviewPixels: IntArray? = null
    private var lastPreviewW = 0
    private var lastPreviewH = 0

    // Always-on diagnostics CSV logger
    private var diagWriter: BufferedWriter? = null
    private var diagFile: File? = null
    private var diagFileName: String? = null
    private var diagRowCount = 0
    private var diagLastFlushMs = 0L
    private var diagLastFingerMs = 0L
    private val diagLock = Any()

    // Session state (guarded by sessionLock across PpgCameraThread and UI thread)
    private val sessionLock = Any()
    @Volatile private var sessionActive = false
    private var sessionStartElapsedMs = 0L
    private var sessionCleanSec = 0f
    private var sessionChannelUsed = "AUTO"
    private var sessionActivity: ActivityContext = ActivityContext.REST
    private var sessionTags: Set<ContextTag> = emptySet()
    private var sessionFileName: String? = null
    private val sessionBpmSamples = mutableListOf<Float>()
    private val sessionSnrSamples = mutableListOf<Float>()
    private val sessionPiSamples = mutableListOf<Float>()
    private val sessionRmssdSamples = mutableListOf<Float>()
    private var lastResult: SavedSession? = null
    private val sessions = mutableListOf<SavedSession>()

    // Manual 30s tap counter state & views
    private val manualHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var manualRunning = false
    private var manualStartMs = 0L
    private var manualFinishedAtMs = 0L
    private val manualTapTimestampsMs = mutableListOf<Long>()
    private var manualLastResult: SavedSession? = null
    private lateinit var manualStatusText: TextView
    private lateinit var manualTimerText: TextView
    private lateinit var manualCountText: TextView
    private lateinit var manualLiveBpmText: TextView
    private lateinit var manualProgressTrack: FrameLayout
    private lateinit var manualProgressFill: View
    private lateinit var manualTapPad: TextView
    private lateinit var manualResultBox: LinearLayout
    private lateinit var manualResultText: TextView
    private lateinit var manualSaveRefBtn: TextView
    private lateinit var manualResetBtn: TextView
    private lateinit var manualActivityRow: LinearLayout
    private lateinit var manualTagRow: LinearLayout

    private val manualTickRunnable = object : Runnable {
        override fun run() {
            if (!manualRunning || isFinishing || isDestroyed) return
            val elapsedMs = SystemClock.elapsedRealtime() - manualStartMs
            val remainMs = (30_000L - elapsedMs).coerceAtLeast(0L)
            manualTimerText.text = String.format(Locale.US, "%.1f", remainMs / 1000f)
            val tw = manualProgressTrack.width
            if (tw > 0) {
                val lp = manualProgressFill.layoutParams
                val targetW = (tw * (elapsedMs / 30_000f).coerceIn(0f, 1f)).toInt()
                if (lp.width != targetW) {
                    lp.width = targetW
                    manualProgressFill.layoutParams = lp
                }
            }
            if (remainMs <= 0L) {
                finishManualTapSession()
            } else {
                manualHandler.postDelayed(this, 60L)
            }
        }
    }

    private val appVersionName: String by lazy {
        try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "7.2.0"
        } catch (_: Exception) {
            "7.2.0"
        }
    }

    // Header & Tabs
    private lateinit var hwBadge: TextView
    private lateinit var recBadge: TextView
    private lateinit var tabRow: LinearLayout
    private lateinit var measureTabView: LinearLayout
    private lateinit var manualTabView: LinearLayout
    private lateinit var insightsTabView: LinearLayout
    private lateinit var historyTabView: LinearLayout
    private lateinit var profileTabView: LinearLayout

    // Measure tab views
    private lateinit var resultCard: LinearLayout
    private lateinit var resConsistencyBadge: TextView
    private lateinit var resProfileBadge: TextView
    private lateinit var resFinalBpm: TextView
    private lateinit var resFinalSub: TextView
    private lateinit var resLowAvg: TextView
    private lateinit var resNormAvg: TextView
    private lateinit var resHighAvg: TextView
    private lateinit var resDetails: TextView
    private lateinit var liveCard: LinearLayout
    private lateinit var stateDot: View
    private lateinit var stateLine: TextView
    private lateinit var bpmText: TextView
    private lateinit var statusDetailText: TextView
    private lateinit var heartPreview: HeartPreviewView
    private lateinit var progressTrack: FrameLayout
    private lateinit var progressFill: View
    private lateinit var qualityValue: TextView
    private lateinit var samplesValue: TextView
    private lateinit var fpsValue: TextView
    private lateinit var waveformView: WaveformView
    private lateinit var activityRow: LinearLayout
    private lateinit var tagRow: LinearLayout
    private lateinit var lensRow: LinearLayout
    private lateinit var flashRow: LinearLayout
    private lateinit var primarySessionBtn: TextView
    private lateinit var cancelSessionBtn: TextView
    private lateinit var advancedToggleBtn: TextView

    // Advanced panel
    private lateinit var advancedContainer: LinearLayout
    private lateinit var fftRrValue: TextView
    private lateinit var activeChValue: TextView
    private lateinit var spectrumView: SpectrumView
    private lateinit var channelRow: LinearLayout
    private lateinit var modeToggleBtn: TextView
    private lateinit var recalibBtn: TextView
    private lateinit var pauseBtn: TextView
    private lateinit var hapticBtn: TextView
    private lateinit var telemetryText: TextView

    // Insights tab views
    private lateinit var insightsFilterRow: LinearLayout
    private lateinit var insightsContent: LinearLayout

    // History tab views
    private lateinit var historyFilterRow: LinearLayout
    private lateinit var historyTitle: TextView
    private lateinit var exportHistoryBtn: TextView
    private lateinit var clearHistoryBtn: TextView
    private lateinit var historyContainer: LinearLayout

    // Profile tab views
    private lateinit var ageInput: EditText
    private lateinit var manualRestInput: EditText
    private lateinit var refBpmInput: EditText
    private lateinit var sexRow: LinearLayout
    private lateinit var fitnessRow: LinearLayout
    private lateinit var profileSummaryCard: TextView
    private lateinit var updateStatusText: TextView
    private lateinit var updateProgressTrack: View
    private lateinit var updateProgressFill: View
    private lateinit var updateActionBtn: TextView
    private lateinit var autoUpdateChip: TextView
    private lateinit var appUpdater: AppUpdater
    private var availableUpdate: UpdateInfo? = null
    private var autoUpdateCheck = true
    private var lastUpdateCheckMs = 0L
    private var pendingSex: Sex = Sex.UNSPECIFIED
    private var pendingFitness: FitnessLevel = FitnessLevel.AVERAGE

    private val monoTypeface: Typeface = Typeface.MONOSPACE

    private fun getVibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL

        loadPrefs()
        pendingSex = profile.sex
        pendingFitness = profile.fitnessLevel
        appUpdater = AppUpdater(this, appVersionName)

        cameraEngine = PpgCameraEngine(
            context = this,
            onFrame = { frame -> handleFrame(frame) },
            onError = { msg -> runOnUiThread { showCameraError(msg) } }
        )

        lenses = cameraEngine.discoverBackLenses()
        selectedLens = lenses.firstOrNull { it.id == "3" }
            ?: lenses.firstOrNull { it.focalLengthMm in 3.5f..10f }
            ?: lenses.firstOrNull()

        setContentView(buildUi())
        refreshTabs()
        refreshActivityChips()
        refreshManualActivityChips()
        refreshTagChips()
        refreshLensChips()
        refreshFlashChips()
        refreshChannelChips()
        refreshControlButtons()
        refreshProfileTab()
        refreshInsightsTab()
        refreshHistoryUi()
        renderResultCard(null)

        if (!hasCameraPermission()) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }

        maybeAutoCheckUpdates()
    }

    override fun onResume() {
        super.onResume()
        if (!isPaused && activeTab == AppTab.MEASURE && hasCameraPermission() && selectedLens != null && !cameraEngine.isRunning) {
            startActiveLens()
        }
    }

    override fun onPause() {
        manualHandler.removeCallbacks(manualTickRunnable)
        if (manualRunning) manualRunning = false
        if (sessionActive) cancelSession(silent = true)
        closeDiagWriter()
        cameraEngine.stop()
        super.onPause()
    }

    override fun onDestroy() {
        manualHandler.removeCallbacks(manualTickRunnable)
        if (sessionActive) cancelSession(silent = true)
        closeDiagWriter()
        appUpdater.unregister()
        cameraEngine.release()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startActiveLens()
        } else {
            showCameraError("נדרשת הרשאת מצלמה למדידת דופק")
        }
    }

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun startActiveLens() {
        val lens = selectedLens ?: return
        processor.reset()
        lastBeatTsNs = 0L
        hwBadge.text = "v$appVersionName · ${Build.DEVICE} · L${lens.id}"
        cameraEngine.start(lens)
    }

    private fun showCameraError(msg: String) {
        stateLine.text = SignalState.ERROR.hebrewLabel
        stateLine.setTextColor(SignalState.ERROR.colorHex)
        (stateDot.background as? GradientDrawable)?.setColor(SignalState.ERROR.colorHex)
        statusDetailText.text = msg
    }

    private fun startSession() {
        if (cameraEngine.flashMode == FlashMode.OFF) {
            cameraEngine.setFlashMode(FlashMode.SESSION)
            refreshFlashChips()
            Toast.makeText(this, "הפלאש הועבר ל\"בסשן\" וייכבה מיד בסיום", Toast.LENGTH_SHORT).show()
        }
        if (isPaused) {
            isPaused = false
            startActiveLens()
        } else if (!cameraEngine.isRunning && hasCameraPermission()) {
            startActiveLens()
        }
        lastResult = null
        resultCard.visibility = View.GONE
        liveCard.visibility = View.VISIBLE

        processor.reset()
        cameraEngine.setSessionForceTorch(force = true, turnOffImmediately = false)
        cameraEngine.triggerRecalibrate()

        synchronized(sessionLock) {
            sessionBpmSamples.clear()
            sessionSnrSamples.clear()
            sessionPiSamples.clear()
            sessionRmssdSamples.clear()
            sessionCleanSec = 0f
            sessionChannelUsed = selectedChannel.label
            sessionActivity = selectedActivity
            sessionTags = selectedTags.toSet()
            sessionStartElapsedMs = SystemClock.elapsedRealtime()
            lastAnalyzeMs = sessionStartElapsedMs
            sessionFileName = diagFileName
            sessionActive = true
        }
        refreshControlButtons()
        if (hapticEnabled) {
            getVibrator()?.let { if (it.hasVibrator()) it.vibrate(VibrationEffect.createOneShot(25, 90)) }
        }
    }

    private fun cancelSession(silent: Boolean = false) {
        synchronized(sessionLock) {
            sessionActive = false
            sessionFileName = null
        }
        cameraEngine.setSessionForceTorch(force = false, turnOffImmediately = true)
        refreshControlButtons()
        if (!silent) {
            Toast.makeText(this, "הסשן בוטל", Toast.LENGTH_SHORT).show()
        }
    }

    private fun finishSessionAndSummarize() {
        val bpmSnap: List<Float>
        val snrSnap: List<Float>
        val piSnap: List<Float>
        val rmssdSnap: List<Float>
        val durationSec: Int
        val cleanSecSnap: Float
        val channelSnap: String
        val actSnap: ActivityContext
        val tagsSnap: Set<ContextTag>
        val csvName: String?

        synchronized(sessionLock) {
            if (!sessionActive) return
            durationSec = ((SystemClock.elapsedRealtime() - sessionStartElapsedMs) / 1000f).toInt().coerceAtLeast(1)
            sessionActive = false
            bpmSnap = sessionBpmSamples.toList()
            snrSnap = sessionSnrSamples.toList()
            piSnap = sessionPiSamples.toList()
            rmssdSnap = sessionRmssdSamples.toList()
            cleanSecSnap = sessionCleanSec
            channelSnap = sessionChannelUsed
            actSnap = sessionActivity
            tagsSnap = sessionTags
            csvName = sessionFileName ?: diagFileName
            sessionFileName = null
        }

        // Immediately turn torch OFF in AUTO mode when session finishes (with cooldown so finger resting doesn't re-ignite!)
        cameraEngine.setSessionForceTorch(force = false, turnOffImmediately = true)
        flushDiagWriter()

        val result = SessionAnalyzer.summarize(
            bpmSamples = bpmSnap,
            snrSamples = snrSnap,
            piSamples = piSnap,
            rmssdSamples = rmssdSnap,
            durationSec = durationSec,
            cleanSec = cleanSecSnap,
            lensId = selectedLens?.id ?: "?",
            channel = channelSnap,
            manualLock = cameraEngine.manualModeEnabled,
            refBpm = profile.referenceBpm,
            csvFileName = csvName
        ).copy(activity = actSnap, tags = tagsSnap)

        lastResult = result
        sessions.add(0, result)
        if (sessions.size > MAX_HISTORY) sessions.removeAt(sessions.lastIndex)
        saveSessions()

        renderResultCard(result)
        refreshHistoryUi()
        refreshInsightsTab()
        refreshProfileTab()
        refreshControlButtons()

        if (hapticEnabled) {
            getVibrator()?.let { v ->
                if (v.hasVibrator()) {
                    val pattern = when (result.consistency) {
                        ConsistencyLevel.CONSISTENT -> longArrayOf(0, 40, 60, 60)
                        ConsistencyLevel.PARTIAL -> longArrayOf(0, 50)
                        ConsistencyLevel.INCONSISTENT -> longArrayOf(0, 30, 50, 30, 50, 30)
                    }
                    v.vibrate(VibrationEffect.createWaveform(pattern, -1))
                }
            }
        }
    }

    // ---- Always-on Diagnostics Logger ----
    private fun ensureDiagWriterLocked(nowMs: Long) {
        if (diagWriter != null) return
        try {
            val dir = File(getExternalFilesDir(null), "recordings").apply { mkdirs() }
            val existing = dir.listFiles { f -> f.isFile && f.name.endsWith(".csv") }
                ?.sortedBy { it.lastModified() } ?: emptyList()
            if (existing.size >= 25) {
                existing.take(existing.size - 24).forEach { try { it.delete() } catch (_: Exception) {} }
            }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val lensId = selectedLens?.id ?: "x"
            val name = "diag_${Build.DEVICE}_L${lensId}_$stamp.csv"
            val f = File(dir, name)
            diagWriter = BufferedWriter(FileWriter(f)).apply {
                write("timestamp_ns,r,g,b,y,channel_val,clip_pct,exp_us,iso,fps,manual_lock,session_active,state,bpm,snr_db,rr_ms,pi_pct,drift_ratio,dc_var_pct\n")
            }
            diagFile = f
            diagFileName = name
            diagRowCount = 0
            diagLastFlushMs = nowMs
            if (sessionActive && sessionFileName == null) sessionFileName = name
            runOnUiThread { recBadge.visibility = View.VISIBLE }
        } catch (_: Exception) {
            diagWriter = null
            diagFile = null
            diagFileName = null
        }
    }

    private fun flushDiagWriter() {
        synchronized(diagLock) { try { diagWriter?.flush() } catch (_: Exception) {} }
    }

    private fun closeDiagWriter() {
        val wasOpen: Boolean
        synchronized(diagLock) {
            wasOpen = diagWriter != null
            try { diagWriter?.flush() } catch (_: Exception) {}
            try { diagWriter?.close() } catch (_: Exception) {}
            if (diagRowCount < MIN_DIAG_ROWS_TO_KEEP) {
                try { diagFile?.delete() } catch (_: Exception) {}
            }
            diagWriter = null
            diagFile = null
            diagFileName = null
            diagRowCount = 0
        }
        if (wasOpen) runOnUiThread { recBadge.visibility = View.GONE }
    }

    private fun writeDiagRow(
        frame: PpgFrame,
        rawVal: Double,
        state: SignalState?,
        bpm: Float?,
        snr: Float?,
        rr: Float?,
        pi: Float?,
        drift: Float?,
        dcVar: Float?,
        nowMs: Long
    ) {
        synchronized(diagLock) {
            if (frame.fingerDetected) {
                diagLastFingerMs = nowMs
                ensureDiagWriterLocked(nowMs)
            } else if (diagWriter != null && (nowMs - diagLastFingerMs) > 2500L) {
                try { diagWriter?.flush() } catch (_: Exception) {}
                try { diagWriter?.close() } catch (_: Exception) {}
                if (diagRowCount < MIN_DIAG_ROWS_TO_KEEP) {
                    try { diagFile?.delete() } catch (_: Exception) {}
                }
                diagWriter = null
                diagFile = null
                diagFileName = null
                diagRowCount = 0
                runOnUiThread { recBadge.visibility = View.GONE }
                return
            }
            val w = diagWriter ?: return
            try {
                w.write(
                    String.format(
                        Locale.US,
                        "%d,%.2f,%.2f,%.2f,%.2f,%.3f,%.2f,%.0f,%d,%.2f,%d,%d,%s,%s,%s,%s,%s,%s,%s\n",
                        frame.timestampNs,
                        frame.r, frame.g, frame.b, frame.y, rawVal,
                        frame.clipPct,
                        frame.exposureNs / 1000.0,
                        frame.iso,
                        frame.fpsMeasured,
                        if (frame.manualLocked) 1 else 0,
                        if (sessionActive) 1 else 0,
                        state?.name ?: "",
                        bpm?.let { String.format(Locale.US, "%.2f", it) } ?: "",
                        snr?.let { String.format(Locale.US, "%.2f", it) } ?: "",
                        rr?.let { String.format(Locale.US, "%.1f", it) } ?: "",
                        pi?.let { String.format(Locale.US, "%.2f", it) } ?: "",
                        drift?.let { String.format(Locale.US, "%.2f", it) } ?: "",
                        dcVar?.let { String.format(Locale.US, "%.1f", it) } ?: ""
                    )
                )
                diagRowCount++
                if (nowMs - diagLastFlushMs >= 2000L) {
                    diagLastFlushMs = nowMs
                    w.flush()
                }
            } catch (_: Exception) {}
        }
    }

    private fun handleFrame(frame: PpgFrame) {
        if (isPaused) return
        val rawVal = processor.pushSample(frame, selectedChannel)
        if (frame.previewPixels != null) {
            lastPreviewPixels = frame.previewPixels
            lastPreviewW = frame.previewWidth
            lastPreviewH = frame.previewHeight
        }

        val now = SystemClock.elapsedRealtime()
        if (now - lastUiUpdateMs < 65L) {
            writeDiagRow(frame, rawVal, null, null, null, null, null, null, null, now)
            return
        }
        val dtSec = ((now - lastAnalyzeMs).coerceIn(0L, 400L)) / 1000f
        lastAnalyzeMs = now
        lastUiUpdateMs = now

        val isSessionRunning = synchronized(sessionLock) { sessionActive }
        val metrics = processor.analyze(
            latest = frame,
            selectedChannel = selectedChannel,
            manualModeEnabled = cameraEngine.manualModeEnabled,
            isCalibrating = cameraEngine.isCalibrating,
            lockAutoChannel = isSessionRunning
        )

        writeDiagRow(
            frame, rawVal, metrics.state, metrics.bpm, metrics.snrDb,
            metrics.lastRrMs, metrics.piPct, metrics.driftRatio, metrics.dcVarPct, now
        )

        var shouldFinish = false
        val cleanSecSnap: Float
        val sampleCountSnap: Int
        synchronized(sessionLock) {
            if (sessionActive) {
                sessionChannelUsed = metrics.activeChannelLabel
                // Strict accuracy gate: only collect samples when brightness, lock, PI%, drift, and SNR are all clean
                val strictlyAcceptable = metrics.isStrictClean &&
                    metrics.bpm != null &&
                    (metrics.state == SignalState.MEASURING || metrics.state == SignalState.LOCKED_GOOD)
                if (strictlyAcceptable) {
                    sessionBpmSamples.add(metrics.bpm!!)
                    sessionSnrSamples.add(metrics.snrDb)
                    if (metrics.piPct > 0f) sessionPiSamples.add(metrics.piPct)
                    metrics.rmssdMs?.let { sessionRmssdSamples.add(it) }
                    sessionCleanSec += dtSec
                }
                if (sessionCleanSec >= SESSION_CLEAN_TARGET_SEC) {
                    shouldFinish = true
                }
            }
            cleanSecSnap = sessionCleanSec
            sampleCountSnap = sessionBpmSamples.size
        }

        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (shouldFinish) {
                finishSessionAndSummarize()
            } else if (activeTab == AppTab.MEASURE) {
                renderMetrics(metrics, cleanSecSnap, sampleCountSnap)
            }
        }
    }

    private fun renderMetrics(m: PpgMetrics, cleanSecSnap: Float, sampleCountSnap: Int) {
        if (lastResult != null && !sessionActive) {
            waveformView.updateData(m.waveform, m.peakIndices, m.state == SignalState.LOCKED_GOOD || m.state == SignalState.MEASURING)
            return
        }

        val effectiveProgress = if (sessionActive) {
            (cleanSecSnap / SESSION_CLEAN_TARGET_SEC).coerceIn(0f, 1f)
        } else {
            m.stabilityProgress
        }

        if (sessionActive) {
            val remaining = (SESSION_CLEAN_TARGET_SEC - cleanSecSnap).toInt().coerceAtLeast(1)
            when (m.state) {
                SignalState.NO_FINGER -> {
                    stateLine.text = "סשן ממתין לאצבע"
                    stateLine.setTextColor(0xFF94A3B8.toInt())
                    (stateDot.background as? GradientDrawable)?.setColor(0xFF94A3B8.toInt())
                    statusDetailText.text = "הנח בעדינות את האצבע על העדשה והפלאש"
                }
                SignalState.CALIBRATING, SignalState.CLIPPING -> {
                    stateLine.text = "מכייל ומייצב לפני איסוף..."
                    stateLine.setTextColor(0xFFF5B041.toInt())
                    (stateDot.background as? GradientDrawable)?.setColor(0xFFF5B041.toInt())
                    statusDetailText.text = m.statusDetail
                }
                SignalState.POOR_SIGNAL -> {
                    stateLine.text = "מחכה לאות יציב (${String.format(Locale.US, "%.0f/%.0f", cleanSecSnap, SESSION_CLEAN_TARGET_SEC)} שנ׳)"
                    stateLine.setTextColor(0xFFF5B041.toInt())
                    (stateDot.background as? GradientDrawable)?.setColor(0xFFF5B041.toInt())
                    statusDetailText.text = m.statusDetail
                }
                else -> {
                    if (!m.isStrictClean) {
                        stateLine.text = "מייצב (${String.format(Locale.US, "%.0f/%.0f", cleanSecSnap, SESSION_CLEAN_TARGET_SEC)} שנ׳)"
                        stateLine.setTextColor(0xFFF5B041.toInt())
                        (stateDot.background as? GradientDrawable)?.setColor(0xFFF5B041.toInt())
                        statusDetailText.text = m.statusDetail
                    } else {
                        stateLine.text = "אוסף דוגמאות נקיות · ~${remaining} שנ׳"
                        stateLine.setTextColor(0xFF18D48F.toInt())
                        (stateDot.background as? GradientDrawable)?.setColor(0xFF18D48F.toInt())
                        statusDetailText.text = "נאספו $sampleCountSnap דוגמאות · SNR ${String.format(Locale.US, "%.1f", m.snrDb)} dB · P2R ${String.format(Locale.US, "%.1f", m.p2rDb)} dB"
                    }
                }
            }
        } else {
            stateLine.text = if (m.state == SignalState.NO_FINGER) "מוכן למדידה" else m.state.hebrewLabel
            stateLine.setTextColor(m.state.colorHex)
            (stateDot.background as? GradientDrawable)?.setColor(m.state.colorHex)
            statusDetailText.text = when {
                !cameraEngine.isTorchCurrentlyOn && cameraEngine.flashMode == FlashMode.OFF ->
                    "1. כסה עדשה (L3) + פלאש בעדינות   2. לחץ \"התחל סשן\""
                !cameraEngine.isTorchCurrentlyOn && cameraEngine.flashMode == FlashMode.SESSION ->
                    "1. הנח אצבע על L3 + הפלאש   2. לחץ \"התחל סשן\" (פלאש יידלק רק במדידה)"
                !cameraEngine.isTorchCurrentlyOn && m.state == SignalState.NO_FINGER ->
                    "הנח אצבע על L3 והפלאש כדי להתחיל, או לחץ \"התחל סשן\""
                m.state == SignalState.NO_FINGER ->
                    "כוון כך שהלב למעלה אדום ואחיד, לחיצה עדינה בלבד"
                else ->
                    "נראה טוב! השאר בלי לזוז ולחץ \"התחל סשן\""
            }
        }

        if (m.bpm != null) {
            bpmText.text = String.format(Locale.US, "%.0f", m.bpm)
            bpmText.setTextColor(if (m.bpmStale) 0xFF94A3B8.toInt() else 0xFFEEF2F7.toInt())
        } else {
            bpmText.text = "--"
            bpmText.setTextColor(0xFF4A5568.toInt())
        }

        val trackW = progressTrack.width
        if (trackW > 0) {
            val lp = progressFill.layoutParams
            val targetW = (trackW * effectiveProgress).toInt()
            if (lp.width != targetW) {
                lp.width = targetW
                progressFill.layoutParams = lp
            }
        }
        (progressFill.background as? GradientDrawable)?.setColor(
            if (sessionActive) 0xFF18D48F.toInt() else 0xFF38BDF8.toInt()
        )

        heartPreview.updatePreview(
            pixels = lastPreviewPixels,
            pw = lastPreviewW,
            ph = lastPreviewH,
            stateColor = m.state.colorHex,
            activeLensShort = selectedLens?.let { "L${it.id}" } ?: ""
        )

        if (m.beatTimestampNs > lastBeatTsNs && (m.state == SignalState.LOCKED_GOOD || m.state == SignalState.MEASURING)) {
            lastBeatTsNs = m.beatTimestampNs
            heartPreview.triggerBeat()
            if (hapticEnabled && !m.bpmStale && sessionActive) {
                getVibrator()?.let { if (it.hasVibrator()) it.vibrate(VibrationEffect.createOneShot(14, 70)) }
            }
        }

        qualityValue.text = if (m.state == SignalState.NO_FINGER) "--" else "${m.qualityPct}%"
        qualityValue.setTextColor(
            when {
                m.qualityPct >= 60 -> 0xFF18D48F.toInt()
                m.qualityPct >= 35 -> 0xFFF5B041.toInt()
                else -> 0xFF8B98AD.toInt()
            }
        )
        samplesValue.text = if (sessionActive) "$sampleCountSnap" else String.format(Locale.US, "%.1f%%", m.piPct)
        fpsValue.text = String.format(Locale.US, "%.0f fps", m.fpsMeasured)

        waveformView.updateData(m.waveform, m.peakIndices, m.state == SignalState.LOCKED_GOOD || m.state == SignalState.MEASURING)

        fftRrValue.text = when {
            m.fftBpm != null && m.rrBpm != null -> String.format(Locale.US, "%.0f / %.0f", m.fftBpm, m.rrBpm)
            m.fftBpm != null -> String.format(Locale.US, "%.0f / --", m.fftBpm)
            else -> "-- / --"
        }
        activeChValue.text = m.activeChannelLabel
        spectrumView.updateData(m.spectrumBpm, m.spectrumMag, m.fftBpm, m.state == SignalState.LOCKED_GOOD || m.state == SignalState.MEASURING)

        val lockTag = if (m.manualLocked) "LOCKED" else "CAL"
        val torchTag = if (cameraEngine.isTorchCurrentlyOn) "LED:ON" else "LED:OFF"
        val rmssdStr = m.rmssdMs?.let { String.format(Locale.US, "%.0fms", it) } ?: "--"
        val rrStr = m.lastRrMs?.let { String.format(Locale.US, "%.0fms", it) } ?: "--"
        val snrStr = if (m.snrDb > -14f) String.format(Locale.US, "%.1fdB", m.snrDb) else "--"
        telemetryText.text = String.format(
            Locale.US,
            "%s | %s | Exp %.1fms | ISO %d | SNR %s\nR %.0f · G %.0f · B %.0f | Clip %.1f%% | RR %s | RMSSD %s",
            lockTag, torchTag, m.exposureMs, m.iso, snrStr,
            m.rMean, m.gMean, m.bMean, m.clipPct,
            rrStr, rmssdStr
        )

        if (sessionActive) {
            primarySessionBtn.text = if (sampleCountSnap >= 28) {
                "סיים וחשב (${String.format(Locale.US, "%.0f/%.0fש׳", cleanSecSnap, SESSION_CLEAN_TARGET_SEC)})"
            } else {
                "מודד... (${String.format(Locale.US, "%.0f/%.0fש׳", cleanSecSnap, SESSION_CLEAN_TARGET_SEC)})"
            }
        }
    }

    private fun renderResultCard(result: SavedSession?) {
        if (result == null) {
            resultCard.visibility = View.GONE
            liveCard.visibility = View.VISIBLE
            return
        }
        liveCard.visibility = View.GONE
        resultCard.visibility = View.VISIBLE

        resConsistencyBadge.text = result.consistency.label
        resConsistencyBadge.setTextColor(result.consistency.colorHex)
        resConsistencyBadge.background = pillBg(0xFF101722.toInt(), (result.consistency.colorHex and 0x00FFFFFF) or 0x66000000)

        val eval = InsightsEngine.evaluateAgainstProfile(result, profile, sessions)
        if (eval != null) {
            resProfileBadge.visibility = View.VISIBLE
            resProfileBadge.text = eval.verdict.label
            resProfileBadge.setTextColor(eval.verdict.colorHex)
            resProfileBadge.background = pillBg(0xFF101722.toInt(), (eval.verdict.colorHex and 0x00FFFFFF) or 0x55000000)
        } else {
            resProfileBadge.visibility = View.GONE
        }

        if (result.avgBpm != null && result.lowAvgBpm != null && result.highAvgBpm != null) {
            resFinalBpm.text = String.format(Locale.US, "%.1f", result.avgBpm)
            resFinalBpm.setTextColor(result.consistency.colorHex)
            resFinalSub.text = "המספר הסופי · ${result.dayPart.label} · ${result.activity.shortLabel}"
            resLowAvg.text = String.format(Locale.US, "%.1f", result.lowAvgBpm)
            resNormAvg.text = String.format(Locale.US, "%.1f", result.avgBpm)
            resHighAvg.text = String.format(Locale.US, "%.1f", result.highAvgBpm)
        } else {
            resFinalBpm.text = "--"
            resFinalBpm.setTextColor(0xFFFF5C77.toInt())
            resFinalSub.text = "אין מספר סופי — חסרה עקביות"
            resLowAvg.text = "--"
            resNormAvg.text = "--"
            resHighAvg.text = "--"
        }

        val evalLine = eval?.detail?.let { "\n$it" } ?: ""
        val refPart = if (result.refBpm != null && result.avgBpm != null) {
            String.format(Locale.US, " · Δ ייחוס (%.0f): %+.1f", result.refBpm, result.avgBpm - result.refBpm)
        } else ""
        resDetails.text = "${result.consistencyReason}\nSNR ${String.format(Locale.US, "%.1f", result.snrDb)} dB · N=${result.sampleCount} · L${result.lensId}${refPart}$evalLine"
    }

    private fun showSessionDetails(s: SavedSession) {
        if (isFinishing || isDestroyed) return
        val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.US)
        val eval = InsightsEngine.evaluateAgainstProfile(s, profile, sessions)
        val body = buildString {
            appendLine("תאריך: ${fmt.format(Date(s.timestampMs))} (${s.dayPart.label})")
            appendLine("מצב פעילות: ${s.activity.label}")
            appendLine("עקביות: ${s.consistency.label}")
            appendLine("סיבה: ${s.consistencyReason}")
            if (eval != null) appendLine("הערכה מול פרופיל: ${eval.verdict.label} — ${eval.detail}")
            appendLine()
            if (s.avgBpm != null && s.lowAvgBpm != null && s.highAvgBpm != null) {
                appendLine(String.format(Locale.US, "ממוצע נמוך (25%%): %.1f BPM", s.lowAvgBpm))
                appendLine(String.format(Locale.US, "ממוצע רגיל (סופי): %.1f BPM", s.avgBpm))
                appendLine(String.format(Locale.US, "ממוצע גבוה (25%%): %.1f BPM", s.highAvgBpm))
                appendLine(String.format(Locale.US, "פיזור: %.1f BPM · SD: ±%.1f BPM", s.spreadBpm, s.stdBpm))
            }
            appendLine()
            if (s.lensId == "MAN") {
                appendLine(String.format(Locale.US, "שיטה: ספירה ידנית (30 שנ׳: %d לחיצות × 2)", s.sampleCount))
                appendLine(String.format(Locale.US, "תוצאה: %.0f BPM · קצב לחיצות SD ±%.1f", s.avgBpm ?: 0f, s.stdBpm))
            } else {
                appendLine(String.format(Locale.US, "עדשה: L%s · ערוץ: %s · %s", s.lensId, s.channel, if (s.manualLock) "ידני" else "AE"))
                appendLine(String.format(Locale.US, "SNR: %.1f dB · PI%%: %.2f%% · דוגמאות: %d", s.snrDb, s.piPct, s.sampleCount))
                s.rmssdMs?.let { appendLine(String.format(Locale.US, "HRV (RMSSD משוער): %.0f ms", it)) }
                s.csvFileName?.let { appendLine("\nקובץ CSV: $it") }
            }
        }
        val toggleLabel = if (s.activity == ActivityContext.REST) "סמן כאחרי פעילות" else "סמן כללא פעילות"
        val tagsLine = if (s.tags.isNotEmpty()) "\nתגיות: ${s.tags.joinToString(", ") { it.label }}" else ""
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("פרטי סשן")
            .setMessage((body.trim() + tagsLine))
            .setPositiveButton("תגיות") { _, _ -> promptEditTags(s) }
            .setNeutralButton(toggleLabel) { _, _ ->
                val idx = sessions.indexOfFirst { it.id == s.id }
                if (idx >= 0) {
                    val nextAct = if (s.activity == ActivityContext.REST) ActivityContext.POST_ACTIVITY else ActivityContext.REST
                    sessions[idx] = s.copy(activity = nextAct)
                    saveSessions()
                    refreshHistoryUi()
                    refreshInsightsTab()
                    refreshProfileTab()
                }
            }
            .setNegativeButton("מחק") { _, _ ->
                sessions.removeAll { it.id == s.id }
                saveSessions()
                refreshHistoryUi()
                refreshInsightsTab()
                refreshProfileTab()
            }
            .show()
    }

    private fun promptEditTags(s: SavedSession) {
        val allTags = ContextTag.values()
        val labels = allTags.map { it.label }.toTypedArray()
        val checked = BooleanArray(allTags.size) { allTags[it] in s.tags }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("עריכת תגיות הקשר")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("שמור") { _, _ ->
                val newTags = allTags.indices.filter { checked[it] }.map { allTags[it] }.toSet()
                val idx = sessions.indexOfFirst { it.id == s.id }
                if (idx >= 0) {
                    sessions[idx] = s.copy(tags = newTags)
                    saveSessions()
                    refreshHistoryUi()
                    refreshInsightsTab()
                }
            }
            .setNegativeButton("ביטול", null)
            .show()
    }

    private fun shareExportReport() {
        if (sessions.isEmpty()) {
            Toast.makeText(this, "אין סשנים לייצוא עדיין", Toast.LENGTH_SHORT).show()
            return
        }
        val report = InsightsEngine.buildShareReport(profile, sessions, insightsIncludePartial)
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(android.content.Intent.EXTRA_SUBJECT, "PulseLab — דוח מעקב דופק")
            putExtra(android.content.Intent.EXTRA_TEXT, report)
        }
        startActivity(android.content.Intent.createChooser(intent, "שיתוף דוח דופק"))
    }

    private fun promptClearHistory() {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("מחיקת היסטוריה")
            .setMessage("למחוק את כל ${sessions.size} הסשנים השמורים?")
            .setPositiveButton("מחק הכל") { _, _ ->
                sessions.clear()
                saveSessions()
                refreshHistoryUi()
                refreshInsightsTab()
                refreshProfileTab()
            }
            .setNegativeButton("ביטול", null)
            .show()
    }

    private fun showGuideDialog() {
        if (isFinishing || isDestroyed) return
        val text = """
            PulseLab v$appVersionName (Xiaomi 15T Pro · klimt)

            איך מודדים נכון (3 שלבים)
            1. בחר "ללא פעילות" או "אחרי פעילות", והנח אצבע בעדינות על העדשה (L3 ★ הכי קרובה לפלאש) כך שתכסה גם את העדשה וגם את הפלאש.
            2. במצב פלאש "אוטומטי" האור נדלק לבד עם כיסוי האצבע או תחילת סשן, ונכבה מיד בסיום סשן או 3 שנ׳ אחרי הרמת האצבע.
            3. החזק יציב 20 שניות נטו של אות נקי לקבלת המספר הסופי.

            לשוניות האפליקציה
            • מדידה: הלב החי, הגל, בחירת עדשה/פלאש והרצת סשן.
            • ידני: ספירת דופק ידנית עם טיימר 30 שנ׳ (×2) להשוואה אמיתית מול המצלמה.
            • תובנות: ממוצע נמוך / רגיל / גבוה על כל ההיסטוריה, לפי בוקר / צהריים / ערב / לילה, ופיצול לללא פעילות מול אחרי פעילות.
            • היסטוריה: כל הסשנים (לחץ לפרטים מלאים, שינוי תגית פעילות או מחיקה).
            • פרופיל: גיל, מין, רמת כושר ודופק מנוחה אישי — לחישוב טווח תקין וזיהוי חריגות.

            מילון קצר
            • BPM: פעימות לדקה (דופק).
            • ממוצע נמוך / רגיל / גבוה: רבעון תחתון 25% / ממוצע קטום 80% (המספר הסופי) / רבעון עליון 25%.
            • עקביות (SD / פיזור): כשמופיע "עקבי — אמין", הפיזור קטן והאות חזק.
            • ערוץ צבע / AUTO: כל צבע מגיב מעט אחרת לזרימת הדם. אדום (R) הכי יציב; AUTO בוחר לבד את הכי נקי.
            • ידני מול AE: AE משנה בהירות לבד ומעוות את הגל; ידני נועל בהירות קבועה כך שרק הדופק מזיז את הגל.
            • SNR (dB): איכות האות מעל רעש. מעל 6 טוב; מעל 12 מעולה.
            • PI%: עוצמת גל הדופק ביחס לאור הכללי.
            • ● REC: מקליט אוטומטית CSV בכל פעם שהאצבע על העדשה.

            חשוב: זו לא אפליקציה רפואית.
        """.trimIndent()
        val msgView = TextView(this).apply {
            this.text = text
            textSize = 12.2f
            setTextColor(0xFFDCE4F0.toInt())
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(18), dp(10), dp(18), dp(10))
        }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("מדריך PulseLab")
            .setView(ScrollView(this).apply { addView(msgView) })
            .setPositiveButton("סגור", null)
            .show()
    }

    // ---- Build UI ----
    private fun buildUi(): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF06080D.toInt())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setOnApplyWindowInsetsListener { v, insets ->
                    val sys = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                    v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
                    insets
                }
            }
        }

        // Fixed top header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(4))
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleRow.addView(android.widget.ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply {
                marginEnd = dp(8)
                gravity = Gravity.CENTER_VERTICAL
            }
        })
        titleRow.addView(TextView(this).apply {
            text = "PulseLab"
            textSize = 19f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFEEF2F7.toInt())
        })
        hwBadge = TextView(this).apply {
            text = "v$appVersionName · ${Build.DEVICE} · L3"
            textSize = 10.5f
            typeface = monoTypeface
            setTextColor(0xFF6B7B94.toInt())
            textDirection = View.TEXT_DIRECTION_LTR
            setPadding(dp(7), 0, dp(4), dp(2))
            maxLines = 1
        }
        recBadge = TextView(this).apply {
            text = "● REC"
            textSize = 10f
            typeface = monoTypeface
            setTextColor(0xFFFF4D6D.toInt())
            textDirection = View.TEXT_DIRECTION_LTR
            setPadding(dp(3), 0, dp(3), dp(2))
            visibility = View.GONE
        }
        titleRow.addView(hwBadge)
        titleRow.addView(recBadge)

        val guideBtn = TextView(this).apply {
            text = "הנחיות"
            textSize = 11f
            setTextColor(0xFF38BDF8.toInt())
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = pillBg(0xFF0E131D.toInt(), 0x5538BDF8)
            setOnClickListener { showGuideDialog() }
        }
        header.addView(titleRow)
        header.addView(guideBtn)
        outer.addView(header)

        // Clean 4-tab bar
        tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(2), dp(12), dp(6))
        }
        outer.addView(tabRow)

        // Scrollable tab content area
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            isFillViewport = true
        }
        val contentWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(2), dp(12), dp(20))
        }

        measureTabView = buildMeasureTab()
        manualTabView = buildManualTab()
        insightsTabView = buildInsightsTab()
        historyTabView = buildHistoryTab()
        profileTabView = buildProfileTab()

        contentWrap.addView(measureTabView)
        contentWrap.addView(manualTabView)
        contentWrap.addView(insightsTabView)
        contentWrap.addView(historyTabView)
        contentWrap.addView(profileTabView)

        scroll.addView(contentWrap)
        outer.addView(scroll)
        return outer
    }

    private fun buildMeasureTab(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Completed Session Final Result Card
        resultCard = cardContainer().apply {
            setPadding(dp(14), dp(13), dp(14), dp(13))
            visibility = View.GONE
        }
        val badgeWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        resConsistencyBadge = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        resProfileBadge = TextView(this).apply {
            textSize = 11f
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        badgeWrap.addView(resConsistencyBadge)
        badgeWrap.addView(resProfileBadge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
        })
        resultCard.addView(badgeWrap)

        resFinalBpm = TextView(this).apply {
            text = "--"
            textSize = 54f
            typeface = monoTypeface
            gravity = Gravity.CENTER
            textDirection = View.TEXT_DIRECTION_LTR
            includeFontPadding = false
            setPadding(0, dp(6), 0, dp(2))
        }
        resultCard.addView(resFinalBpm)

        resFinalSub = TextView(this).apply {
            text = "המספר הסופי"
            textSize = 12f
            setTextColor(0xFF94A3B8.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(9))
        }
        resultCard.addView(resFinalSub)

        val avgRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        resLowAvg = addMiniMetric(avgRow, "ממוצע נמוך", "--", isLast = false, big = true)
        resNormAvg = addMiniMetric(avgRow, "ממוצע רגיל", "--", isLast = false, big = true)
        resHighAvg = addMiniMetric(avgRow, "ממוצע גבוה", "--", isLast = true, big = true)
        resultCard.addView(avgRow)

        resDetails = TextView(this).apply {
            textSize = 11.5f
            setTextColor(0xFF94A3B8.toInt())
            setPadding(0, dp(8), 0, dp(9))
            setLineSpacing(dp(2).toFloat(), 1f)
            gravity = Gravity.CENTER
        }
        resultCard.addView(resDetails)

        resultCard.addView(actionButton("סשן חדש") { startSession() }.apply {
            setTextColor(0xFF06080D.toInt())
            background = pillBg(0xFF18D48F.toInt(), 0xFF18D48F.toInt(), radius = 10f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            textSize = 13.5f
        })
        col.addView(resultCard, cardParams(4))

        // Live Session Card
        liveCard = cardContainer().apply { setPadding(dp(14), dp(11), dp(14), dp(11)) }
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        stateDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(7) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(SignalState.IDLE.colorHex)
            }
        }
        stateLine = TextView(this).apply {
            text = "מוכן לסשן חדש"
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(SignalState.IDLE.colorHex)
            maxLines = 1
        }
        statusRow.addView(stateDot)
        statusRow.addView(stateLine)
        liveCard.addView(statusRow)

        val bpmTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, dp(2))
        }
        val bpmLeft = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            textDirection = View.TEXT_DIRECTION_LTR
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        bpmText = TextView(this).apply {
            text = "--"
            textSize = 50f
            typeface = monoTypeface
            setTextColor(0xFF4A5568.toInt())
            includeFontPadding = false
            textDirection = View.TEXT_DIRECTION_LTR
        }
        bpmLeft.addView(bpmText)
        bpmLeft.addView(TextView(this).apply {
            text = "BPM"
            textSize = 13f
            typeface = monoTypeface
            setTextColor(0xFF6B7B94.toInt())
            setPadding(dp(7), 0, dp(7), dp(10))
            textDirection = View.TEXT_DIRECTION_LTR
        })
        heartPreview = HeartPreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(92), dp(84))
            setOnClickListener { showGuideDialog() }
        }
        bpmTop.addView(bpmLeft)
        bpmTop.addView(heartPreview)
        liveCard.addView(bpmTop)

        statusDetailText = TextView(this).apply {
            text = "כסה את העדשה או לחץ \"התחל סשן\""
            textSize = 11.5f
            setTextColor(0xFF94A3B8.toInt())
            setPadding(0, dp(2), 0, dp(6))
            maxLines = 2
        }
        liveCard.addView(statusDetailText)

        progressTrack = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(5)).apply {
                bottomMargin = dp(8)
            }
            background = pillBg(0xFF172030.toInt(), 0x00000000, radius = 4f)
        }
        progressFill = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
            background = pillBg(0xFF38BDF8.toInt(), 0x00000000, radius = 4f)
        }
        progressTrack.addView(progressFill)
        liveCard.addView(progressTrack)

        val metricsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        qualityValue = addMiniMetric(metricsRow, "איכות אות", "--", isLast = false)
        samplesValue = addMiniMetric(metricsRow, "PI% / דוגמאות", "--", isLast = false)
        fpsValue = addMiniMetric(metricsRow, "קצב", "--", isLast = true)
        liveCard.addView(metricsRow)
        col.addView(liveCard, cardParams(4))

        // Live Waveform
        val waveCard = cardContainer().apply { setPadding(dp(10), dp(8), dp(10), dp(8)) }
        waveCard.addView(sectionLabel("גל דופק חי (נקודה אדומה = פעימה)"))
        waveformView = WaveformView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(116))
        }
        waveCard.addView(waveformView)
        col.addView(waveCard, cardParams(8))

        // Primary Controls Card
        val ctrlCard = cardContainer().apply { setPadding(dp(10), dp(9), dp(10), dp(9)) }
        activityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6))
        }
        ctrlCard.addView(activityRow)

        tagRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(7))
        }
        ctrlCard.addView(tagRow)

        lensRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(7))
        }
        ctrlCard.addView(lensRow)

        val flashWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        flashWrap.addView(TextView(this).apply {
            text = "פלאש:"
            textSize = 11.5f
            setTextColor(0xFF8B98AD.toInt())
            setPaddingRelative(0, 0, dp(8), 0)
        })
        flashRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        flashWrap.addView(flashRow)
        ctrlCard.addView(flashWrap)

        val actRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        primarySessionBtn = actionButton("התחל סשן (20ש׳)") {
            val countSnap = synchronized(sessionLock) { sessionBpmSamples.size }
            if (!sessionActive) {
                startSession()
            } else if (countSnap >= 28) {
                finishSessionAndSummarize()
            } else {
                Toast.makeText(this, "צריך עוד מעט אות נקי ($countSnap/28)", Toast.LENGTH_SHORT).show()
            }
        }
        cancelSessionBtn = actionButton("בטל") { cancelSession() }
        advancedToggleBtn = actionButton("מתקדם ▾") {
            showAdvanced = !showAdvanced
            advancedContainer.visibility = if (showAdvanced) View.VISIBLE else View.GONE
            refreshControlButtons()
        }
        actRow.addView(primarySessionBtn, btnParams(1.55f, 6))
        actRow.addView(cancelSessionBtn, btnParams(0.6f, 6))
        actRow.addView(advancedToggleBtn, btnParams(0.8f, 0))
        ctrlCard.addView(actRow)
        col.addView(ctrlCard, cardParams(8))

        // Collapsible Advanced Lab Panel
        advancedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val specCard = cardContainer().apply { setPadding(dp(10), dp(9), dp(10), dp(9)) }
        specCard.addView(sectionLabel("ספקטרום FFT (47–201 BPM)"))
        spectrumView = SpectrumView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(82))
        }
        specCard.addView(spectrumView)
        val advTiles = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        fftRrValue = addMiniMetric(advTiles, "FFT / RR", "-- / --", isLast = false)
        activeChValue = addMiniMetric(advTiles, "ערוץ פעיל", "AUTO", isLast = true)
        specCard.addView(advTiles)
        advancedContainer.addView(specCard, cardParams(8))

        val tuneCard = cardContainer().apply { setPadding(dp(10), dp(10), dp(10), dp(10)) }
        tuneCard.addView(sectionLabel("ערוץ צבע (מומלץ: AUTO)"))
        channelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(8))
        }
        tuneCard.addView(channelRow)

        val advRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6))
        }
        modeToggleBtn = actionButton("מצב: ידני") {
            if (sessionActive) {
                cancelSession(silent = true)
                Toast.makeText(this, "הסשן אופס עקב שינוי מצב חשיפה", Toast.LENGTH_SHORT).show()
            }
            cameraEngine.setManualMode(!cameraEngine.manualModeEnabled)
            processor.reset()
            refreshControlButtons()
        }
        recalibBtn = actionButton("כייל חשיפה") {
            cameraEngine.triggerRecalibrate()
            processor.reset()
        }
        pauseBtn = actionButton("השהה") {
            isPaused = !isPaused
            if (isPaused) {
                if (sessionActive) cancelSession(silent = true)
                cameraEngine.stop()
            } else startActiveLens()
            refreshControlButtons()
        }
        hapticBtn = actionButton("רטט: פעיל") {
            hapticEnabled = !hapticEnabled
            refreshControlButtons()
        }
        advRow1.addView(modeToggleBtn, btnParams(1f, 5))
        advRow1.addView(recalibBtn, btnParams(1f, 5))
        advRow1.addView(pauseBtn, btnParams(0.8f, 5))
        advRow1.addView(hapticBtn, btnParams(0.95f, 0))
        tuneCard.addView(advRow1)
        advancedContainer.addView(tuneCard, cardParams(8))

        val teleCard = cardContainer().apply { setPadding(dp(10), dp(8), dp(10), dp(8)) }
        teleCard.addView(sectionLabel("טלמטריית חיישן"))
        telemetryText = TextView(this).apply {
            text = "CAL | Exp -- | ISO --"
            textSize = 11f
            typeface = monoTypeface
            setTextColor(0xFFBAC7DA.toInt())
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.START
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        teleCard.addView(telemetryText)
        advancedContainer.addView(teleCard, cardParams(8))

        col.addView(advancedContainer)
        return col
    }

    private fun buildManualTab(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val topCard = cardContainer().apply { setPadding(dp(14), dp(12), dp(14), dp(12)) }
        topCard.addView(sectionLabel("ספירה ידנית — 30 שניות × 2 (בסיס אמת לדיאגנוסטיקה)"))

        manualActivityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(6))
        }
        topCard.addView(manualActivityRow)

        manualTagRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        topCard.addView(manualTagRow)

        manualStatusText = TextView(this).apply {
            text = "הנח אצבע על פרק כף היד/צוואר — לחיצה ראשונה תפעיל טיימר 30 שנ׳"
            textSize = 11.5f
            setTextColor(0xFF94A3B8.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }
        topCard.addView(manualStatusText)

        val statsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        manualTimerText = addMiniMetric(statsRow, "נותרו (שנ׳)", "30.0", isLast = false, big = true)
        manualCountText = addMiniMetric(statsRow, "לחיצות (count)", "0", isLast = false, big = true)
        manualLiveBpmText = addMiniMetric(statsRow, "הערכה חיה", "--", isLast = true, big = true)
        topCard.addView(statsRow)

        manualProgressTrack = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)).apply {
                topMargin = dp(10)
            }
            background = pillBg(0xFF172030.toInt(), 0x00000000, radius = 4f)
        }
        manualProgressFill = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
            background = pillBg(0xFFFF4D6D.toInt(), 0x00000000, radius = 4f)
        }
        manualProgressTrack.addView(manualProgressFill)
        topCard.addView(manualProgressTrack)

        // Large tactile tap pad
        val padWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(14))
        }
        manualTapPad = TextView(this).apply {
            text = "לחץ בכל פעימה\n\n0"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFEEF2F7.toInt())
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(196), dp(196))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF1D1320.toInt())
                setStroke(dp(3), 0xFFFF4D6D.toInt())
            }
            setOnClickListener { handleManualTap() }
        }
        padWrap.addView(manualTapPad)
        topCard.addView(padWrap)

        // Result box (shown after 30s completes)
        manualResultBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = pillBg(0xFF121A26.toInt(), 0x6618D48F, radius = 10f)
            visibility = View.GONE
        }
        manualResultText = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFEEF2F7.toInt())
            gravity = Gravity.CENTER
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        manualResultBox.addView(manualResultText)

        manualSaveRefBtn = actionButton("שמור כדופק ייחוס (ל-Δ מול המצלמה)") {
            val res = manualLastResult?.avgBpm ?: return@actionButton
            profile = profile.copy(referenceBpm = res)
            saveProfile()
            refBpmInput.setText(res.toInt().toString())
            refreshProfileTab()
            Toast.makeText(this@MainActivity, String.format(Locale.US, "ייחוס עודכן ל-%.0f BPM", res), Toast.LENGTH_SHORT).show()
        }.apply {
            setTextColor(0xFF06080D.toInt())
            background = pillBg(0xFF18D48F.toInt(), 0xFF18D48F.toInt(), radius = 9f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        manualResultBox.addView(manualSaveRefBtn)
        topCard.addView(manualResultBox)

        // Reset button
        manualResetBtn = actionButton("אפס ספירה") {
            resetManualTapSession()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        }
        topCard.addView(manualResetBtn)

        col.addView(topCard, cardParams(4))

        col.addView(cardContainer().apply {
            setPadding(dp(12), dp(9), dp(12), dp(9))
            addView(TextView(this@MainActivity).apply {
                text = "טיפ: הפלאש והמצלמה כבויים אוטומטית בלשונית זו. אחרי 30 שניות תקבל את התוצאה (count × 2) והשוואה אוטומטית למדידת המצלמה האחרונה שלך."
                textSize = 11f
                setTextColor(0xFF8B98AD.toInt())
                setLineSpacing(dp(2).toFloat(), 1f)
            })
        }, cardParams(8))

        return col
    }

    private fun refreshManualActivityChips() {
        manualActivityRow.removeAllViews()
        val acts = listOf(ActivityContext.REST, ActivityContext.POST_ACTIVITY)
        acts.forEachIndexed { idx, act ->
            val sel = act == selectedActivity
            val accent = if (act == ActivityContext.REST) 0xFF18D48F.toInt() else 0xFF38BDF8.toInt()
            val chip = TextView(this).apply {
                text = act.label
                textSize = 11.5f
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(6), dp(6), dp(6))
                setTextColor(if (sel) 0xFF06080D.toInt() else 0xFFCBD5E1.toInt())
                background = pillBg(if (sel) accent else 0xFF151C28.toInt(), if (sel) accent else 0xFF283448.toInt(), radius = 8f)
                setOnClickListener {
                    selectedActivity = act
                    refreshActivityChips()
                    refreshManualActivityChips()
                }
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (idx == 0) lp.marginEnd = dp(6)
            manualActivityRow.addView(chip, lp)
        }
    }

    private fun handleManualTap() {
        val now = SystemClock.elapsedRealtime()
        if (!manualRunning) {
            if (manualResultBox.visibility == View.VISIBLE) {
                // Ignore accidental extra tap right as the 30s timer hits 0.0s
                if (now - manualFinishedAtMs < 1500L) return
                resetManualTapSession()
            }
            manualRunning = true
            manualStartMs = now
            manualTapTimestampsMs.clear()
            manualStatusText.text = "סופר 30 שניות — המשך ללחוץ בקצב הפעימות"
            manualStatusText.setTextColor(0xFF18D48F.toInt())
            manualHandler.removeCallbacks(manualTickRunnable)
            manualHandler.post(manualTickRunnable)
        }

        manualTapTimestampsMs.add(now)
        val count = manualTapTimestampsMs.size
        manualCountText.text = count.toString()
        manualTapPad.text = "לחץ בכל פעימה\n\n$count"

        // Gentle tactile pulse + animation on each tap
        if (hapticEnabled) {
            getVibrator()?.let { if (it.hasVibrator()) it.vibrate(VibrationEffect.createOneShot(18, 95)) }
        }
        manualTapPad.animate().cancel()
        manualTapPad.scaleX = 0.94f
        manualTapPad.scaleY = 0.94f
        manualTapPad.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()

        // Live tap-to-tap median BPM preview after 4 taps
        if (count >= 4) {
            val intervals = (1 until count).map { manualTapTimestampsMs[it] - manualTapTimestampsMs[it - 1] }
                .filter { it in 280L..1600L }
                .sorted()
            if (intervals.isNotEmpty()) {
                val medMs = intervals[intervals.size / 2].toFloat()
                manualLiveBpmText.text = String.format(Locale.US, "%.0f", 60_000f / medMs)
            }
        }
    }

    private fun finishManualTapSession() {
        manualRunning = false
        manualFinishedAtMs = SystemClock.elapsedRealtime()
        manualHandler.removeCallbacks(manualTickRunnable)
        val count = manualTapTimestampsMs.size
        val finalBpm = (count * 2).toFloat()

        // Compute tap rhythm SD for diagnostic insight
        val intervals = (1 until count).map { (manualTapTimestampsMs[it] - manualTapTimestampsMs[it - 1]).toDouble() }
            .filter { it in 280.0..1600.0 }
        var stdBpm = 0f
        var spreadBpm = 0f
        if (intervals.size >= 3) {
            val bpms = intervals.map { 60_000.0 / it }.sorted()
            val mean = bpms.average()
            stdBpm = kotlin.math.sqrt(bpms.sumOf { (it - mean) * (it - mean) } / bpms.size).toFloat()
            spreadBpm = (bpms.last() - bpms.first()).toFloat()
        }

        val cons = when {
            count >= 18 -> ConsistencyLevel.CONSISTENT
            count >= 10 -> ConsistencyLevel.PARTIAL
            else -> ConsistencyLevel.INCONSISTENT
        }
        val reason = "ספירה ידנית 30 שנ׳ ($count × 2 = ${count * 2})"

        val saved = SavedSession(
            timestampMs = System.currentTimeMillis(),
            durationSec = 30,
            cleanSec = 30f,
            sampleCount = count,
            lensId = "MAN",
            channel = "TAP_30S",
            manualLock = true,
            consistency = cons,
            consistencyReason = reason,
            avgBpm = if (cons != ConsistencyLevel.INCONSISTENT) finalBpm else null,
            lowAvgBpm = if (cons != ConsistencyLevel.INCONSISTENT) finalBpm else null,
            highAvgBpm = if (cons != ConsistencyLevel.INCONSISTENT) finalBpm else null,
            stdBpm = stdBpm,
            spreadBpm = spreadBpm,
            snrDb = 30f,
            piPct = 0f,
            rmssdMs = null,
            refBpm = null,
            csvFileName = null,
            activity = selectedActivity,
            tags = selectedTags.toSet()
        )
        manualLastResult = saved
        if (cons != ConsistencyLevel.INCONSISTENT) {
            sessions.add(0, saved)
            if (sessions.size > MAX_HISTORY) sessions.removeAt(sessions.lastIndex)
            saveSessions()
            refreshHistoryUi()
            refreshInsightsTab()
            refreshProfileTab()
        }

        // Compare directly against most recent consistent camera PPG reading!
        val lastCam = sessions.firstOrNull {
            it.lensId != "MAN" && it.avgBpm != null && it.consistency != ConsistencyLevel.INCONSISTENT
        }
        val compareLine = if (lastCam?.avgBpm != null && cons != ConsistencyLevel.INCONSISTENT) {
            val delta = lastCam.avgBpm - finalBpm
            String.format(Locale.US, "\nהשוואה למצלמה האחרונה (L%s: %.1f): Δ %+.1f BPM", lastCam.lensId, lastCam.avgBpm, delta)
        } else ""

        manualTimerText.text = "0.0"
        manualProgressFill.layoutParams = manualProgressFill.layoutParams.apply { width = manualProgressTrack.width }
        manualStatusText.text = if (cons != ConsistencyLevel.INCONSISTENT) "הסתיים! נשמר להיסטוריה" else "מעט מדי לחיצות — נסה שוב"
        manualStatusText.setTextColor(cons.colorHex)
        manualResultText.text = if (cons != ConsistencyLevel.INCONSISTENT) {
            String.format(Locale.US, "%d × 2 = %.0f BPM\nקצב לחיצות: SD ±%.1f BPM%s", count, finalBpm, stdBpm, compareLine)
        } else {
            "נספרו רק $count לחיצות — לחץ \"אפס ספירה\" ונסה שוב"
        }
        manualResultBox.visibility = View.VISIBLE
        manualSaveRefBtn.visibility = if (cons != ConsistencyLevel.INCONSISTENT) View.VISIBLE else View.GONE

        if (hapticEnabled) {
            getVibrator()?.let { if (it.hasVibrator()) it.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 50, 60, 80), -1)) }
        }
    }

    private fun resetManualTapSession() {
        manualRunning = false
        manualHandler.removeCallbacks(manualTickRunnable)
        manualTapTimestampsMs.clear()
        manualLastResult = null
        manualTimerText.text = "30.0"
        manualCountText.text = "0"
        manualLiveBpmText.text = "--"
        manualTapPad.text = "לחץ בכל פעימה\n\n0"
        manualStatusText.text = "הנח אצבע על פרק כף היד/צוואר — לחיצה ראשונה תפעיל טיימר 30 שנ׳"
        manualStatusText.setTextColor(0xFF94A3B8.toInt())
        manualResultBox.visibility = View.GONE
        manualProgressFill.layoutParams = manualProgressFill.layoutParams.apply { width = 0 }
    }

    private fun buildInsightsTab(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        insightsFilterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(4))
        }
        col.addView(insightsFilterRow)
        insightsContent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(insightsContent)
        return col
    }

    private fun buildHistoryTab(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        historyFilterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(6))
        }
        col.addView(historyFilterRow)

        val histCard = cardContainer().apply { setPadding(dp(10), dp(10), dp(10), dp(10)) }
        val histHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
        }
        historyTitle = TextView(this).apply {
            text = "היסטוריית סשנים"
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFCBD5E1.toInt())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        exportHistoryBtn = TextView(this).apply {
            text = "ייצוא דוח"
            textSize = 11f
            setTextColor(0xFF38BDF8.toInt())
            setPadding(dp(8), dp(2), dp(8), dp(2))
            setOnClickListener { shareExportReport() }
        }
        clearHistoryBtn = TextView(this).apply {
            text = "נקה הכל"
            textSize = 11f
            setTextColor(0xFF6B7B94.toInt())
            setPadding(dp(8), dp(2), dp(8), dp(2))
            setOnClickListener { promptClearHistory() }
        }
        histHeader.addView(historyTitle)
        histHeader.addView(exportHistoryBtn)
        histHeader.addView(clearHistoryBtn)
        histCard.addView(histHeader)

        historyContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        histCard.addView(historyContainer)
        col.addView(histCard, cardParams(4))
        return col
    }

    private fun buildProfileTab(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val formCard = cardContainer().apply { setPadding(dp(14), dp(12), dp(14), dp(12)) }
        formCard.addView(sectionLabel("פרופיל אישי (לחישוב טווח תקין וחריגות)"))

        ageInput = labeledNumberInput(formCard, "גיל (שנים)", "למשל 35", profile.age?.toString() ?: "")
        formCard.addView(sectionLabel("מין (אופציונלי)").apply { setPadding(0, dp(8), 0, dp(4)) })
        sexRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        formCard.addView(sexRow)

        formCard.addView(sectionLabel("רמת כושר").apply { setPadding(0, dp(8), 0, dp(4)) })
        fitnessRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        formCard.addView(fitnessRow)

        manualRestInput = labeledNumberInput(formCard, "דופק מנוחה אישי ידוע (אופציונלי)", "ריק = חישוב אוטומטי מהסשנים שלך", profile.manualRestingBpm?.toInt()?.toString() ?: "")
        refBpmInput = labeledNumberInput(formCard, "דופק ייחוס משעון/מד סטורציה (אופציונלי)", "למשל 68 (לחישוב Δ במדידה)", profile.referenceBpm?.toInt()?.toString() ?: "")

        formCard.addView(actionButton("שמור פרופיל") {
            val ageRaw = ageInput.text.toString().trim()
            val restRaw = manualRestInput.text.toString().trim()
            val refRaw = refBpmInput.text.toString().trim()
            val ageVal = if (ageRaw.isEmpty()) null else ageRaw.toIntOrNull()?.takeIf { it in 10..110 }
            val restVal = if (restRaw.isEmpty()) null else restRaw.toFloatOrNull()?.takeIf { it in 35f..140f }
            val refVal = if (refRaw.isEmpty()) null else refRaw.toFloatOrNull()?.takeIf { it in 35f..220f }

            val invalid = mutableListOf<String>()
            if (ageRaw.isNotEmpty() && ageVal == null) invalid.add("גיל (10–110)")
            if (restRaw.isNotEmpty() && restVal == null) invalid.add("דופק מנוחה (35–140)")
            if (refRaw.isNotEmpty() && refVal == null) invalid.add("ייחוס BPM (35–220)")
            if (invalid.isNotEmpty()) {
                Toast.makeText(this, "ערכים מחוץ לטווח: ${invalid.joinToString(", ")}", Toast.LENGTH_LONG).show()
                return@actionButton
            }

            profile = UserProfile(
                age = ageVal,
                sex = pendingSex,
                fitnessLevel = pendingFitness,
                manualRestingBpm = restVal,
                referenceBpm = refVal
            )
            saveProfile()
            refreshProfileTab()
            refreshInsightsTab()
            renderResultCard(lastResult)
            Toast.makeText(this, "הפרופיל נשמר", Toast.LENGTH_SHORT).show()
        }.apply {
            setTextColor(0xFF06080D.toInt())
            background = pillBg(0xFF18D48F.toInt(), 0xFF18D48F.toInt(), radius = 10f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        })
        col.addView(formCard, cardParams(4))

        val summaryCard = cardContainer().apply { setPadding(dp(14), dp(12), dp(14), dp(12)) }
        summaryCard.addView(sectionLabel("טווחי הייחוס האישיים שלך"))
        profileSummaryCard = TextView(this).apply {
            textSize = 12.5f
            setTextColor(0xFFDCE4F0.toInt())
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        summaryCard.addView(profileSummaryCard)
        col.addView(summaryCard, cardParams(8))

        val updateCard = cardContainer().apply { setPadding(dp(14), dp(12), dp(14), dp(12)) }
        updateCard.addView(sectionLabel("עדכוני אפליקציה (GitHub Releases)"))
        updateStatusText = TextView(this).apply {
            text = "גרסה מותקנת: v$appVersionName"
            textSize = 12.5f
            setTextColor(0xFFDCE4F0.toInt())
            setPadding(0, dp(2), 0, dp(8))
        }
        updateCard.addView(updateStatusText)

        val upTrackWrap = android.widget.FrameLayout(this).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)).apply {
                bottomMargin = dp(10)
            }
        }
        updateProgressTrack = View(this).apply {
            background = pillBg(0xFF1A2332.toInt(), 0xFF1A2332.toInt(), radius = 4f)
            layoutParams = android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        updateProgressFill = View(this).apply {
            background = pillBg(0xFF18D48F.toInt(), 0xFF18D48F.toInt(), radius = 4f)
            layoutParams = android.widget.FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        upTrackWrap.addView(updateProgressTrack)
        upTrackWrap.addView(updateProgressFill)
        updateCard.addView(upTrackWrap)

        val updateBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        updateActionBtn = actionButton("בדוק עדכונים") {
            val found = availableUpdate
            if (found != null) {
                startInAppUpdate(found, upTrackWrap)
            } else {
                runUpdateCheck(manual = true, progressWrap = upTrackWrap)
            }
        }.apply {
            textSize = 12.5f
            setTextColor(0xFF06080D.toInt())
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = pillBg(0xFF38BDF8.toInt(), 0xFF38BDF8.toInt(), radius = 10f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        updateBtnRow.addView(updateActionBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f).apply {
            marginEnd = dp(8)
        })
        autoUpdateChip = actionButton(autoUpdateLabel()) {
            autoUpdateCheck = !autoUpdateCheck
            getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_AUTO_UPDATE, autoUpdateCheck).apply()
            refreshAutoUpdateChip()
        }.apply {
            textSize = 11.5f
            setPadding(dp(8), dp(9), dp(8), dp(9))
        }
        updateBtnRow.addView(autoUpdateChip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        updateCard.addView(updateBtnRow)
        refreshAutoUpdateChip()
        col.addView(updateCard, cardParams(8))

        col.addView(TextView(this).apply {
            text = "PulseLab v$appVersionName · Xiaomi 15T Pro (klimt)"
            textSize = 11f
            typeface = monoTypeface
            setTextColor(0xFF5D6B82.toInt())
            gravity = Gravity.CENTER
            textDirection = View.TEXT_DIRECTION_LTR
            setPadding(0, dp(10), 0, dp(4))
        })
        return col
    }

    private fun labeledNumberInput(parent: LinearLayout, label: String, hint: String, value: String): EditText {
        parent.addView(sectionLabel(label).apply { setPadding(0, dp(8), 0, dp(3)) })
        return EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            this.hint = hint
            setText(value)
            setTextColor(0xFFEEF2F7.toInt())
            setHintTextColor(0xFF5D6B82.toInt())
            textSize = 13.5f
            setPadding(dp(11), dp(9), dp(11), dp(9))
            background = pillBg(0xFF121823.toInt(), 0xFF283448.toInt(), radius = 9f)
            parent.addView(this)
        }
    }

    // ---- Refresh Functions ----
    private fun refreshTabs() {
        tabRow.removeAllViews()
        AppTab.values().forEachIndexed { idx, tab ->
            val sel = tab == activeTab
            val tv = TextView(this).apply {
                text = tab.label
                textSize = 11f
                typeface = if (sel) Typeface.create("sans-serif-medium", Typeface.BOLD) else Typeface.DEFAULT
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(7), dp(2), dp(7))
                setTextColor(if (sel) 0xFF06080D.toInt() else 0xFF94A3B8.toInt())
                background = pillBg(
                    if (sel) 0xFF18D48F.toInt() else 0xFF0E131D.toInt(),
                    if (sel) 0xFF18D48F.toInt() else 0xFF1F2A3C.toInt(),
                    radius = 9f
                )
                setOnClickListener {
                    val prevTab = activeTab
                    activeTab = tab
                    refreshTabs()
                    if (tab != AppTab.MEASURE && !sessionActive) {
                        closeDiagWriter()
                        cameraEngine.stop()
                    } else if (tab == AppTab.MEASURE && prevTab != AppTab.MEASURE && !isPaused && hasCameraPermission() && !cameraEngine.isRunning) {
                        startActiveLens()
                    }
                    if (tab == AppTab.MANUAL) { refreshManualActivityChips(); refreshTagChips() }
                    if (tab == AppTab.MEASURE) refreshTagChips()
                    if (tab == AppTab.INSIGHTS) refreshInsightsTab()
                    if (tab == AppTab.HISTORY) refreshHistoryUi()
                    if (tab == AppTab.PROFILE) refreshProfileTab()
                }
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (idx < AppTab.values().lastIndex) lp.marginEnd = dp(4)
            tabRow.addView(tv, lp)
        }
        measureTabView.visibility = if (activeTab == AppTab.MEASURE) View.VISIBLE else View.GONE
        manualTabView.visibility = if (activeTab == AppTab.MANUAL) View.VISIBLE else View.GONE
        insightsTabView.visibility = if (activeTab == AppTab.INSIGHTS) View.VISIBLE else View.GONE
        historyTabView.visibility = if (activeTab == AppTab.HISTORY) View.VISIBLE else View.GONE
        profileTabView.visibility = if (activeTab == AppTab.PROFILE) View.VISIBLE else View.GONE
    }

    private fun refreshActivityChips() {
        activityRow.removeAllViews()
        val acts = listOf(ActivityContext.REST, ActivityContext.POST_ACTIVITY)
        acts.forEachIndexed { idx, act ->
            val sel = act == selectedActivity
            val accent = if (act == ActivityContext.REST) 0xFF18D48F.toInt() else 0xFF38BDF8.toInt()
            val chip = TextView(this).apply {
                text = act.label
                textSize = 11.5f
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(6), dp(6), dp(6))
                setTextColor(if (sel) 0xFF06080D.toInt() else 0xFFCBD5E1.toInt())
                background = pillBg(if (sel) accent else 0xFF151C28.toInt(), if (sel) accent else 0xFF283448.toInt(), radius = 8f)
                setOnClickListener {
                    selectedActivity = act
                    refreshActivityChips()
                    refreshManualActivityChips()
                }
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (idx == 0) lp.marginEnd = dp(6)
            activityRow.addView(chip, lp)
        }
    }

    private fun refreshTagChips() {
        listOf(tagRow, manualTagRow).forEach { row ->
            row.removeAllViews()
            val all = ContextTag.values()
            all.forEachIndexed { idx, tag ->
                val sel = tag in selectedTags
                val chip = TextView(this).apply {
                    text = tag.label
                    textSize = 10f
                    gravity = Gravity.CENTER
                    setPadding(dp(3), dp(5), dp(3), dp(5))
                    setTextColor(if (sel) 0xFF06080D.toInt() else 0xFF94A3B8.toInt())
                    background = pillBg(
                        if (sel) 0xFF38BDF8.toInt() else 0xFF121823.toInt(),
                        if (sel) 0xFF38BDF8.toInt() else 0xFF253042.toInt(),
                        radius = 7f
                    )
                    setOnClickListener {
                        if (tag in selectedTags) selectedTags.remove(tag) else selectedTags.add(tag)
                        refreshTagChips()
                    }
                }
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                if (idx < all.lastIndex) lp.marginEnd = dp(4)
                row.addView(chip, lp)
            }
        }
    }

    private fun refreshLensChips() {
        lensRow.removeAllViews()
        lenses.forEachIndexed { idx, lens ->
            val selected = lens.id == selectedLens?.id
            val star = if (lens.id == "3") " ★" else ""
            val chip = TextView(this).apply {
                text = String.format(Locale.US, "%s%s\n%.1fmm f/%.1f", lens.displayName, star, lens.focalLengthMm, lens.aperture)
                textSize = 10.5f
                gravity = Gravity.CENTER
                setPadding(dp(5), dp(6), dp(5), dp(6))
                setTextColor(if (selected) 0xFF06080D.toInt() else 0xFFCBD5E1.toInt())
                background = pillBg(if (selected) 0xFF18D48F.toInt() else 0xFF151C28.toInt(), if (selected) 0xFF18D48F.toInt() else 0xFF283448.toInt(), radius = 9f)
                setOnClickListener {
                    if (selectedLens?.id != lens.id) {
                        if (sessionActive) cancelSession(silent = true)
                        closeDiagWriter()
                        selectedLens = lens
                        isPaused = false
                        refreshLensChips()
                        refreshControlButtons()
                        if (hasCameraPermission()) startActiveLens()
                    }
                }
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (idx < lenses.lastIndex) lp.marginEnd = dp(6)
            lensRow.addView(chip, lp)
        }
    }

    private fun refreshFlashChips() {
        flashRow.removeAllViews()
        val modes = listOf(FlashMode.OFF, FlashMode.SESSION, FlashMode.AUTO, FlashMode.ON)
        modes.forEachIndexed { idx, mode ->
            val selected = mode == cameraEngine.flashMode
            val accent = when (mode) {
                FlashMode.OFF -> 0xFF94A3B8.toInt()
                FlashMode.SESSION -> 0xFF18D48F.toInt()
                FlashMode.AUTO -> 0xFF38BDF8.toInt()
                FlashMode.ON -> 0xFFF5B041.toInt()
            }
            val chip = TextView(this).apply {
                text = mode.label
                textSize = 11.5f
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(6), dp(4), dp(6))
                setTextColor(if (selected) 0xFF06080D.toInt() else 0xFFCBD5E1.toInt())
                background = pillBg(if (selected) accent else 0xFF151C28.toInt(), if (selected) accent else 0xFF283448.toInt(), radius = 8f)
                setOnClickListener {
                    cameraEngine.setFlashMode(mode)
                    refreshFlashChips()
                }
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (idx < modes.lastIndex) lp.marginEnd = dp(6)
            flashRow.addView(chip, lp)
        }
    }

    private fun refreshChannelChips() {
        channelRow.removeAllViews()
        val channels = listOf(SignalChannel.AUTO, SignalChannel.RED, SignalChannel.GREEN, SignalChannel.RG_RATIO, SignalChannel.BLUE, SignalChannel.LUMA)
        channels.forEachIndexed { idx, ch ->
            val selected = ch == selectedChannel
            val chip = TextView(this).apply {
                text = ch.label
                textSize = 10.5f
                typeface = monoTypeface
                gravity = Gravity.CENTER
                setPadding(dp(3), dp(7), dp(3), dp(7))
                setTextColor(if (selected) 0xFF06080D.toInt() else 0xFFCBD5E1.toInt())
                background = pillBg(if (selected) 0xFF38BDF8.toInt() else 0xFF151C28.toInt(), if (selected) 0xFF38BDF8.toInt() else 0xFF283448.toInt(), radius = 8f)
                setOnClickListener {
                    if (sessionActive && ch != selectedChannel) {
                        cancelSession(silent = true)
                        Toast.makeText(this@MainActivity, "הסשן אופס עקב שינוי ערוץ צבע", Toast.LENGTH_SHORT).show()
                    }
                    selectedChannel = ch
                    processor.reset()
                    refreshChannelChips()
                }
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (idx < channels.lastIndex) lp.marginEnd = dp(4)
            channelRow.addView(chip, lp)
        }
    }

    private fun refreshControlButtons() {
        if (sessionActive) {
            primarySessionBtn.text = "מודד... (0/${SESSION_CLEAN_TARGET_SEC.toInt()}ש׳)"
            primarySessionBtn.setTextColor(0xFFEEF2F7.toInt())
            primarySessionBtn.background = pillBg(0xFF13293A.toInt(), 0xFF38BDF8.toInt(), radius = 9f)
            cancelSessionBtn.visibility = View.VISIBLE
        } else {
            primarySessionBtn.text = "התחל סשן (20ש׳)"
            primarySessionBtn.setTextColor(0xFF06080D.toInt())
            primarySessionBtn.background = pillBg(0xFF18D48F.toInt(), 0xFF18D48F.toInt(), radius = 9f)
            primarySessionBtn.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            cancelSessionBtn.visibility = View.GONE
        }
        val manual = cameraEngine.manualModeEnabled
        modeToggleBtn.text = if (manual) "מצב: ידני" else "מצב: AE"
        modeToggleBtn.setTextColor(if (manual) 0xFF18D48F.toInt() else 0xFFF5B041.toInt())
        advancedToggleBtn.text = if (showAdvanced) "מתקדם ▴" else "מתקדם ▾"
        advancedToggleBtn.setTextColor(if (showAdvanced) 0xFF38BDF8.toInt() else 0xFFCBD5E1.toInt())
        pauseBtn.text = if (isPaused) "המשך" else "השהה"
        hapticBtn.text = if (hapticEnabled) "רטט: פעיל" else "רטט: כבוי"
        hapticBtn.setTextColor(if (hapticEnabled) 0xFF18D48F.toInt() else 0xFF8B98AD.toInt())
    }

    private fun refreshInsightsTab() {
        // Filter chips
        insightsFilterRow.removeAllViews()
        val fItems: List<Triple<String, Boolean, () -> Unit>> = listOf(
            Triple("הכל", insightsActivityFilter == null) { insightsActivityFilter = null; refreshInsightsTab() },
            Triple("ללא פעילות", insightsActivityFilter == ActivityContext.REST) { insightsActivityFilter = ActivityContext.REST; refreshInsightsTab() },
            Triple("אחרי פעילות", insightsActivityFilter == ActivityContext.POST_ACTIVITY) { insightsActivityFilter = ActivityContext.POST_ACTIVITY; refreshInsightsTab() },
            Triple(if (insightsIncludePartial) "כולל חלקי ✓" else "עקבי בלבד", insightsIncludePartial) {
                insightsIncludePartial = !insightsIncludePartial; refreshInsightsTab()
            }
        )
        fItems.forEachIndexed { idx, (lbl, active, click) ->
            val tv = TextView(this).apply {
                text = lbl
                textSize = 10.5f
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(6), dp(4), dp(6))
                setTextColor(if (active) 0xFF06080D.toInt() else 0xFFCBD5E1.toInt())
                background = pillBg(if (active) 0xFF38BDF8.toInt() else 0xFF121823.toInt(), if (active) 0xFF38BDF8.toInt() else 0xFF283448.toInt(), radius = 8f)
                setOnClickListener { click() }
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (idx < fItems.lastIndex) lp.marginEnd = dp(5)
            insightsFilterRow.addView(tv, lp)
        }

        insightsContent.removeAllViews()
        val (expLo, expHi) = InsightsEngine.expectedRestingRange(profile)
        val overallSessions = InsightsEngine.filterEligible(sessions, insightsActivityFilter, insightsIncludePartial)
        val overallStats = InsightsEngine.computeStats(overallSessions)

        // 1) All-history summary card
        val allCard = cardContainer().apply { setPadding(dp(12), dp(11), dp(12), dp(11)) }
        val filterName = insightsActivityFilter?.shortLabel ?: "משולב מנוחה + פעילות"
        val consNote = if (insightsIncludePartial) "עקבי + חלקי" else "עקבי בלבד"
        allCard.addView(sectionLabel("סיכום כל ההיסטוריה · $filterName ($consNote)"))

        if (overallStats != null) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            addMiniMetric(row, "ממוצע נמוך", String.format(Locale.US, "%.1f", overallStats.lowAvg), isLast = false, big = true)
            addMiniMetric(row, "ממוצע רגיל", String.format(Locale.US, "%.1f", overallStats.normalAvg), isLast = false, big = true)
            addMiniMetric(row, "ממוצע גבוה", String.format(Locale.US, "%.1f", overallStats.highAvg), isLast = true, big = true)
            allCard.addView(row)

            val bar = RangeBarView(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32)).apply { topMargin = dp(8) }
            }
            val barColor = when {
                insightsActivityFilter == ActivityContext.POST_ACTIVITY -> 0xFF38BDF8.toInt()
                overallStats.normalAvg > expHi + 10f -> 0xFFFF5C77.toInt()
                overallStats.normalAvg > expHi -> 0xFFF5B041.toInt()
                else -> 0xFF18D48F.toInt()
            }
            bar.setRange(expLo, expHi, overallStats.lowAvg, overallStats.normalAvg, overallStats.highAvg, barColor)
            allCard.addView(bar)

            allCard.addView(TextView(this).apply {
                text = String.format(Locale.US, "מבוסס על %d סשנים · טווח %.0f–%.0f · SD ±%.1f · ירוק רקע = טווח מצופה (%.0f–%.0f)", overallStats.count, overallStats.minBpm, overallStats.maxBpm, overallStats.stdBpm, expLo, expHi)
                textSize = 10.5f
                setTextColor(0xFF94A3B8.toInt())
                setPadding(0, dp(3), 0, 0)
            })
        } else {
            allCard.addView(TextView(this).apply {
                text = "אין מספיק סשנים עקביים לסינון הזה עדיין. נסה להפעיל \"כולל חלקי\" או בצע סשן חדש."
                textSize = 11.5f
                setTextColor(0xFF6B7B94.toInt())
                setPadding(0, dp(4), 0, dp(2))
            })
        }
        insightsContent.addView(allCard, cardParams(6))

        // 1B) 7 / 30-day trend chart
        val trendCard = cardContainer().apply { setPadding(dp(12), dp(10), dp(12), dp(10)) }
        val trendHdr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
        }
        trendHdr.addView(TextView(this).apply {
            text = "מגמת דופק ($trendDays ימים)"
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFEEF2F7.toInt())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        listOf(7 to "7 ימים", 30 to "30 ימים").forEachIndexed { idx, (d, lbl) ->
            val sel = trendDays == d
            trendHdr.addView(TextView(this).apply {
                text = lbl
                textSize = 10f
                setTextColor(if (sel) 0xFF06080D.toInt() else 0xFF94A3B8.toInt())
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = pillBg(if (sel) 0xFF18D48F.toInt() else 0xFF121823.toInt(), if (sel) 0xFF18D48F.toInt() else 0xFF283448.toInt(), radius = 7f)
                setOnClickListener { trendDays = d; refreshInsightsTab() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx == 0) marginEnd = dp(5)
            })
        }
        trendCard.addView(trendHdr)
        val trendPts = InsightsEngine.computeDailyTrends(sessions, trendDays, insightsActivityFilter, insightsIncludePartial)
        val trendView = TrendChartView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(132))
        }
        trendView.setData(trendPts, expLo, expHi)
        trendCard.addView(trendView)
        insightsContent.addView(trendCard, cardParams(7))

        // 1C) Personal accuracy report: Camera PPG vs Manual 30s Tap
        val acc = InsightsEngine.computeAccuracyReport(sessions)
        val accCard = cardContainer().apply { setPadding(dp(12), dp(10), dp(12), dp(10)) }
        accCard.addView(sectionLabel("דיוק אישי — מצלמה מול ספירה ידנית (±5 דק׳)"))
        if (acc != null) {
            val accRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            addMiniMetric(accRow, "זוגות", "${acc.pairCount}", isLast = false)
            addMiniMetric(accRow, "סטייה ממוצעת (MAE)", String.format(Locale.US, "±%.1f", acc.maeBpm), isLast = false)
            addMiniMetric(accRow, "הטיה (Bias)", String.format(Locale.US, "%+.1f", acc.meanBiasBpm), isLast = true)
            accCard.addView(accRow)
            if (acc.perLensMae.isNotEmpty()) {
                val lensLine = acc.perLensMae.entries.joinToString("  ·  ") { (lid, pair) ->
                    String.format(Locale.US, "L%s: ±%.1f BPM (n=%d)", lid, pair.second, pair.first)
                }
                accCard.addView(TextView(this).apply {
                    text = lensLine
                    textSize = 10.5f
                    typeface = monoTypeface
                    setTextColor(0xFF94A3B8.toInt())
                    setPadding(0, dp(6), 0, 0)
                    textDirection = View.TEXT_DIRECTION_LTR
                    gravity = Gravity.CENTER
                })
            }
        } else {
            accCard.addView(TextView(this).apply {
                text = "בצע סשן מצלמה וספירה ידנית (בטאב \"ידני\") בהפרש של עד 5 דקות כדי לראות את הסטייה האמיתית שלך."
                textSize = 11f
                setTextColor(0xFF6B7B94.toInt())
            })
        }
        insightsContent.addView(accCard, cardParams(7))

        // 1D) Context tag impact comparison (REST only)
        val impacts = InsightsEngine.computeTagImpacts(sessions, insightsIncludePartial)
        if (impacts.isNotEmpty()) {
            val tagCard = cardContainer().apply { setPadding(dp(12), dp(10), dp(12), dp(10)) }
            tagCard.addView(sectionLabel("השפעת תגיות הקשר במנוחה (מול ללא תגית)"))
            impacts.forEach { ti ->
                val color = when {
                    ti.deltaBpm >= 5f -> 0xFFF5B041.toInt()
                    ti.deltaBpm <= -4f -> 0xFF18D48F.toInt()
                    else -> 0xFFCBD5E1.toInt()
                }
                tagCard.addView(TextView(this).apply {
                    text = String.format(Locale.US, "• %s (%d): %.1f מול %.1f  (Δ %+.1f BPM)", ti.tag.label, ti.taggedCount, ti.taggedAvg, ti.baselineAvg, ti.deltaBpm)
                    textSize = 11.2f
                    setTextColor(color)
                    setPadding(0, dp(2), 0, dp(2))
                })
            }
            insightsContent.addView(tagCard, cardParams(7))
        }

        // 2) Day-part cards (בוקר / צהריים / ערב / לילה) with rest vs post-activity breakdown
        val partInsights = InsightsEngine.computeDayPartInsights(sessions, insightsIncludePartial)
        for (pi in partInsights) {
            val activeStats = when (insightsActivityFilter) {
                ActivityContext.REST -> pi.restStats
                ActivityContext.POST_ACTIVITY -> pi.postActivityStats
                null -> pi.allStats
            }
            val pCard = cardContainer().apply { setPadding(dp(12), dp(10), dp(12), dp(10)) }
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(TextView(this).apply {
                text = "${pi.dayPart.label}  (${pi.dayPart.rangeLabel})"
                textSize = 12.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(0xFFEEF2F7.toInt())
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            top.addView(TextView(this).apply {
                text = activeStats?.let { "${it.count} סשנים" } ?: "אין נתונים"
                textSize = 10.5f
                setTextColor(if (activeStats != null) 0xFF18D48F.toInt() else 0xFF5D6B82.toInt())
            })
            pCard.addView(top)

            if (activeStats != null) {
                val r = RangeBarView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(30)).apply { topMargin = dp(4) }
                }
                r.setRange(
                    expLo, expHi,
                    if (insightsActivityFilter == null && pi.restStats != null) pi.restStats.lowAvg else activeStats.lowAvg,
                    if (insightsActivityFilter == null && pi.restStats != null) pi.restStats.normalAvg else activeStats.normalAvg,
                    if (insightsActivityFilter == null && pi.restStats != null) pi.restStats.highAvg else activeStats.highAvg,
                    if (insightsActivityFilter == ActivityContext.POST_ACTIVITY) 0xFF38BDF8.toInt() else 0xFF18D48F.toInt()
                )
                pCard.addView(r)

                pCard.addView(TextView(this).apply {
                    text = String.format(Locale.US, "נמוך %.1f · רגיל %.1f · גבוה %.1f · \u2066SD ±%.1f\u2069", activeStats.lowAvg, activeStats.normalAvg, activeStats.highAvg, activeStats.stdBpm)
                    textSize = 10.5f
                    typeface = monoTypeface
                    setTextColor(0xFFDCE4F0.toInt())
                    setPadding(0, dp(2), 0, dp(4))
                })

                // Sub-sections when viewing ALL
                if (insightsActivityFilter == null) {
                    val restLine = pi.restStats?.let {
                        String.format(Locale.US, "ללא פעילות (%d): נמוך %.0f · רגיל %.0f · גבוה %.0f", it.count, it.lowAvg, it.normalAvg, it.highAvg)
                    } ?: "ללא פעילות: אין מדידות"
                    val postLine = pi.postActivityStats?.let {
                        String.format(Locale.US, "אחרי פעילות (%d): נמוך %.0f · רגיל %.0f · גבוה %.0f", it.count, it.lowAvg, it.normalAvg, it.highAvg)
                    } ?: "אחרי פעילות: אין מדידות"
                    pCard.addView(TextView(this).apply {
                        text = "$restLine\n$postLine"
                        textSize = 10.5f
                        setTextColor(0xFF8B98AD.toInt())
                        setLineSpacing(dp(2).toFloat(), 1f)
                    })
                }
            }
            insightsContent.addView(pCard, cardParams(7))
        }

        // 3) Outliers / unusual readings alert
        val outliers = InsightsEngine.findOutliers(sessions, insightsIncludePartial)
        if (outliers.isNotEmpty()) {
            val outCard = cardContainer().apply { setPadding(dp(12), dp(10), dp(12), dp(10)) }
            outCard.addView(sectionLabel("מדידות חריגות מהרגיל שלך"))
            val fmt = SimpleDateFormat("dd/MM HH:mm", Locale.US)
            outliers.forEach { (s, delta) ->
                outCard.addView(TextView(this).apply {
                    text = String.format(Locale.US, "%s · %s/%s · %.1f BPM (%+.1f מהממוצע לאותה שעה)", fmt.format(Date(s.timestampMs)), s.dayPart.label, s.activity.shortLabel, s.avgBpm ?: 0f, delta)
                    textSize = 11f
                    setTextColor(0xFFFF7A59.toInt())
                    setPadding(0, dp(3), 0, dp(2))
                })
            }
            insightsContent.addView(outCard, cardParams(7))
        }
    }

    private fun refreshHistoryUi() {
        historyFilterRow.removeAllViews()
        HistoryFilter.values().forEachIndexed { idx, f ->
            val sel = f == historyFilter
            val chip = TextView(this).apply {
                text = f.label
                textSize = 10.5f
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(6), dp(4), dp(6))
                setTextColor(if (sel) 0xFF06080D.toInt() else 0xFFCBD5E1.toInt())
                background = pillBg(if (sel) 0xFF18D48F.toInt() else 0xFF121823.toInt(), if (sel) 0xFF18D48F.toInt() else 0xFF283448.toInt(), radius = 8f)
                setOnClickListener { historyFilter = f; refreshHistoryUi() }
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (idx < HistoryFilter.values().lastIndex) lp.marginEnd = dp(5)
            historyFilterRow.addView(chip, lp)
        }

        val filtered = when (historyFilter) {
            HistoryFilter.ALL -> sessions
            HistoryFilter.CONSISTENT -> sessions.filter { it.consistency == ConsistencyLevel.CONSISTENT }
            HistoryFilter.REST -> sessions.filter { it.activity == ActivityContext.REST }
            HistoryFilter.POST -> sessions.filter { it.activity == ActivityContext.POST_ACTIVITY }
        }

        historyContainer.removeAllViews()
        historyTitle.text = if (sessions.isEmpty()) "היסטוריית סשנים" else "היסטוריה (${filtered.size}/${sessions.size})"
        exportHistoryBtn.visibility = if (sessions.isEmpty()) View.GONE else View.VISIBLE
        clearHistoryBtn.visibility = if (sessions.isEmpty()) View.GONE else View.VISIBLE

        if (filtered.isEmpty()) {
            historyContainer.addView(TextView(this).apply {
                text = "אין סשנים להצגה בסינון הנוכחי."
                textSize = 11.5f
                setTextColor(0xFF5D6B82.toInt())
                setPadding(0, dp(4), 0, dp(2))
            })
            return
        }

        val fmt = SimpleDateFormat("dd/MM HH:mm", Locale.US)
        filtered.forEach { s ->
            val eval = InsightsEngine.evaluateAgainstProfile(s, profile, sessions)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = pillBg(0xFF121823.toInt(), (s.consistency.colorHex and 0x00FFFFFF) or 0x33000000, radius = 9f)
                setOnClickListener { showSessionDetails(s) }
            }
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(this).apply {
                text = "${fmt.format(Date(s.timestampMs))} · ${s.dayPart.label} · ${s.activity.shortLabel} · ${s.consistency.shortLabel}"
                textSize = 10.5f
                setTextColor(s.consistency.colorHex)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            topRow.addView(TextView(this).apply {
                text = s.avgBpm?.let { String.format(Locale.US, "%.1f BPM", it) } ?: "--"
                textSize = 13f
                typeface = monoTypeface
                setTextColor(if (s.avgBpm != null) 0xFFEEF2F7.toInt() else 0xFFFF5C77.toInt())
                textDirection = View.TEXT_DIRECTION_LTR
            })
            card.addView(topRow)

            val tagPart = if (s.tags.isNotEmpty()) " [${s.tags.joinToString(",") { it.label }}]" else ""
            val sub = if (s.avgBpm != null && s.lowAvgBpm != null && s.highAvgBpm != null) {
                val pTag = eval?.let { " · ${it.verdict.label}" } ?: ""
                if (s.lensId == "MAN") {
                    String.format(Locale.US, "ספירה ידנית 30ש׳ (%d × 2) · SD ±%.1f%s%s", s.sampleCount, s.stdBpm, pTag, tagPart)
                } else {
                    String.format(Locale.US, "נמוך %.1f · רגיל %.1f · גבוה %.1f | L%s · SNR %.0fdB%s%s", s.lowAvgBpm, s.avgBpm, s.highAvgBpm, s.lensId, s.snrDb, pTag, tagPart)
                }
            } else {
                s.consistencyReason + tagPart
            }
            card.addView(TextView(this).apply {
                text = sub
                textSize = 10.2f
                setTextColor(0xFF94A3B8.toInt())
                setPadding(0, dp(3), 0, 0)
            })
            historyContainer.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            })
        }
    }

    private fun refreshProfileTab() {
        sexRow.removeAllViews()
        Sex.values().forEachIndexed { idx, sx ->
            val sel = sx == pendingSex
            val chip = TextView(this).apply {
                text = sx.label
                textSize = 11.5f
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(7), dp(4), dp(7))
                setTextColor(if (sel) 0xFF06080D.toInt() else 0xFFCBD5E1.toInt())
                background = pillBg(if (sel) 0xFF38BDF8.toInt() else 0xFF151C28.toInt(), if (sel) 0xFF38BDF8.toInt() else 0xFF283448.toInt(), radius = 8f)
                setOnClickListener { pendingSex = sx; refreshProfileTab() }
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (idx < Sex.values().lastIndex) lp.marginEnd = dp(6)
            sexRow.addView(chip, lp)
        }

        fitnessRow.removeAllViews()
        FitnessLevel.values().forEachIndexed { idx, fl ->
            val sel = fl == pendingFitness
            val chip = TextView(this).apply {
                text = fl.label
                textSize = 11.5f
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(7), dp(4), dp(7))
                setTextColor(if (sel) 0xFF06080D.toInt() else 0xFFCBD5E1.toInt())
                background = pillBg(if (sel) 0xFF18D48F.toInt() else 0xFF151C28.toInt(), if (sel) 0xFF18D48F.toInt() else 0xFF283448.toInt(), radius = 8f)
                setOnClickListener { pendingFitness = fl; refreshProfileTab() }
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (idx < FitnessLevel.values().lastIndex) lp.marginEnd = dp(6)
            fitnessRow.addView(chip, lp)
        }

        val (lo, hi) = InsightsEngine.expectedRestingRange(profile)
        val autoBase = InsightsEngine.personalBaseline(profile, sessions)
        val maxHr = InsightsEngine.estimatedMaxHr(profile)
        profileSummaryCard.text = buildString {
            appendLine(String.format(Locale.US, "• טווח דופק מנוחה מצופה: %.0f–%.0f BPM", lo, hi))
            if (autoBase != null) {
                val src = if (profile.manualRestingBpm != null) "לפי הזנה ידנית" else "אוטומטי מהסשנים העקביים"
                appendLine(String.format(Locale.US, "• דופק הבסיס האישי שלך: %.1f BPM (%s)", autoBase, src))
            } else {
                appendLine("• דופק הבסיס האישי: יחושב אוטומטית אחרי סשן עקבי במנוחה.")
            }
            if (maxHr != null) {
                appendLine("• דופק מרבי משוער (Tanaka): $maxHr BPM")
                appendLine("  – התאוששות (50–60%): ${(maxHr * 0.50).toInt()}–${(maxHr * 0.60).toInt()} BPM")
                appendLine("  – אירובי קל (60–70%): ${(maxHr * 0.60).toInt()}–${(maxHr * 0.70).toInt()} BPM")
                appendLine("  – אירובי בינוני (70–85%): ${(maxHr * 0.70).toInt()}–${(maxHr * 0.85).toInt()} BPM")
            } else {
                appendLine("• הזן גיל כדי לחשב דופק מרבי וטווחי פעילות.")
            }
            append("\nשימו לב: טווחים כלליים להמחשה בלבד ואינם אבחנה רפואית.")
        }
    }

    private fun addMiniMetric(parent: LinearLayout, label: String, initVal: String, isLast: Boolean, big: Boolean = false): TextView {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(if (big) 8 else 6), dp(4), dp(if (big) 8 else 6))
            background = pillBg(0xFF121823.toInt(), 0xFF1E293B.toInt(), radius = 9f)
        }
        val valView = TextView(this).apply {
            text = initVal
            textSize = if (big) 17f else 12.5f
            typeface = monoTypeface
            setTextColor(0xFFEEF2F7.toInt())
            gravity = Gravity.CENTER
            textDirection = View.TEXT_DIRECTION_LTR
        }
        val lblView = TextView(this).apply {
            text = label
            textSize = if (big) 10.5f else 10f
            setTextColor(0xFF6B7B94.toInt())
            gravity = Gravity.CENTER
        }
        box.addView(valView)
        box.addView(lblView)
        parent.addView(box, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            if (!isLast) marginEnd = dp(6)
        })
        return valView
    }

    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 11f
        setTextColor(0xFF8B98AD.toInt())
        setPadding(0, 0, 0, dp(4))
    }

    private fun actionButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 11.5f
        gravity = Gravity.CENTER
        setPadding(dp(6), dp(9), dp(6), dp(9))
        setTextColor(0xFFEEF2F7.toInt())
        background = pillBg(0xFF151C28.toInt(), 0xFF283448.toInt(), radius = 9f)
        setOnClickListener { onClick() }
    }

    private fun cardContainer(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = pillBg(0xFF0E131D.toInt(), 0xFF1B2434.toInt(), radius = 14f)
    }

    private fun cardParams(topDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(topDp)
        }

    private fun btnParams(weight: Float, endMargin: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
            marginEnd = dp(endMargin)
        }

    private fun pillBg(fill: Int, stroke: Int, radius: Float = 20f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radius).toFloat()
            setColor(fill)
            setStroke(dp(1), stroke)
        }

    private fun dp(v: Int): Int = dp(v.toFloat()).toInt()
    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    // ---- Persistence ----
    private fun loadPrefs() {
        val sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        autoUpdateCheck = sp.getBoolean(KEY_AUTO_UPDATE, true)
        lastUpdateCheckMs = sp.getLong(KEY_LAST_UPDATE_CHECK, 0L)
        val pRaw = sp.getString(KEY_PROFILE, null)
        if (pRaw != null) {
            try {
                val o = JSONObject(pRaw)
                val sx = try { Sex.valueOf(o.optString("sex", Sex.UNSPECIFIED.name)) } catch (_: Exception) { Sex.UNSPECIFIED }
                val fl = try { FitnessLevel.valueOf(o.optString("fit", FitnessLevel.AVERAGE.name)) } catch (_: Exception) { FitnessLevel.AVERAGE }
                profile = UserProfile(
                    age = if (o.has("age") && !o.isNull("age")) o.getInt("age") else null,
                    sex = sx,
                    fitnessLevel = fl,
                    manualRestingBpm = if (o.has("rest") && !o.isNull("rest")) o.getDouble("rest").toFloat() else null,
                    referenceBpm = if (o.has("ref") && !o.isNull("ref")) o.getDouble("ref").toFloat() else null
                )
            } catch (_: Exception) {}
        } else if (sp.contains(KEY_REF_BPM)) {
            profile = profile.copy(referenceBpm = sp.getFloat(KEY_REF_BPM, 0f).takeIf { it in 35f..220f })
        }

        val raw = sp.getString(KEY_HISTORY, null) ?: return
        try {
            val arr = JSONArray(raw)
            sessions.clear()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val cons = try { ConsistencyLevel.valueOf(o.optString("cons", ConsistencyLevel.PARTIAL.name)) } catch (_: Exception) { ConsistencyLevel.PARTIAL }
                val act = try { ActivityContext.valueOf(o.optString("act", ActivityContext.REST.name)) } catch (_: Exception) { ActivityContext.REST }
                val tagsSet = mutableSetOf<ContextTag>()
                val tagsArr = o.optJSONArray("tags")
                if (tagsArr != null) {
                    for (t in 0 until tagsArr.length()) {
                        try { tagsSet.add(ContextTag.valueOf(tagsArr.getString(t))) } catch (_: Exception) {}
                    }
                }
                sessions.add(
                    SavedSession(
                        timestampMs = o.getLong("ts"),
                        durationSec = o.getInt("dur"),
                        cleanSec = o.optDouble("cleanSec", o.getInt("dur").toDouble()).toFloat(),
                        sampleCount = o.optInt("n", 0),
                        lensId = o.getString("lensId"),
                        channel = o.getString("ch"),
                        manualLock = o.optBoolean("man", true),
                        consistency = cons,
                        consistencyReason = o.optString("reason", ""),
                        avgBpm = if (o.has("bpm") && !o.isNull("bpm")) o.getDouble("bpm").toFloat() else null,
                        lowAvgBpm = if (o.has("low") && !o.isNull("low")) o.getDouble("low").toFloat() else null,
                        highAvgBpm = if (o.has("high") && !o.isNull("high")) o.getDouble("high").toFloat() else null,
                        stdBpm = o.optDouble("std", 0.0).toFloat(),
                        spreadBpm = o.optDouble("spread", 0.0).toFloat(),
                        snrDb = o.optDouble("snr", 0.0).toFloat(),
                        piPct = o.optDouble("pi", 0.0).toFloat(),
                        rmssdMs = if (o.has("rmssd") && !o.isNull("rmssd")) o.getDouble("rmssd").toFloat() else null,
                        refBpm = if (o.has("ref") && !o.isNull("ref")) o.getDouble("ref").toFloat() else null,
                        csvFileName = if (o.has("csv") && !o.isNull("csv")) o.getString("csv") else null,
                        activity = act,
                        tags = tagsSet,
                        id = o.optString("id", o.getLong("ts").toString())
                    )
                )
            }
        } catch (_: Exception) {}
    }

    private fun autoUpdateLabel(): String =
        if (autoUpdateCheck) "בדיקה אוטומטית: פעילה" else "בדיקה אוטומטית: כבויה"

    private fun refreshAutoUpdateChip() {
        if (!::autoUpdateChip.isInitialized) return
        autoUpdateChip.text = autoUpdateLabel()
        val accent = if (autoUpdateCheck) 0xFF18D48F.toInt() else 0xFF64748B.toInt()
        autoUpdateChip.setTextColor(if (autoUpdateCheck) 0xFF18D48F.toInt() else 0xFF94A3B8.toInt())
        autoUpdateChip.background = pillBg(0xFF141C28.toInt(), accent, radius = 10f)
    }

    private fun maybeAutoCheckUpdates() {
        if (!autoUpdateCheck) return
        val now = System.currentTimeMillis()
        if (now - lastUpdateCheckMs < UPDATE_CHECK_INTERVAL_MS) return
        lastUpdateCheckMs = now
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_LAST_UPDATE_CHECK, now).apply()
        appUpdater.checkForUpdates { info, _, _ ->
            if (isFinishing || isDestroyed) return@checkForUpdates
            if (info != null) {
                availableUpdate = info
                if (::updateStatusText.isInitialized) {
                    updateStatusText.text = "זמינה גרסה חדשה: ${info.tagName} (מותקנת v$appVersionName)"
                    updateStatusText.setTextColor(0xFF18D48F.toInt())
                    updateActionBtn.text = "עדכן ל-${info.tagName}"
                    updateActionBtn.background = pillBg(0xFF18D48F.toInt(), 0xFF18D48F.toInt(), radius = 10f)
                }
                showUpdateDialog(info)
            }
        }
    }

    private fun runUpdateCheck(manual: Boolean, progressWrap: View) {
        updateStatusText.text = "בודק עדכונים ב-GitHub..."
        updateStatusText.setTextColor(0xFF94A3B8.toInt())
        updateActionBtn.isEnabled = false
        val now = System.currentTimeMillis()
        lastUpdateCheckMs = now
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_LAST_UPDATE_CHECK, now).apply()
        appUpdater.checkForUpdates { info, isLatest, err ->
            if (isFinishing || isDestroyed) return@checkForUpdates
            updateActionBtn.isEnabled = true
            when {
                info != null -> {
                    availableUpdate = info
                    val mb = String.format(Locale.US, "%.1f MB", info.apkSizeBytes / (1024f * 1024f))
                    updateStatusText.text = "זמינה גרסה חדשה ${info.tagName} ($mb)\n${info.releaseNotes}"
                    updateStatusText.setTextColor(0xFF18D48F.toInt())
                    updateActionBtn.text = "עדכן ל-${info.tagName}"
                    updateActionBtn.background = pillBg(0xFF18D48F.toInt(), 0xFF18D48F.toInt(), radius = 10f)
                    if (manual) showUpdateDialog(info)
                }
                isLatest -> {
                    availableUpdate = null
                    progressWrap.visibility = View.GONE
                    updateStatusText.text = "אתה על הגרסה העדכנית ביותר (v$appVersionName) ✓"
                    updateStatusText.setTextColor(0xFF18D48F.toInt())
                    updateActionBtn.text = "בדוק עדכונים"
                    updateActionBtn.background = pillBg(0xFF38BDF8.toInt(), 0xFF38BDF8.toInt(), radius = 10f)
                }
                else -> {
                    updateStatusText.text = err ?: "בדיקת עדכונים נכשלה"
                    updateStatusText.setTextColor(0xFFF5B041.toInt())
                }
            }
        }
    }

    private fun showUpdateDialog(info: UpdateInfo) {
        if (isFinishing || isDestroyed) return
        val mb = if (info.apkSizeBytes > 0L) String.format(Locale.US, " (%.1f MB)", info.apkSizeBytes / (1024f * 1024f)) else ""
        val notesPart = if (info.releaseNotes.isNotBlank()) "\n\n${info.releaseNotes}" else ""
        android.app.AlertDialog.Builder(this)
            .setTitle("עדכון זמין: ${info.tagName}$mb")
            .setMessage("מותקנת כרגע v$appVersionName.$notesPart")
            .setPositiveButton("עדכן עכשיו") { _, _ ->
                activeTab = AppTab.PROFILE
                refreshTabs()
                val parentWrap = (updateProgressTrack.parent as? View) ?: updateProgressTrack
                startInAppUpdate(info, parentWrap)
            }
            .setNeutralButton("דפדפן") { _, _ ->
                appUpdater.openInBrowser(this, info.apkUrl)
            }
            .setNegativeButton("לא עכשיו", null)
            .show()
    }

    private fun startInAppUpdate(info: UpdateInfo, progressWrap: View) {
        progressWrap.visibility = View.VISIBLE
        updateActionBtn.isEnabled = false
        appUpdater.downloadAndInstall(
            activity = this,
            info = info,
            onProgress = { pct ->
                if (isFinishing || isDestroyed) return@downloadAndInstall
                val tw = updateProgressTrack.width
                if (tw > 0) {
                    val lp = updateProgressFill.layoutParams
                    lp.width = (tw * pct) / 100
                    updateProgressFill.layoutParams = lp
                }
                updateStatusText.text = "מוריד ${info.tagName}... $pct%"
            },
            onStatus = { msg, isErr ->
                if (isFinishing || isDestroyed) return@downloadAndInstall
                updateStatusText.text = msg
                updateStatusText.setTextColor(if (isErr) 0xFFFF5C77.toInt() else 0xFF18D48F.toInt())
                updateActionBtn.isEnabled = true
                if (isErr) {
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        )
    }

    private fun saveProfile() {
        val o = JSONObject().apply {
            if (profile.age != null) put("age", profile.age)
            put("sex", profile.sex.name)
            put("fit", profile.fitnessLevel.name)
            if (profile.manualRestingBpm != null) put("rest", profile.manualRestingBpm!!.toDouble())
            if (profile.referenceBpm != null) put("ref", profile.referenceBpm!!.toDouble())
        }
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_PROFILE, o.toString()).apply()
    }

    private fun saveSessions() {
        val arr = JSONArray()
        sessions.forEach { s ->
            arr.put(JSONObject().apply {
                put("ts", s.timestampMs)
                put("dur", s.durationSec)
                put("cleanSec", s.cleanSec.toDouble())
                put("n", s.sampleCount)
                put("lensId", s.lensId)
                put("ch", s.channel)
                put("man", s.manualLock)
                put("cons", s.consistency.name)
                put("reason", s.consistencyReason)
                put("act", s.activity.name)
                put("id", s.id)
                if (s.tags.isNotEmpty()) {
                    val tArr = JSONArray()
                    s.tags.forEach { tArr.put(it.name) }
                    put("tags", tArr)
                }
                if (s.avgBpm != null) put("bpm", s.avgBpm.toDouble())
                if (s.lowAvgBpm != null) put("low", s.lowAvgBpm.toDouble())
                if (s.highAvgBpm != null) put("high", s.highAvgBpm.toDouble())
                put("std", s.stdBpm.toDouble())
                put("spread", s.spreadBpm.toDouble())
                put("snr", s.snrDb.toDouble())
                put("pi", s.piPct.toDouble())
                if (s.rmssdMs != null) put("rmssd", s.rmssdMs.toDouble())
                if (s.refBpm != null) put("ref", s.refBpm.toDouble())
                if (s.csvFileName != null) put("csv", s.csvFileName)
            })
        }
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_HISTORY, arr.toString()).apply()
    }
}
