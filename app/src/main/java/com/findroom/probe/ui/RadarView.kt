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
import android.view.MotionEvent
import android.view.View
import com.findroom.probe.fusion.DualMicDirectionSolver
import com.findroom.probe.fusion.GeoRelate
import com.findroom.probe.fusion.OrientationHistory
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Unified 360° multi-peer radar instrument (aligned with find-room Web `radar.js` + `geo.js`):
 *  - Renders ALL endpoints in the room simultaneously (persistent per-peer color dot + initial +
 *    clipped GPS accuracy blur circle; dashed/hollow when stale or vague; clamped on outer bezel).
 *  - Supports tapping any peer dot directly on the radar to switch the selected target.
 *  - For the selected target:
 *      * Far/mid GPS: `ARROW` / `SECTOR` / `NEAR` / `RING` matching Web `geo.relate()`
 *      * Active acoustic lock: crisp emerald gyro-anchored arrow & wedge + 360° probability heatmap
 *      * Post-stop retained acoustic: soft muted dashed ghost wedge & arrow so last-known direction
 *        never abruptly vanishes when stopping sound
 *  - Rotating 360° compass bezel ticks, subtle E/S/W labels, and outward red North triangle + "N".
 */
class RadarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    data class AcousticGuide(
        val azimuthDeg: Double,
        val errorDeg: Int,
        val locked: Boolean,
        val retained: Boolean,
        val ageMs: Long,
        val distM: Double? = null,
        val heatmap: FloatArray? = null,
    )

    data class PeerMark(
        val id: String,
        val letter: String,
        val color: Int,
        val selected: Boolean,
        val rel: GeoRelate.Relation?,
        val stale: Boolean,
        val acoustic: AcousticGuide? = null,
    )

    private data class DrawnDot(
        var id: String = "",
        var x: Float = 0f,
        var y: Float = 0f,
    )

    var onPeerTapped: ((String) -> Unit)? = null

    private var marks: List<PeerMark> = emptyList()
    private var liveHeatmapEstimate: DualMicDirectionSolver.Estimate? = null
    private var phoneForwardDeg: Double = 0.0
    private var compassHeadingDeg: Double? = null
    private var compassConfident: Boolean = true
    private var rangeMeters: Double = 20.0
    private var lastChirpPulseMs: Long = 0L

    private val chirpPulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 52, 211, 153)
        style = Paint.Style.STROKE
        strokeWidth = 6.5f
    }

    private val drawnDots = ArrayList<DrawnDot>(16)
    private var drawnDotCount = 0

    private var lastShaderCx: Float = -1f
    private var lastShaderCy: Float = -1f
    private var lastShaderRadius: Float = -1f
    private val dialClipPath = Path()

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
    private val blurFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val blurStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
    }
    private val distRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f)
    }
    private val wedgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val ghostArrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 94, 234, 212)
        style = Paint.Style.STROKE
        strokeWidth = 5.5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        pathEffect = DashPathEffect(floatArrayOf(16f, 12f), 0f)
    }
    private val ghostHeadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(185, 94, 234, 212)
        style = Paint.Style.STROKE
        strokeWidth = 5.5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(175, 10, 15, 12)
        style = Paint.Style.FILL
    }
    private val dotFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#ECF5F0")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val dotDashedBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(9f, 6f), 0f)
    }
    private val selectedRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(185, 52, 211, 153)
        style = Paint.Style.STROKE
        strokeWidth = 2.8f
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
        textSize = 32f
        isFakeBoldText = true
    }

    private val dotDistBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 10, 15, 12)
        style = Paint.Style.FILL
    }
    private val dotDistTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E5F0EA")
        textAlign = Paint.Align.CENTER
        textSize = 24f
        isFakeBoldText = true
    }
    private val distTagRect = RectF()
    private val heatRect = RectF()
    private val wedgeRect = RectF()
    private val path = Path()

    fun pulseChirp(nowMs: Long = System.currentTimeMillis()) {
        lastChirpPulseMs = nowMs
        postInvalidateOnAnimation()
    }

    fun update(
        peerMarks: List<PeerMark>,
        liveHeatmapEstimate: DualMicDirectionSolver.Estimate?,
        phoneForwardDeg: Double,
        compassHeadingDeg: Double?,
        compassConfident: Boolean,
    ) {
        this.marks = peerMarks
        this.liveHeatmapEstimate = liveHeatmapEstimate
        this.phoneForwardDeg = phoneForwardDeg
        this.compassHeadingDeg = compassHeadingDeg
        this.compassConfident = compassConfident

        val focus = peerMarks.firstOrNull { it.selected }
        val allRels = peerMarks.mapNotNull { it.rel }
        val acousticClose = focus?.acoustic?.locked == true
        if (allRels.isNotEmpty()) {
            rangeMeters = GeoRelate.chooseRadarRange(
                allRelations = allRels,
                focusRel = focus?.rel,
                lastRange = rangeMeters,
                acousticClose = acousticClose,
            )
        } else if (focus?.acoustic?.distM != null && focus.acoustic.distM.isFinite()) {
            rangeMeters = GeoRelate.niceRange(focus.acoustic.distM * 1.25, least = 5.0)
        }
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP) {
            val hitRadiusPx = 28f * resources.displayMetrics.density
            var bestId: String? = null
            var bestDist = hitRadiusPx
            for (i in 0 until drawnDotCount) {
                val d = drawnDots[i]
                val dist = hypot(event.x - d.x, event.y - d.y)
                if (dist <= bestDist) {
                    bestDist = dist
                    bestId = d.id
                }
            }
            if (bestId != null) {
                onPeerTapped?.invoke(bestId)
                performClick()
                return true
            }
        }
        return event.action == MotionEvent.ACTION_DOWN || super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    private fun ensureDialGeometry(cx: Float, cy: Float, radius: Float) {
        if (cx == lastShaderCx && cy == lastShaderCy && radius == lastShaderRadius) return
        lastShaderCx = cx
        lastShaderCy = cy
        lastShaderRadius = radius
        dialClipPath.reset()
        dialClipPath.addCircle(cx, cy, radius, Path.Direction.CW)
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
        val radius = min(cx, cy) * 0.935f
        if (radius <= 20f) return

        ensureDialGeometry(cx, cy, radius)
        drawnDotCount = 0

        // 1) Base gradient disc & concentric reference rings
        canvas.drawCircle(cx, cy, radius, bgPaint)
        canvas.drawCircle(cx, cy, radius * 0.25f, subtleRingPaint)
        canvas.drawCircle(cx, cy, radius * 0.50f, ringPaint)
        canvas.drawCircle(cx, cy, radius * 0.75f, subtleRingPaint)
        canvas.drawLine(cx - radius * 0.96f, cy, cx + radius * 0.96f, cy, subtleRingPaint)
        canvas.drawLine(cx, cy - radius * 0.96f, cx, cy + radius * 0.96f, subtleRingPaint)
        canvas.drawCircle(cx, cy, radius, bezelPaint)

        // Subtle outer bezel shimmer on each received chirp (#42 C: live hearing feedback without faking certainty)
        val pulseElapsed = System.currentTimeMillis() - lastChirpPulseMs
        if (lastChirpPulseMs > 0L && pulseElapsed in 0L..259L) {
            val frac = 1f - (pulseElapsed / 260f)
            chirpPulsePaint.alpha = (155f * frac * frac).toInt().coerceIn(0, 155)
            canvas.drawCircle(cx, cy, radius, chirpPulsePaint)
        }

        // Fixed 12-o'clock forward lubber mark
        val lubW = radius * 0.028f
        val lubH = radius * 0.042f
        path.reset()
        path.moveTo(cx, cy - radius + lubH)
        path.lineTo(cx - lubW, cy - radius - 1f)
        path.lineTo(cx + lubW, cy - radius - 1f)
        path.close()
        canvas.drawPath(path, lubberPaint)

        val heading = compassHeadingDeg
        val headingValid = heading != null && heading.isFinite()
        if (headingValid) {
            drawCompassBezel(canvas, cx, cy, radius, heading!!, compassConfident)
        }

        // Range labels in Traditional Chinese matching Web
        labelPaint.textSize = radius * 0.070f
        canvas.drawText(GeoRelate.formatScaleLabel(rangeMeters / 2.0), cx, cy + radius * 0.5f - 8f, labelPaint)
        canvas.drawText(GeoRelate.formatScaleLabel(rangeMeters), cx, cy + radius * 0.94f - 6f, labelPaint)

        // 2) Clipped GPS accuracy blur circles for ALL endpoints simultaneously
        canvas.save()
        canvas.clipPath(dialClipPath)
        for (m in marks) {
            val rel = m.rel ?: continue
            if (rel.mode == GeoRelate.Mode.RING) continue
            val angleDeg = OrientationHistory.norm360(rel.bearingDeg - (heading ?: 0.0))
            val rad = angleDeg * PI / 180.0
            val distPx = ((rel.distM / rangeMeters) * radius).toFloat()
            val bx = cx + distPx * sin(rad).toFloat()
            val by = cy - distPx * cos(rad).toFloat()
            val blurR = ((rel.radiusM / rangeMeters) * radius).toFloat().coerceAtLeast(10f)
            val baseColor = if (m.stale) Color.parseColor("#8B978F") else m.color
            val fillAlpha = if (m.selected) 44 else 24
            val strokeAlpha = if (m.selected) 130 else 72
            blurFillPaint.color = withAlpha(baseColor, fillAlpha)
            blurStrokePaint.color = withAlpha(baseColor, strokeAlpha)
            canvas.drawCircle(bx, by, blurR, blurFillPaint)
            canvas.drawCircle(bx, by, blurR, blurStrokePaint)
        }
        canvas.restore()

        // 3) 360° dual-mic probability bright arc (live active / locked_hold / faded retained after stop)
        val focus = marks.firstOrNull { it.selected }
        val est = liveHeatmapEstimate
        val showLiveHeatmap = est != null &&
            est.coneCount > 0 &&
            (est.locked || (est.axisSpreadDeg >= 30.0 && est.rawErrorDeg <= 45))
        val retainedHeatmap = if (!showLiveHeatmap && focus?.acoustic?.retained == true) {
            focus.acoustic.heatmap
        } else {
            null
        }
        val activeHeatmap = if (showLiveHeatmap) est!!.heatmap else retainedHeatmap
        if (activeHeatmap != null && activeHeatmap.isNotEmpty()) {
            val bandRadius = radius * 0.89f
            heatPaint.strokeWidth = radius * 0.095f
            heatRect.set(cx - bandRadius, cy - bandRadius, cx + bandRadius, cy + bandRadius)
            val step = DualMicDirectionSolver.STEP_DEG.toFloat()
            val isRetained = !showLiveHeatmap
            val isLocked = showLiveHeatmap && est!!.locked
            val retainedFade = if (isRetained) retainedOpacityFactor(focus?.acoustic?.ageMs ?: 0L) else 1f
            for (i in activeHeatmap.indices) {
                val p = activeHeatmap[i].coerceIn(0f, 1f)
                if (p < 0.08f) continue
                val intensity = p.pow(1.35f)
                val maxAlpha = if (isRetained) (165f * retainedFade).coerceAtLeast(35f) else 240f
                val alpha = (intensity * maxAlpha).toInt().coerceIn(if (isRetained) 10 else 18, maxAlpha.toInt())
                heatPaint.color = when {
                    isRetained -> Color.argb(alpha, 94, 234, 212) // Muted teal fading smoothly with age
                    isLocked -> Color.argb(alpha, 52, 211, 153)   // Vibrant emerald when locked / hold
                    else -> Color.argb(alpha, 56, 189, 248)       // Crisp sky-cyan while converging
                }
                val relDeg = OrientationHistory.norm360(i * step - phoneForwardDeg).toFloat()
                val startCanvasDeg = relDeg - 90f - step / 2f
                canvas.drawArc(heatRect, startCanvasDeg, step + 0.6f, false, heatPaint)
            }
        }

        // 4) Pointer / Wedge for the selected target (Live Acoustic > Retained Acoustic Ghost > GPS Relation)
        if (focus != null) {
            val ac = focus.acoustic
            if (ac != null && ac.locked && !ac.retained) {
                val relDeg = OrientationHistory.norm360(ac.azimuthDeg - phoneForwardDeg).toFloat()
                val distR = acousticPointerRadius(ac.distM ?: focus.rel?.distM, radius)
                drawAcousticPointer(
                    canvas = canvas,
                    cx = cx,
                    cy = cy,
                    radius = radius,
                    distR = distR,
                    relDeg = relDeg,
                    errDeg = ac.errorDeg.toFloat().coerceIn(4f, 60f),
                    retained = false,
                    letter = focus.letter,
                    drawDot = focus.rel == null,
                )
            } else {
                // Draw GPS pointer first if applicable
                val rel = focus.rel
                if (rel != null && (headingValid || rel.mode == GeoRelate.Mode.RING)) {
                    drawGpsPointer(canvas, cx, cy, radius, focus, rel, heading ?: 0.0)
                }
                // Overlay muted retained acoustic ghost direction after stopping sound so direction stays visible!
                if (ac != null && ac.retained) {
                    val relDeg = OrientationHistory.norm360(ac.azimuthDeg - phoneForwardDeg).toFloat()
                    val distR = acousticPointerRadius(ac.distM ?: focus.rel?.distM, radius)
                    drawAcousticPointer(
                        canvas = canvas,
                        cx = cx,
                        cy = cy,
                        radius = radius,
                        distR = distR,
                        relDeg = relDeg,
                        errDeg = ac.errorDeg.toFloat().coerceIn(6f, 65f),
                        retained = true,
                        retainedAgeMs = ac.ageMs,
                        letter = focus.letter,
                        drawDot = focus.rel == null,
                    )
                }
            }
        }

        // 5) Draw ALL peer dots (non-selected first, selected on top)
        for (pass in 0..1) {
            val wantSelected = pass == 1
            for (m in marks) {
                if (m.selected != wantSelected) continue
                val ac = m.acoustic
                val rel = m.rel
                // If selected peer is live acoustic locked, draw its emerald dot along the acoustic vector!
                if (m.selected && ac != null && ac.locked && !ac.retained) {
                    val relDeg = OrientationHistory.norm360(ac.azimuthDeg - phoneForwardDeg)
                    val distR = acousticPointerRadius(ac.distM ?: rel?.distM, radius)
                    val rad = relDeg * PI / 180.0
                    val tx = cx + distR * sin(rad).toFloat()
                    val ty = cy - distR * cos(rad).toFloat()
                    drawPeerDot(
                        canvas = canvas,
                        id = m.id,
                        x = tx,
                        y = ty,
                        radius = radius,
                        letter = m.letter,
                        color = Color.parseColor("#10B981"),
                        selected = true,
                        hollowDashed = false,
                        distLabel = rel?.let { GeoRelate.formatCompactDistance(it) }
                            ?: ac.distM?.let { GeoRelate.formatCompactMeters(it) },
                    )
                    continue
                }
                if (rel == null || rel.mode == GeoRelate.Mode.RING) continue
                val angleDeg = OrientationHistory.norm360(rel.bearingDeg - (heading ?: 0.0))
                val rawR = (min(rel.distM / rangeMeters, 1.0) * radius * 0.90).toFloat()
                // Keep nearby dots clear of the center "me" chevron so direction & tap target stay legible
                val clampedR = if (rel.distM > 0.3) rawR.coerceIn(radius * 0.22f, radius * 0.90f) else rawR
                val rad = angleDeg * PI / 180.0
                val tx = cx + clampedR * sin(rad).toFloat()
                val ty = cy - clampedR * cos(rad).toFloat()
                val vague = rel.mode == GeoRelate.Mode.NEAR && rel.radiusM > GeoRelate.POOR_ACC_M
                val dotColor = if (m.stale) Color.parseColor("#8B978F") else m.color
                drawPeerDot(
                    canvas = canvas,
                    id = m.id,
                    x = tx,
                    y = ty,
                    radius = radius,
                    letter = m.letter,
                    color = dotColor,
                    selected = m.selected,
                    hollowDashed = m.stale || vague,
                    distLabel = GeoRelate.formatCompactDistance(rel),
                )
            }
        }

        // 6) Red North arrow + upright "N" marker on compass rim (always above heatmap/dots)
        if (headingValid) {
            drawNorthMarker(canvas, cx, cy, radius, heading!!, compassConfident)
        }

        // 7) Center "me" glowing chevron pointing straight up (phone top edge)
        val s = radius * 0.080f
        canvas.drawCircle(cx, cy, s * 1.65f, meGlowPaint)
        path.reset()
        path.moveTo(cx, cy - s * 1.25f)
        path.lineTo(cx + s * 0.85f, cy + s * 0.92f)
        path.lineTo(cx, cy + s * 0.44f)
        path.lineTo(cx - s * 0.85f, cy + s * 0.92f)
        path.close()
        canvas.drawPath(path, mePaint)
    }

    private fun acousticPointerRadius(distM: Double?, radius: Float): Float {
        return if (distM != null && distM.isFinite()) {
            (min(distM / rangeMeters, 1.0) * radius * 0.84).toFloat().coerceAtLeast(radius * 0.28f)
        } else {
            radius * 0.68f
        }
    }

    private fun drawGpsPointer(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        mark: PeerMark,
        rel: GeoRelate.Relation,
        headingDeg: Double,
    ) {
        val color = if (mark.stale || rel.isOld) Color.parseColor("#8B978F") else mark.color
        val relDeg = OrientationHistory.norm360(rel.bearingDeg - headingDeg).toFloat()
        val distR = (min(rel.distM / rangeMeters, 1.0) * radius * 0.94).toFloat()
        when (rel.mode) {
            GeoRelate.Mode.RING -> {
                distRingPaint.color = color
                canvas.drawCircle(cx, cy, distR.coerceAtLeast(radius * 0.16f), distRingPaint)
            }
            GeoRelate.Mode.SECTOR -> {
                val spread = rel.spreadDeg.toFloat().coerceIn(5f, 89f)
                wedgePaint.color = withAlpha(color, 58)
                val wedgeR = radius * 0.92f
                wedgeRect.set(cx - wedgeR, cy - wedgeR, cx + wedgeR, cy + wedgeR)
                canvas.drawArc(wedgeRect, relDeg - 90f - spread, spread * 2f, true, wedgePaint)
            }
            GeoRelate.Mode.ARROW -> {
                if (distR > radius * 0.28f) {
                    arrowPaint.color = color
                    drawArrowShaft(canvas, cx, cy, radius, distR, relDeg, arrowPaint, arrowPaint)
                }
            }
            GeoRelate.Mode.NEAR -> Unit // Blur circle + dot already convey proximity cleanly
        }
    }

    private fun retainedOpacityFactor(ageMs: Long): Float {
        // Freshly stopped -> 1.0, smoothly fades to 0.30 over 120 seconds so radar conveys age visually!
        val sec = (ageMs / 1000f).coerceAtLeast(0f)
        return (1f - (sec / 120f) * 0.70f).coerceIn(0.30f, 1f)
    }

    private fun drawAcousticPointer(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        distR: Float,
        relDeg: Float,
        errDeg: Float,
        retained: Boolean,
        retainedAgeMs: Long = 0L,
        letter: String,
        drawDot: Boolean,
    ) {
        val fade = if (retained) retainedOpacityFactor(retainedAgeMs) else 1f
        val wedgeR = radius * 0.86f
        wedgeRect.set(cx - wedgeR, cy - wedgeR, cx + wedgeR, cy + wedgeR)
        wedgePaint.color = if (retained) {
            Color.argb((48f * fade).toInt().coerceIn(14, 52), 94, 234, 212)
        } else {
            Color.argb(68, 52, 211, 153)
        }
        canvas.drawArc(wedgeRect, relDeg - 90f - errDeg, errDeg * 2f, true, wedgePaint)

        if (distR > radius * 0.24f) {
            if (retained) {
                ghostArrowPaint.alpha = (185f * fade).toInt().coerceIn(55, 185)
                ghostHeadPaint.alpha = (200f * fade).toInt().coerceIn(65, 200)
                drawArrowShaft(canvas, cx, cy, radius, distR, relDeg, ghostArrowPaint, ghostHeadPaint)
            } else {
                arrowPaint.color = Color.parseColor("#34D399")
                drawArrowShaft(canvas, cx, cy, radius, distR, relDeg, arrowPaint, arrowPaint)
            }
        }

        if (drawDot && retained) {
            val rad = relDeg * PI / 180.0
            val tx = cx + distR * sin(rad).toFloat()
            val ty = cy - distR * cos(rad).toFloat()
            drawPeerDot(
                canvas = canvas,
                id = "",
                x = tx,
                y = ty,
                radius = radius,
                letter = letter,
                color = Color.argb((220f * fade).toInt().coerceIn(75, 220), 94, 234, 212),
                selected = false,
                hollowDashed = true,
                distLabel = null,
            )
        }
    }

    private fun drawArrowShaft(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        distR: Float,
        relDeg: Float,
        shaftPaint: Paint,
        headPaint: Paint,
    ) {
        val rad = relDeg * PI / 180.0
        val sinA = sin(rad).toFloat()
        val cosA = cos(rad).toFloat()
        val startR = radius * 0.15f
        val tipR = distR - radius * 0.115f
        if (tipR <= startR) return
        val sx = cx + startR * sinA
        val sy = cy - startR * cosA
        val ex = cx + tipR * sinA
        val ey = cy - tipR * cosA
        canvas.drawLine(sx, sy, ex, ey, shaftPaint)

        val headLen = radius * 0.088f
        val wingDeg = 28.0 * PI / 180.0
        val lx = ex - headLen * sin(rad - wingDeg).toFloat()
        val ly = ey + headLen * cos(rad - wingDeg).toFloat()
        val rx = ex - headLen * sin(rad + wingDeg).toFloat()
        val ry = ey + headLen * cos(rad + wingDeg).toFloat()
        canvas.drawLine(lx, ly, ex, ey, headPaint)
        canvas.drawLine(rx, ry, ex, ey, headPaint)
    }

    private fun drawPeerDot(
        canvas: Canvas,
        id: String,
        x: Float,
        y: Float,
        radius: Float,
        letter: String,
        color: Int,
        selected: Boolean,
        hollowDashed: Boolean,
        distLabel: String? = null,
    ) {
        val dotR = radius * (if (selected) 0.082f else 0.068f)
        if (id.isNotEmpty()) {
            if (drawnDotCount < drawnDots.size) {
                drawnDots[drawnDotCount].apply {
                    this.id = id
                    this.x = x
                    this.y = y
                }
            } else {
                drawnDots.add(DrawnDot(id, x, y))
            }
            drawnDotCount++
        }

        if (selected) {
            selectedRingPaint.color = withAlpha(color, 175)
            canvas.drawCircle(x, y, dotR + 6.5f, selectedRingPaint)
        }
        canvas.drawCircle(x, y, dotR + 3.2f, dotHaloPaint)
        if (hollowDashed) {
            dotFillPaint.color = Color.parseColor("#111A15")
            canvas.drawCircle(x, y, dotR, dotFillPaint)
            dotDashedBorderPaint.color = color
            canvas.drawCircle(x, y, dotR, dotDashedBorderPaint)
            letterPaint.color = color
        } else {
            dotFillPaint.color = color
            canvas.drawCircle(x, y, dotR, dotFillPaint)
            canvas.drawCircle(x, y, dotR, dotBorderPaint)
            letterPaint.color = Color.WHITE
        }
        letterPaint.textSize = dotR * 1.12f
        val textOffset = (letterPaint.descent() + letterPaint.ascent()) / 2f
        canvas.drawText(letter, x, y - textOffset, letterPaint)

        // Compact distance pill directly beneath the peer dot on the radar
        if (!distLabel.isNullOrEmpty()) {
            dotDistTextPaint.textSize = radius * (if (selected) 0.062f else 0.054f)
            dotDistTextPaint.color = if (hollowDashed) Color.parseColor("#9DB0A5") else Color.parseColor("#ECF5F0")
            val tw = dotDistTextPaint.measureText(distLabel)
            val padH = radius * 0.028f
            val pillH = dotDistTextPaint.textSize * 1.38f
            val py = y + dotR + pillH * 0.56f + 3f
            distTagRect.set(x - tw / 2f - padH, py - pillH / 2f, x + tw / 2f + padH, py + pillH / 2f)
            canvas.drawRoundRect(distTagRect, pillH / 2f, pillH / 2f, dotDistBgPaint)
            val dOff = (dotDistTextPaint.descent() + dotDistTextPaint.ascent()) / 2f
            canvas.drawText(distLabel, x, py - dOff, dotDistTextPaint)
        }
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
            if (deg == 0) continue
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
        val relNorthDeg = OrientationHistory.norm360(-phoneHeadingDeg)
        val rad = relNorthDeg * PI / 180.0
        val sinN = sin(rad).toFloat()
        val cosN = cos(rad).toFloat()
        val perpX = cosN
        val perpY = sinN

        val alpha = if (confident) 255 else 135
        northArrowPaint.alpha = alpha
        northTextPaint.alpha = alpha
        northBadgeStrokePaint.alpha = if (confident) 180 else 95

        val tipR = radius * 1.052f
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

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
}
