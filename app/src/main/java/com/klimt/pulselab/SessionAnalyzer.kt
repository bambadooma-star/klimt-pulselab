package com.klimt.pulselab

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Computes consistent final session statistics from raw clean BPM snapshots.
 * - Filters extreme spikes with Tukey IQR fence (when enough samples exist).
 * - Normal/Final average: 10% trimmed mean (drops lowest 10% and highest 10%).
 * - Low average: mean of bottom 25% (exhale / lower resting band).
 * - High average: mean of top 25% (inhale / upper resting band).
 * - Enforces strict consistency gating before crowning a final number.
 */
object SessionAnalyzer {

    fun summarize(
        bpmSamples: List<Float>,
        snrSamples: List<Float>,
        piSamples: List<Float>,
        rmssdSamples: List<Float>,
        durationSec: Int,
        cleanSec: Float,
        lensId: String,
        channel: String,
        manualLock: Boolean,
        refBpm: Float?,
        csvFileName: String?
    ): SavedSession {
        val avgSnr = if (snrSamples.isNotEmpty()) snrSamples.average().toFloat() else -10f
        val avgPi = if (piSamples.isNotEmpty()) piSamples.average().toFloat() else 0f
        val avgRmssd = if (rmssdSamples.size >= 5) rmssdSamples.average().toFloat() else null

        if (bpmSamples.size < 18) {
            return SavedSession(
                timestampMs = System.currentTimeMillis(),
                durationSec = durationSec,
                cleanSec = cleanSec,
                sampleCount = bpmSamples.size,
                lensId = lensId,
                channel = channel,
                manualLock = manualLock,
                consistency = ConsistencyLevel.INCONSISTENT,
                consistencyReason = "מעט מדי דוגמאות נקיות (${bpmSamples.size}) — החזק יציב יותר",
                avgBpm = null,
                lowAvgBpm = null,
                highAvgBpm = null,
                stdBpm = 0f,
                spreadBpm = 0f,
                snrDb = avgSnr,
                piPct = avgPi,
                rmssdMs = avgRmssd,
                refBpm = refBpm,
                csvFileName = csvFileName
            )
        }

        // Tukey IQR outlier filtering
        val sortedRaw = bpmSamples.sorted()
        val q1 = percentile(sortedRaw, 0.25)
        val q3 = percentile(sortedRaw, 0.75)
        val iqr = max(0.5f, q3 - q1)
        val loFence = q1 - 1.5f * iqr
        val hiFence = q3 + 1.5f * iqr
        val clean = sortedRaw.filter { it in loFence..hiFence }.ifEmpty { sortedRaw }

        val n = clean.size
        // 10% trimmed mean -> final / normal average
        val trim = (n * 0.10).toInt().coerceAtMost(n / 4)
        val core = clean.subList(trim, n - trim)
        val normalAvg = core.average().toFloat()

        // Low average (bottom 25%) and High average (top 25%)
        val qCount = max(3, n / 4)
        val lowAvg = clean.take(qCount).average().toFloat()
        val highAvg = clean.takeLast(qCount).average().toFloat()
        val spread = highAvg - lowAvg

        // Standard deviation on cleaned samples
        val meanAll = clean.average()
        val variance = clean.sumOf { (it - meanAll) * (it - meanAll) } / n
        val std = sqrt(variance).toFloat()

        val consistency: ConsistencyLevel
        val reason: String
        val piInRange = avgPi in 0.20f..8.5f
        when {
            n >= 45 && cleanSec >= 10f && avgSnr >= 7.2f && piInRange && spread <= 10.0f && std <= 4.2f -> {
                consistency = ConsistencyLevel.CONSISTENT
                reason = "דיוק גבוה · פיזור ${fmt1(spread)} BPM · SNR ${fmt1(avgSnr)} dB"
            }
            n >= 28 && avgSnr >= 5.5f && avgPi <= 9.5f && spread <= 15.5f && std <= 6.8f -> {
                consistency = ConsistencyLevel.PARTIAL
                reason = when {
                    avgSnr < 7.2f -> "איכות אות בינונית (SNR ${fmt1(avgSnr)} dB) — מומלץ למדוד שוב"
                    avgPi > 8.5f -> "רעש תנועה בינוני (PI ${fmt1(avgPi)}%)"
                    spread > 10.0f -> "פיזור בינוני (${fmt1(spread)} BPM) — מומלץ למדוד שוב לדיוק מרבי"
                    else -> "מעט קצר — מומלץ סשן מלא"
                }
            }
            else -> {
                consistency = ConsistencyLevel.INCONSISTENT
                reason = when {
                    avgSnr < 5.5f -> "איכות אות חלשה מדי (SNR ${fmt1(avgSnr)} dB) — נפסל לדיוק"
                    avgPi > 9.5f -> "רעש תנועה גבוה מדי (PI ${fmt1(avgPi)}%) — החזק אצבע יציב"
                    spread > 15.5f -> "הדופק השתנה יותר מדי (${fmt1(spread)} BPM) — מדוד במנוחה ללא תזוזה"
                    std > 6.8f -> "סטיית תקן גבוהה (±${fmt1(std)} BPM)"
                    else -> "לא מספיק דוגמאות נקיות (${n})"
                }
            }
        }

        val showValues = consistency != ConsistencyLevel.INCONSISTENT
        return SavedSession(
            timestampMs = System.currentTimeMillis(),
            durationSec = durationSec,
            cleanSec = cleanSec,
            sampleCount = n,
            lensId = lensId,
            channel = channel,
            manualLock = manualLock,
            consistency = consistency,
            consistencyReason = reason,
            avgBpm = if (showValues) normalAvg else null,
            lowAvgBpm = if (showValues) lowAvg else null,
            highAvgBpm = if (showValues) highAvg else null,
            stdBpm = std,
            spreadBpm = spread,
            snrDb = avgSnr,
            piPct = avgPi,
            rmssdMs = avgRmssd,
            refBpm = refBpm,
            csvFileName = csvFileName
        )
    }

    private fun percentile(sorted: List<Float>, p: Double): Float {
        if (sorted.isEmpty()) return 0f
        if (sorted.size == 1) return sorted[0]
        val pos = p * (sorted.size - 1)
        val lo = pos.toInt()
        val hi = min(sorted.lastIndex, lo + 1)
        val frac = (pos - lo).toFloat()
        return sorted[lo] + frac * (sorted[hi] - sorted[lo])
    }

    private fun fmt1(v: Float): String = String.format(java.util.Locale.US, "%.1f", v)
}
