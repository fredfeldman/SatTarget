package com.sattarget.app

import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.*

/** A two-line orbital element set. */
class Tle private constructor(
    val line1: String, val line2: String, val catalog: Int, val epochMs: Long, val bstar: Double,
    val inclination: Double, val node: Double, val eccentricity: Double,
    val perigee: Double, val anomaly: Double, val revsPerDay: Double
) {
    companion object {
        /** Returns null unless both lines are well formed and pass their checksums. */
        fun parse(line1: String, line2: String): Tle? {
            val a = line1.trimEnd()
            val b = line2.trimEnd()
            if (!valid(a, '1') || !valid(b, '2')) return null
            return try {
                val yy = a.substring(18, 20).trim().toInt()
                val day = a.substring(20, 32).trim().toDouble()
                val start = LocalDate.of(if (yy < 57) 2000 + yy else 1900 + yy, 1, 1)
                    .atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
                val mantissa = a.substring(53, 59).trim().toDouble() * 1e-5
                Tle(
                    a, b, a.substring(2, 7).trim().toInt(),
                    start + ((day - 1) * 86400000).roundToLong(),
                    mantissa * 10.0.pow(a.substring(59, 61).trim().toInt()),
                    b.substring(8, 16).trim().toDouble(), b.substring(17, 25).trim().toDouble(),
                    ("0." + b.substring(26, 33).trim()).toDouble(),
                    b.substring(34, 42).trim().toDouble(), b.substring(43, 51).trim().toDouble(),
                    b.substring(52, 63).trim().toDouble()
                )
            } catch (e: NumberFormatException) {
                null
            }
        }

        private fun valid(l: String, first: Char): Boolean {
            if (l.length != 69 || l[0] != first) return false
            val sum = l.take(68).sumOf { c -> if (c.isDigit()) c - '0' else if (c == '-') 1 else 0 }
            return l[68].isDigit() && sum % 10 == l[68] - '0'
        }
    }
}

/**
 * SGP4 orbit model for satellites with periods below 225 minutes, such as the space station.
 * Written from the equations in Spacetrack Report No. 3 and its 2006 revision (AIAA 2006-6753).
 */
class Sgp4(val tle: Tle) {
    private val e0 = tle.eccentricity
    private val i0 = SkyMath.rad(tle.inclination)
    private val node0 = SkyMath.rad(tle.node)
    private val w0 = SkyMath.rad(tle.perigee)
    private val m0 = SkyMath.rad(tle.anomaly)
    private val bstar = tle.bstar

    private val n0: Double
    private val a0: Double
    private val cosI = cos(i0)
    private val sinI = sin(i0)
    private val con41: Double
    private val x1mth2 = 1 - cosI * cosI
    private val x7thm1 = 7 * cosI * cosI - 1
    private val simple: Boolean
    private val eta: Double
    private val c1: Double
    private val c4: Double
    private val c5: Double
    private val mDot: Double
    private val wDot: Double
    private val nodeDot: Double
    private val omgCof: Double
    private val xmCof: Double
    private val nodeCof: Double
    private val t2: Double
    private var t3 = 0.0
    private var t4 = 0.0
    private var t5 = 0.0
    private var d2 = 0.0
    private var d3 = 0.0
    private var d4 = 0.0
    private val xlCof: Double
    private val ayCof: Double
    private val delM0: Double
    private val sinM0 = sin(m0)

    init {
        val kozai = tle.revsPerDay * 2 * PI / 1440
        require(2 * PI / kozai < 225) { "Deep-space orbits are not supported" }
        val cos2 = cosI * cosI
        val cos4 = cos2 * cos2
        val omeosq = 1 - e0 * e0
        val rteosq = sqrt(omeosq)

        val ak = (KE / kozai).pow(2.0 / 3)
        val d = 0.75 * J2 * (3 * cos2 - 1) / (rteosq * omeosq)
        var del = d / (ak * ak)
        val adel = ak * (1 - del * del - del * (1.0 / 3 + 134 * del * del / 81))
        del = d / (adel * adel)
        n0 = kozai / (1 + del)
        a0 = (KE / n0).pow(2.0 / 3)

        val po = a0 * omeosq
        val con42 = 1 - 5 * cos2
        con41 = -con42 - 2 * cos2
        val pinvsq = 1 / (po * po)
        val rp = a0 * (1 - e0)
        simple = rp < 220 / RE + 1

        var s = 78 / RE + 1
        var q = ((120 - 78) / RE).pow(4)
        val perigeeKm = (rp - 1) * RE
        if (perigeeKm < 156) {
            val h = if (perigeeKm < 98) 20.0 else perigeeKm - 78
            q = ((120 - h) / RE).pow(4)
            s = h / RE + 1
        }
        val tsi = 1 / (a0 - s)
        eta = a0 * e0 * tsi
        val etasq = eta * eta
        val eeta = e0 * eta
        val psisq = abs(1 - etasq)
        val coef = q * tsi.pow(4)
        val coef1 = coef / psisq.pow(3.5)
        val c2 = coef1 * n0 * (a0 * (1 + 1.5 * etasq + eeta * (4 + etasq)) +
            0.375 * J2 * tsi / psisq * con41 * (8 + 3 * etasq * (8 + etasq)))
        c1 = bstar * c2
        val c3 = if (e0 > 1e-4) -2 * coef * tsi * J3OJ2 * n0 * sinI / e0 else 0.0
        c4 = 2 * n0 * coef1 * a0 * omeosq * (eta * (2 + 0.5 * etasq) + e0 * (0.5 + 2 * etasq) -
            J2 * tsi / (a0 * psisq) * (-3 * con41 * (1 - 2 * eeta + etasq * (1.5 - 0.5 * eeta)) +
            0.75 * x1mth2 * (2 * etasq - eeta * (1 + etasq)) * cos(2 * w0)))
        c5 = 2 * coef1 * a0 * omeosq * (1 + 2.75 * (etasq + eeta) + eeta * etasq)

        val temp1 = 1.5 * J2 * pinvsq * n0
        val temp2 = 0.5 * temp1 * J2 * pinvsq
        val temp3 = -0.46875 * J4 * pinvsq * pinvsq * n0
        mDot = n0 + 0.5 * temp1 * rteosq * con41 + 0.0625 * temp2 * rteosq * (13 - 78 * cos2 + 137 * cos4)
        wDot = -0.5 * temp1 * con42 + 0.0625 * temp2 * (7 - 114 * cos2 + 395 * cos4) +
            temp3 * (3 - 36 * cos2 + 49 * cos4)
        val xhdot1 = -temp1 * cosI
        nodeDot = xhdot1 + (0.5 * temp2 * (4 - 19 * cos2) + 2 * temp3 * (3 - 7 * cos2)) * cosI
        omgCof = bstar * c3 * cos(w0)
        xmCof = if (e0 > 1e-4) -2.0 / 3 * coef * bstar / eeta else 0.0
        nodeCof = 3.5 * omeosq * xhdot1 * c1
        t2 = 1.5 * c1
        xlCof = -0.25 * J3OJ2 * sinI * (3 + 5 * cosI) / (if (abs(cosI + 1) > 1.5e-12) 1 + cosI else 1.5e-12)
        ayCof = -0.5 * J3OJ2 * sinI
        delM0 = (1 + eta * cos(m0)).pow(3)

        if (!simple) {
            val c1sq = c1 * c1
            d2 = 4 * a0 * tsi * c1sq
            val t = d2 * tsi * c1 / 3
            d3 = (17 * a0 + s) * t
            d4 = 0.5 * t * a0 * tsi * (221 * a0 + 31 * s) * c1
            t3 = d2 + 2 * c1sq
            t4 = 0.25 * (3 * d3 + c1 * (12 * d2 + 10 * c1sq))
            t5 = 0.2 * (3 * d4 + 12 * c1 * d3 + 6 * d2 * d2 + 15 * c1sq * (2 * d2 + c1sq))
        }
    }

    /** Position in km in the TEME frame, or null if the orbit has decayed in the model. */
    fun position(epochMs: Long): DoubleArray? = at((epochMs - tle.epochMs) / 60000.0)

    fun at(t: Double): DoubleArray? {
        val mdf = m0 + mDot * t
        val wdf = w0 + wDot * t
        val tt = t * t
        val node = node0 + nodeDot * t + nodeCof * tt
        var w = wdf
        var mm = mdf
        var ta = 1 - c1 * t
        var te = bstar * c4 * t
        var tl = t2 * tt
        if (!simple) {
            val dw = omgCof * t
            val dm = xmCof * ((1 + eta * cos(mdf)).pow(3) - delM0)
            mm = mdf + dw + dm
            w = wdf - dw - dm
            ta -= (d2 + (d3 + d4 * t) * t) * tt
            te += bstar * c5 * (sin(mm) - sinM0)
            tl += tt * t * (t3 + t * (t4 + t * t5))
        }
        val a = (KE / n0).pow(2.0 / 3) * ta * ta
        val n = KE / a.pow(1.5)
        var e = e0 - te
        if (e >= 1 || e < -0.001 || a < 0.95) return null
        e = max(e, 1e-6)
        mm += n0 * tl

        // Long-period terms
        val axnl = e * cos(w)
        val inv = 1 / (a * (1 - e * e))
        val aynl = e * sin(w) + inv * ayCof
        val u = (mm + w + inv * xlCof * axnl) % (2 * PI)
        var eo = u
        for (k in 0 until 10) {
            val step = ((u - aynl * cos(eo) + axnl * sin(eo) - eo) / (1 - cos(eo) * axnl - sin(eo) * aynl))
                .coerceIn(-0.95, 0.95)
            eo += step
            if (abs(step) < 1e-12) break
        }

        // Short-period terms
        val se = sin(eo)
        val ce = cos(eo)
        val ecose = axnl * ce + aynl * se
        val esine = axnl * se - aynl * ce
        val el2 = axnl * axnl + aynl * aynl
        val pl = a * (1 - el2)
        if (pl < 0 || n <= 0) return null
        val rl = a * (1 - ecose)
        val betal = sqrt(1 - el2)
        val k = esine / (1 + betal)
        val sinU = a / rl * (se - aynl - axnl * k)
        val cosU = a / rl * (ce - axnl + aynl * k)
        val sin2u = 2 * cosU * sinU
        val cos2u = 1 - 2 * sinU * sinU
        val temp1 = 0.5 * J2 / pl
        val temp2 = temp1 / pl
        val r = rl * (1 - 1.5 * temp2 * betal * con41) + 0.5 * temp1 * x1mth2 * cos2u
        if (r < 1) return null
        val su = atan2(sinU, cosU) - 0.25 * temp2 * x7thm1 * sin2u
        val om = node + 1.5 * temp2 * cosI * sin2u
        val inc = i0 + 1.5 * temp2 * cosI * sinI * cos2u
        val km = r * RE
        return doubleArrayOf(
            km * (cos(om) * cos(su) - sin(om) * cos(inc) * sin(su)),
            km * (sin(om) * cos(su) + cos(om) * cos(inc) * sin(su)),
            km * sin(inc) * sin(su)
        )
    }

    private companion object {
        // WGS-72, which the published element sets are fitted with.
        const val RE = 6378.135
        const val J2 = 0.001082616
        const val J3OJ2 = -0.00000253881 / 0.001082616
        const val J4 = -0.00000165597
        val KE = 60 / sqrt(RE * RE * RE / 398600.8)
    }
}
