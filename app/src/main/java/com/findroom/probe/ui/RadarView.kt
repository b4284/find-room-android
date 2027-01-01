package com.findroom.probe.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.findroom.probe.fusion.DualMicDirectionSolver
import com.findroom.probe.fusion.OrientationHistory
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * High-FPS unified radar view displaying:
 *  - Far/mid range (when acoustic is not locked): GPS true-North direction wedge, arrow & target dot
 *    (or dashed distance ring when inside the GPS accuracy circle / compass unstable)
 *  - Close range: 360° dual-mic probability heatmap ring + locked emerald acoustic arrow (100 Hz gyro)
 */
class RadarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    data class GpsGuide(
        val meters: Double,
        val bearingDeg: Double,
        val errDeg: Double,
        val phoneNorthDeg: Double,
        val compassValid: Boolean,
    )

    private var estimate: DualMicDirectionSolver.Estimate? = null
    private var gpsGuide: GpsGuide? = null
    private var phoneForwardDeg: Double = 0.0
    private var compassHeadingDeg: Double? = null
    private var compassConfident: Boolean = true
    private var targetLetter: String = "?"
    private var rangeMeters: Double = 10.0

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#141B17")
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2A3931")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val heatPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val distRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 4f
        pathEffect = DashPathEffect(floatArrayOf(16f, 12f), 0f)
    }
    private val wedgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(65, 52, 211, 153)
        style = Paint.Style.FILL
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#34D399")
        style = Paint.Style.STROKE
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#10B981")
        style = Paint.Style.FILL
    }
    private val gpsWedgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(58, 245, 158, 11)
        style = Paint.Style.FILL
    }
    private val gpsArrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F59E0B")
        style = Paint.Style.STROKE
        strokeWidth = 6.5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val gpsDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#D97706")
        style = Paint.Style.FILL
    }
    private val gpsRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F59E0B")
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        pathEffect = DashPathEffect(floatArrayOf(14f, 12f), 0f)
    }
    private val mePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E2EFE8")
        style = Paint.Style.FILL
    }
    private val northArrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EF4444")
        style = Paint.Style.FILL
    }
    private val northBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 14, 19, 16)
        style = Paint.Style.FILL
    }
    private val northTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EF4444")
        textAlign = Paint.Align.CENTER
        textSize = 36f
        isFakeBoldText = true
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#7D9487")
        textAlign = Paint.Align.CENTER
        textSize = 28f
    }
    private val letterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 34f
        isFakeBoldText = true
    }

    private val heatRect = RectF()
    private val wedgeRect = RectF()
    private val path = Path()

    fun update(
        estimate: DualMicDirectionSolver.Estimate?,
        phoneForwardDeg: Double,
        targetLetter: String = "?",
        gpsGuide: GpsGuide? = null,
        compassHeadingDeg: Double? = null,
        compassConfident: Boolean = true,
    ) {
        this.estimate = estimate
        this.gpsGuide = gpsGuide
        this.phoneForwardDeg = phoneForwardDeg
        this.compassHeadingDeg = compassHeadingDeg
        this.compassConfident = compassConfident
        this.targetLetter = targetLetter
        val m = estimate?.aroundMeters ?: estimate?.meters ?: gpsGuide?.meters
        if (m != null && m.isFinite()) {
            val wanted = max(2.0, m * 1.25)
            rangeMeters = niceRange(wanted)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(cx, cy) * 0.91f
        if (radius <= 20f) return

        // Base disc & reference circles
        canvas.drawCircle(cx, cy, radius, bgPaint)
        canvas.drawCircle(cx, cy, radius, ringPaint)
        canvas.drawCircle(cx, cy, radius * 0.5f, ringPaint)
        // Crosshairs
        canvas.drawLine(cx - radius, cy, cx + radius, cy, ringPaint)
        canvas.drawLine(cx, cy - radius, cx, cy + radius, ringPaint)

        // Range labels
        labelPaint.textSize = radius * 0.085f
        canvas.drawText(formatScale(rangeMeters / 2.0), cx, cy + radius * 0.5f - 8f, labelPaint)
        canvas.drawText(formatScale(rangeMeters), cx, cy + radius - 10f, labelPaint)

        val est = estimate
        val showHeatmap = est != null &&
            est.coneCount > 0 &&
            (est.locked || (est.axisSpreadDeg >= 30.0 && est.rawErrorDeg <= 45))
        if (showHeatmap) {
            // 1) Draw 360° live probability heatmap around outer band
            val bandRadius = radius * 0.92f
            heatPaint.strokeWidth = radius * 0.09f
            heatRect.set(cx - bandRadius, cy - bandRadius, cx + bandRadius, cy + bandRadius)
            val step = DualMicDirectionSolver.STEP_DEG.toFloat()
            for (i in est.heatmap.indices) {
                val p = est.heatmap[i].coerceIn(0f, 1f)
                if (p < 0.08f) continue
                val intensity = p.pow(1.4f)
                val alpha = (intensity * 225f).toInt().coerceIn(15, 230)
                heatPaint.color = if (est.locked) {
                    Color.argb(alpha, 52, 211, 153) // Emerald when locked
                } else {
                    Color.argb(alpha, 56, 189, 248) // Cyan when converging / bimodal
                }
                val relDeg = OrientationHistory.norm360(i * step - phoneForwardDeg).toFloat()
                // Android canvas arc: 0° = 3 o'clock (East), clockwise; our 0° = 12 o'clock (Forward)
                val startCanvasDeg = relDeg - 90f - step / 2f
                canvas.drawArc(heatRect, startCanvasDeg, step + 0.6f, false, heatPaint)
            }
        }

        // 2) Distance ring & pointer (acoustic locked emerald > GPS amber fallback)
        val gps = gpsGuide
        val distM = est?.aroundMeters ?: est?.meters ?: gps?.meters
        val distR = if (distM != null && distM.isFinite()) {
            (min(distM / rangeMeters, 1.0) * radius * 0.85).toFloat().coerceAtLeast(radius * 0.14f)
        } else {
            radius * 0.65f
        }

        if (est != null && est.locked) {
            val relDeg = OrientationHistory.norm360(est.azimuthDeg - phoneForwardDeg).toFloat()
            drawPointer(canvas, cx, cy, radius, distR, relDeg, est.errorDeg.toFloat().coerceIn(4f, 60f), wedgePaint, arrowPaint, dotPaint)
        } else if (gps != null && gps.meters.isFinite()) {
            if (gps.compassValid && gps.errDeg < 80.0) {
                val relGps = OrientationHistory.norm360(gps.bearingDeg - gps.phoneNorthDeg).toFloat()
                drawPointer(canvas, cx, cy, radius, distR, relGps, gps.errDeg.toFloat().coerceIn(6f, 75f), gpsWedgePaint, gpsArrowPaint, gpsDotPaint)
            } else {
                // Inside GPS accuracy circle or compass unstable -> dashed amber distance ring
                canvas.drawCircle(cx, cy, distR, gpsRingPaint)
            }
        } else if (distM != null) {
            // Distance known, direction still converging -> dashed ring
            canvas.drawCircle(cx, cy, distR, distRingPaint)
        }

        // 3) Red North arrow + upright "N" marker on compass rim (from magnetometer / true North)
        val heading = compassHeadingDeg ?: gpsGuide?.phoneNorthDeg
        if (heading != null && heading.isFinite()) {
            drawNorthMarker(canvas, cx, cy, radius, heading, compassConfident)
        }

        // 4) Center "me" chevron pointing straight up (phone top edge)
        val s = radius * 0.085f
        path.reset()
        path.moveTo(cx, cy - s * 1.25f)
        path.lineTo(cx + s * 0.85f, cy + s * 0.95f)
        path.lineTo(cx, cy + s * 0.45f)
        path.lineTo(cx - s * 0.85f, cy + s * 0.95f)
        path.close()
        canvas.drawPath(path, mePaint)
    }

    private fun drawNorthMarker(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        phoneHeadingDeg: Double,
        confident: Boolean,
    ) {
        // North (0°) relative to phone top edge (12 o'clock)
        val relNorthDeg = OrientationHistory.norm360(-phoneHeadingDeg)
        val rad = relNorthDeg * PI / 180.0
        val sinN = sin(rad).toFloat()
        val cosN = cos(rad).toFloat()
        // Perpendicular unit vector (clockwise tangent)
        val perpX = cosN
        val perpY = sinN

        val alpha = if (confident) 255 else 135
        northArrowPaint.alpha = alpha
        northTextPaint.alpha = alpha

        // Crisp red triangle arrow pointing outward at North on the compass rim
        val tipR = radius * 1.055f
        val baseR = radius * 0.92f
        val halfW = radius * 0.058f
        val tipX = cx + tipR * sinN
        val tipY = cy - tipR * cosN
        val baseCx = cx + baseR * sinN
        val baseCy = cy - baseR * cosN

        path.reset()
        path.moveTo(tipX, tipY)
        path.lineTo(baseCx + halfW * perpX, baseCy + halfW * perpY)
        path.lineTo(baseCx - halfW * perpX, baseCy - halfW * perpY)
        path.close()
        canvas.drawPath(path, northArrowPaint)

        // Upright bold red "N" pill right inside the North arrow
        val labelR = radius * 0.81f
        val lx = cx + labelR * sinN
        val ly = cy - labelR * cosN
        val badgeR = radius * 0.072f
        canvas.drawCircle(lx, ly, badgeR, northBadgeBgPaint)
        northTextPaint.textSize = radius * 0.105f
        val textOffset = (northTextPaint.descent() + northTextPaint.ascent()) / 2f
        canvas.drawText("N", lx, ly - textOffset, northTextPaint)
    }

    private fun drawPointer(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        distR: Float,
        relDeg: Float,
        errDeg: Float,
        wPaint: Paint,
        aPaint: Paint,
        dPaint: Paint,
    ) {
        val wedgeR = radius * 0.85f
        wedgeRect.set(cx - wedgeR, cy - wedgeR, cx + wedgeR, cy + wedgeR)
        canvas.drawArc(wedgeRect, relDeg - 90f - errDeg, errDeg * 2f, true, wPaint)

        val rad = relDeg * PI / 180.0
        val sinA = sin(rad).toFloat()
        val cosA = cos(rad).toFloat()
        val tx = cx + distR * sinA
        val ty = cy - distR * cosA

        if (distR > radius * 0.28f) {
            val startR = radius * 0.14f
            val tipR = distR - radius * 0.11f
            val sx = cx + startR * sinA
            val sy = cy - startR * cosA
            val ex = cx + tipR * sinA
            val ey = cy - tipR * cosA
            canvas.drawLine(sx, sy, ex, ey, aPaint)

            val headLen = radius * 0.09f
            val wingDeg = 28.0 * PI / 180.0
            val lx = ex - headLen * sin(rad - wingDeg).toFloat()
            val ly = ey + headLen * cos(rad - wingDeg).toFloat()
            val rx = ex - headLen * sin(rad + wingDeg).toFloat()
            val ry = ey + headLen * cos(rad + wingDeg).toFloat()
            canvas.drawLine(lx, ly, ex, ey, aPaint)
            canvas.drawLine(rx, ry, ex, ey, aPaint)
        }

        val dotR = radius * 0.085f
        canvas.drawCircle(tx, ty, dotR, dPaint)
        letterPaint.textSize = dotR * 1.15f
        canvas.drawText(targetLetter, tx, ty + dotR * 0.4f, letterPaint)
    }

    private fun niceRange(m: Double): Double = when {
        m <= 3.0 -> 3.0
        m <= 5.0 -> 5.0
        m <= 10.0 -> 10.0
        m <= 20.0 -> 20.0
        m <= 50.0 -> 50.0
        m <= 100.0 -> 100.0
        m <= 200.0 -> 200.0
        m <= 500.0 -> 500.0
        m <= 1000.0 -> 1000.0
        m <= 2000.0 -> 2000.0
        else -> 5000.0
    }

    private fun formatScale(m: Double): String = when {
        m >= 1000.0 -> if (m % 1000.0 == 0.0) "${(m / 1000.0).toInt()} km" else String.format("%.1f km", m / 1000.0)
        m < 10.0 && m % 1.0 != 0.0 -> String.format("%.1f m", m)
        else -> "${m.toInt()} m"
    }
}
