package com.klimt.pulselab

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Computes personal healthy HR ranges, day-part & activity insights, and anomaly flags.
 * Only uses CONSISTENT sessions by default (optional toggle to include PARTIAL).
 */
object InsightsEngine {

    /** Expected resting HR range (min, max) derived from fitness level, sex, and age. */
    fun expectedRestingRange(profile: UserProfile): Pair<Float, Float> {
        var lo: Float
        var hi: Float
        when (profile.fitnessLevel) {
            FitnessLevel.ATHLETIC -> { lo = 46f; hi = 66f }
            FitnessLevel.AVERAGE -> { lo = 58f; hi = 82f }
            FitnessLevel.BEGINNER -> { lo = 66f; hi = 92f }
        }
        // Subtle physiological adjustments
        if (profile.sex == Sex.FEMALE) {
            lo += 3f
            hi += 3f
        }
        val age = profile.age
        if (age != null) {
            when {
                age < 25 -> { lo += 1f; hi += 2f }
                age >= 55 -> { lo += 1f; hi += 2f }
            }
        }
        return lo to hi
    }

    /** Tanaka formula for estimated maximum heart rate. */
    fun estimatedMaxHr(profile: UserProfile): Int? {
        val age = profile.age ?: return null
        return (208.0 - 0.7 * age).roundToInt().coerceIn(130, 210)
    }

    /** Personal baseline: manual entry if set, else average of consistent REST sessions. */
    fun personalBaseline(profile: UserProfile, allSessions: List<SavedSession>, includePartial: Boolean = false): Float? {
        if (profile.manualRestingBpm != null && profile.manualRestingBpm in 35f..140f) {
            return profile.manualRestingBpm
        }
        val restVals = filterEligible(allSessions, ActivityContext.REST, includePartial)
            .mapNotNull { it.avgBpm }
        return if (restVals.size >= 2) restVals.average().toFloat() else restVals.firstOrNull()
    }

    fun filterEligible(
        sessions: List<SavedSession>,
        activityFilter: ActivityContext?,
        includePartial: Boolean
    ): List<SavedSession> {
        return sessions.filter { s ->
            val okConsistency = s.consistency == ConsistencyLevel.CONSISTENT ||
                (includePartial && s.consistency == ConsistencyLevel.PARTIAL)
            val okActivity = activityFilter == null || s.activity == activityFilter
            okConsistency && okActivity && s.avgBpm != null
        }
    }

    fun computeStats(sessions: List<SavedSession>): RangeStats? {
        val finals = sessions.mapNotNull { it.avgBpm }.sorted()
        if (finals.isEmpty()) return null
        val lows = sessions.mapNotNull { it.lowAvgBpm ?: it.avgBpm }
        val highs = sessions.mapNotNull { it.highAvgBpm ?: it.avgBpm }
        val mean = finals.average().toFloat()
        val variance = finals.sumOf { (it - mean).toDouble() * (it - mean).toDouble() } / finals.size
        val std = sqrt(variance).toFloat()
        return RangeStats(
            count = finals.size,
            lowAvg = lows.average().toFloat(),
            normalAvg = mean,
            highAvg = highs.average().toFloat(),
            minBpm = finals.first(),
            maxBpm = finals.last(),
            stdBpm = std
        )
    }

    fun computeDayPartInsights(
        allSessions: List<SavedSession>,
        includePartial: Boolean
    ): List<DayPartInsight> {
        val eligibleAll = filterEligible(allSessions, null, includePartial)
        return DayPart.values().map { part ->
            val partSessions = eligibleAll.filter { it.dayPart == part }
            val restSessions = partSessions.filter { it.activity == ActivityContext.REST }
            val postSessions = partSessions.filter { it.activity == ActivityContext.POST_ACTIVITY }
            DayPartInsight(
                dayPart = part,
                allStats = computeStats(partSessions),
                restStats = computeStats(restSessions),
                postActivityStats = computeStats(postSessions)
            )
        }
    }

    fun evaluateAgainstProfile(
        session: SavedSession,
        profile: UserProfile,
        allSessions: List<SavedSession>
    ): ProfileEvaluation? {
        val bpm = session.avgBpm ?: return null
        if (session.activity == ActivityContext.POST_ACTIVITY) {
            val maxHr = estimatedMaxHr(profile)
            val pct = maxHr?.let { ((bpm / it) * 100f).roundToInt() }
            val detail = if (pct != null) {
                "כ-${pct}% מדופק מרבי משוער ($maxHr BPM)"
            } else {
                "לא מושווה לטווח מנוחה (סומן כאחרי פעילות)"
            }
            return ProfileEvaluation(ProfileVerdict.POST_EXERCISE, detail)
        }

        val (expLo, expHi) = expectedRestingRange(profile)
        val restOthers = filterEligible(allSessions, ActivityContext.REST, includePartial = false)
            .filter { it.id != session.id }
        val baseline = profile.manualRestingBpm
            ?: if (restOthers.size >= 2) restOthers.mapNotNull { it.avgBpm }.average().toFloat() else null
        val baseStd = if (restOthers.size >= 3) {
            val m = restOthers.mapNotNull { it.avgBpm }.average()
            sqrt(restOthers.mapNotNull { it.avgBpm }.sumOf { (it - m) * (it - m) } / restOthers.size).toFloat()
        } else null

        val delta = baseline?.let { bpm - it }
        val z = if (delta != null && baseStd != null && baseStd >= 1.5f) delta / baseStd else null

        val farOutsideProfile = bpm > expHi + 14f || bpm < expLo - 10f
        val mildHighProfile = bpm > expHi && bpm <= expHi + 14f
        val mildLowProfile = bpm < expLo && bpm >= expLo - 10f

        val farFromBaseline = delta != null && (abs(delta) >= 12f || (z != null && abs(z) >= 1.9f))
        val mildHighBaseline = delta != null && delta >= 7f
        val mildLowBaseline = delta != null && delta <= -7f

        val verdict = when {
            farOutsideProfile || farFromBaseline -> ProfileVerdict.UNUSUAL
            mildHighProfile || mildHighBaseline -> ProfileVerdict.SLIGHT_HIGH
            mildLowProfile || mildLowBaseline -> ProfileVerdict.SLIGHT_LOW
            else -> ProfileVerdict.NORMAL
        }

        val detail = buildString {
            append(String.format(Locale.US, "טווח מצופה: %.0f–%.0f", expLo, expHi))
            if (delta != null) {
                append(String.format(Locale.US, " · %+.1f מהרגיל שלך (%.0f)", delta, baseline))
            }
            if (z != null && abs(z) >= 1.5f) {
                append(String.format(Locale.US, " · %.1fσ", z))
            }
        }
        return ProfileEvaluation(verdict, detail, delta, z)
    }

    /** Finds sessions that deviate notably from CONSISTENT-only peers in the same day-part+activity. */
    fun findOutliers(allSessions: List<SavedSession>, includePartial: Boolean): List<Pair<SavedSession, Float>> {
        val eligible = filterEligible(allSessions, null, includePartial)
        val consistentPool = filterEligible(allSessions, null, includePartial = false)
        val out = mutableListOf<Pair<SavedSession, Float>>()
        for (s in eligible) {
            val bpm = s.avgBpm ?: continue
            val peers = consistentPool.filter {
                it.dayPart == s.dayPart && it.activity == s.activity && it.id != s.id
            }
            if (peers.size < 2) continue
            val mean = peers.mapNotNull { it.avgBpm }.average().toFloat()
            val delta = bpm - mean
            val variance = peers.mapNotNull { it.avgBpm }.sumOf { (it - mean).toDouble() * (it - mean).toDouble() } / peers.size
            val sd = max(2.5f, sqrt(variance).toFloat())
            if (abs(delta) >= 10f || abs(delta) >= 1.8f * sd) {
                out.add(s to delta)
            }
        }
        return out.sortedByDescending { abs(it.second) }.take(5)
    }

    /** Computes daily resting/filtered trend points for the last [days] days. */
    fun computeDailyTrends(
        allSessions: List<SavedSession>,
        days: Int,
        activityFilter: ActivityContext?,
        includePartial: Boolean
    ): List<DailyTrendPoint> {
        val now = System.currentTimeMillis()
        val cutoff = now - days.toLong() * 86_400_000L
        val eligible = filterEligible(allSessions, activityFilter, includePartial)
            .filter { it.timestampMs >= cutoff }
        if (eligible.isEmpty()) return emptyList()

        val cal = java.util.Calendar.getInstance()
        val fmt = java.text.SimpleDateFormat("dd/MM", Locale.US)
        val grouped = LinkedHashMap<String, MutableList<SavedSession>>()
        eligible.sortedBy { it.timestampMs }.forEach { s ->
            cal.timeInMillis = s.timestampMs
            val key = "${cal.get(java.util.Calendar.YEAR)}-${cal.get(java.util.Calendar.DAY_OF_YEAR)}"
            grouped.getOrPut(key) { mutableListOf() }.add(s)
        }
        return grouped.values.mapNotNull { list ->
            val st = computeStats(list) ?: return@mapNotNull null
            val firstTs = list.first().timestampMs
            DailyTrendPoint(
                dayKey = fmt.format(java.util.Date(firstTs)),
                dayStartMs = firstTs,
                count = st.count,
                lowAvg = st.lowAvg,
                normalAvg = st.normalAvg,
                highAvg = st.highAvg
            )
        }
    }

    /** Compares each context tag's REST average against untagged REST sessions. */
    fun computeTagImpacts(
        allSessions: List<SavedSession>,
        includePartial: Boolean
    ): List<TagImpact> {
        val restSessions = filterEligible(allSessions, ActivityContext.REST, includePartial)
        if (restSessions.size < 2) return emptyList()
        val out = mutableListOf<TagImpact>()
        for (tag in ContextTag.values()) {
            val withTag = restSessions.filter { tag in it.tags }.mapNotNull { it.avgBpm }
            val withoutTag = restSessions.filter { tag !in it.tags }.mapNotNull { it.avgBpm }
            if (withTag.isNotEmpty() && withoutTag.isNotEmpty()) {
                val tAvg = withTag.average().toFloat()
                val bAvg = withoutTag.average().toFloat()
                out.add(
                    TagImpact(
                        tag = tag,
                        taggedCount = withTag.size,
                        taggedAvg = tAvg,
                        baselineAvg = bAvg,
                        deltaBpm = tAvg - bAvg
                    )
                )
            }
        }
        return out.sortedByDescending { abs(it.deltaBpm) }
    }

    /**
     * Pairs each manual 30s pulse count (TAP_30S) with the nearest camera PPG session
     * within ±5 minutes and matching activity context to measure real personal accuracy.
     */
    fun computeAccuracyReport(allSessions: List<SavedSession>, windowMinutes: Int = 5): AccuracyReport? {
        val manuals = allSessions.filter {
            it.lensId == "MAN" && it.avgBpm != null && it.consistency != ConsistencyLevel.INCONSISTENT
        }
        val cams = allSessions.filter {
            it.lensId != "MAN" && it.avgBpm != null && it.consistency != ConsistencyLevel.INCONSISTENT
        }
        if (manuals.isEmpty() || cams.isEmpty()) return null

        val maxDeltaMs = windowMinutes.toLong() * 60_000L
        val biases = mutableListOf<Float>()
        val perLens = LinkedHashMap<String, MutableList<Float>>()

        for (m in manuals) {
            val mBpm = m.avgBpm ?: continue
            val nearest = cams
                .filter { it.activity == m.activity && abs(it.timestampMs - m.timestampMs) <= maxDeltaMs }
                .minByOrNull { abs(it.timestampMs - m.timestampMs) }
                ?: continue
            val cBpm = nearest.avgBpm ?: continue
            val diff = cBpm - mBpm
            biases.add(diff)
            perLens.getOrPut(nearest.lensId) { mutableListOf() }.add(abs(diff))
        }

        if (biases.isEmpty()) return null
        val meanBias = biases.average().toFloat()
        val mae = biases.map { abs(it) }.average().toFloat()
        val lensSummary = perLens.mapValues { (_, list) ->
            list.size to list.average().toFloat()
        }
        return AccuracyReport(
            pairCount = biases.size,
            meanBiasBpm = meanBias,
            maeBpm = mae,
            perLensMae = lensSummary
        )
    }

    /** Builds a clean plain-text report suitable for sharing via WhatsApp / Email / Notes. */
    fun buildShareReport(profile: UserProfile, allSessions: List<SavedSession>, includePartial: Boolean): String {
        val fmt = java.text.SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.US)
        val (expLo, expHi) = expectedRestingRange(profile)
        val restStats = computeStats(filterEligible(allSessions, ActivityContext.REST, includePartial))
        val acc = computeAccuracyReport(allSessions)
        return buildString {
            appendLine("PulseLab — דוח מעקב דופק")
            appendLine("תאריך הפקה: ${fmt.format(java.util.Date())}")
            if (profile.age != null) appendLine("פרופיל: גיל ${profile.age}, ${profile.sex.label}, כושר ${profile.fitnessLevel.label}")
            appendLine(String.format(Locale.US, "טווח מנוחה מצופה: %.0f–%.0f BPM", expLo, expHi))
            if (restStats != null) {
                appendLine(String.format(Locale.US, "סיכום מנוחה (%d סשנים): נמוך %.1f | רגיל %.1f | גבוה %.1f BPM (SD ±%.1f)", restStats.count, restStats.lowAvg, restStats.normalAvg, restStats.highAvg, restStats.stdBpm))
            }
            if (acc != null) {
                appendLine(String.format(Locale.US, "דיוק מצלמה מול ספירה ידנית (%d זוגות): Bias %+.1f BPM | MAE %.1f BPM", acc.pairCount, acc.meanBiasBpm, acc.maeBpm))
            }
            appendLine()
            appendLine("סשנים אחרונים (עד 30):")
            allSessions.take(30).forEach { s ->
                val tagStr = if (s.tags.isNotEmpty()) " [${s.tags.joinToString(",") { it.label }}]" else ""
                val src = if (s.lensId == "MAN") "ידני30ש׳" else "L${s.lensId}"
                val valStr = s.avgBpm?.let { String.format(Locale.US, "%.1f BPM", it) } ?: "--"
                val diag = if (s.lensId == "MAN") "" else String.format(
                    Locale.US,
                    " (SNR %.1f | PI %.1f%% | SD ±%.1f | spr %.1f | %s)",
                    s.snrDb, s.piPct, s.stdBpm, s.spreadBpm, s.channel
                )
                appendLine("• ${fmt.format(java.util.Date(s.timestampMs))} | ${s.dayPart.label} | ${s.activity.shortLabel} | $src | ${s.consistency.shortLabel} | $valStr$diag$tagStr")
            }
            appendLine()
            appendLine("* יומן מעקב אישי בלבד — אינו מכשיר רפואי ואינו מחליף אבחון או הולטר.")
        }.trim()
    }
}
