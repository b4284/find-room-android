package com.findroom.probe.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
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
 * High-FPS unified radar instrument displaying:
 *  - Far/mid range (when acoustic is not locked): GPS true-North direction wedge, arrow & target dot
 *    (or dashed distance ring when inside the GPS accuracy circle / compass unstable)
 *  - Close range: 360° dual-mic probability heatmap ring + locked emerald acoustic arrow (100 Hz gyro)
 *  - Rotating 360° compass bezel ticks, cardinal E/S/W labels, and outward red North triangle + "N"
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

    private var lastShaderCx: Float = -1f
    private var lastShaderCy: Float = -1f
    private var lastShaderRadius: Float = -1f

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#111A15")
        style = Paint.Style.FILL
    }
    private val bezelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2F473A")
        style = Paint.Style.STROKE
        strokeWidth = 3.2f
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#213229")
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val subtleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#192720")
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
    }
    private val minorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#283C31")
        style = Paint.Style.STROKE
        strokeWidth = 2f
        strokeCap = Paint.Cap.ROUND
    }
    private val majorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#476554")
        style = Paint.Style.STROKE
        strokeWidth = 2.8f
        strokeCap = Paint.Cap.ROUND
    }
    private val lubberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#A7F3D0")
        style = Paint.Style.FILL
    }
    private val cardinalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6E8B7B")
        textAlign = Paint.Align.CENTER
        textSize = 26f
        isFakeBoldText = true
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
        color = Color.argb(66, 52, 211, 153)
        style = Paint.Style.FILL
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#34D399")
        style = Paint.Style.STROKE
        strokeWidth = 7.5f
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
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val gpsDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#D97706")
        style = Paint.Style.FILL
    }
    private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(175, 10, 15, 12)
        style = Paint.Style.FILL
    }
    private val dotBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#ECF5F0")
        style = Paint.Style.STROKE
        strokeWidth = 3.2f
    }
    private val gpsRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F59E0B")
        style = Paint.Style.STROKE
        strokeWidth = 3.8f
        pathEffect = DashPathEffect(floatArrayOf(14f, 12f), 0f)
    }
    private val meGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(42, 52, 211, 153)
        style = Paint.Style.FILL
    }
    private val mePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#ECF5F0")
        style = Paint.Style.FILL
    }
    private val northArrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EF4444")
        style = Paint.Style.FILL
    }
    private val northBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 12, 18, 15)
        style = Paint.Style.FILL
    }
    private val northBadgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(165, 239, 68, 68)
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
    }
    private val northTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EF4444")
        textAlign = Paint.Align.CENTER
        textSize = 36f
        isFakeBoldText = true
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6D8678")
        textAlign = Paint.Align.CENTER
        textSize = 26f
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

    private fun ensureDialShader(cx: Float, cy: Float, radius: Float) {
        if (cx == lastShaderCx && cy == lastShaderCy && radius == lastShaderRadius) return
        lastShaderCx = cx
        lastShaderCy = cy
        lastShaderRadius = radius
        bgPaint.shader = RadialGradient(
            cx,
            cy,
            radius,
            intArrayOf(
                Color.parseColor("#182920"),
                Color.parseColor("#101A15"),
                Color.parseColor("#0B110E"),
            ),
            floatArrayOf(0f, 0.62f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(cx, cy) * 0.90f
        if (radius <= 20f) return

        ensureDialShader(cx, cy, radius)

        // Base gradient disc & concentric reference rings
        canvas.drawCircle(cx, cy, radius, bgPaint)
        canvas.drawCircle(cx, cy, radius * 0.25f, subtleRingPaint)
        canvas.drawCircle(cx, cy, radius * 0.50f, ringPaint)
        canvas.drawCircle(cx, cy, radius * 0.75f, subtleRingPaint)
        // Subtle crosshairs
        canvas.drawLine(cx - radius * 0.96f, cy, cx + radius * 0.96f, cy, subtleRingPaint)
        canvas.drawLine(cx, cy - radius * 0.96f, cx, cy + radius * 0.96f, subtleRingPaint)
        // Outer precision bezel
        canvas.drawCircle(cx, cy, radius, bezelPaint)

        // Fixed 12-o'clock forward lubber mark
        val lubW = radius * 0.028f
        val lubH = radius * 0.042f
        path.reset()
        path.moveTo(cx, cy - radius + lubH)
        path.lineTo(cx - lubW, cy - radius - 1f)
        path.lineTo(cx + lubW, cy - radius - 1f)
        path.close()
        canvas.drawPath(path, lubberPaint)

        // Rotating 360° compass bezel ticks & E/S/W cardinal labels
        val heading = compassHeadingDeg ?: gpsGuide?.phoneNorthDeg
        if (heading != null && heading.isFinite()) {
            drawCompassBezel(canvas, cx, cy, radius, heading, compassConfident)
        }

        // Range labels along lower axis
        labelPaint.textSize = radius * 0.072f
        canvas.drawText(formatScale(rangeMeters / 2.0), cx, cy + radius * 0.5f - 8f, labelPaint)
        canvas.drawText(formatScale(rangeMeters), cx, cy + radius * 0.94f - 6f, labelPaint)

        val est = estimate
        val showHeatmap = est != null &&
            est.coneCount > 0 &&
            (est.locked || (est.axisSpreadDeg >= 30.0 && est.rawErrorDeg <= 45))
        if (showHeatmap) {
            // 1) Draw 360° live probability heatmap around outer band
            val bandRadius = radius * 0.91f
            heatPaint.strokeWidth = radius * 0.085f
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
            (min(distM / rangeMeters, 1.0) * radius * 0.84).toFloat().coerceAtLeast(radius * 0.16f)
        } else {
            radius * 0.64f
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

        // 3) Red North arrow + upright "N" marker on compass rim (always rendered above heatmap/pointer)
        if (heading != null && heading.isFinite()) {
            drawNorthMarker(canvas, cx, cy, radius, heading, compassConfident)
        }

        // 4) Center "me" glowing chevron pointing straight up (phone top edge)
        val s = radius * 0.082f
        canvas.drawCircle(cx, cy, s * 1.65f, meGlowPaint)
        path.reset()
        path.moveTo(cx, cy - s * 1.25f)
        path.lineTo(cx + s * 0.85f, cy + s * 0.92f)
        path.lineTo(cx, cy + s * 0.44f)
        path.lineTo(cx - s * 0.85f, cy + s * 0.92f)
        path.close()
        canvas.drawPath(path, mePaint)
    }

    private fun drawCompassBezel(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        phoneHeadingDeg: Double,
        confident: Boolean,
    ) {
        val tickAlpha = if (confident) 255 else 130
        minorTickPaint.alpha = tickAlpha
        majorTickPaint.alpha = tickAlpha
        cardinalPaint.alpha = if (confident) 220 else 115
        cardinalPaint.textSize = radius * 0.078f
        val textOffset = (cardinalPaint.descent() + cardinalPaint.ascent()) / 2f

        val outerR = radius * 0.985f
        val minorInnerR = radius * 0.945f
        val majorInnerR = radius * 0.91f
        val cardinalR = radius * 0.815f

        for (deg in 0 until 360 step 10) {
            if (deg == 0) continue // Reserved for hero red North arrow
            val rad = (deg - phoneHeadingDeg) * PI / 180.0
            val sinA = sin(rad).toFloat()
            val cosA = cos(rad).toFloat()
            val isMajor = deg % 30 == 0
            val innerR = if (isMajor) majorInnerR else minorInnerR
            val paint = if (isMajor) majorTickPaint else minorTickPaint
            canvas.drawLine(
                cx + innerR * sinA,
                cy - innerR * cosA,
                cx + outerR * sinA,
                cy - outerR * cosA,
                paint,
            )
            if (deg == 90 || deg == 180 || deg == 270) {
                val label = when (deg) {
                    90 -> "E"
                    180 -> "S"
                    else -> "W"
                }
                canvas.drawText(
                    label,
                    cx + cardinalR * sinA,
                    cy - cardinalR * cosA - textOffset,
                    cardinalPaint,
                )
            }
        }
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
        northBadgeStrokePaint.alpha = if (confident) 180 else 95

        // Crisp red triangle arrow pointing outward at North on the compass rim
        val tipR = radius * 1.065f
        val baseR = radius * 0.915f
        val halfW = radius * 0.056f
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

        // Upright bold red "N" badge right inside the North arrow
        val labelR = radius * 0.80f
        val lx = cx + labelR * sinN
        val ly = cy - labelR * cosN
        val badgeR = radius * 0.074f
        canvas.drawCircle(lx, ly, badgeR, northBadgeBgPaint)
        canvas.drawCircle(lx, ly, badgeR, northBadgeStrokePaint)
        northTextPaint.textSize = radius * 0.102f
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
            val startR = radius * 0.15f
            val tipR = distR - radius * 0.115f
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

        val dotR = radius * 0.088f
        canvas.drawCircle(tx, ty, dotR + 5f, dotHaloPaint)
        canvas.drawCircle(tx, ty, dotR, dPaint)
        canvas.drawCircle(tx, ty, dotR, dotBorderPaint)
        letterPaint.textSize = dotR * 1.12f
        val textOffset = (letterPaint.descent() + letterPaint.ascent()) / 2f
        canvas.drawText(targetLetter, tx, ty - textOffset, letterPaint)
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
