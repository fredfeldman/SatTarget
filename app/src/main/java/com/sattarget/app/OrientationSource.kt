package com.sattarget.app

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Phone orientation as a device-to-world matrix.
 *
 * Normally follows the compass. Once [lock] is called it follows the gyroscope only, so a
 * steel mast or dish cannot pull the heading away after the user has aligned the overlay.
 */
class OrientationSource(context: Context, private val onUpdate: () -> Unit) : SensorEventListener {
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val compass: Sensor? = manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val game: Sensor? = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        ?.takeIf { manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null }
    private val magnet: Sensor? = manager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)

    val available get() = compass != null
    var locked = false
        private set
    var hasFix = false
        private set
    /** Magnetometer calibration, one of SensorManager.SENSOR_STATUS_*. */
    var accuracy = SensorManager.SENSOR_STATUS_ACCURACY_HIGH
        private set
    val matrix = FloatArray(9)

    private var compassQ: FloatArray? = null
    private var gameQ: FloatArray? = null
    private val scratch = FloatArray(9)
    private var gameToCompass = 0.0

    fun start() {
        listOfNotNull(compass, game).forEach {
            manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        magnet?.let { manager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    fun stop() {
        manager.unregisterListener(this)
        // The gyroscope's reference direction is arbitrary again after a restart.
        unlock()
        compassQ = null
        gameQ = null
        hasFix = false
    }

    /** Freezes the current heading reference. Returns false if the phone has no gyroscope. */
    fun lock(): Boolean {
        if (locked) return true
        val c = compassQ ?: return false
        val g = gameQ ?: return false
        val rc = FloatArray(9).also { SensorManager.getRotationMatrixFromVector(it, c) }
        val rg = FloatArray(9).also { SensorManager.getRotationMatrixFromVector(it, g) }
        // rc * transpose(rg) is a rotation about the vertical axis.
        var m00 = 0.0
        var m10 = 0.0
        for (k in 0..2) {
            m00 += rc[k] * rg[k]
            m10 += rc[3 + k] * rg[k]
        }
        gameToCompass = atan2(m10, m00)
        locked = true
        return true
    }

    fun unlock() {
        locked = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                compassQ = smooth(compassQ, event.values, 0.15f)
                if (!locked) {
                    SensorManager.getRotationMatrixFromVector(matrix, compassQ)
                    hasFix = true
                    onUpdate()
                }
            }
            Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                gameQ = smooth(gameQ, event.values, 0.35f)
                if (locked) {
                    SensorManager.getRotationMatrixFromVector(scratch, gameQ)
                    val c = cos(gameToCompass).toFloat()
                    val s = sin(gameToCompass).toFloat()
                    for (k in 0..2) {
                        matrix[k] = c * scratch[k] - s * scratch[3 + k]
                        matrix[3 + k] = s * scratch[k] + c * scratch[3 + k]
                        matrix[6 + k] = scratch[6 + k]
                    }
                    hasFix = true
                    onUpdate()
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor, value: Int) {
        if (sensor.type == Sensor.TYPE_MAGNETIC_FIELD) {
            accuracy = value
            onUpdate()
        }
    }

    /** Low-pass filter on quaternions that speeds up when the phone really turns. */
    private fun smooth(prev: FloatArray?, v: FloatArray, base: Float): FloatArray {
        val w = if (v.size > 3) v[3] else {
            sqrt((1 - v[0] * v[0] - v[1] * v[1] - v[2] * v[2]).coerceAtLeast(0f))
        }
        val q = floatArrayOf(v[0], v[1], v[2], w)
        if (prev == null) return q
        var dot = 0f
        for (i in 0..3) dot += prev[i] * q[i]
        if (dot < 0) for (i in 0..3) q[i] = -q[i]
        val gap = 2 * sqrt((1 - dot * dot).coerceAtLeast(0f)) // about the angle in radians
        val a = (base + gap * 6).coerceAtMost(1f)
        var len = 0f
        for (i in 0..3) {
            q[i] = prev[i] + a * (q[i] - prev[i])
            len += q[i] * q[i]
        }
        len = sqrt(len)
        for (i in 0..3) q[i] /= len
        return q
    }
}
