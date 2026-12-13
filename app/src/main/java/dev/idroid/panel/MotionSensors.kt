// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.ContentResolver
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import kotlin.math.abs

/**
 * Bridges Android accelerometer, gyro, magnetometer, fused device motion, and orientation into CoreMotion packets.
 */
class MotionSensors(
    private val context: Context,
    private val link: PanelLink
) : SensorEventListener {
    private val resolver: ContentResolver = context.contentResolver
    private val manager: SensorManager? = context.getSystemService(SensorManager::class.java)
    private val sensors = arrayOfNulls<Sensor>(4)
    private val micros = IntArray(6)
    private val thread = HandlerThread("motion-sensors").apply { start() }
    private val handler = Handler(thread.looper)

    private val rotation: Sensor? = manager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val rate: Sensor? = manager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val userAcceleration: Sensor? = manager?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
    private val gravity: Sensor?
    private val lastRate = FloatArray(3)
    private val lastAcceleration = FloatArray(3)
    private var rateTime = 0L
    private var accelerationTime = 0L
    private val quaternion = FloatArray(4)
    private var held = 0

    init {
        sensors[ACCELEROMETER] = manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        sensors[GYRO] = first(Sensor.TYPE_GYROSCOPE_UNCALIBRATED, Sensor.TYPE_GYROSCOPE)
        sensors[MAGNETOMETER] = first(Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED, Sensor.TYPE_MAGNETIC_FIELD)
        gravity = sensors[ACCELEROMETER]
    }

    private fun first(type: Int, otherwise: Int): Sensor? {
        val m = manager ?: return null
        return m.getDefaultSensor(type) ?: m.getDefaultSensor(otherwise)
    }

    @Synchronized
    fun rate(sensor: Int, us: Int) {
        val m = manager ?: return
        if (sensor !in 1..5 || micros[sensor] == us) return
        when (sensor) {
            DEVICE_MOTION -> {
                if (rotation == null) return
                if (micros[sensor] != 0) m.unregisterListener(motion)
                micros[sensor] = us
                if (us == 0) return
                val at = maxOf(us, FASTEST_US)
                m.registerListener(motion, rotation, at, handler)
                if (rate != null) m.registerListener(motion, rate, at, handler)
                if (userAcceleration != null) m.registerListener(motion, userAcceleration, at, handler)
            }
            ORIENTATION -> {
                if (gravity == null) return
                if (micros[sensor] != 0) m.unregisterListener(orientation)
                micros[sensor] = us
                held = 0
                if (us != 0) m.registerListener(orientation, gravity, SensorManager.SENSOR_DELAY_UI, handler)
            }
            else -> {
                val target = sensors[sensor] ?: return
                if (micros[sensor] != 0) m.unregisterListener(this, target)
                micros[sensor] = us
                if (us != 0) m.registerListener(this, target, maxOf(us, FASTEST_US), handler)
            }
        }
    }

    @Synchronized
    fun off() {
        manager?.unregisterListener(this)
        manager?.unregisterListener(motion)
        manager?.unregisterListener(orientation)
        micros.fill(0)
    }

    fun quit() {
        off()
        thread.quitSafely()
    }

    private fun displayRotation(): Int {
        var d: Display? = null
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                d = context.display
            } catch (_: UnsupportedOperationException) {
            }
        }
        if (d == null) {
            @Suppress("DEPRECATION")
            d = context.getSystemService(WindowManager::class.java)?.defaultDisplay
        }
        return d?.rotation ?: Surface.ROTATION_0
    }

    override fun onSensorChanged(e: SensorEvent) {
        val v = e.values
        val nanos = e.timestamp - (SystemClock.elapsedRealtimeNanos() - System.nanoTime())
        val rot = displayRotation()
        val sx = MotionAxes.remapX(rot, v[0], v[1])
        val sy = MotionAxes.remapY(rot, v[0], v[1])
        when (e.sensor) {
            sensors[ACCELEROMETER] -> link.sensor(nanos, ACCELEROMETER, -sx / G, -sy / G, -v[2] / G)
            sensors[GYRO] -> link.sensor(nanos, GYRO, sx, sy, v[2])
            sensors[MAGNETOMETER] -> link.sensor(nanos, MAGNETOMETER, sx, sy, v[2])
        }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit

    private val motion = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            if (e.sensor === rate) {
                System.arraycopy(e.values, 0, lastRate, 0, 3)
                rateTime = e.timestamp
                return
            }
            if (e.sensor === userAcceleration) {
                for (i in 0..2) lastAcceleration[i] = -e.values[i] / G
                accelerationTime = e.timestamp
                return
            }
            val rot = displayRotation()
            SensorManager.getQuaternionFromVector(quaternion, e.values)
            val m = FloatArray(10)
            MotionAxes.remapQuaternion(rot, quaternion, m)
            if (abs(e.timestamp - rateTime) < 100_000_000L) {
                m[4] = MotionAxes.remapX(rot, lastRate[0], lastRate[1])
                m[5] = MotionAxes.remapY(rot, lastRate[0], lastRate[1])
                m[6] = lastRate[2]
            }
            if (abs(e.timestamp - accelerationTime) < 100_000_000L) {
                m[7] = MotionAxes.remapX(rot, lastAcceleration[0], lastAcceleration[1])
                m[8] = MotionAxes.remapY(rot, lastAcceleration[0], lastAcceleration[1])
                m[9] = lastAcceleration[2]
            }
            link.deviceMotion(e.timestamp - (SystemClock.elapsedRealtimeNanos() - System.nanoTime()), m)
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    private val orientation = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val now = if (Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 0) {
                1
            } else {
                MotionAxes.fromGravity(e.values, G, displayRotation(), held)
            }
            if (now == held) return
            held = now
            link.sensor(e.timestamp - (SystemClock.elapsedRealtimeNanos() - System.nanoTime()), ORIENTATION, now.toFloat(), 0f, 0f)
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    companion object {
        const val ACCELEROMETER = 1
        const val GYRO = 2
        const val MAGNETOMETER = 3
        const val DEVICE_MOTION = 4
        const val ORIENTATION = 5
        private const val FASTEST_US = 5000
        private const val G = SensorManager.GRAVITY_EARTH
    }
}
