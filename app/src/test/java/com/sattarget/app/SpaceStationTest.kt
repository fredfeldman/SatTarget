package com.sattarget.app

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class SpaceStationTest {
    private val iss = Tle.parse(
        "1 25544U 98067A   27001.40763817  .00006481  00000+0  12103-3 0  9994",
        "2 25544  51.6329  38.9552 0006358 190.6818 169.4037 15.50093012602481"
    )!!
    private fun ms(s: String) = Instant.parse(s).toEpochMilli()

    private fun check(orbit: Sgp4, minutes: Double, x: Double, y: Double, z: Double) {
        val r = orbit.at(minutes)!!
        assertEquals("x at $minutes", x, r[0], 0.001)
        assertEquals("y at $minutes", y, r[1], 0.001)
        assertEquals("z at $minutes", z, r[2], 0.001)
    }

    /** Published verification case from AIAA 2006-6753. */
    @Test fun matchesPublishedVectors() {
        val s = Sgp4(
            Tle.parse(
                "1 00005U 58002B   00179.78495062  .00000023  00000-0  28098-4 0  4753",
                "2 00005  34.2682 348.7242 1859667 331.7664  19.3264 10.82419157413667"
            )!!
        )
        check(s, 0.0, 7022.46529266, -1400.08296755, 0.03995155)
        check(s, 360.0, -7154.03120202, -3783.17682504, -3536.19412294)
    }

    /** Values from the independent python-sgp4 library. */
    @Test fun matchesReferenceLibraryForAWeek() {
        val s = Sgp4(iss)
        check(s, 0.0, 5287.60790, 4274.98145, 0.00219)
        check(s, 90.0, 5716.45976, 3540.58865, -1015.65299)
        check(s, 1440.0, -5441.62337, -4044.63154, -391.99207)
        check(s, 10080.0, -5737.58983, -2514.00727, -2628.14133)
    }

    /** Passes over 40N 100W from the independent Skyfield library, above 10 degrees. */
    @Test fun passesMatchSkyfield() {
        val expected = listOf(
            listOf("2027-01-02T04:28:50Z", "2027-01-02T04:34:13Z", "2027-01-02T04:39:37Z", 219.29, 49.64, 57.04),
            listOf("2027-01-02T06:05:57Z", "2027-01-02T06:11:07Z", "2027-01-02T06:16:18Z", 263.80, 24.21, 46.95),
            listOf("2027-01-02T07:44:13Z", "2027-01-02T07:48:47Z", "2027-01-02T07:53:21Z", 298.12, 11.73, 52.57),
            listOf("2027-01-02T09:21:47Z", "2027-01-02T09:26:38Z", "2027-01-02T09:31:28Z", 312.87, 15.60, 79.11),
            listOf("2027-01-02T10:58:29Z", "2027-01-02T11:03:55Z", "2027-01-02T11:09:18Z", 309.10, 60.49, 120.14),
            listOf("2027-01-02T12:35:38Z", "2027-01-02T12:40:18Z", "2027-01-02T12:44:56Z", 290.06, 14.27, 170.39),
            listOf("2027-01-03T03:40:40Z", "2027-01-03T03:45:50Z", "2027-01-03T03:51:02Z", 206.29, 27.45, 62.09)
        )
        val station = SpaceStation(Sgp4(iss), 40.0, -100.0)
        val got = station.passes(ms("2027-01-02T00:00:00Z"), ms("2027-01-03T04:00:00Z")).toList()
        assertEquals(expected.size, got.size)
        for ((e, p) in expected.zip(got)) {
            assertEquals(ms(e[0] as String).toDouble(), p.start.toDouble(), 3000.0)
            assertEquals(ms(e[1] as String).toDouble(), p.peak.toDouble(), 3000.0)
            assertEquals(ms(e[2] as String).toDouble(), p.end.toDouble(), 3000.0)
            assertEquals(e[3] as Double, p.startDir.az, 0.3)
            assertEquals(e[4] as Double, p.peakDir.el, 0.2)
            assertEquals(e[5] as Double, p.endDir.az, 0.3)
        }
        // Late evening in winter the station is in the Earth's shadow; before dawn it is sunlit.
        assertNull(got[1].visible)
        assertNotNull(got[5].visible)
    }

    @Test fun findsAPassAlreadyUnderWay() {
        val station = SpaceStation(Sgp4(iss), 40.0, -100.0)
        val now = ms("2027-01-02T04:36:00Z")
        val p = station.passes(now, now + 3600_000).first()
        assertTrue(now in p.start..p.end)
        assertTrue(station.path(p).all { it.el > -0.1 })
    }

    @Test fun noPassesNearThePole() {
        val now = ms("2027-01-02T00:00:00Z")
        assertEquals(0, SpaceStation(Sgp4(iss), 85.0, 0.0).passes(now, now + 86400_000L * 3).count())
    }

    @Test fun rejectsDamagedElements() {
        assertNull(Tle.parse(iss.line1.replace("25544", "25545"), iss.line2))
        assertNull(Tle.parse("<html>", ""))
        assertEquals(25544, iss.catalog)
    }

    @Test fun compassPoints() {
        assertEquals(0, SkyMath.compassPoint(350.0))
        assertEquals(1, SkyMath.compassPoint(40.0))
        assertEquals(6, SkyMath.compassPoint(270.0))
    }
}
