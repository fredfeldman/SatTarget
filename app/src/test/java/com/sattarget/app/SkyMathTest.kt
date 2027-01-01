package com.sattarget.app

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.Instant
import kotlin.math.*

class SkyMathTest {
    private fun ms(s: String) = Instant.parse(s).toEpochMilli()

    /** Textbook spherical-earth formula, written independently of the vector code. */
    private fun spherical(lat: Double, lon: Double, sat: Double): AzEl {
        val p = Math.toRadians(lat); val d = Math.toRadians(sat - lon)
        val c = cos(p) * cos(d)
        val el = atan((c - 6378.137 / 42164.17) / sqrt(1 - c * c))
        val az = atan2(sin(d), -sin(p) * cos(d))
        return AzEl((Math.toDegrees(az) + 360) % 360, Math.toDegrees(el))
    }

    @Test fun lookAnglesMatchTextbookWorldwide() {
        for (lat in listOf(-60.0, -33.9, 10.0, 25.8, 40.0, 51.5, 65.0))
            for (lon in listOf(-120.0, -0.1, 77.0, 175.0))
                for (off in listOf(-50.0, -20.0, 3.0, 45.0)) {
                    val a = SkyMath.lookAngles(lat, lon, lon + off)
                    val b = spherical(lat, lon, lon + off)
                    assertEquals("az $lat $lon $off", 0.0, SkyMath.norm180(a.az - b.az), 0.3)
                    assertEquals("el $lat $lon $off", b.el, a.el, 0.3)
                }
    }

    @Test fun satelliteIsDueSouthOrNorthOnOwnMeridian() {
        assertEquals(180.0, SkyMath.lookAngles(50.0, 19.2, 19.2).az, 1e-6)
        assertEquals(0.0, SkyMath.norm180(SkyMath.lookAngles(-34.0, 156.0, 156.0).az), 1e-6)
        assertEquals(90.0, SkyMath.lookAngles(0.0, 10.0, 10.0).el, 1e-6)
        assertTrue(SkyMath.lookAngles(51.5, 0.0, -101.0).el < 0)
    }

    @Test fun skewSign() {
        // London to 28.2E: satellite is east of south, so the LNB turns anticlockwise.
        assertEquals(-20.7, SkyMath.skew(51.5, -0.1, 28.2), 0.3)
        assertTrue(SkyMath.skew(40.0, -75.0, -101.0) > 0)
        assertEquals(0.0, SkyMath.skew(0.0, 5.0, 5.0), 0.0)
    }

    @Test fun sunAtKnownMoments() {
        // Seasons fix the declination, and noon elevation is 90 - lat + declination.
        val jun = SkyMath.sun(50.0, 0.0, ms("2026-06-21T12:02:00Z"))
        assertEquals(63.44, jun.el, 0.05)
        assertEquals(180.0, jun.az, 0.6)
        val dec = SkyMath.sun(50.0, 0.0, ms("2026-12-21T11:58:00Z"))
        assertEquals(16.56, dec.el, 0.05)
        // At the March equinox the sun rises due east, 90 degrees from solar noon.
        val eq = SkyMath.sun(0.0, 0.0, ms("2026-03-20T06:07:30Z"))
        assertEquals(90.0, eq.az, 0.3)
        assertEquals(0.0, eq.el, 0.3)
    }

    /** Phone held upright with the back camera facing north. */
    private val north = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f)

    @Test fun projectionDirections() {
        val pose = CameraPose(north, 0.0, 0.0)
        assertEquals(0.0, pose.centre().el, 1e-6)
        assertEquals(0.0, SkyMath.norm180(pose.centre().az), 1e-6)
        val right = pose.toCamera(AzEl(10.0, 0.0))
        assertEquals(tan(Math.toRadians(10.0)), right.x / right.fwd, 1e-6)
        val up = pose.toCamera(AzEl(0.0, 10.0))
        assertEquals(tan(Math.toRadians(10.0)), up.y / up.fwd, 1e-6)
        assertTrue(pose.toCamera(AzEl(180.0, 0.0)).fwd < 0)
    }

    @Test fun centreAgreesWithProjectionUnderCorrections() {
        val pose = CameraPose(north, 12.0, 5.0)
        val c = pose.centre()
        assertEquals(12.0, c.az, 1e-5)
        assertEquals(5.0, c.el, 1e-5)
        val v = pose.toCamera(c)
        assertEquals(0.0, v.x, 1e-6)
        assertEquals(0.0, v.y, 1e-6)
        assertEquals(1.0, v.fwd, 1e-6)
        // Raising the corrections moves a fixed object left and down on screen.
        val before = CameraPose(north, 0.0, 0.0).toCamera(AzEl(0.0, 0.0))
        val after = pose.toCamera(AzEl(0.0, 0.0))
        assertTrue(after.x < before.x && after.y < before.y)
    }

    @Test fun focalLengthFollowsFillCentreCrop() {
        // 4:3 stream filling a 1080x2400 view: height decides the scale.
        val f = focalPixels(5.0, 8.0, 6.0, 1600, 1200, 1080, 2400)
        assertEquals(5.0 / 8.0 * 2400, f, 1e-6)
    }

    @Test fun satelliteListIsSane() {
        val sats = File("src/main/assets/satellites.csv").useLines { Satellites.parse(it) }
        assertTrue(sats.size > 100)
        assertEquals(sats.size, sats.map { it.lon }.toSet().size)
        assertTrue(sats.all { it.lon > -180 && it.lon <= 180 && it.name.isNotEmpty() })
    }

    @Test fun customPositions() {
        assertEquals(-101.0, Satellites.parsePosition("101 w")!!.lon, 0.0)
        assertEquals(19.2, Satellites.parsePosition("19,2°E")!!.lon, 0.0)
        assertNull(Satellites.parsePosition("190E"))
        assertNull(Satellites.parsePosition("Astra"))
        assertEquals("101.0°W", SkyMath.formatLon(-101.0))
        assertEquals("180.0°E", SkyMath.formatLon(180.0))
    }
}
