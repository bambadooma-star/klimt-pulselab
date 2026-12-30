package com.klimt.pulselab

import java.util.Calendar

enum class SignalChannel(val label: String) {
    AUTO("AUTO"),
    RED("R"),
    GREEN("G"),
    BLUE("B"),
    RG_RATIO("R/G"),
    LUMA("Y")
}

enum class FlashMode(val label: String) {
    OFF("כבוי"),
    SESSION("בסשן"),
    AUTO("אוטומטי"),
    ON("דלוק")
}

enum class ActivityContext(val label: String, val shortLabel: String) {
    REST("ללא פעילות (מנוחה)", "ללא פעילות"),
    POST_ACTIVITY("אחרי פעילות", "אחרי פעילות")
}

enum class ContextTag(val label: String) {
    WAKE_UP("בקימה"),
    CAFFEINE("קפאין"),
    TIRED("עייף"),
    STRESS("סטרס"),
    POST_MEAL("אחרי אוכל")
}

data class DailyTrendPoint(
    val dayKey: String,     // e.g. "29/12"
    val dayStartMs: Long,
    val count: Int,
    val lowAvg: Float,
    val normalAvg: Float,
    val highAvg: Float
)

data class TagImpact(
    val tag: ContextTag,
    val taggedCount: Int,
    val taggedAvg: Float,
    val baselineAvg: Float,
    val deltaBpm: Float
)

data class AccuracyReport(
    val pairCount: Int,
    val meanBiasBpm: Float,   // camera - manual
    val maeBpm: Float,        // mean |camera - manual|
    val perLensMae: Map<String, Pair<Int, Float>>
)

enum class DayPart(val label: String, val rangeLabel: String) {
    MORNING("בוקר", "05:00–11:59"),
    NOON("צהריים", "12:00–16:59"),
    EVENING("ערב", "17:00–21:59"),
    NIGHT("לילה", "22:00–04:59");

    companion object {
        fun fromTimestamp(tsMs: Long): DayPart {
            val cal = Calendar.getInstance().apply { timeInMillis = tsMs }
            val h = cal.get(Calendar.HOUR_OF_DAY)
            return when (h) {
                in 5..11 -> MORNING
                in 12..16 -> NOON
                in 17..21 -> EVENING
                else -> NIGHT
            }
        }
    }
}

enum class Sex(val label: String) {
    UNSPECIFIED("לא צוין"),
    MALE("זכר"),
    FEMALE("נקבה")
}

enum class FitnessLevel(val label: String) {
    BEGINNER("מתחיל"),
    AVERAGE("ממוצע"),
    ATHLETIC("ספורטיבי")
}

data class UserProfile(
    val age: Int? = null,
    val sex: Sex = Sex.UNSPECIFIED,
    val fitnessLevel: FitnessLevel = FitnessLevel.AVERAGE,
    val manualRestingBpm: Float? = null,
    val referenceBpm: Float? = null
)

enum class SignalState(val hebrewLabel: String, val colorHex: Int) {
    IDLE("מוכן למדידה", 0xFF8B98AD.toInt()),
    NO_FINGER("הנח אצבע על העדשה והפלאש", 0xFF94A3B8.toInt()),
    CALIBRATING("מכייל ומייצב...", 0xFFF5B041.toInt()),
    CLIPPING("אור חזק מדי — מתאים חשיפה", 0xFFFF7A59.toInt()),
    POOR_SIGNAL("אות לא יציב — אל תזוז", 0xFFF5B041.toInt()),
    MEASURING("מודד דופק...", 0xFF38BDF8.toInt()),
    LOCKED_GOOD("אות יציב ✓", 0xFF18D48F.toInt()),
    ERROR("שגיאת מצלמה", 0xFFFF4757.toInt())
}

enum class ConsistencyLevel(val label: String, val shortLabel: String, val colorHex: Int) {
    CONSISTENT("עקבי — אמין ✓", "עקבי", 0xFF18D48F.toInt()),
    PARTIAL("עקבי חלקית", "חלקי", 0xFFF5B041.toInt()),
    INCONSISTENT("לא עקבי — מדוד שוב", "לא עקבי", 0xFFFF5C77.toInt())
}

enum class ProfileVerdict(val label: String, val colorHex: Int) {
    NORMAL("בטווח תקין", 0xFF18D48F.toInt()),
    SLIGHT_LOW("מעט נמוך מהרגיל", 0xFF38BDF8.toInt()),
    SLIGHT_HIGH("מעט גבוה מהרגיל", 0xFFF5B041.toInt()),
    UNUSUAL("חריג — בדוק שוב במנוחה", 0xFFFF5C77.toInt()),
    POST_EXERCISE("מדידה אחרי פעילות", 0xFF38BDF8.toInt())
}

data class ProfileEvaluation(
    val verdict: ProfileVerdict,
    val detail: String,
    val deltaFromBaseline: Float? = null,
    val zScore: Float? = null
)

data class RangeStats(
    val count: Int,
    val lowAvg: Float,
    val normalAvg: Float,
    val highAvg: Float,
    val minBpm: Float,
    val maxBpm: Float,
    val stdBpm: Float
)

data class DayPartInsight(
    val dayPart: DayPart,
    val allStats: RangeStats?,
    val restStats: RangeStats?,
    val postActivityStats: RangeStats?
)

data class LensInfo(
    val id: String,
    val displayName: String,
    val focalLengthMm: Float,
    val aperture: Float,
    val hardwareLevel: Int,
    val hasFlash: Boolean,
    val minExpNs: Long,
    val maxExpNs: Long,
    val minIso: Int,
    val maxIso: Int,
    val isPhysicalSubCamera: Boolean,
    val parentLogicalId: String? = null
)

data class PpgFrame(
    val timestampNs: Long,
    val r: Float,
    val g: Float,
    val b: Float,
    val y: Float,
    val clipPct: Float,
    val exposureNs: Long,
    val iso: Int,
    val fpsMeasured: Float,
    val jitterMs: Float,
    val manualLocked: Boolean,
    val fingerDetected: Boolean,
    val previewPixels: IntArray? = null,
    val previewWidth: Int = 0,
    val previewHeight: Int = 0
)

data class PpgMetrics(
    val state: SignalState = SignalState.IDLE,
    val statusDetail: String = "",
    val bpm: Float? = null,
    val bpmStale: Boolean = false,
    val fftBpm: Float? = null,
    val rrBpm: Float? = null,
    val snrDb: Float = -20f,
    val p2rDb: Float = 0f,
    val qualityPct: Int = 0,
    val piPct: Float = 0f,
    val driftRatio: Float = 0f,
    val dcVarPct: Float = 0f,
    val isStrictClean: Boolean = false,
    val stabilityProgress: Float = 0f,
    val rmssdMs: Float? = null,
    val lastRrMs: Float? = null,
    val fpsMeasured: Float = 0f,
    val jitterMs: Float = 0f,
    val rMean: Float = 0f,
    val gMean: Float = 0f,
    val bMean: Float = 0f,
    val clipPct: Float = 0f,
    val exposureMs: Float = 0f,
    val iso: Int = 0,
    val manualLocked: Boolean = false,
    val activeChannelLabel: String = "R",
    val waveform: FloatArray = FloatArray(0),
    val peakIndices: IntArray = IntArray(0),
    val spectrumBpm: FloatArray = FloatArray(0),
    val spectrumMag: FloatArray = FloatArray(0),
    val beatTimestampNs: Long = 0L,
    val lockedJustNow: Boolean = false,
    val activeLensLabel: String = "",
    val frameCount: Int = 0
)

data class SavedSession(
    val timestampMs: Long,
    val durationSec: Int,
    val cleanSec: Float,
    val sampleCount: Int,
    val lensId: String,
    val channel: String,
    val manualLock: Boolean,
    val consistency: ConsistencyLevel,
    val consistencyReason: String,
    val avgBpm: Float?,
    val lowAvgBpm: Float?,
    val highAvgBpm: Float?,
    val stdBpm: Float,
    val spreadBpm: Float,
    val snrDb: Float,
    val piPct: Float,
    val rmssdMs: Float?,
    val refBpm: Float?,
    val csvFileName: String?,
    val activity: ActivityContext = ActivityContext.REST,
    val tags: Set<ContextTag> = emptySet(),
    val id: String = java.util.UUID.randomUUID().toString()
) {
    val dayPart: DayPart get() = DayPart.fromTimestamp(timestampMs)
}
