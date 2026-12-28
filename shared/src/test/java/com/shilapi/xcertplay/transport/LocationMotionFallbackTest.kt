package com.shilapi.xcertplay.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationMotionFallbackTest {
    @Test
    fun derivesSpeedAndBearingWhenFixOmitsThemWhileMoving() {
        val fallback = LocationMotionFallback()
        val first = fallback.resolve(
            latitudeDegrees = 31.23000,
            longitudeDegrees = 121.47000,
            elapsedMillis = 1_000L,
            reportedSpeedMetersPerSecond = null,
            reportedBearingDegrees = null,
        )
        assertNull(first.speedMetersPerSecond)
        assertNull(first.bearingDegrees)

        // Move ~11.1 meters north in 1 second (~40 km/h)
        val second = fallback.resolve(
            latitudeDegrees = 31.23010,
            longitudeDegrees = 121.47000,
            elapsedMillis = 2_000L,
            reportedSpeedMetersPerSecond = null,
            reportedBearingDegrees = null,
        )
        assertNotNull(second.speedMetersPerSecond)
        assertTrue(second.speedMetersPerSecond!! in 10.0..12.5)
        assertNotNull(second.bearingDegrees)
        assertTrue(second.bearingDegrees!! < 5.0 || second.bearingDegrees!! > 355.0)
    }

    @Test
    fun prefersReportedPositiveSpeedAndWheelSpeedOverDerivedEstimate() {
        val fallback = LocationMotionFallback()
        fallback.resolve(31.23000, 121.47000, 1_000L, null, null)

        val wheel = fallback.resolve(31.23010, 121.47000, 2_000L, 0.0, null, externalWheelSpeedMetersPerSecond = 14.0)
        assertEquals(14.0, wheel.speedMetersPerSecond!!, 1e-6)

        val gps = fallback.resolve(31.23020, 121.47000, 3_000L, 18.5, 90.0, externalWheelSpeedMetersPerSecond = 14.0)
        assertEquals(18.5, gps.speedMetersPerSecond!!, 1e-6)
        assertEquals(90.0, gps.bearingDegrees!!, 1e-6)
    }

    @Test
    fun ignoresTinyGpsJitterWhenStationary() {
        val fallback = LocationMotionFallback()
        fallback.resolve(31.230000, 121.470000, 1_000L, null, null)
        val jitter = fallback.resolve(31.230004, 121.470000, 2_000L, null, null)
        assertEquals(0.0, jitter.speedMetersPerSecond!!, 1e-6)
        assertNull(jitter.bearingDegrees)
    }
}
