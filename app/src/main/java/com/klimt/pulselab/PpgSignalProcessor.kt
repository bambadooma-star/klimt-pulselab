package com.klimt.pulselab

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Stabilized real-time PPG signal processor.
 * - Stores R, G, B, Y simultaneously so AUTO mode can dynamically pick the cleanest channel (R, G, or R/G).
 * - Resamples irregular sensor timestamps onto a strict 60 Hz uniform grid.
 * - Uses robust P90-P10 amplitude for Perfusion Index (PI%) so motion transients never pin PI% to 25%.
 * - Smooths BPM with outlier rejection and a calm hold/EMA window so the number stops flickering.
 * - Tracks steady-measurement progress (0..100%) and signals when a clean 10-second lock completes.
 */
class PpgSignalProcessor {

    companion object {
        const val RESAMPLE_HZ = 60.0
        const val FFT_SIZE = 2048
        const val WINDOW_SAMPLES = 720 // 12.0s — captures ~12 beats at 60 BPM & averages breathing/RSA
        const val DISPLAY_SAMPLES = 270 // 4.5s
        const val MIN_SAMPLES_FOR_BPM = 180 // 3.0s
        const val MIN_HR_HZ = 0.78 // ~47 BPM — cuts slow finger-pressure drift near 40 BPM
        const val MAX_HR_HZ = 3.35 // ~201 BPM
        const val MAX_BUFFER_FRAMES = 1020 // 17s at 60 fps
        const val GOOD_SNR_DB = 6.0f
        const val STRICT_MIN_P2R_DB = 3.5f
        const val STRICT_MIN_RED = 40f
        const val STRICT_MAX_CLIP_PCT = 2.0f
        const val STRICT_MIN_PI = 0.20f
        const val STRICT_MAX_PI = 8.5f
        const val STRICT_MAX_DC_VAR_PCT = 45.0f
        const val TARGET_HOLD_SEC = 10.0
    }

    private val tsRing = LongArray(MAX_BUFFER_FRAMES)
    private val rRing = DoubleArray(MAX_BUFFER_FRAMES)
    private val gRing = DoubleArray(MAX_BUFFER_FRAMES)
    private val bRing = DoubleArray(MAX_BUFFER_FRAMES)
    private val yRing = DoubleArray(MAX_BUFFER_FRAMES)
    private var head = 0
    private var count = 0

    private val specStartBin: Int
    private val specEndBin: Int
    private val spectrumBpmAxis: FloatArray
    private val fftRe = DoubleArray(FFT_SIZE)
    private val fftIm = DoubleArray(FFT_SIZE)
    private val hannWindow = DoubleArray(WINDOW_SAMPLES)

    // Stateful smoothing & stability tracking
    private var autoChosenChannel: SignalChannel = SignalChannel.RED
    private var lastAutoSwitchNs: Long = 0L
    private var smoothedBpm: Float? = null
    private var lastGoodBpmTsNs: Long = 0L
    private var lastReportedBeatTsNs: Long = 0L
    private var smoothedWaveScale: Double = 0.01
    private var steadyAccumSec: Double = 0.0
    private var lastAnalyzeTsNs: Long = 0L
    private var lockChimeFired: Boolean = false
    private var absentFrames: Int = 0
    private var lastExpNs: Long = 0L
    private var lastIsoVal: Int = 0

    init {
        val binHz = RESAMPLE_HZ / FFT_SIZE
        specStartBin = max(1, (MIN_HR_HZ / binHz).toInt())
        specEndBin = min(FFT_SIZE / 2 - 2, (MAX_HR_HZ / binHz).toInt())
        val len = specEndBin - specStartBin + 1
        spectrumBpmAxis = FloatArray(len) { i -> ((specStartBin + i) * binHz * 60.0).toFloat() }
        for (i in 0 until WINDOW_SAMPLES) {
            hannWindow[i] = 0.5 * (1.0 - cos(2.0 * PI * i / (WINDOW_SAMPLES - 1)))
        }
    }

    @Synchronized
    fun reset() {
        head = 0
        count = 0
        autoChosenChannel = SignalChannel.RED
        lastAutoSwitchNs = 0L
        smoothedBpm = null
        lastGoodBpmTsNs = 0L
        lastReportedBeatTsNs = 0L
        smoothedWaveScale = 0.01
        steadyAccumSec = 0.0
        lastAnalyzeTsNs = 0L
        lockChimeFired = false
        absentFrames = 0
        lastExpNs = 0L
        lastIsoVal = 0
    }

    @Synchronized
    fun pushSample(frame: PpgFrame, selectedChannel: SignalChannel): Double {
        if (!frame.fingerDetected) {
            absentFrames++
            if (absentFrames >= 12) {
                // Only clear buffer once finger is genuinely removed
                head = 0
                count = 0
                smoothedBpm = null
                lastGoodBpmTsNs = 0L
                steadyAccumSec = 0.0
                lockChimeFired = false
                lastExpNs = 0L
                lastIsoVal = 0
            }
            return frame.r.toDouble()
        }
        absentFrames = 0

        // Reset stale buffer if manual exposure/ISO stepped sharply mid-capture (prevents FFT step artifact)
        if (frame.manualLocked && frame.exposureNs > 0L && frame.iso > 0) {
            val expChanged = lastExpNs > 0L && abs(frame.exposureNs - lastExpNs).toDouble() / lastExpNs > 0.12
            val isoChanged = lastIsoVal > 0 && abs(frame.iso - lastIsoVal).toDouble() / lastIsoVal > 0.12
            if (expChanged || isoChanged) {
                head = 0
                count = 0
                smoothedBpm = null
                lastGoodBpmTsNs = 0L
                steadyAccumSec = 0.0
                lockChimeFired = false
            }
            lastExpNs = frame.exposureNs
            lastIsoVal = frame.iso
        }

        tsRing[head] = frame.timestampNs
        rRing[head] = frame.r.toDouble()
        gRing[head] = frame.g.toDouble()
        bRing[head] = frame.b.toDouble()
        yRing[head] = frame.y.toDouble()
        head = (head + 1) % MAX_BUFFER_FRAMES
        if (count < MAX_BUFFER_FRAMES) count++

        return when (selectedChannel) {
            SignalChannel.GREEN -> frame.g.toDouble()
            SignalChannel.BLUE -> frame.b.toDouble()
            SignalChannel.LUMA -> frame.y.toDouble()
            SignalChannel.RG_RATIO -> (frame.r.toDouble() / max(1.0, frame.g.toDouble())) * 60.0
            else -> frame.r.toDouble()
        }
    }

    private data class ChannelEval(
        val channel: SignalChannel,
        val filtered: DoubleArray,
        val dispWave: FloatArray,
        val peaksDisplay: IntArray,
        val peaksAll: List<Int>,
        val uniTs: LongArray,
        val uniLen: Int,
        val fftBpm: Float?,
        val rrBpm: Float?,
        val lastRrMs: Float?,
        val rmssdMs: Float?,
        val rrCv: Double,
        val snrDb: Float,
        val p2rDb: Float,
        val piPct: Float,
        val driftRatio: Float,
        val dcVarPct: Float,
        val acRms: Double,
        val specMag: FloatArray
    )

    @Synchronized
    fun analyze(
        latest: PpgFrame,
        selectedChannel: SignalChannel,
        manualModeEnabled: Boolean,
        isCalibrating: Boolean,
        lockAutoChannel: Boolean = false
    ): PpgMetrics {
        if (!latest.fingerDetected) {
            return PpgMetrics(
                state = SignalState.NO_FINGER,
                statusDetail = "כסה בעדינות את העדשה והפלאש (היעזר בלב למעלה)",
                fpsMeasured = latest.fpsMeasured,
                jitterMs = latest.jitterMs,
                rMean = latest.r,
                gMean = latest.g,
                bMean = latest.b,
                clipPct = latest.clipPct,
                exposureMs = latest.exposureNs / 1_000_000f,
                iso = latest.iso,
                manualLocked = latest.manualLocked,
                activeChannelLabel = selectedChannel.label,
                spectrumBpm = spectrumBpmAxis,
                spectrumMag = FloatArray(spectrumBpmAxis.size),
                frameCount = count
            )
        }

        if (latest.clipPct > 12f) {
            return PpgMetrics(
                state = SignalState.CLIPPING,
                statusDetail = "בהיר מדי — מוריד חשיפה אוטומטית",
                fpsMeasured = latest.fpsMeasured,
                jitterMs = latest.jitterMs,
                rMean = latest.r,
                gMean = latest.g,
                bMean = latest.b,
                clipPct = latest.clipPct,
                exposureMs = latest.exposureNs / 1_000_000f,
                iso = latest.iso,
                manualLocked = latest.manualLocked,
                activeChannelLabel = selectedChannel.label,
                spectrumBpm = spectrumBpmAxis,
                spectrumMag = FloatArray(spectrumBpmAxis.size),
                frameCount = count
            )
        }

        val dtSec = if (lastAnalyzeTsNs > 0L && latest.timestampNs > lastAnalyzeTsNs) {
            ((latest.timestampNs - lastAnalyzeTsNs) / 1e9).coerceIn(0.0, 0.5)
        } else 0.0
        lastAnalyzeTsNs = latest.timestampNs

        if (count < 24) {
            return PpgMetrics(
                state = SignalState.CALIBRATING,
                statusDetail = "מאתר אות ראשוני מהאצבע...",
                fpsMeasured = latest.fpsMeasured,
                jitterMs = latest.jitterMs,
                rMean = latest.r,
                gMean = latest.g,
                bMean = latest.b,
                clipPct = latest.clipPct,
                exposureMs = latest.exposureNs / 1_000_000f,
                iso = latest.iso,
                manualLocked = latest.manualLocked,
                activeChannelLabel = selectedChannel.label,
                spectrumBpm = spectrumBpmAxis,
                spectrumMag = FloatArray(spectrumBpmAxis.size),
                frameCount = count
            )
        }

        // Snapshot chronological ring arrays
        val n = count
        val ts = LongArray(n)
        val rArr = DoubleArray(n)
        val gArr = DoubleArray(n)
        val bArr = DoubleArray(n)
        val yArr = DoubleArray(n)
        val start = if (count < MAX_BUFFER_FRAMES) 0 else head
        for (i in 0 until n) {
            val idx = (start + i) % MAX_BUFFER_FRAMES
            ts[i] = tsRing[idx]
            rArr[i] = rRing[idx]
            gArr[i] = gRing[idx]
            bArr[i] = bRing[idx]
            yArr[i] = yRing[idx]
        }

        val spanSec = (ts[n - 1] - ts[0]) / 1e9
        if (spanSec < 1.2) {
            return PpgMetrics(
                state = SignalState.CALIBRATING,
                statusDetail = "אוסף דוגמאות התחלתיות...",
                stabilityProgress = (spanSec / TARGET_HOLD_SEC).toFloat().coerceIn(0f, 0.25f),
                fpsMeasured = latest.fpsMeasured,
                jitterMs = latest.jitterMs,
                rMean = latest.r,
                gMean = latest.g,
                bMean = latest.b,
                clipPct = latest.clipPct,
                exposureMs = latest.exposureNs / 1_000_000f,
                iso = latest.iso,
                manualLocked = latest.manualLocked,
                activeChannelLabel = selectedChannel.label,
                spectrumBpm = spectrumBpmAxis,
                spectrumMag = FloatArray(spectrumBpmAxis.size),
                frameCount = count
            )
        }

        // Evaluate either the chosen channel or compare R, G, and R/G in AUTO mode.
        // Real klimt CSV data showed RED resists slow pressure drift far better than G / R/G,
        // so bias AUTO toward RED and only switch when an alternative beats it cleanly (>2.5 dB)
        // with a plausible heart rate (>48 BPM).
        // When a session is active, lock AUTO onto its active channel (defaults to RED after reset)
        // so mid-session channel switches never introduce BPM jumps or spread inflation.
        val eval: ChannelEval = if (selectedChannel == SignalChannel.AUTO) {
            if (lockAutoChannel) {
                evaluateChannel(autoChosenChannel, ts, rArr, gArr, bArr, yArr)
            } else {
                val candR = evaluateChannel(SignalChannel.RED, ts, rArr, gArr, bArr, yArr)
                val candG = evaluateChannel(SignalChannel.GREEN, ts, rArr, gArr, bArr, yArr)
                val candRG = evaluateChannel(SignalChannel.RG_RATIO, ts, rArr, gArr, bArr, yArr)
                val candidates = listOf(candR, candG, candRG)
                val current = candidates.firstOrNull { it.channel == autoChosenChannel } ?: candR
                val viable = candidates.filter { it.channel == SignalChannel.RED || (it.fftBpm ?: 0f) >= 49f }
                val best = viable.maxByOrNull { c ->
                    if (c.channel == SignalChannel.RED) c.snrDb + 1.0f else c.snrDb
                } ?: candR
                val canSwitch = (latest.timestampNs - lastAutoSwitchNs) > 2_500_000_000L
                val bestEffective = if (best.channel == SignalChannel.RED) best.snrDb + 1.0f else best.snrDb
                val curEffective = if (current.channel == SignalChannel.RED) current.snrDb + 1.0f else current.snrDb
                if (canSwitch && best.channel != current.channel && bestEffective > curEffective + 2.0f) {
                    autoChosenChannel = best.channel
                    lastAutoSwitchNs = latest.timestampNs
                    best
                } else {
                    current
                }
            }
        } else {
            evaluateChannel(selectedChannel, ts, rArr, gArr, bArr, yArr)
        }

        val hasEnoughData = eval.uniLen >= MIN_SAMPLES_FOR_BPM
        val fftBpmVal = eval.fftBpm
        val rrAgree = eval.rrBpm != null && fftBpmVal != null && abs(fftBpmVal - eval.rrBpm) < 9f
        val brightEnough = latest.r >= STRICT_MIN_RED && latest.clipPct < STRICT_MAX_CLIP_PCT
        val ambientLeak = latest.g > 28f && (latest.r / max(1f, latest.g)) < 2.6f
        val piSane = eval.piPct in STRICT_MIN_PI..STRICT_MAX_PI
        val dcStable = eval.dcVarPct <= STRICT_MAX_DC_VAR_PCT
        val expStable = !manualModeEnabled || latest.manualLocked
        val snrOk = (eval.snrDb >= GOOD_SNR_DB && eval.p2rDb >= STRICT_MIN_P2R_DB) ||
            (eval.snrDb >= 5.0f && eval.p2rDb >= 3.0f && rrAgree && eval.rrCv < 0.18)
        val isGood = !isCalibrating && expStable && hasEnoughData && fftBpmVal != null &&
            brightEnough && !ambientLeak && piSane && dcStable && snrOk

        // Update waveform display scale ONCE for the selected winning channel (avoids AUTO amplitude jumping)
        val targetWaveScale = max(0.001, eval.acRms * 2.5)
        smoothedWaveScale = smoothedWaveScale * 0.78 + targetWaveScale * 0.22
        val dispStart = max(0, eval.uniLen - DISPLAY_SAMPLES)
        val dispLen = eval.uniLen - dispStart
        val safeScale = max(0.001, smoothedWaveScale)
        val stableDispWave = FloatArray(dispLen) { i ->
            (eval.filtered[dispStart + i] / safeScale).coerceIn(-1.6, 1.6).toFloat()
        }

        // Instantaneous candidate BPM
        val rawBpm: Float? = if (isGood) {
            if (eval.rrBpm != null && abs(fftBpmVal - eval.rrBpm) < 7f) {
                fftBpmVal * 0.65f + eval.rrBpm * 0.35f
            } else {
                fftBpmVal
            }
        } else null

        // Calm BPM smoothing with outlier rejection
        var bpmStale = false
        if (rawBpm != null) {
            val prev = smoothedBpm
            smoothedBpm = when {
                prev == null -> rawBpm
                abs(rawBpm - prev) > 18f -> prev + (rawBpm - prev) * 0.12f // resist sudden glitch jump
                else -> prev * 0.80f + rawBpm * 0.20f
            }
            lastGoodBpmTsNs = latest.timestampNs
            steadyAccumSec = min(TARGET_HOLD_SEC, steadyAccumSec + dtSec)
        } else if (smoothedBpm != null && (latest.timestampNs - lastGoodBpmTsNs) < 2_500_000_000L) {
            // Keep displaying last valid reading briefly during tiny micro-tremors
            bpmStale = true
            steadyAccumSec = max(0.0, steadyAccumSec - dtSec * 0.4)
        } else {
            smoothedBpm = null
            steadyAccumSec = max(0.0, steadyAccumSec - dtSec * 1.2)
            lockChimeFired = false
        }

        // Trigger real beat dot only when signal is actually clean
        if (isGood && eval.peaksAll.isNotEmpty()) {
            val newestPeakIdx = eval.peaksAll.last()
            val newestPeakTs = eval.uniTs[newestPeakIdx]
            if (newestPeakTs > lastReportedBeatTsNs && (eval.uniLen - 1 - newestPeakIdx) <= 18) {
                lastReportedBeatTsNs = newestPeakTs
            }
        }

        val progress = (steadyAccumSec / TARGET_HOLD_SEC).toFloat().coerceIn(0f, 1f)
        val justLocked = if (progress >= 1f && !lockChimeFired && isGood) {
            lockChimeFired = true
            true
        } else false

        // Consistent percentage scale matching v7.3 (SNR 5 dB ≈ 50%, 8 dB ≈ 75%, 10 dB ≈ 92%, 11+ ≈ 100%)
        val qualityPct = (((eval.snrDb + 1f) / 12f) * 100f).toInt().coerceIn(0, 100)

        val state: SignalState
        val detail: String
        when {
            isCalibrating || !expStable -> {
                state = SignalState.CALIBRATING
                detail = "מתאים בהירות — השאר את האצבע ללא תזוזה"
            }
            !brightEnough -> {
                state = SignalState.POOR_SIGNAL
                detail = if (latest.clipPct >= STRICT_MAX_CLIP_PCT) {
                    "אור חזק מדי — הרפה מעט את הלחיצה"
                } else {
                    "העדשה לא מכוסה מספיק — הזז את האצבע למרכז הפלאש (מומלצת L3)"
                }
            }
            ambientLeak -> {
                state = SignalState.POOR_SIGNAL
                detail = "חודר אור מהצד — כסה את העדשה והפלאש לחלוטין עם האצבע"
            }
            !hasEnoughData -> {
                state = SignalState.CALIBRATING
                detail = "מייצב את הקריאה (${String.format("%.1f", spanSec)}/3.0 שנ׳) — אל תזוז"
            }
            progress >= 1f && isGood -> {
                state = SignalState.LOCKED_GOOD
                detail = "אות יציב ונקי · איכות ${qualityPct}%"
            }
            isGood -> {
                state = SignalState.MEASURING
                val rem = max(1, (TARGET_HOLD_SEC - steadyAccumSec).toInt() + 1)
                detail = "מעולה! אל תזוז — עוד כ-${rem} שנ׳"
            }
            bpmStale -> {
                state = SignalState.MEASURING
                detail = "תזוזה קלה — שמור על לחץ אחיד ועדין"
            }
            else -> {
                state = SignalState.POOR_SIGNAL
                detail = when {
                    !dcStable ->
                        "האצבע זזה — הנח אותה בעדינות בלי ללחוץ חזק"
                    eval.piPct > STRICT_MAX_PI ->
                        "זוהתה תנועה — הנח את היד על שולחן/משטח ואל תזוז"
                    eval.piPct < STRICT_MIN_PI ->
                        "דופק חלש בכרית האצבע — הרפה מעט לחיצה או חמם את האצבע"
                    eval.p2rDb < STRICT_MIN_P2R_DB ->
                        "האות עדיין מעורבב — נסה כרית אצבע אחרת עם לחיצה קלה וקבועה"
                    else ->
                        "ממתין לאות ברור יותר — שמור על לחץ עדין ללא תזוזה"
                }
            }
        }

        val chLabel = if (selectedChannel == SignalChannel.AUTO) "AUTO→${eval.channel.label}" else eval.channel.label

        return PpgMetrics(
            state = state,
            statusDetail = detail,
            bpm = smoothedBpm,
            bpmStale = bpmStale,
            fftBpm = eval.fftBpm,
            rrBpm = eval.rrBpm,
            snrDb = eval.snrDb,
            p2rDb = eval.p2rDb,
            qualityPct = qualityPct,
            piPct = eval.piPct,
            driftRatio = eval.driftRatio,
            dcVarPct = eval.dcVarPct,
            isStrictClean = isGood && !bpmStale,
            stabilityProgress = progress,
            rmssdMs = if (isGood && eval.rrCv < 0.20) eval.rmssdMs else null,
            lastRrMs = if (isGood) eval.lastRrMs else null,
            fpsMeasured = latest.fpsMeasured,
            jitterMs = latest.jitterMs,
            rMean = latest.r,
            gMean = latest.g,
            bMean = latest.b,
            clipPct = latest.clipPct,
            exposureMs = latest.exposureNs / 1_000_000f,
            iso = latest.iso,
            manualLocked = latest.manualLocked,
            activeChannelLabel = chLabel,
            waveform = stableDispWave,
            peakIndices = eval.peaksDisplay,
            spectrumBpm = spectrumBpmAxis,
            spectrumMag = eval.specMag,
            beatTimestampNs = lastReportedBeatTsNs,
            lockedJustNow = justLocked,
            frameCount = count
        )
    }

    private fun evaluateChannel(
        ch: SignalChannel,
        ts: LongArray,
        rArr: DoubleArray,
        gArr: DoubleArray,
        bArr: DoubleArray,
        yArr: DoubleArray
    ): ChannelEval {
        val n = ts.size
        val raw = DoubleArray(n) { i ->
            when (ch) {
                SignalChannel.RED -> rArr[i]
                SignalChannel.GREEN -> gArr[i]
                SignalChannel.BLUE -> bArr[i]
                SignalChannel.LUMA -> yArr[i]
                SignalChannel.RG_RATIO -> (rArr[i] / max(1.0, gArr[i])) * 60.0
                SignalChannel.AUTO -> rArr[i]
            }
        }

        val tEnd = ts[n - 1]
        val spanSec = min((tEnd - ts[0]) / 1e9, WINDOW_SAMPLES / RESAMPLE_HZ)
        val uniLen = min(WINDOW_SAMPLES, max(60, (spanSec * RESAMPLE_HZ).toInt()))
        val dtNs = (1e9 / RESAMPLE_HZ).toLong()
        val gridStartNs = tEnd - (uniLen - 1) * dtNs

        val uni = DoubleArray(uniLen)
        val uniTs = LongArray(uniLen)
        var ptr = 0
        for (i in 0 until uniLen) {
            val t = gridStartNs + i * dtNs
            uniTs[i] = t
            while (ptr < n - 2 && ts[ptr + 1] < t) ptr++
            val t0 = ts[ptr]
            val t1 = ts[ptr + 1]
            val alpha = if (t1 > t0) ((t - t0).toDouble() / (t1 - t0).toDouble()).coerceIn(0.0, 1.0) else 0.0
            uni[i] = raw[ptr] + alpha * (raw[ptr + 1] - raw[ptr])
        }

        val dcMean = uni.average()
        // Beer-Lambert log transform: converts multiplicative pressure/brightness drift into additive offset
        val logUni = DoubleArray(uniLen) { ln(max(1.0, uni[it])) }
        // Gentle 5.0× MAD derivative clamp removes sudden micro-twitches/taps without clipping systolic upstrokes
        val despiked = DoubleArray(uniLen)
        despiked[0] = logUni[0]
        if (uniLen >= 10) {
            val diffs = DoubleArray(uniLen - 1) { i -> logUni[i + 1] - logUni[i] }
            val sortedDiffs = diffs.sortedArray()
            val medDiff = sortedDiffs[sortedDiffs.size / 2]
            val absDev = DoubleArray(diffs.size) { i -> abs(diffs[i] - medDiff) }
            absDev.sort()
            val madSigma = max(1e-5, 1.4826 * absDev[absDev.size / 2])
            val limit = 5.0 * madSigma
            for (i in diffs.indices) {
                val clamped = (diffs[i] - medDiff).coerceIn(-limit, limit) + medDiff
                despiked[i + 1] = despiked[i] + clamped
            }
        } else {
            for (i in 1 until uniLen) despiked[i] = logUni[i]
        }
        val logMean = despiked.average()
        val inverted = DoubleArray(uniLen) { -(despiked[it] - logMean) }

        // Linear detrend preserves slow resting heart rates (55–68 BPM) without moving-average distortion
        var sumT = 0.0; var sumY = 0.0; var sumTT = 0.0; var sumTY = 0.0
        for (i in 0 until uniLen) {
            val t = i.toDouble()
            sumT += t; sumY += inverted[i]
            sumTT += t * t; sumTY += t * inverted[i]
        }
        val denomLin = max(1e-9, uniLen * sumTT - sumT * sumT)
        val slopeLin = (uniLen * sumTY - sumT * sumY) / denomLin
        val interceptLin = (sumY - slopeLin * sumT) / uniLen
        val detrended = DoubleArray(uniLen) { i -> inverted[i] - (slopeLin * i + interceptLin) }

        // DC brightness drift across the analysis window (P95 - P5 as % of mean)
        val uniSorted = uni.sortedArray()
        val uP5 = uniSorted[(uniSorted.size * 0.05).toInt().coerceIn(0, uniSorted.lastIndex)]
        val uP95 = uniSorted[(uniSorted.size * 0.95).toInt().coerceIn(0, uniSorted.lastIndex)]
        val dcVarPct = if (abs(dcMean) > 1.0) {
            (((uP95 - uP5) / abs(dcMean)) * 100.0).toFloat().coerceIn(0f, 300f)
        } else 0f

        val filtered = applyBandpass(detrended, RESAMPLE_HZ, MIN_HR_HZ, MAX_HR_HZ)

        // Trim filter edges for robust PI% & RMS calculation
        val trimStart = min(uniLen / 5, 48)
        val trimEnd = max(trimStart + 30, uniLen - 8)
        val statVals = filtered.sliceArray(trimStart until trimEnd)
        var acSumSq = 0.0
        for (v in statVals) acSumSq += v * v
        val acRms = sqrt(acSumSq / max(1, statVals.size))

        // Robust P90 - P10 amplitude for PI% (in log domain, Δln(I) ≈ ΔI/I directly!)
        val sortedAbs = statVals.sortedArray()
        val p10 = sortedAbs[(sortedAbs.size * 0.10).toInt().coerceIn(0, sortedAbs.lastIndex)]
        val p90 = sortedAbs[(sortedAbs.size * 0.90).toInt().coerceIn(0, sortedAbs.lastIndex)]
        val robustP2P = max(0.0, p90 - p10)
        val piPct = (robustP2P * 100.0).coerceIn(0.0, 15.0).toFloat()

        // Placeholder dispWave; final normalized waveform is computed once for the winning channel
        val dispStart = max(0, uniLen - DISPLAY_SAMPLES)
        val dispWave = FloatArray(0)

        // Trim filter edge distortion at both start and end when detecting peaks
        val peaksAll = detectPeaks(filtered, trimStart, trimEnd, acRms)
        val peaksDisplay = peaksAll.filter { it >= dispStart }.map { it - dispStart }.toIntArray()

        // RR intervals with median outlier rejection
        val rrRaw = mutableListOf<Double>()
        for (i in 1 until peaksAll.size) {
            val dtMs = (peaksAll[i] - peaksAll[i - 1]) * 1000.0 / RESAMPLE_HZ
            if (dtMs in 290.0..1450.0) rrRaw.add(dtMs)
        }
        var rrBpm: Float? = null
        var lastRrMs: Float? = null
        var rmssdMs: Float? = null
        var rrCv = 1.0
        if (rrRaw.size >= 3) {
            val medRr = rrRaw.sorted()[rrRaw.size / 2]
            val cleanRr = rrRaw.filter { abs(it - medRr) / medRr < 0.22 }
            if (cleanRr.size >= 2) {
                val meanRr = cleanRr.average()
                rrBpm = (60_000.0 / meanRr).toFloat()
                lastRrMs = cleanRr.last().toFloat()
                val variance = cleanRr.sumOf { (it - meanRr) * (it - meanRr) } / cleanRr.size
                rrCv = sqrt(variance) / meanRr
                val diffsSq = mutableListOf<Double>()
                for (i in 1 until rrRaw.size) {
                    val a = rrRaw[i - 1]; val b = rrRaw[i]
                    if (abs(a - medRr) / medRr < 0.20 && abs(b - medRr) / medRr < 0.20) {
                        val d = b - a
                        diffsSq.add(d * d)
                    }
                }
                if (diffsSq.size >= 3) rmssdMs = sqrt(diffsSq.average()).toFloat()
            }
        }

        // FFT periodogram
        var fftBpm: Float? = null
        var snrDb = -20f
        var p2rDb = 0f
        var driftRatio = 0f
        val specMag = FloatArray(spectrumBpmAxis.size)
        if (uniLen >= MIN_SAMPLES_FOR_BPM) {
            fftRe.fill(0.0)
            fftIm.fill(0.0)
            val winDenom = max(1, uniLen - 1).toDouble()
            val curWin = DoubleArray(uniLen) { i -> 0.5 * (1.0 - cos(2.0 * PI * i / winDenom)) }
            for (i in 0 until uniLen) fftRe[i] = filtered[i] * curWin[i]
            fftRadix2(fftRe, fftIm)

            val power = DoubleArray(FFT_SIZE / 2)
            for (k in 0 until FFT_SIZE / 2) power[k] = fftRe[k] * fftRe[k] + fftIm[k] * fftIm[k]

            var peakBin = specStartBin
            var peakPower = 0.0
            for (k in specStartBin..specEndBin) {
                if (power[k] > peakPower) {
                    peakPower = power[k]
                    peakBin = k
                }
            }

            val maxSpec = max(1e-9, peakPower)
            for (i in specMag.indices) {
                specMag[i] = sqrt(power[specStartBin + i] / maxSpec).toFloat().coerceIn(0f, 1f)
            }

            val y0 = ln(max(1e-12, power[peakBin - 1]))
            val y1 = ln(max(1e-12, power[peakBin]))
            val y2 = ln(max(1e-12, power[peakBin + 1]))
            val denom = (y0 - 2.0 * y1 + y2)
            val delta = if (abs(denom) > 1e-12) (0.5 * (y0 - y2) / denom).coerceIn(-0.5, 0.5) else 0.0
            val binHz = RESAMPLE_HZ / FFT_SIZE
            val refinedHz = (peakBin + delta) * binHz
            fftBpm = (refinedHz * 60.0).toFloat()

            val harmCenter = (refinedHz * 2.0 / binHz).toInt()
            val fundHalf = max(3, FFT_SIZE / 340)
            val p2rHalf = max(4, FFT_SIZE / 250)
            var sigPower = 0.0; var sigBins = 0.0
            var noisePower = 0.0; var noiseBins = 0
            for (k in specStartBin..specEndBin) {
                val inFund = abs(k - peakBin) <= fundHalf
                val inHarm = harmCenter in specStartBin..specEndBin && abs(k - harmCenter) <= fundHalf
                if (inFund) {
                    sigPower += power[k]; sigBins += 1.0
                } else if (inHarm) {
                    sigPower += power[k] * 0.5; sigBins += 0.5
                } else {
                    noisePower += power[k]; noiseBins++
                }
            }
            val avgSig = sigPower / max(1.0, sigBins)
            val avgNoise = noisePower / max(1, noiseBins)
            snrDb = (10.0 * log10(max(1e-9, avgSig) / max(1e-9, avgNoise)))
                .toFloat().coerceIn(-15f, 30f)

            // Peak-to-2nd-competing-peak prominence (dB) — exposes drift/ambiguous peaks even when mean SNR looks decent
            var maxOtherPwr = 0.0
            for (k in specStartBin..specEndBin) {
                val nearFund = abs(k - peakBin) <= p2rHalf
                val nearHarm = harmCenter in specStartBin..specEndBin && abs(k - harmCenter) <= p2rHalf
                if (!nearFund && !nearHarm && power[k] > maxOtherPwr) {
                    maxOtherPwr = power[k]
                }
            }
            p2rDb = if (maxOtherPwr > 0.0) {
                (10.0 * log10(max(1e-9, peakPower) / max(1e-9, maxOtherPwr))).toFloat().coerceIn(-10f, 30f)
            } else 20f

            // Low-frequency drift logged for diagnostics only (not used as a hard gate)
            fftRe.fill(0.0)
            fftIm.fill(0.0)
            for (i in 0 until uniLen) fftRe[i] = detrended[i] * curWin[i]
            fftRadix2(fftRe, fftIm)
            val dStart = max(1, (0.15 / binHz).toInt())
            val dEnd = max(dStart + 1, (0.72 / binHz).toInt())
            var maxDriftPwr = 0.0
            for (k in dStart..dEnd) {
                val p = fftRe[k] * fftRe[k] + fftIm[k] * fftIm[k]
                if (p > maxDriftPwr) maxDriftPwr = p
            }
            val rawPeakPwr = fftRe[peakBin] * fftRe[peakBin] + fftIm[peakBin] * fftIm[peakBin]
            driftRatio = (maxDriftPwr / max(1e-9, rawPeakPwr)).toFloat().coerceIn(0f, 999f)
        }

        return ChannelEval(
            channel = ch,
            filtered = filtered,
            dispWave = dispWave,
            peaksDisplay = peaksDisplay,
            peaksAll = peaksAll,
            uniTs = uniTs,
            uniLen = uniLen,
            fftBpm = fftBpm,
            rrBpm = rrBpm,
            lastRrMs = lastRrMs,
            rmssdMs = rmssdMs,
            rrCv = rrCv,
            snrDb = snrDb,
            p2rDb = p2rDb,
            piPct = piPct,
            driftRatio = driftRatio,
            dcVarPct = dcVarPct,
            acRms = acRms,
            specMag = specMag
        )
    }

    private fun detectPeaks(signal: DoubleArray, startIdx: Int, endIdx: Int, acRms: Double): List<Int> {
        val peaks = mutableListOf<Int>()
        if (acRms < 1e-5) return peaks
        val minDistance = (0.30 * RESAMPLE_HZ).toInt()
        val minHeight = acRms * 0.52

        var i = max(2, startIdx)
        val stop = min(signal.size - 3, endIdx)
        while (i <= stop) {
            val v = signal[i]
            if (v > minHeight &&
                v >= signal[i - 1] && v > signal[i + 1] &&
                v >= signal[i - 2] && v >= signal[i + 2]
            ) {
                if (peaks.isEmpty() || (i - peaks.last()) >= minDistance) {
                    peaks.add(i)
                    i += minDistance / 2
                    continue
                } else if (v > signal[peaks.last()]) {
                    peaks[peaks.lastIndex] = i
                }
            }
            i++
        }
        return peaks
    }

    private fun applyBandpass(input: DoubleArray, fs: Double, lowCutHz: Double, highCutHz: Double): DoubleArray {
        // 4th-order zero-phase Butterworth high-pass rejects slow breathing/pressure drift much more cleanly
        val hp1 = Biquad.highPass(fs, lowCutHz, 0.5412)
        val hp2 = Biquad.highPass(fs, lowCutHz, 1.3065)
        val lp = Biquad.lowPass(fs, highCutHz, 0.7071)
        val fwd = DoubleArray(input.size)
        for (i in input.indices) fwd[i] = lp.process(hp2.process(hp1.process(input[i])))
        hp1.reset(); hp2.reset(); lp.reset()
        val out = DoubleArray(input.size)
        for (i in input.indices.reversed()) out[i] = lp.process(hp2.process(hp1.process(fwd[i])))
        return out
    }

    private class Biquad(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double
    ) {
        private var z1 = 0.0
        private var z2 = 0.0
        fun reset() { z1 = 0.0; z2 = 0.0 }
        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }
        companion object {
            fun lowPass(fs: Double, fc: Double, q: Double = 0.7071): Biquad {
                val w0 = 2.0 * PI * fc / fs
                val cosW = cos(w0); val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha
                val b0 = (1.0 - cosW) / 2.0 / a0
                return Biquad(b0, (1.0 - cosW) / a0, b0, (-2.0 * cosW) / a0, (1.0 - alpha) / a0)
            }
            fun highPass(fs: Double, fc: Double, q: Double = 0.7071): Biquad {
                val w0 = 2.0 * PI * fc / fs
                val cosW = cos(w0); val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha
                val b0 = (1.0 + cosW) / 2.0 / a0
                return Biquad(b0, -(1.0 + cosW) / a0, b0, (-2.0 * cosW) / a0, (1.0 - alpha) / a0)
            }
        }
    }

    private fun fftRadix2(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wlenRe = cos(ang); val wlenIm = sin(ang)
            var i = 0
            while (i < n) {
                var wRe = 1.0; var wIm = 0.0
                val half = len shr 1
                for (k in 0 until half) {
                    val uRe = re[i + k]; val uIm = im[i + k]
                    val vRe = re[i + k + half] * wRe - im[i + k + half] * wIm
                    val vIm = re[i + k + half] * wIm + im[i + k + half] * wRe
                    re[i + k] = uRe + vRe; im[i + k] = uIm + vIm
                    re[i + k + half] = uRe - vRe; im[i + k + half] = uIm - vIm
                    val nextWRe = wRe * wlenRe - wIm * wlenIm
                    wIm = wRe * wlenIm + wIm * wlenRe
                    wRe = nextWRe
                }
                i += len
            }
            len = len shl 1
        }
    }
}
