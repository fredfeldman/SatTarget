package com.sattarget.app

import kotlin.math.*

/** One trip of the space station across the sky. Times are epoch milliseconds. */
class Pass(
    val start: Long, val peak: Long, val end: Long,
    val startDir: AzEl, val peakDir: AzEl, val endDir: AzEl,
    /** When it can be seen by eye, or null: the station must be sunlit in a dark sky. */
    val visible: LongRange?
)

/** Where the space station is, as seen from one place. No Android dependencies. */
class SpaceStation(private val orbit: Sgp4, private val lat: Double, private val lon: Double) {
    private val site: DoubleArray
    private val p = SkyMath.rad(lat)
    private val l = SkyMath.rad(lon)

    init {
        val n = 6378.137 / sqrt(1 - E2 * sin(p).pow(2))
        site = doubleArrayOf(n * cos(p) * cos(l), n * cos(p) * sin(l), n * (1 - E2) * sin(p))
    }

    class Look(val dir: AzEl, val rangeKm: Double)

    fun look(ms: Long): Look? {
        val r = orbit.position(ms) ?: return null
        val g = SkyMath.rad(SkyMath.siderealDegrees(ms))
        val dx = cos(g) * r[0] + sin(g) * r[1] - site[0]
        val dy = -sin(g) * r[0] + cos(g) * r[1] - site[1]
        val dz = r[2] - site[2]
        val e = -sin(l) * dx + cos(l) * dy
        val n = -sin(p) * cos(l) * dx - sin(p) * sin(l) * dy + cos(p) * dz
        val u = cos(p) * cos(l) * dx + cos(p) * sin(l) * dy + sin(p) * dz
        return Look(
            AzEl(SkyMath.norm360(SkyMath.deg(atan2(e, n))), SkyMath.deg(atan2(u, hypot(e, n)))),
            sqrt(dx * dx + dy * dy + dz * dz)
        )
    }

    private fun el(ms: Long) = look(ms)?.dir?.el ?: -90.0

    private fun sunlit(ms: Long): Boolean {
        val r = orbit.position(ms) ?: return false
        val s = SkyMath.sunVector(ms)
        val along = r[0] * s[0] + r[1] * s[1] + r[2] * s[2]
        val off = sqrt((r[0] * r[0] + r[1] * r[1] + r[2] * r[2] - along * along).coerceAtLeast(0.0))
        return along > 0 || off > 6378.137
    }

    /** Passes still to finish after [from], in order, that climb above [MIN_PEAK] degrees. */
    fun passes(from: Long, until: Long): Sequence<Pass> = sequence {
        // Starting early catches a pass that is already under way.
        var t = from - 15 * 60_000
        var below = el(t) < 0
        while (t < until) {
            val next = t + STEP
            val up = el(next) >= 0
            if (below && up) {
                val start = crossing(t, next)
                var hi = next
                while (el(hi) >= 0) hi += STEP
                val end = crossing(hi, hi - STEP)
                val peak = highest(start, end)
                if (end > from && el(peak) >= MIN_PEAK) {
                    yield(
                        Pass(start, peak, end, look(start)!!.dir, look(peak)!!.dir, look(end)!!.dir, seen(start, end))
                    )
                }
                t = hi
                below = true
            } else {
                below = !up
                t = next
            }
        }
    }

    /** Directions along a pass, for drawing it. */
    fun path(pass: Pass): List<AzEl> =
        (pass.start..pass.end step 10_000).mapNotNull { look(it)?.dir } + pass.endDir

    private fun crossing(below: Long, above: Long): Long {
        var lo = below
        var hi = above
        while (abs(hi - lo) > 200) {
            val m = (lo + hi) / 2
            if (el(m) < 0) lo = m else hi = m
        }
        return hi
    }

    private fun highest(start: Long, end: Long): Long {
        var lo = start
        var hi = end
        while (hi - lo > 300) {
            val a = lo + (hi - lo) / 3
            val b = hi - (hi - lo) / 3
            if (el(a) < el(b)) lo = a else hi = b
        }
        return (lo + hi) / 2
    }

    private fun seen(start: Long, end: Long): LongRange? {
        val t = (start..end step 10_000).filter {
            el(it) >= MIN_PEAK && SkyMath.sun(lat, lon, it).el < DARK_SUN && sunlit(it)
        }
        return if (t.isEmpty()) null else t.first()..t.last()
    }

    companion object {
        const val MIN_PEAK = 10.0
        private const val DARK_SUN = -6.0
        private const val STEP = 60_000L
        private const val E2 = 0.00669437999014
    }
}
