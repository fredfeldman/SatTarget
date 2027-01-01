package com.sattarget.app

import android.content.Context

data class Satellite(val lon: Double, val name: String) {
    val position: String get() = SkyMath.formatLon(lon)
}

object Satellites {
    private val POSITION = Regex("""^\s*(\d{1,3}(?:[.,]\d+)?)\s*°?\s*([EeWw])\s*$""")

    fun load(context: Context): List<Satellite> =
        context.assets.open("satellites.csv").bufferedReader().useLines { parse(it) }

    fun parse(lines: Sequence<String>): List<Satellite> = lines
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .map { line ->
            val (lon, name) = line.split(",", limit = 2)
            Satellite(lon.trim().toDouble(), name.trim())
        }
        .sortedBy { it.lon }
        .toList()

    /** Turns text such as "19.2E" or "101 W" into a custom satellite, or null. */
    fun parsePosition(text: String): Satellite? {
        val m = POSITION.matchEntire(text) ?: return null
        val v = m.groupValues[1].replace(',', '.').toDouble()
        if (v > 180) return null
        return Satellite(if (m.groupValues[2].equals("W", true)) -v else v, "Custom position")
    }
}
