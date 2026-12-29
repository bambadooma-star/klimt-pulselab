package com.klimt.pulselab

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Clean, high-contrast OLED PPG oscilloscope view.
 */
class WaveformView(context: Context) : View(context) {

    private var samples = FloatArray(0)
    private var peaks = IntArray(0)
    private var waveColor = 0xFF18D48F.toInt()

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1A2230.toInt(); strokeWidth = dp(1f) }
    private val centerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF253247.toInt(); strokeWidth = dp(1f) }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = waveColor; style = Paint.Style.STROKE; strokeWidth = dp(2.2f)
        strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF4D6D.toInt(); style = Paint.Style.FILL }
    private val peakRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55FF4D6D; style = Paint.Style.FILL }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF5D6B82.toInt(); textSize = sp(13f); textAlign = Paint.Align.CENTER
    }
    private val path = Path()
    private val fillPath = Path()

    fun updateData(waveform: FloatArray, peakIndices: IntArray, goodSignal: Boolean) {
        samples = waveform; peaks = peakIndices
        waveColor = if (goodSignal) 0xFF18D48F.toInt() else 0xFFF5B041.toInt()
        linePaint.color = waveColor
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        val padTop = dp(12f); val padBot = dp(12f)
        val usableH = max(1f, h - padTop - padBot); val midY = padTop + usableH * 0.5f

        for (i in 1..3) {
            val y = padTop + usableH * (i / 4f)
            canvas.drawLine(0f, y, w, y, if (i == 2) centerLinePaint else gridPaint)
        }
        for (i in 1 until 6) {
            val x = w * (i / 6f)
            canvas.drawLine(x, 0f, x, h, gridPaint)
        }
        if (samples.size < 2) {
            canvas.drawText("ממתין לגל PPG מהחיישן...", w * 0.5f, midY + dp(4f), emptyPaint)
            return
        }
        path.reset(); fillPath.reset()
        val n = samples.size; val dx = w / max(1, n - 1)
        for (i in 0 until n) {
            val x = i * dx; val v = samples[i].coerceIn(-1.6f, 1.6f)
            val y = midY - (v / 1.6f) * (usableH * 0.44f)
            if (i == 0) { path.moveTo(x, y); fillPath.moveTo(x, h); fillPath.lineTo(x, y) }
            else { path.lineTo(x, y); fillPath.lineTo(x, y) }
        }
        fillPath.lineTo((n - 1) * dx, h); fillPath.close()
        fillPaint.shader = LinearGradient(0f, padTop, 0f, h, (waveColor and 0x00FFFFFF) or 0x33000000, 0x00000000, Shader.TileMode.CLAMP)
        canvas.drawPath(fillPath, fillPaint); canvas.drawPath(path, linePaint)
        for (idx in peaks) {
            if (idx in 0 until n) {
                val x = idx * dx; val v = samples[idx].coerceIn(-1.6f, 1.6f)
                val y = midY - (v / 1.6f) * (usableH * 0.44f)
                canvas.drawCircle(x, y, dp(5.5f), peakRingPaint); canvas.drawCircle(x, y, dp(2.6f), peakPaint)
            }
        }
    }

    private fun dp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun sp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
}

/**
 * Real-time FFT spectrum bar plot across 47..201 BPM.
 */
class SpectrumView(context: Context) : View(context) {
    private var bpmAxis = FloatArray(0); private var mags = FloatArray(0); private var peakBpm: Float? = null
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2B4160.toInt(); style = Paint.Style.FILL }
    private val peakBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF18D48F.toInt(); style = Paint.Style.FILL }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF4D6D.toInt(); strokeWidth = dp(1.5f) }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF6B7B94.toInt(); textSize = sp(10f); textAlign = Paint.Align.CENTER }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1A2230.toInt(); strokeWidth = dp(1f) }

    fun updateData(bpm: FloatArray, magnitudes: FloatArray, peak: Float?, isGood: Boolean) {
        bpmAxis = bpm; mags = magnitudes; peakBpm = peak
        peakBarPaint.color = if (isGood) 0xFF18D48F.toInt() else 0xFFF5B041.toInt()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        val labelH = dp(18f); val topPad = dp(8f); val chartH = max(1f, h - labelH - topPad); val baseY = topPad + chartH
        canvas.drawLine(0f, baseY, w, baseY, gridPaint)
        val minBpm = if (bpmAxis.isNotEmpty()) bpmAxis.first() else 45f
        val maxBpm = if (bpmAxis.isNotEmpty()) bpmAxis.last() else 200f
        val span = max(1f, maxBpm - minBpm)
        for (t in intArrayOf(60, 90, 120, 150, 180)) {
            if (t in minBpm.toInt()..maxBpm.toInt()) {
                val x = ((t - minBpm) / span) * w
                canvas.drawLine(x, topPad, x, baseY, gridPaint)
                canvas.drawText(t.toString(), x, h - dp(3f), labelPaint)
            }
        }
        if (mags.isNotEmpty() && bpmAxis.size == mags.size) {
            val barW = max(dp(2f), (w / mags.size) * 0.72f); val pb = peakBpm
            for (i in mags.indices) {
                val x = ((bpmAxis[i] - minBpm) / span) * w
                val bh = mags[i].coerceIn(0f, 1f) * (chartH - dp(2f))
                val nearPeak = pb != null && abs(bpmAxis[i] - pb) < 7f
                canvas.drawRect(x - barW * 0.5f, baseY - bh, x + barW * 0.5f, baseY, if (nearPeak) peakBarPaint else barPaint)
            }
            if (pb != null && pb in minBpm..maxBpm) {
                val px = ((pb - minBpm) / span) * w
                canvas.drawLine(px, topPad, px, baseY, markerPaint)
            }
        }
    }

    private fun dp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun sp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
}

/**
 * Heart-shaped live camera preview showing the active physical lens feed.
 */
class HeartPreviewView(context: Context) : View(context) {
    private var pulse = 0f; private var previewBitmap: Bitmap? = null
    private var borderColor = 0xFF475569.toInt(); private var lensTag = ""
    private val heartPath = Path()
    private val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF101622.toInt(); style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = borderColor; style = Paint.Style.STROKE; strokeWidth = dp(2.4f); strokeJoin = Paint.Join.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = borderColor; style = Paint.Style.STROKE; strokeWidth = dp(6f); strokeJoin = Paint.Join.ROUND
    }
    private val roiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FFFFFF; style = Paint.Style.STROKE; strokeWidth = dp(1f) }
    private val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCEEF2F7.toInt(); textSize = sp(9.5f); textAlign = Paint.Align.CENTER; typeface = Typeface.MONOSPACE
    }
    private val srcRect = Rect(); private val dstRect = RectF()

    fun updatePreview(pixels: IntArray?, pw: Int, ph: Int, stateColor: Int, activeLensShort: String) {
        borderColor = stateColor; lensTag = activeLensShort
        if (pixels != null && pw > 0 && ph > 0 && pixels.size == pw * ph) {
            val bmp = previewBitmap
            if (bmp == null || bmp.width != pw || bmp.height != ph) {
                previewBitmap = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
            }
            previewBitmap?.setPixels(pixels, 0, pw, 0, 0, pw, ph)
        }
        invalidate()
    }

    fun triggerBeat() { pulse = 1f; postInvalidateOnAnimation() }

    private fun buildHeartPath(w: Float, h: Float, scale: Float) {
        heartPath.reset()
        val cx = w * 0.5f; val cy = h * 0.52f; val hw = w * 0.44f * scale; val hh = h * 0.44f * scale
        heartPath.moveTo(cx, cy + hh * 0.96f)
        heartPath.cubicTo(cx - hw * 1.15f, cy + hh * 0.25f, cx - hw * 1.25f, cy - hh * 0.78f, cx - hw * 0.50f, cy - hh * 0.86f)
        heartPath.cubicTo(cx - hw * 0.16f, cy - hh * 0.90f, cx, cy - hh * 0.62f, cx, cy - hh * 0.36f)
        heartPath.cubicTo(cx, cy - hh * 0.62f, cx + hw * 0.16f, cy - hh * 0.90f, cx + hw * 0.50f, cy - hh * 0.86f)
        heartPath.cubicTo(cx + hw * 1.25f, cy - hh * 0.78f, cx + hw * 1.15f, cy + hh * 0.25f, cx, cy + hh * 0.96f)
        heartPath.close()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val scale = 0.94f + 0.06f * pulse
        buildHeartPath(w, h, scale)
        glowPaint.color = borderColor; glowPaint.alpha = (28 + (95 * pulse).toInt()).coerceIn(0, 140)
        canvas.drawPath(heartPath, glowPaint)
        val save = canvas.save()
        canvas.clipPath(heartPath)
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        val bmp = previewBitmap
        if (bmp != null) {
            val bw = bmp.width.toFloat(); val bh = bmp.height.toFloat()
            val viewRatio = w / max(1f, h); val bmpRatio = bw / max(1f, bh)
            if (bmpRatio > viewRatio) {
                val cropW = bh * viewRatio; val sx = ((bw - cropW) * 0.5f).toInt()
                srcRect.set(sx, 0, (sx + cropW).toInt(), bmp.height)
            } else {
                val cropH = bw / max(0.1f, viewRatio); val sy = ((bh - cropH) * 0.5f).toInt()
                srcRect.set(0, sy, bmp.width, (sy + cropH).toInt())
            }
            dstRect.set(0f, 0f, w, h)
            canvas.drawBitmap(bmp, srcRect, dstRect, imgPaint)
        }
        canvas.drawCircle(w * 0.5f, h * 0.50f, min(w, h) * 0.16f, roiPaint)
        if (lensTag.isNotEmpty()) canvas.drawText(lensTag, w * 0.5f, h * 0.72f, tagPaint)
        canvas.restoreToCount(save)
        borderPaint.color = borderColor; borderPaint.alpha = (170 + (85 * pulse).toInt()).coerceIn(0, 255)
        canvas.drawPath(heartPath, borderPaint)
        if (pulse > 0.02f) { pulse *= 0.84f; postInvalidateOnAnimation() } else pulse = 0f
    }

    private fun dp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun sp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
}

/**
 * Minimal horizontal BPM range bar comparing measured low–avg–high
 * against the user's expected healthy resting range.
 */
class RangeBarView(context: Context) : View(context) {
    private var expectedLo = 58f; private var expectedHi = 82f
    private var measuredLo = 0f; private var measuredAvg = 0f; private var measuredHi = 0f
    private var hasData = false; private var accentColor = 0xFF18D48F.toInt()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF172030.toInt(); style = Paint.Style.FILL }
    private val expectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x4418D48F; style = Paint.Style.FILL }
    private val measuredPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accentColor; style = Paint.Style.FILL }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFEEF2F7.toInt(); style = Paint.Style.FILL }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF6B7B94.toInt(); textSize = sp(9.5f); textAlign = Paint.Align.CENTER; typeface = Typeface.MONOSPACE
    }

    fun setRange(expLo: Float, expHi: Float, lo: Float?, avg: Float?, hi: Float?, color: Int = 0xFF18D48F.toInt()) {
        expectedLo = expLo; expectedHi = expHi; accentColor = color; measuredPaint.color = color
        if (lo != null && avg != null && hi != null) { measuredLo = lo; measuredAvg = avg; measuredHi = hi; hasData = true }
        else hasData = false
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val padX = dp(10f); val usableW = max(1f, w - padX * 2f)
        val barH = dp(8f); val barY = dp(6f); val r = dp(4f)
        fun toX(bpm: Float): Float = padX + ((bpm.coerceIn(40f, 140f) - 40f) / 100f) * usableW
        canvas.drawRoundRect(padX, barY, w - padX, barY + barH, r, r, trackPaint)
        canvas.drawRoundRect(toX(expectedLo), barY, toX(expectedHi), barY + barH, r, r, expectedPaint)
        if (hasData) {
            val x1 = toX(measuredLo); val x2 = max(x1 + dp(5f), toX(measuredHi))
            canvas.drawRoundRect(x1, barY + dp(1f), x2, barY + barH - dp(1f), r, r, measuredPaint)
            canvas.drawCircle(toX(measuredAvg), barY + barH * 0.5f, dp(4.8f), dotPaint)
        }
        for (t in intArrayOf(40, 60, 80, 100, 120, 140)) {
            canvas.drawText(t.toString(), toX(t.toFloat()), barY + barH + dp(13f), labelPaint)
        }
    }

    private fun dp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun sp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
}

/**
 * Clean OLED trend chart plotting daily BPM averages + low-high vertical spread
 * against the user's expected resting HR band.
 */
class TrendChartView(context: Context) : View(context) {
    private var points: List<DailyTrendPoint> = emptyList()
    private var expectedLo = 58f; private var expectedHi = 82f
    private val bandExpectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x2218D48F; style = Paint.Style.FILL }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1A2230.toInt(); strokeWidth = dp(1f) }
    private val spreadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x5538BDF8; strokeWidth = dp(5f); strokeCap = Paint.Cap.ROUND }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF18D48F.toInt(); style = Paint.Style.STROKE; strokeWidth = dp(2.2f)
        strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFEEF2F7.toInt(); style = Paint.Style.FILL }
    private val dotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF18D48F.toInt(); style = Paint.Style.STROKE; strokeWidth = dp(1.8f) }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF6B7B94.toInt(); textSize = sp(9.5f); textAlign = Paint.Align.CENTER; typeface = Typeface.MONOSPACE
    }
    private val yLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF6B7B94.toInt(); textSize = sp(9.5f); textAlign = Paint.Align.RIGHT; typeface = Typeface.MONOSPACE
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF5D6B82.toInt(); textSize = sp(11.5f); textAlign = Paint.Align.CENTER
    }
    private val linePath = Path()

    fun setData(pts: List<DailyTrendPoint>, expLo: Float, expHi: Float) {
        points = pts; expectedLo = expLo; expectedHi = expHi; invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (points.isEmpty()) {
            canvas.drawText("אין עדיין נתונים בטווח הזה", w * 0.5f, h * 0.54f, emptyPaint)
            return
        }
        val padLeft = dp(30f); val padRight = dp(14f); val padTop = dp(10f); val padBot = dp(20f)
        val cw = max(1f, w - padLeft - padRight); val ch = max(1f, h - padTop - padBot)
        var yMin = min(expectedLo - 6f, points.minOf { it.lowAvg } - 5f)
        var yMax = max(expectedHi + 6f, points.maxOf { it.highAvg } + 5f)
        if (yMax - yMin < 18f) { val mid = (yMax + yMin) * 0.5f; yMin = mid - 9f; yMax = mid + 9f }
        fun toY(bpm: Float): Float = padTop + (1f - ((bpm - yMin) / max(1f, yMax - yMin))) * ch
        fun toX(i: Int): Float = if (points.size == 1) padLeft + cw * 0.5f else padLeft + (i.toFloat() / (points.size - 1)) * cw

        canvas.drawRect(padLeft, toY(expectedHi).coerceIn(padTop, padTop + ch), w - padRight, toY(expectedLo).coerceIn(padTop, padTop + ch), bandExpectedPaint)
        val step = if (yMax - yMin > 45f) 20f else 10f
        var tick = ((yMin / step).toInt() + 1) * step
        while (tick < yMax) {
            val ty = toY(tick)
            canvas.drawLine(padLeft, ty, w - padRight, ty, gridPaint)
            canvas.drawText(tick.toInt().toString(), padLeft - dp(4f), ty + dp(3f), yLabelPaint)
            tick += step
        }
        linePath.reset()
        for (i in points.indices) {
            val p = points[i]; val x = toX(i); val y = toY(p.normalAvg)
            canvas.drawLine(x, toY(p.lowAvg), x, toY(p.highAvg), spreadPaint)
            if (i == 0) linePath.moveTo(x, y) else linePath.lineTo(x, y)
        }
        if (points.size >= 2) canvas.drawPath(linePath, linePaint)
        val labelStep = max(1, points.size / 5)
        for (i in points.indices) {
            val p = points[i]; val x = toX(i); val y = toY(p.normalAvg)
            canvas.drawCircle(x, y, dp(4f), dotPaint); canvas.drawCircle(x, y, dp(4f), dotRingPaint)
            if (i % labelStep == 0 || i == points.lastIndex) canvas.drawText(p.dayKey, x, h - dp(4f), labelPaint)
        }
    }

    private fun dp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun sp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
}
