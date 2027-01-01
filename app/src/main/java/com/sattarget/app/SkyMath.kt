package com.sattarget.app

import kotlin.math.*

/** Direction in the sky. Azimuth is clockwise from true north, both in degrees. */
data class AzEl(val az: Double, val el: Double)

/** Pure geometry: no Android dependencies, so all of it is unit tested. */
object SkyMath {
    private const val GEO_RADIUS_KM = 42164.17
    private const val EARTH_A_KM = 6378.137
    private const val EARTH_E2 = 0.00669437999014

    fun rad(d: Double) = d * PI / 180
    fun deg(r: Double) = r * 180 / PI
    fun norm360(d: Double) = ((d % 360) + 360) % 360
    fun norm180(d: Double) = norm360(d + 180) - 180

    /** Look angles from a WGS84 position to a satellite above the equator at [satLon]. */
    fun lookAngles(lat: Double, lon: Double, satLon: Double): AzEl {
        val p = rad(lat); val l = rad(lon); val s = rad(satLon)
        val n = EARTH_A_KM / sqrt(1 - EARTH_E2 * sin(p).pow(2))
        val dx = GEO_RADIUS_KM * cos(s) - n * cos(p) * cos(l)
        val dy = GEO_RADIUS_KM * sin(s) - n * cos(p) * sin(l)
        val dz = -n * (1 - EARTH_E2) * sin(p)
        val e = -sin(l) * dx + cos(l) * dy
        val nn = -sin(p) * cos(l) * dx - sin(p) * sin(l) * dy + cos(p) * dz
        val u = cos(p) * cos(l) * dx + cos(p) * sin(l) * dy + sin(p) * dz
        return AzEl(norm360(deg(atan2(e, nn))), deg(atan2(u, hypot(e, nn))))
    }

    /**
     * LNB skew for linear polarisation, in degrees.
     * Positive is clockwise as seen from behind the dish, facing the satellite.
     */
    fun skew(lat: Double, lon: Double, satLon: Double): Double {
        val num = sin(rad(lon - satLon))
        if (abs(num) < 1e-12) return 0.0
        return deg(atan(num / tan(rad(lat))))
    }

    private fun days(epochMs: Long) = epochMs / 86400000.0 + 2440587.5 - 2451545.0

    /** Greenwich sidereal angle. */
    fun siderealDegrees(epochMs: Long) = norm360(280.46061837 + 360.98564736629 * days(epochMs))

    /** Unit vector to the Sun in equatorial coordinates, good to a few hundredths of a degree. */
    fun sunVector(epochMs: Long): DoubleArray {
        val d = days(epochMs)
        val g = rad(357.529 + 0.98560028 * d)
        val lambda = rad(280.459 + 0.98564736 * d + 1.915 * sin(g) + 0.020 * sin(2 * g))
        val obl = rad(23.439 - 0.00000036 * d)
        return doubleArrayOf(cos(lambda), cos(obl) * sin(lambda), sin(obl) * sin(lambda))
    }

    /** Direction of the Sun (refraction ignored). */
    fun sun(lat: Double, lon: Double, epochMs: Long): AzEl {
        val v = sunVector(epochMs)
        val dec = asin(v[2])
        val ha = rad(siderealDegrees(epochMs) + lon) - atan2(v[1], v[0])
        val p = rad(lat)
        val e = -cos(dec) * sin(ha)
        val n = sin(dec) * cos(p) - cos(dec) * cos(ha) * sin(p)
        val u = sin(dec) * sin(p) + cos(dec) * cos(ha) * cos(p)
        return AzEl(norm360(deg(atan2(e, n))), deg(atan2(u, hypot(e, n))))
    }

    /** Nearest of the eight compass points, as an index: 0 is north, 2 is east. */
    fun compassPoint(az: Double) = (norm360(az) / 45).roundToInt() % 8

    fun formatLon(lon: Double): String {
        val l = norm180(lon)
        return String.format(java.util.Locale.US, "%.1f°%s", abs(l), if (l < 0 && l > -180) "W" else "E")
    }
}

/** A point in camera space: x right, y up, forward along the lens axis. */
class CamVec(val x: Double, val y: Double, val fwd: Double)

/**
 * Maps sky directions to the camera and back.
 *
 * [r] is Android's row-major device-to-world rotation matrix (world: east, north, up).
 * [yaw] is added to the sensor's heading to get true heading: declination plus alignment.
 * [pitch] corrects the angle between the lens axis and the phone body.
 */
class CameraPose(private val r: FloatArray, private val yaw: Double, private val pitch: Double) {
    private val cp = cos(SkyMath.rad(pitch))
    private val sp = sin(SkyMath.rad(pitch))

    fun toCamera(d: AzEl): CamVec {
        val a = SkyMath.rad(d.az - yaw); val el = SkyMath.rad(d.el)
        val e = cos(el) * sin(a); val n = cos(el) * cos(a); val u = sin(el)
        val x = r[0] * e + r[3] * n + r[6] * u
        val y = r[1] * e + r[4] * n + r[7] * u
        val f = -(r[2] * e + r[5] * n + r[8] * u)
        // Positive pitch means that the lens looks higher than the phone body.
        return CamVec(x, y * cp - f * sp, f * cp + y * sp)
    }

    /** Where the centre of the picture points. */
    fun centre(): AzEl {
        val e = r[1] * sp - r[2] * cp
        val n = r[4] * sp - r[5] * cp
        val u = r[7] * sp - r[8] * cp
        return AzEl(SkyMath.norm360(SkyMath.deg(atan2(e, n)) + yaw), SkyMath.deg(atan2(u, hypot(e, n))))
    }
}

/** Focal length in screen pixels for a 1x fill-centre preview (all sizes as held upright). */
fun focalPixels(
    focalMm: Double, sensorLongMm: Double, sensorShortMm: Double,
    bufLong: Int, bufShort: Int, viewW: Int, viewH: Int
): Double {
    // The stream is the largest centred crop of the sensor with the stream's aspect ratio.
    val mmPerPx = min(sensorLongMm / bufLong, sensorShortMm / bufShort)
    val scale = max(viewW.toDouble() / bufShort, viewH.toDouble() / bufLong)
    return focalMm / mmPerPx * scale
}
