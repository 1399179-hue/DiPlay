package com.shilapi.xcertplay

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.transport.Iap2LocationProvider
import com.shilapi.xcertplay.transport.VehicleGear
import com.shilapi.xcertplay.transport.VehicleSpeedReading
import com.shilapi.xcertplay.transport.VehicleSpeedSample
import com.shilapi.xcertplay.transport.VehicleSpeedSource
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Wheel speed and gear from the ECARX car SDK (`ISensor`), for the iPhone's dead reckoning. The SDK is
 * in the head unit's boot classpath, so it is reached by reflection; an ordinary app reads these
 * sensors with no extra permission (Geely Monjaro, ECARX KX11, Android 9).
 *
 * The speed is polled rather than subscribed to: a listener only fires on a change, so a standing car
 * would send nothing, and the iPhone should hear 0 m/s at a red light. Its raw value is taken as m/s:
 * the Monjaro tweak app MConfig+ shows raw x 3.72 as the cluster's km/h, and clusters read about 3 %
 * over the true speed.
 */
internal object EcarxWheelSpeed : VehicleSpeedSource {
    private const val TAG = "DiPlay-EcarxSpeed"
    private const val CAR = "com.ecarx.xui.adaptapi.car.Car"
    private const val ICAR = "com.ecarx.xui.adaptapi.car.ICar"
    private const val SENSOR = "com.ecarx.xui.adaptapi.car.sensor.ISensor"
    private const val SENSOR_TYPE_CAR_SPEED = 1048832
    private const val SENSOR_TYPE_CAR_SPEED_FROM_IPK = 1055232
    private const val SENSOR_TYPE_GEAR = 2097664
    private const val GEAR_PARK = 2097712
    private const val GEAR_REVERSE = 2097728
    private const val GEAR_NEUTRAL = 2097680
    private const val GEAR_DRIVE = 2097696
    private val GEAR_FORWARD = 2097665..2097674 // GEAR_FIRST..GEAR_TENTH, manual mode
    private const val MAX_METERS_PER_SECOND = 90.0
    private const val READ_MILLIS = 250L
    private const val GEAR_EVERY_READS = 4
    private const val MAX_SAMPLES = 40
    private const val RETRY_MILLIS = 5_000L

    @Volatile private var context: Context? = null
    @Volatile private var sensor: Any? = null
    /** Guards the lookup of the sensor manager and the count of failed calls through it. */
    private val sensorLock = Any()
    @Volatile private var speedSupported = false
    @Volatile private var ipkSpeedSupported = false
    @Volatile private var permissionDenied = false
    @Volatile private var speedDeniedAt: Long? = null
    @Volatile private var latestSpeedMps: Double? = null
    @Volatile private var latestSpeedAtMs: Long = 0L
    private var speedStatusLogged: String? = null // poll thread
    private var lastAttemptAt = 0L // guarded by sensorLock
    private var lastSuccessAt = 0L // guarded by sensorLock: a lookup or a call that answered
    private var failures = 0 // guarded by sensorLock: calls in a row that threw
    private var executor: ScheduledExecutorService? = null
    private val samples = ArrayList<VehicleSpeedSample>()
    private var gear: VehicleGear? = null
    private var lastGearEvent: Int? = null
    private var lastSpeedRaw: Float? = null
    private var lastLookupError: String? = null
    private var reads = 0
    private var firstSampleLogged = false
    private var failureLogged = false

    /**
     * No position for the iPhone: the Monjaro's head unit has no GPS receiver, and an Android network
     * fix would only mislead it. With this, only `$PASCD` is sent, beside the iPhone's own GPS.
     */
    object NoPosition : Iap2LocationProvider {
        override fun start(): Boolean = false

        override fun stop() = Unit

        override fun latestNmea(): String? = null
    }

    /** Whether the ECARX car SDK is on this head unit. */
    fun present(): Boolean = runCatching { Class.forName(CAR); Class.forName(SENSOR) }.isSuccess

    /**
     * Whether ECARX sensor access is both present and permitted for this APK signature.
     * Head units such as DesaySV CS11_A4 expose ECARX classes in the boot classpath yet reject
     * `Car.create()` with `SecurityException`; probing once keeps CarPlay from advertising
     * `$PASCD` (component 20) that can never arrive.
     */
    fun accessible(appContext: Context): Boolean {
        attach(appContext)
        if (permissionDenied) return false
        if (sensor != null) return true
        if (!present()) return false
        return sensor() != null && !permissionDenied
    }

    fun attach(appContext: Context) = apply { context = appContext.applicationContext }

    @Synchronized
    override fun start() {
        if (permissionDenied) {
            Log.i(TAG, "wheel speed skipped: ECARX sensor permission denied")
            return
        }
        if (executor != null) return
        samples.clear()
        gear = null
        reads = 0
        firstSampleLogged = false
        speedDeniedAt = null // a new session asks again at once
        executor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "diplay-ecarx-speed").apply { isDaemon = true }
        }.also { it.scheduleWithFixedDelay(::poll, 0, READ_MILLIS, TimeUnit.MILLISECONDS) }
        Log.i(TAG, "wheel speed started")
    }

    override fun stop() {
        val running = synchronized(this) { executor.also { executor = null } } ?: return
        running.shutdown()
        Log.i(TAG, "wheel speed stopped")
    }

    @Synchronized
    override fun drain(): VehicleSpeedReading? {
        val current = gear ?: return null
        if (samples.isEmpty()) return null
        return VehicleSpeedReading(current, samples.toList()).also { samples.clear() }
    }

    /**
     * Latest genuine ECARX speed in m/s even if gear was unavailable for `$PASCD`,
     * so `$GPRMC` can still carry real wheel speed when GNSS omits `hasSpeed()`.
     */
    fun latestSpeedMetersPerSecond(maxAgeMillis: Long = 2_000L): Double? {
        val value = latestSpeedMps ?: return null
        val at = latestSpeedAtMs
        return value.takeIf { at > 0L && SystemClock.elapsedRealtime() - at in 0L..maxAgeMillis }
    }

    @Synchronized
    override fun status(): String {
        val lookup = if (sensor != null) "ok" else lastLookupError ?: "unready"
        val speedState = speedStatusLogged ?: "unasked"
        val gearState = gear?.letter?.toString() ?: "none(raw=$lastGearEvent)"
        val speedValue = lastSpeedRaw?.let { String.format(java.util.Locale.US, "%.2f", it) } ?: "none"
        return "sensor=$lookup speedStatus=$speedState gear=$gearState rawSpeed=$speedValue"
    }

    internal fun gear(event: Int): VehicleGear? = when (event) {
        GEAR_PARK -> VehicleGear.PARK
        GEAR_REVERSE -> VehicleGear.REVERSE
        GEAR_NEUTRAL -> VehicleGear.NEUTRAL
        GEAR_DRIVE, in GEAR_FORWARD -> VehicleGear.DRIVE
        else -> null
    }

    private fun statusSupported(status: String?): Boolean = status != null && status != "notavailable" && status != "error"

    internal fun metersPerSecond(raw: Float): Double? =
        raw.toDouble().takeIf { it.isFinite() && it in 0.0..MAX_METERS_PER_SECOND }

    private fun poll() {
        val sensor = sensor() ?: run {
            if (permissionDenied) stop()
            return
        }
        if (reads++ % GEAR_EVERY_READS == 0) {
            val event = runCatching { call(sensor, "getSensorEvent", SENSOR_TYPE_GEAR) as Int }.getOrNull()
            val next = event?.let(::gear)
            val changed = synchronized(this) {
                lastGearEvent = event
                (gear != next).also { gear = next }
            }
            if (changed) Log.i(TAG, "gear $next (event $event)")
        }
        // The gear read may have dropped this manager: the new one is asked, not this one.
        if (this.sensor !== sensor) return
        val before = SystemClock.elapsedRealtime()
        val rawSpeed = readCarSpeedMetersPerSecond(sensor) ?: return
        val speed = metersPerSecond(rawSpeed) ?: return
        val nowMs = (before + SystemClock.elapsedRealtime()) / 2
        latestSpeedMps = speed
        latestSpeedAtMs = nowMs
        val sample = VehicleSpeedSample(nowMs, speed)
        synchronized(this) {
            lastSpeedRaw = rawSpeed
            if (samples.size == MAX_SAMPLES) samples.removeAt(0)
            samples += sample
        }
        if (!firstSampleLogged) {
            firstSampleLogged = true
            Log.i(TAG, "first wheel speed raw $rawSpeed = ${"%.1f".format(speed * 3.6)} km/h")
        }
    }

    private fun readCarSpeedMetersPerSecond(manager: Any): Float? {
        if (askSpeedSupported(manager)) {
            val raw = runCatching {
                (call(manager, "getSensorLatestValue", SENSOR_TYPE_CAR_SPEED) as? Number)?.toFloat()
            }.getOrNull()
            if (raw != null && raw.isFinite() && raw in 0f..MAX_METERS_PER_SECOND.toFloat()) {
                return raw
            }
        }
        if (askIpkSpeedSupported(manager)) {
            val kmh = runCatching {
                (call(manager, "getSensorLatestValue", SENSOR_TYPE_CAR_SPEED_FROM_IPK) as? Number)?.toFloat()
            }.getOrNull()
            if (kmh != null && kmh.isFinite() && kmh in 0f..320f) {
                return kmh / 3.6f
            }
        }
        return null
    }

    private fun askIpkSpeedSupported(manager: Any): Boolean {
        if (ipkSpeedSupported) return true
        val status = runCatching { call(manager, "isSensorSupported", SENSOR_TYPE_CAR_SPEED_FROM_IPK)?.toString() }
            .getOrElse { return false }
        val supported = statusSupported(status)
        if (supported) {
            ipkSpeedSupported = true
            Log.i(TAG, "ECARX IPK speed sensor $status")
        }
        return supported
    }

    /**
     * The ECARX sensor manager. The ECARX framework can come up after DiPlay at boot, so a failed
     * lookup is retried, but at most every few seconds: each try goes through `Car.create`.
     */
    private fun sensor(): Any? = synchronized(sensorLock) { findSensor() }

    private fun findSensor(): Any? {
        if (permissionDenied) return null
        sensor?.let { return it }
        val app = context ?: return null
        val now = SystemClock.elapsedRealtime()
        if (lastAttemptAt != 0L && now - lastAttemptAt < RETRY_MILLIS) return null
        lastAttemptAt = now
        return runCatching {
            val car = Class.forName(CAR).getMethod("create", Context::class.java).invoke(null, app)
            // Through the public interface: the implementing class may not be accessible to reflection.
            Class.forName(ICAR).getMethod("getSensorManager").invoke(car)!!
        }.onSuccess {
            sensor = it
            lastSuccessAt = now
            failures = 0
            synchronized(this) { lastLookupError = null }
        }.onFailure { error ->
            synchronized(this) { lastLookupError = (error.cause ?: error).javaClass.simpleName }
            if (isEcarxPermissionFailure(error)) {
                permissionDenied = true
                Log.w(TAG, "ECARX sensors denied by platform signature; disabling wheel speed")
            } else if (!failureLogged) {
                Log.w(TAG, "ECARX sensors unavailable, retrying", error)
            }
            failureLogged = true
        }.getOrNull()
    }

    /**
     * Whether the speed sensor is supported. A yes holds until the sensor manager is looked up again; a
     * no is asked again after a while: the framework may answer no while it is still coming up at boot. An
     * unsupported sensor may read 0, and a false 0 would tell the iPhone the car stands while its GPS
     * sees it moving. The gear does not depend on it.
     */
    private fun askSpeedSupported(manager: Any): Boolean {
        if (speedSupported) return true
        val now = SystemClock.elapsedRealtime()
        if (ecarxStillDenied(speedDeniedAt, now)) return false
        // A failed call is asked again at the next read; only an answer is kept.
        val status = runCatching { call(manager, "isSensorSupported", SENSOR_TYPE_CAR_SPEED)?.toString() }
            .getOrElse { return false }
        val supported = statusSupported(status)
        // Logged when the answer changes, not every time a no is asked again.
        if (status != speedStatusLogged) {
            speedStatusLogged = status
            Log.i(TAG, "ECARX speed sensor $status")
        }
        if (supported) speedSupported = true else speedDeniedAt = now
        return supported
    }

    private fun call(sensor: Any, method: String, type: Int): Any? = try {
        Class.forName(SENSOR).getMethod(method, Int::class.javaPrimitiveType).invoke(sensor, type)
            .also {
                synchronized(sensorLock) {
                    if (this.sensor === sensor) {
                        failures = 0
                        lastSuccessAt = SystemClock.elapsedRealtime()
                    }
                }
            }
    } catch (failure: Exception) {
        failed(sensor, method, failure)
        throw failure
    }

    /**
     * The sensor manager is a proxy to the ECARX car service. When that service restarts, every call
     * through the old proxy throws for good; without a new lookup the speed and the gear would stay
     * empty until DiPlay restarts. Only a manager through which nothing has answered for a while is
     * dropped: one sensor that keeps throwing while another answers is no restart.
     */
    private fun failed(used: Any, method: String, failure: Exception) = synchronized(sensorLock) {
        if (sensor !== used) return@synchronized
        if (isEcarxPermissionFailure(failure)) {
            permissionDenied = true
            sensor = null
            speedSupported = false
            ipkSpeedSupported = false
            latestSpeedMps = null
            latestSpeedAtMs = 0L
            Log.w(TAG, "ECARX sensor call $method denied by platform signature; disabling wheel speed")
            synchronized(this) {
                lastLookupError = "SecurityException"
                gear = null
                samples.clear()
            }
            return@synchronized
        }
        failures++
        if (!ecarxReconnectDue(failures, SystemClock.elapsedRealtime() - lastSuccessAt)) return@synchronized
        Log.w(TAG, "ECARX sensor calls keep failing ($method: ${failure.cause ?: failure}); looking the sensor manager up again")
        sensor = null
        failures = 0
        lastAttemptAt = 0L
        failureLogged = false
        speedStatusLogged = null // the new manager's answer is logged
        // The new manager is asked again, and nothing read through the old one is sent with its readings.
        speedSupported = false
        ipkSpeedSupported = false
        speedDeniedAt = null
        latestSpeedMps = null
        latestSpeedAtMs = 0L
        synchronized(this) {
            gear = null
            samples.clear()
        }
    }
}

/**
 * The framework may answer "no" while it is still coming up, so a no is asked again after this. Asking
 * is one call through a manager already held, and each answer keeps the manager from being looked up again.
 */
private const val ECARX_ASK_AGAIN_MILLIS = 5_000L
/** Calls in a row that throw before the sensor manager is looked up again. */
private const val ECARX_FAILURES_BEFORE_RECONNECT = 3
/** How long nothing must have answered through a sensor manager before it is looked up again. */
private const val ECARX_RECONNECT_MIN_MILLIS = 30_000L

/** Whether a sensor that answered no at [deniedAt] is still taken as unsupported at [now]. */
internal fun ecarxStillDenied(deniedAt: Long?, now: Long): Boolean =
    deniedAt != null && now - deniedAt < ECARX_ASK_AGAIN_MILLIS

/**
 * Whether [failures] calls in a row that threw, through a manager that last answered (or was found)
 * [sinceAnswerMillis] ago, call for a new lookup.
 */
internal fun ecarxReconnectDue(failures: Int, sinceAnswerMillis: Long): Boolean =
    failures >= ECARX_FAILURES_BEFORE_RECONNECT && sinceAnswerMillis >= ECARX_RECONNECT_MIN_MILLIS

/** True when [error] or its causal chain indicates a permanent platform signature/permission rejection. */
internal fun isEcarxPermissionFailure(error: Throwable): Boolean {
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth++ < 8) {
        if (current is SecurityException) return true
        current = current.cause
    }
    return false
}
