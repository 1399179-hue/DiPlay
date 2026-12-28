package com.shilapi.xcertplay.transport

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure JVM helper that supplies ground speed and bearing when an Android head unit's GNSS/fused
 * fix delivers accurate coordinates without `hasSpeed()` / `hasBearing()` (or leaves speed stuck
 * at 0 while the vehicle is clearly moving).
 */
class LocationMotionFallback {
    private data class Anchor(val lat: Double, val lon: Double, val elapsedMillis: Long)

    private var anchor: Anchor? = null

    data class Result(val speedMetersPerSecond: Double?, val bearingDegrees: Double?)

    @Synchronized
    fun resolve(
        latitudeDegrees: Double,
        longitudeDegrees: Double,
        elapsedMillis: Long,
        reportedSpeedMetersPerSecond: Double?,
        reportedBearingDegrees: Double?,
        externalWheelSpeedMetersPerSecond: Double? = null,
    ): Result {
        val reportedSpeed = reportedSpeedMetersPerSecond?.takeIf { it.isFinite() && it in 0.0..MAX_SPEED_MPS }
        val wheelSpeed = externalWheelSpeedMetersPerSecond?.takeIf { it.isFinite() && it in 0.0..MAX_SPEED_MPS }
        val reportedBearing = reportedBearingDegrees?.takeIf { it.isFinite() }?.let(::normalizeBearing)

        val previous = anchor
        var derivedSpeed: Double? = null
        var derivedBearing: Double? = null

        if (previous != null) {
            val dtMs = elapsedMillis - previous.elapsedMillis
            if (dtMs in MIN_DT_MILLIS..MAX_DT_MILLIS) {
                val distMeters = haversineMeters(previous.lat, previous.lon, latitudeDegrees, longitudeDegrees)
                val dtSec = dtMs / 1000.0
                if (distMeters >= MIN_DISPLACEMENT_SPEED_METERS) {
                    val candidate = distMeters / dtSec
                    if (candidate in MIN_MOVING_SPEED_MPS..MAX_SPEED_MPS) {
                        derivedSpeed = candidate
                    }
                } else {
                    derivedSpeed = 0.0
                }
                if (distMeters >= MIN_DISPLACEMENT_BEARING_METERS) {
                    derivedBearing = initialBearingDegrees(previous.lat, previous.lon, latitudeDegrees, longitudeDegrees)
                }
            }
            // Advance anchor when enough time or distance elapsed so slow driving accumulates cleanly.
            if (dtMs >= MIN_DT_MILLIS || dtMs < 0L) {
                anchor = Anchor(latitudeDegrees, longitudeDegrees, elapsedMillis)
            }
        } else {
            anchor = Anchor(latitudeDegrees, longitudeDegrees, elapsedMillis)
        }

        val speed = when {
            reportedSpeed != null && reportedSpeed > ZERO_SPEED_EPSILON_MPS -> reportedSpeed
            wheelSpeed != null -> wheelSpeed
            derivedSpeed != null -> derivedSpeed
            else -> reportedSpeed
        }
        val bearing = reportedBearing ?: derivedBearing
        return Result(speedMetersPerSecond = speed, bearingDegrees = bearing)
    }

    @Synchronized
    fun reset() {
        anchor = null
    }

    companion object {
        private const val EARTH_RADIUS_METERS = 6_371_000.0
        private const val MIN_DT_MILLIS = 250L
        private const val MAX_DT_MILLIS = 10_000L
        private const val MIN_DISPLACEMENT_SPEED_METERS = 1.5
        private const val MIN_DISPLACEMENT_BEARING_METERS = 2.0
        private const val MIN_MOVING_SPEED_MPS = 0.3
        private const val ZERO_SPEED_EPSILON_MPS = 0.2
        private const val MAX_SPEED_MPS = 95.0

        internal fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val phi1 = Math.toRadians(lat1)
            val phi2 = Math.toRadians(lat2)
            val dPhi = Math.toRadians(lat2 - lat1)
            val dLambda = Math.toRadians(lon2 - lon1)
            val a = sin(dPhi / 2.0) * sin(dPhi / 2.0) +
                cos(phi1) * cos(phi2) * sin(dLambda / 2.0) * sin(dLambda / 2.0)
            return 2.0 * EARTH_RADIUS_METERS * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
        }

        internal fun initialBearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val phi1 = Math.toRadians(lat1)
            val phi2 = Math.toRadians(lat2)
            val dLambda = Math.toRadians(lon2 - lon1)
            val y = sin(dLambda) * cos(phi2)
            val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLambda)
            return normalizeBearing(Math.toDegrees(atan2(y, x)))
        }

        private fun normalizeBearing(degrees: Double): Double {
            val mod = degrees % 360.0
            return if (mod < 0.0) mod + 360.0 else mod
        }
    }
}
