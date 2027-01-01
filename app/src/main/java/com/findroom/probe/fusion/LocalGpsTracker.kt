package com.findroom.probe.fusion

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.GeomagneticField
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot

/**
 * Privacy-preserving local ENU (East/North meters) GPS telemetry tracker for experiment logging.
 *
 * - Keeps the room's origin `(originLat, originLng)` STRICTLY IN RAM; never exposes or logs raw coordinates.
 * - Tracks `gps` and `network` providers separately so noisy network fixes never overwrite a fresh (< 10 s) GPS fix.
 * - Computes magnetic declination internally via `GeomagneticField` from the RAM-only origin so `aim_check`
 *   can convert `TYPE_ROTATION_VECTOR` magnetic North to True North (`northAimAz`) without exposing coordinates.
 * - Throttles log writes (moved >= 1 m or >= 5 s elapsed) while keeping the freshest fix in RAM.
 */
class LocalGpsTracker(
    private val context: Context,
    private val onSelfFixLog: (LocalFix) -> Unit,
    private val onSelfRawFix: ((RawFix) -> Unit)? = null,
) : LocationListener {
    companion object {
        const val GPS_PRIORITY_MS = 10_000L
        const val LOG_MIN_MOVE_M = 1.0
        const val LOG_MIN_INTERVAL_MS = 5_000L
    }

    /** Raw WGS84 fix kept strictly in RAM for E2E-encrypted room `state.pos`; NEVER written to local logs. */
    data class RawFix(
        val lat: Double,
        val lng: Double,
        val accM: Double,
        val fixTimeMs: Long,
        val provider: String = "gps",
    )

    data class LocalFix(
        val eastM: Double,
        val northM: Double,
        val accM: Double,
        val fixTimeMs: Long,
        val provider: String = "gps",
    )

    data class GpsRef(
        val gpsMeters: Double,
        val gpsBearingDeg: Double,
        val gpsBearingErrDeg: Double,
    )

    /** Pure-Kotlin local tangent plane projector + provider preference + log throttle for unit testing. */
    class LocalOrigin {
        companion object {
            private const val METERS_PER_DEG_LAT = 111_320.0

            fun shouldLogFix(prev: LocalFix?, next: LocalFix): Boolean {
                if (prev == null) return true
                if (prev.provider != next.provider && next.provider == "gps") return true
                if (next.fixTimeMs - prev.fixTimeMs >= LOG_MIN_INTERVAL_MS) return true
                val moved = hypot(next.eastM - prev.eastM, next.northM - prev.northM)
                return moved >= LOG_MIN_MOVE_M
            }

            fun pickBestFix(gpsFix: LocalFix?, netFix: LocalFix?, nowMs: Long): LocalFix? {
                if (gpsFix != null && nowMs - gpsFix.fixTimeMs <= GPS_PRIORITY_MS) return gpsFix
                if (gpsFix != null && netFix != null) {
                    return if (gpsFix.accM <= netFix.accM) gpsFix else netFix
                }
                return gpsFix ?: netFix
            }

            fun magneticToTrueNorth(magAzDeg: Double, declinationDeg: Double): Double =
                OrientationHistory.norm360(magAzDeg + declinationDeg)
        }

        private var originLat: Double? = null
        private var originLng: Double? = null
        private var originAltM: Double = 0.0
        private var cosLat: Double = 1.0

        @Synchronized
        fun reset() {
            originLat = null
            originLng = null
            originAltM = 0.0
            cosLat = 1.0
        }

        @Synchronized
        fun project(
            lat: Double,
            lng: Double,
            accM: Double,
            fixTimeMs: Long,
            provider: String = "gps",
            altM: Double? = null,
        ): LocalFix? {
            if (!lat.isFinite() || !lng.isFinite() || lat !in -90.0..90.0 || lng !in -180.0..180.0) return null
            if (!accM.isFinite() || accM < 0.0) return null
            val oLat = originLat ?: lat.also {
                originLat = it
                originLng = lng
                if (altM != null && altM.isFinite()) originAltM = altM
                cosLat = cos(it * PI / 180.0).coerceAtLeast(1e-4)
            }
            val oLng = originLng!!
            val northM = (lat - oLat) * METERS_PER_DEG_LAT
            val eastM = (lng - oLng) * METERS_PER_DEG_LAT * cosLat
            return LocalFix(eastM = eastM, northM = northM, accM = accM, fixTimeMs = fixTimeMs, provider = provider)
        }

        /** Compute magnetic declination (deg, +East) strictly from RAM-only origin without exposing lat/lng. */
        @Synchronized
        fun declinationDeg(timeMs: Long = System.currentTimeMillis()): Double? {
            val lat = originLat ?: return null
            val lng = originLng ?: return null
            return GeomagneticField(lat.toFloat(), lng.toFloat(), originAltM.toFloat(), timeMs).declination.toDouble()
        }

        fun computeReference(self: LocalFix, peer: LocalFix): GpsRef {
            val de = peer.eastM - self.eastM
            val dn = peer.northM - self.northM
            val dist = hypot(de, dn)
            val bearing = OrientationHistory.norm360(atan2(de, dn) * 180.0 / PI)
            val combinedAcc = hypot(self.accM, peer.accM)
            val errDeg = if (dist > 0.5) atan2(combinedAcc, dist) * 180.0 / PI else 180.0
            return GpsRef(gpsMeters = dist, gpsBearingDeg = bearing, gpsBearingErrDeg = errDeg)
        }
    }

    private val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    val origin = LocalOrigin()
    @Volatile private var lastGpsFix: LocalFix? = null
    @Volatile private var lastNetFix: LocalFix? = null
    @Volatile private var lastRawGpsFix: RawFix? = null
    @Volatile private var lastRawNetFix: RawFix? = null
    @Volatile private var lastLoggedSelfFix: LocalFix? = null
    private var started = false

    fun hasPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun resetOrigin() {
        origin.reset()
        lastGpsFix = null
        lastNetFix = null
        lastRawGpsFix = null
        lastRawNetFix = null
        lastLoggedSelfFix = null
    }

    fun bestSelfFix(nowMs: Long = System.currentTimeMillis()): LocalFix? =
        LocalOrigin.pickBestFix(lastGpsFix, lastNetFix, nowMs)

    fun bestRawFix(nowMs: Long = System.currentTimeMillis()): RawFix? {
        val gps = lastRawGpsFix
        val net = lastRawNetFix
        if (gps != null && nowMs - gps.fixTimeMs <= GPS_PRIORITY_MS) return gps
        if (gps != null && net != null) return if (gps.accM <= net.accM) gps else net
        return gps ?: net
    }

    fun declinationDeg(timeMs: Long = System.currentTimeMillis()): Double? =
        origin.declinationDeg(timeMs)

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (started) return true
        if (!hasPermission()) return false
        val mgr = lm ?: return false
        var any = false
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            val enabled = runCatching { mgr.isProviderEnabled(provider) }.getOrDefault(false)
            if (!enabled) continue
            runCatching {
                mgr.requestLocationUpdates(provider, 1000L, 0.0f, this, Looper.getMainLooper())
                any = true
            }
        }
        started = any
        return any
    }

    fun stop() {
        if (!started) return
        started = false
        lastRawGpsFix = null
        lastRawNetFix = null
        runCatching { lm?.removeUpdates(this) }
    }

    fun projectPeer(lat: Double, lng: Double, accM: Double, fixTimeMs: Long): LocalFix? =
        origin.project(lat, lng, accM, fixTimeMs, provider = "web")

    override fun onLocationChanged(location: Location) {
        val acc = if (location.hasAccuracy()) location.accuracy.toDouble() else 50.0
        val fixTime = if (location.time > 0L) location.time else System.currentTimeMillis()
        val prov = if (location.provider == LocationManager.GPS_PROVIDER) "gps" else "network"
        val alt = if (location.hasAltitude()) location.altitude else null
        val local = origin.project(location.latitude, location.longitude, acc, fixTime, provider = prov, altM = alt) ?: return
        val raw = RawFix(location.latitude, location.longitude, acc, fixTime, prov)
        if (prov == "gps") {
            lastGpsFix = local
            lastRawGpsFix = raw
        } else {
            lastNetFix = local
            lastRawNetFix = raw
        }
        bestRawFix(System.currentTimeMillis())?.let { onSelfRawFix?.invoke(it) }

        if (LocalOrigin.shouldLogFix(lastLoggedSelfFix, local)) {
            lastLoggedSelfFix = local
            onSelfFixLog(local)
        }
    }

    @Deprecated("Required on older Android API levels")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    override fun onProviderEnabled(provider: String) = Unit
    override fun onProviderDisabled(provider: String) = Unit
}
