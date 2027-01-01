package com.sattarget.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot

/** Draws the satellite belt, horizon, Sun and guidance over the camera picture. */
class OverlayView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    class Marker(val label: String, val dir: AzEl, val lon: Double? = null) {
        constructor(sat: Satellite, dir: AzEl) : this("${sat.position}  ${sat.name}", dir, sat.lon)
    }

    var pose: CameraPose? = null
        set(v) { field = v; postInvalidateOnAnimation() }
    /** Focal length in pixels at the current zoom. */
    var focal = 0.0
        set(v) { field = v; postInvalidateOnAnimation() }
    var target: Marker? = null
        set(v) { field = v; postInvalidateOnAnimation() }
    var sun: AzEl? = null
        set(v) { field = v; postInvalidateOnAnimation() }
    /** The space station while it is above the horizon. */
    var station: Marker? = null
        set(v) { field = v; postInvalidateOnAnimation() }
    /** The station's current or next trip across the sky. */
    var stationPath: List<AzEl> = emptyList()
        set(v) { field = v; postInvalidateOnAnimation() }
    /** Height hidden by the panels, so that arrows stay visible. */
    var insetTop = 0
    var insetBottom = 0

    private var markers: List<Marker> = emptyList()
    private var belt: List<AzEl> = emptyList()

    private val dp = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        setShadowLayer(4 * dp, 0f, 0f, Color.BLACK)
    }
    private val dashes = DashPathEffect(floatArrayOf(10 * dp, 7 * dp), 0f)
    private val path = Path()
    private val pt = FloatArray(2)

    fun setSky(markers: List<Marker>, belt: List<AzEl>) {
        this.markers = markers.filter { it.dir.el > 0 }
        this.belt = belt
        postInvalidateOnAnimation()
    }

    private fun project(p: CameraPose, d: AzEl): Boolean {
        val v = p.toCamera(d)
        if (v.fwd < 0.1) return false
        pt[0] = (width / 2.0 + focal * v.x / v.fwd).toFloat()
        pt[1] = (height / 2.0 - focal * v.y / v.fwd).toFloat()
        return true
    }

    private fun onScreen(margin: Float = 0f) =
        pt[0] in -margin..width + margin && pt[1] in -margin..height + margin

    private fun polyline(canvas: Canvas, p: CameraPose, points: Iterable<AzEl>) {
        path.rewind()
        var open = false
        for (d in points) {
            if (project(p, d)) {
                if (open) path.lineTo(pt[0], pt[1]) else path.moveTo(pt[0], pt[1])
                open = true
            } else open = false
        }
        canvas.drawPath(path, stroke)
    }

    private val horizon = (0..360 step 5).map { AzEl(it.toDouble(), 0.0) }

    override fun onDraw(canvas: Canvas) {
        val p = pose ?: return
        if (focal <= 0) return
        // Keeps labels from showing through the translucent panels.
        canvas.clipRect(0, insetTop, width, height - insetBottom)

        stroke.color = 0x99FFFFFF.toInt()
        stroke.strokeWidth = 1.5f * dp
        polyline(canvas, p, horizon)
        drawBearings(canvas, p)

        stroke.color = BELT
        stroke.strokeWidth = 2.5f * dp
        polyline(canvas, p, belt)

        if (stationPath.isNotEmpty()) {
            stroke.color = STATION
            stroke.pathEffect = dashes
            polyline(canvas, p, stationPath)
            stroke.pathEffect = null
        }

        drawSatellites(canvas, p)
        station?.let { drawStation(canvas, p, it) }
        sun?.let { if (it.el > -1) drawSun(canvas, p, it) }
        drawCrosshair(canvas, p)
    }

    private fun drawBearings(canvas: Canvas, p: CameraPose) {
        text.textAlign = Paint.Align.CENTER
        text.textSize = 14 * sp
        text.color = Color.WHITE
        for (az in 0 until 360 step 15) {
            if (!project(p, AzEl(az.toDouble(), 0.0)) || !onScreen(40 * dp)) continue
            canvas.drawLine(pt[0], pt[1] - 5 * dp, pt[0], pt[1] + 5 * dp, stroke)
            val label = if (az % 45 == 0) COMPASS[az / 45] else "$az°"
            canvas.drawText(label, pt[0], pt[1] + 22 * dp, text)
        }
    }

    private fun drawSatellites(canvas: Canvas, p: CameraPose) {
        text.textAlign = Paint.Align.LEFT
        text.textSize = 13 * sp
        // The target is labelled first, and others only where there is room beside it.
        val labelled = ArrayList<Float>()
        val t = target?.takeIf { it.dir.el >= 0 }
        if (t != null && project(p, t.dir) && onScreen(20 * dp)) {
            val (x, y) = pt
            stroke.color = TARGET
            stroke.strokeWidth = 3 * dp
            canvas.drawCircle(x, y, 18 * dp, stroke)
            fill.color = TARGET
            canvas.drawCircle(x, y, 5 * dp, fill)
            text.textSize = 16 * sp
            label(canvas, t, x, y, TARGET, 24 * dp)
            text.textSize = 13 * sp
            labelled += x
        }
        for (m in markers) {
            if (m.lon == t?.lon) continue
            if (!project(p, m.dir) || !onScreen(20 * dp)) continue
            val (x, y) = pt
            fill.color = Color.WHITE
            canvas.drawCircle(x, y, 4 * dp, fill)
            if (labelled.none { abs(it - x) < 20 * dp }) {
                label(canvas, m, x, y, Color.WHITE, 9 * dp)
                labelled += x
            }
        }
    }

    private fun label(canvas: Canvas, m: Marker, x: Float, y: Float, color: Int, gap: Float) {
        text.color = color
        canvas.save()
        canvas.rotate(-60f, x, y)
        canvas.drawText(m.label, x + gap, y + 4 * dp, text)
        canvas.restore()
    }

    private fun drawStation(canvas: Canvas, p: CameraPose, s: Marker) {
        if (!project(p, s.dir) || !onScreen(20 * dp)) return
        val (x, y) = pt
        fill.color = STATION
        canvas.drawCircle(x, y, 8 * dp, fill)
        if (target?.label == s.label) return
        text.color = STATION
        text.textAlign = Paint.Align.CENTER
        text.textSize = 15 * sp
        canvas.drawText(s.label, x, y + 26 * dp, text)
    }

    private fun drawSun(canvas: Canvas, p: CameraPose, s: AzEl) {
        if (!project(p, s) || !onScreen(40 * dp)) return
        stroke.color = SUN
        stroke.strokeWidth = 3 * dp
        // The Sun is about half a degree wide, so the ring stays larger than the disc.
        val r = maxOf(14 * dp, (focal * 0.0047 * 1.6).toFloat())
        canvas.drawCircle(pt[0], pt[1], r, stroke)
        text.color = SUN
        text.textAlign = Paint.Align.CENTER
        text.textSize = 14 * sp
        canvas.drawText("Sun", pt[0], pt[1] + r + 18 * dp, text)
    }

    private fun drawCrosshair(canvas: Canvas, p: CameraPose) {
        val cx = width / 2f
        val cy = height / 2f
        val c = p.centre()
        val t = target?.takeIf { it.dir.el >= 0 }
        val v = t?.let { p.toCamera(it.dir) }
        val off = v?.let { SkyMath.deg(atan2(hypot(it.x, it.y), it.fwd)) }
        val hit = off != null && off < ON_TARGET_DEG

        stroke.color = if (hit) HIT else Color.WHITE
        stroke.strokeWidth = (if (hit) 4 else 2) * dp
        val a = 8 * dp
        val b = 30 * dp
        canvas.drawLine(cx - b, cy, cx - a, cy, stroke)
        canvas.drawLine(cx + a, cy, cx + b, cy, stroke)
        canvas.drawLine(cx, cy - b, cx, cy - a, stroke)
        canvas.drawLine(cx, cy + a, cx, cy + b, stroke)

        text.textAlign = Paint.Align.CENTER
        var y = height - insetBottom - 16 * dp
        text.color = Color.WHITE
        text.textSize = 16 * sp
        canvas.drawText(
            String.format(Locale.US, "Pointing: heading %.1f°, elevation %.1f°", c.az, c.el), cx, y, text
        )
        if (t == null || v == null || off == null) return

        y -= 28 * dp
        text.textSize = 22 * sp
        text.color = if (hit) HIT else TARGET
        canvas.drawText(if (hit) "On target" else guidance(c, t.dir), cx, y, text)

        // Arrow towards a target outside the picture.
        if (project(p, t.dir) && pt[0] in 0f..width.toFloat() &&
            pt[1] in insetTop.toFloat()..(height - insetBottom).toFloat()
        ) return
        canvas.save()
        canvas.rotate(Math.toDegrees(atan2(-v.y, v.x)).toFloat(), cx, cy)
        fill.color = TARGET
        path.rewind()
        path.moveTo(cx + 112 * dp, cy)
        path.lineTo(cx + 84 * dp, cy - 16 * dp)
        path.lineTo(cx + 84 * dp, cy - 5 * dp)
        path.lineTo(cx + 44 * dp, cy - 5 * dp)
        path.lineTo(cx + 44 * dp, cy + 5 * dp)
        path.lineTo(cx + 84 * dp, cy + 5 * dp)
        path.lineTo(cx + 84 * dp, cy + 16 * dp)
        path.close()
        canvas.drawPath(path, fill)
        canvas.restore()
    }

    private fun guidance(c: AzEl, t: AzEl): String {
        val da = SkyMath.norm180(t.az - c.az)
        val de = t.el - c.el
        return String.format(
            Locale.US, "%s %.1f°   %s %.1f°",
            if (da >= 0) "Right" else "Left", abs(da), if (de >= 0) "Up" else "Down", abs(de)
        )
    }

    companion object {
        private const val ON_TARGET_DEG = 1.0
        private val BELT = Color.parseColor("#4DD0E1")
        private val TARGET = Color.parseColor("#FF8A65")
        private val STATION = Color.parseColor("#E1A6FF")
        private val SUN = Color.parseColor("#FFD54F")
        private val HIT = Color.parseColor("#69F0AE")
        private val COMPASS = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")

        /** Degrees of azimuth and elevation matching a finger movement in pixels. */
        fun dragDegrees(dx: Float, dy: Float, focal: Double, elevation: Double): Pair<Double, Double> {
            val c = cos(SkyMath.rad(elevation)).coerceAtLeast(0.2)
            return SkyMath.deg(dx / focal) / c to SkyMath.deg(dy / focal)
        }
    }
}
