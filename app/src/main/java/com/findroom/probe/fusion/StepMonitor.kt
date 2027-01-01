package com.findroom.probe.fusion

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Permission-free walking step detector using the hardware accelerometer, ported directly from
 * find-room web's proven `StepFilter` in `public/sensors.js` (~60 Hz cadence) with in-place turn rejection.
 */
class StepMonitor(
    context: Context,
    private val orientation: OrientationHistory,
    private val onWalkStep: () -> Unit,
) : SensorEventListener {
    companion object {
        private const val SAMPLE_GAP_MS = 16L // ~60 Hz cadence matching web devicemotion
        private const val STEP_GAP_MS = 320L
        private const val STEP_UP = 1.25
        private const val STEP_DOWN = -0.50
        private const val TURN_WINDOW_MS = 500L
        private const val TURN_LIMIT_DEG = 25.0
    }

    /** Pure-Kotlin step filter matching `StepFilter` in `public/sensors.js` for unit testing. */
    class Filter {
        private var level: Double? = null
        private var smooth: Double = 0.0
        private var ready: Boolean = true
        private var lastStepMs: Long = Long.MIN_VALUE / 2

        fun reset() {
            level = null
            smooth = 0.0
            ready = true
            lastStepMs = Long.MIN_VALUE / 2
        }

        fun push(accelMagMps2: Double, nowMs: Long): Boolean {
            val prev = level ?: accelMagMps2.also { level = it }
            val nextLevel = prev + 0.02 * (accelMagMps2 - prev)
            level = nextLevel
            smooth += 0.3 * (accelMagMps2 - nextLevel - smooth)
            if (smooth < STEP_DOWN) ready = true
            if (!ready || smooth < STEP_UP || nowMs - lastStepMs < STEP_GAP_MS) return false
            ready = false
            lastStepMs = nowMs
            return true
        }
    }

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val filter = Filter()
    private var lastSampleMs = 0L

    fun start(): Boolean {
        val sensor = accel ?: return false
        filter.reset()
        lastSampleMs = 0L
        return sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
    }

    fun stop() {
        sm.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastSampleMs < SAMPLE_GAP_MS) return
        lastSampleMs = nowMs

        val ax = event.values[0].toDouble()
        val ay = event.values[1].toDouble()
        val az = event.values[2].toDouble()
        val mag = sqrt(ax * ax + ay * ay + az * az)
        if (!filter.push(mag, nowMs)) return

        // Ignore shifting weight while spinning in place; only count real walking steps
        if (abs(orientation.turnedDeg(TURN_WINDOW_MS)) > TURN_LIMIT_DEG) return
        onWalkStep()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
