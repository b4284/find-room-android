package com.findroom.probe.fusion

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * 100 Hz drift-free phone orientation tracker using `TYPE_GAME_ROTATION_VECTOR` (no magnetic distortion indoors)
 * for acoustic direction finding, PLUS a lightweight `TYPE_ROTATION_VECTOR` magnetic-North reader so
 * `aim_check` can record a True-North azimuth (`northAimAz`) comparable with `gpsBearing`.
 */
class OrientationHistory(context: Context) : SensorEventListener {
    data class Pose(
        val nanoTime: Long,
        /** Unit vector pointing from Ch1 (bottom mic) toward Ch0 (top/back mic) in local world frame (E', N', Up). */
        val micX: Double,
        val micY: Double,
        val micZ: Double,
        /** Horizontal azimuth (deg, 0..360, CW from +Y_world) of the phone's viewing forward (+Y_dev - Z_dev). */
        val forwardAzimuthDeg: Double,
        /** Horizontal projection length of dual-mic axis (1.0 = flat/horizontal, 0.0 = straight vertical). */
        val horizAperture: Double,
    )

    data class MagneticHeading(
        val magneticAzimuthDeg: Double,
        /** SensorManager accuracy: 0=UNRELIABLE, 1=LOW, 2=MEDIUM, 3=HIGH. */
        val accuracy: Int,
        val nanoTime: Long,
    )

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gameRot = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val magRot = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private val lock = Any()
    private val history = ArrayDeque<Pose>(1500)
    @Volatile var latest: Pose? = null
        private set
    @Volatile var latestMagnetic: MagneticHeading? = null
        private set
    @Volatile private var lastMagAccuracy: Int = SensorManager.SENSOR_STATUS_UNRELIABLE

    fun start(): Boolean {
        val sensor = gameRot ?: return false
        val ok = sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        if (magRot != null && magRot !== sensor) {
            sm.registerListener(this, magRot, SensorManager.SENSOR_DELAY_UI)
        }
        return ok
    }

    fun stop() {
        sm.unregisterListener(this)
    }

    /** Look up the closest pose recorded at or just before [targetNano] (System.nanoTime() clock). */
    fun poseAt(targetNano: Long): Pose? {
        synchronized(lock) {
            if (history.isEmpty()) return latest
            var best = history.last()
            var bestDiff = kotlin.math.abs(best.nanoTime - targetNano)
            for (i in history.lastIndex downTo 0) {
                val p = history[i]
                val diff = kotlin.math.abs(p.nanoTime - targetNano)
                if (diff < bestDiff) {
                    best = p
                    bestDiff = diff
                } else if (p.nanoTime < targetNano) {
                    break
                }
            }
            return best
        }
    }

    /** How many degrees the viewing forward azimuth changed over the last [windowMs] ms. */
    fun turnedDeg(windowMs: Long): Double {
        val cur = latest ?: return 0.0
        val past = poseAt(cur.nanoTime - windowMs * 1_000_000L) ?: return 0.0
        return kotlin.math.abs(norm180(cur.forwardAzimuthDeg - past.forwardAzimuthDeg))
    }

    override fun onSensorChanged(event: SensorEvent) {
        val now = System.nanoTime()
        val r = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(r, event.values)

        // Viewing forward: horizontal sum of +Y_dev (top edge) and -Z_dev (camera back), matching geo.js
        val fx = (r[1] - r[2]).toDouble()
        val fy = (r[4] - r[5]).toDouble()
        val fwd = norm360(atan2(fx, fy) * 180.0 / PI)

        if (event.sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
            val acc = if (event.accuracy >= 0) event.accuracy else lastMagAccuracy
            latestMagnetic = MagneticHeading(magneticAzimuthDeg = fwd, accuracy = acc, nanoTime = now)
            if (gameRot?.type != Sensor.TYPE_ROTATION_VECTOR) return
        }

        // Device +Y (bottom mic Ch1 -> top/back mic Ch0) in local world (E', N', Up)
        val mx = r[1].toDouble()
        val my = r[4].toDouble()
        val mz = r[7].toDouble()

        val pose = Pose(
            nanoTime = now,
            micX = mx,
            micY = my,
            micZ = mz,
            forwardAzimuthDeg = fwd,
            horizAperture = hypot(mx, my),
        )
        latest = pose
        synchronized(lock) {
            history.addLast(pose)
            val cutoff = now - 12_000_000_000L
            while (history.size > 1 && history.first().nanoTime < cutoff) {
                history.removeFirst()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (sensor?.type == Sensor.TYPE_ROTATION_VECTOR) {
            lastMagAccuracy = accuracy
        }
    }

    companion object {
        fun norm360(deg: Double): Double = ((deg % 360.0) + 360.0) % 360.0
        fun norm180(deg: Double): Double = norm360(deg + 180.0) - 180.0
    }
}
