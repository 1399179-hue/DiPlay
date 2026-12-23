package com.shilapi.xcertplay.media

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Keeps the head unit's audio clock in step with the iPhone's during music (#610).
 *
 * The iPhone sends music at its own 48 kHz and the head unit plays it at its own. A head unit whose
 * DAC plays slightly fast drains the start buffer and pauses music to refill; one that plays slow
 * lets the buffer grow until latency is audible. After each write the renderer reports how many
 * frames are queued; a slow average of that level drives a PI controller that, once a second, trims
 * the track's playback rate so the level stays at its target. The trim is bounded by [MAX_TRIM] and
 * settles at the head unit's own drift, which is a hardware constant, so the next music stream
 * starts from the trim this one learned.
 *
 * The level music holds once it plays is not the start threshold. Buffered music (#1031) is fed a
 * second ahead of real time, and realtime music over Wi-Fi comes in bursts, so playback starts
 * partway through one and the rest lands on top (#1068). With [measuresTarget] the controller first
 * watches how deep the queue actually settles and adopts that as its target.
 *
 * Ported from the DiPlay 0.2.20 build (#610), with the #814 backlog corrections (the level includes
 * the compressed packets still waiting for the decoder, and decoder congestion never teaches a
 * permanent clock correction) and the #807/#1074 burst corrections: the level is the mean over the
 * time since the last write, not the peak right after it, and audio that arrived while the track was
 * full counts from its own arrival.
 */
internal class MediaClockTrim(
    private val sampleRate: Int,
    targetFrames: Long,
    integral: Double = learnedTrim,
    private val measuresTarget: Boolean = false,
) {
    /** The level, in frames, the trim steers to. */
    var targetFrames = targetFrames
        private set

    // Clean once for both phases: a NaN or out-of-range learned trim must never reach
    // roundToInt / setPlaybackRate, whether or not this instance measures the target.
    private var integral = if (integral.isFinite()) integral.coerceIn(-MAX_TRIM, MAX_TRIM) else 0.0

    init {
        // Do not leave a bad persisted trim behind for the next stream either.
        if (!learnedTrim.isFinite() || abs(learnedTrim) > MAX_TRIM) learnedTrim = this.integral
    }

    /** A [mean] level over half a measurement, and the mean of the levels the writes in it left, [afterWrites]. */
    private class Half(val mean: Double, val afterWrites: Double)

    private class Measuring(val halfStartNs: Long? = null, val earlier: Half? = null) {
        var levelFrameNs = 0.0
        var afterWriteFrameNs = 0.0
    }

    private var level: Double? = null

    /** When the level was last sampled. */
    var lastSampleNs = 0L
        private set

    /**
     * Frames queued at the last sample. A later sample starts from this and subtracts what the
     * track drained in between, because writes arrive in bursts and the raw reading after one is
     * its peak, not the level that was actually held in between.
     */
    private var lastBuffered = 0L
    private var lastUpdateNs: Long? = null
    private var compressedBacklog = false
    private var measuring: Measuring? = if (measuresTarget) Measuring() else null
    private val startTargetFrames = targetFrames
    /** The most the renderer held when its queue was full and dropped music, or 0 before that happens. */
    private var ceilingFrames = 0L
    /**
     * The target was lowered below what the renderer held when its queue overflowed. Until the level
     * comes down to the target, the waiting packets are the overflow itself, not decoder backpressure,
     * so the integral still learns (#1177).
     */
    private var overflowRecovery = false
    /** The measurement began at play(), with the start threshold queued, not after the lag guard cut the queue. */
    private var measuringFromStart = true
    private var lastMeasured: Measured? = null

    /** What a measurement found as it ended, in frames: the target it set and the shortfall added to reach it. */
    class Measured(val targetFrames: Long, val startFrames: Long, val shortfallFrames: Long)

    /** The measurement that ended since the last call, once, for the diagnostic report; null otherwise. */
    fun takeMeasured(): Measured? = lastMeasured.also { lastMeasured = null }

    /**
     * Restarts target measurement: after play() by default, or [afterCut] when the lag guard cut
     * queued music, which lowers the level for good so it may sit below the start threshold.
     */
    fun measureAgain(afterCut: Boolean = false) {
        overflowRecovery = false
        measuringFromStart = !afterCut
        if (measuresTarget) measuring = Measuring()
    }

    /**
     * The renderer's queue was full and dropped music while [bufferedFrames] were queued, in the
     * track and waiting. The level cannot rise above that, so a target there never reads as
     * overfull (#1177). Keep the target below what the renderer holds.
     */
    fun overflowed(bufferedFrames: Long) {
        ceilingFrames = maxOf(ceilingFrames, bufferedFrames)
        val maxTarget = maxTargetFrames()
        if (targetFrames <= maxTarget) return
        level = level?.let { (targetFrames * (1.0 + it) - maxTarget) / maxTarget }
        targetFrames = maxTarget
        overflowRecovery = true
    }

    private fun maxTargetFrames(): Long =
        if (ceilingFrames <= 0L) Long.MAX_VALUE
        else maxOf((ceilingFrames * MAX_TARGET_OF_CEILING).roundToLong(), startTargetFrames)

    /** The playback rate last asked of the track, in Hz. */
    var rate = sampleRate
        private set

    /** The frames the controller holds the queue at; [measuresTarget] can change it after playback starts. */
    internal val targetFramesForTest: Long
        get() = targetFrames

    /**
     * Records the queued level while music plays.
     *
     * [compressedFrames] is the audio still sitting in the packet queue. Without it a slow decoder
     * looks like "too little audio queued" and the controller slows playback, which grows the
     * packet queue further — the 0.2.20 backlog spiral (#806) that made music pile up 4 s deep and
     * slowed the rate to its bound on every head unit.
     *
     * [headMoving] is false while the track's head has not advanced since playback began, so the
     * drain estimate is meaningless. [arrivedFrameNs] sums, over each frame that arrived since the
     * last sample, how long it has been queued.
     */
    fun sample(
        queuedFrames: Long,
        nowNs: Long,
        compressedFrames: Long = 0L,
        headMoving: Boolean = true,
        arrivedFrameNs: Double = 0.0,
    ) {
        if (targetFrames <= 0L) return
        // Decoder backpressure is not evidence that the head unit's clock runs at a different
        // rate; do not teach the *next* music stream an artificial clock correction. After an
        // overflow lowered the target, waiting packets are the overflow itself, so still learn.
        compressedBacklog = compressedFrames > targetFrames && !overflowRecovery
        val buffered = queuedFrames.coerceAtLeast(0L) +
            compressedFrames.coerceIn(0L, sampleRate.toLong() * MAX_BACKLOG_SECONDS)
        // A clock that jumps backwards is not a negative interval.
        val elapsedNs = (nowNs - lastSampleNs).coerceAtLeast(0L)
        // Samples come only after writes, and over Wi-Fi the writes come in bursts 0.4 s apart: the
        // level just after one is its peak. Average what was queued over the time since the last
        // write, while the track drained it, or a 300 ms target reads as overfull and the trim
        // plays fast (#807).
        // A write that finds the track full blocks while more audio arrives; that audio counts from
        // its arrival, or a full track reads up to 300 ms low and the trim wanders for minutes
        // (#1074).
        val meanSinceLastWrite = drainedMean(lastBuffered.toDouble(), rate * elapsedNs / 1e9) +
            if (elapsedNs > 0) arrivedFrameNs / elapsedNs else 0.0
        val measure = measuring
        if (measure != null) {
            if (!headMoving) return
            addToMeasurement(measure, nowNs, elapsedNs, meanSinceLastWrite, lastBuffered.toDouble())
        } else {
            val previous = level
            level = if (previous == null || elapsedNs > STALE_NS) error(buffered.toDouble())
            else previous + (error(meanSinceLastWrite) - previous) * (1.0 - exp(-elapsedNs.toDouble() / AVERAGE_NS))
        }
        lastBuffered = buffered
        lastSampleNs = nowNs
    }

    /**
     * Adopts the level the queue actually holds once two consecutive halves agree. Disagreement is
     * a navigation prompt or a delivered-ahead stretch, not the level music settles at.
     */
    private fun addToMeasurement(
        measure: Measuring,
        nowNs: Long,
        elapsedNs: Long,
        meanSinceLastWrite: Double,
        afterLastWrite: Double,
    ) {
        val halfStartNs = measure.halfStartNs
        if (halfStartNs == null) {
            measuring = Measuring(nowNs)
            return
        }
        measure.levelFrameNs += meanSinceLastWrite * elapsedNs
        measure.afterWriteFrameNs += afterLastWrite * elapsedNs
        if (nowNs - halfStartNs < MEASURE_HALF_NS) return
        val half = Half(
            measure.levelFrameNs / (nowNs - halfStartNs),
            measure.afterWriteFrameNs / (nowNs - halfStartNs),
        )
        val earlier = measure.earlier
        if (earlier == null || abs(half.mean - earlier.mean) > sampleRate * HALVES_AGREE_SECONDS) {
            measuring = Measuring(nowNs, half)
            return
        }
        val late = if (measuringFromStart) (startTargetFrames - earlier.afterWrites).coerceAtLeast(0.0) else 0.0
        val measured = (earlier.mean + late).roundToLong()
        targetFrames = minOf(measured, maxTargetFrames())
        if (measured > targetFrames) overflowRecovery = true
        level = error(earlier.mean)
        measuring = null
        lastMeasured = Measured(targetFrames, startTargetFrames, late.roundToLong())
    }

    /**
     * The level error the controller works on.
     *
     * Farthest the queue level may push the controller: [MAX_CONTROL_ERROR] keeps the P term within
     * ±0.75 % — more than the ~0.7 % clock seen on the Lynk 03 — so real drift still converges while
     * supply gaps ride the buffer headroom instead of saturating the trim.
     */
    private fun error(frames: Double): Double =
        ((frames - targetFrames) / targetFrames).coerceIn(-MAX_CONTROL_ERROR, MAX_CONTROL_ERROR)

    /** The mean of a level that starts at [start] and drains [drained] frames at a steady pace, stopping at 0. */
    private fun drainedMean(start: Double, drained: Double): Double = when {
        drained <= 0.0 -> start
        drained <= start -> start - drained / 2
        else -> start * start / (2 * drained)
    }

    /** The playback rate to set now, or null to keep the current one. */
    fun rateDue(nowNs: Long): Int? {
        if (measuring != null) {
            // Measuring the target: hold the learned drift so the level observed is not also being
            // moved by a changing rate.
            val learned = (sampleRate * (1.0 + integral)).roundToInt()
            if (learned == rate) return null
            rate = learned
            return learned
        }
        val error = level ?: return null
        // Without new audio the level says nothing about the clocks: keep the trim as it is.
        if (nowNs - lastSampleNs > STALE_NS) return null
        val previousUpdate = lastUpdateNs
        if (previousUpdate != null && nowNs - previousUpdate < UPDATE_NS) return null
        // A pause between updates is not drift: integrate at most one normal step over it.
        val seconds = if (previousUpdate == null) 0.0 else ((nowNs - previousUpdate) / 1e9).coerceAtMost(MAX_STEP_SECONDS)
        lastUpdateNs = nowNs
        if (error <= 0.0) overflowRecovery = false
        if (!compressedBacklog) {
            // Anti-windup: once the bound is reached the integral stops charging, so clearing a
            // transient backlog does not leave minutes of pitch error to unwind.
            val next = (integral + KI * error * seconds).coerceIn(-MAX_TRIM, MAX_TRIM)
            if (next != integral) {
                integral = next
                learnedTrim = integral
            }
        }
        val next = (sampleRate * (1.0 + (KP * error + integral).coerceIn(-MAX_TRIM, MAX_TRIM))).roundToInt()
        if (next == rate) return null
        rate = next
        return next
    }

    internal companion object {
        /**
         * At most 3 % slower or faster. 1.5 % covered the 0.76 % clock seen on #610, but the
         * Lynk 03 head unit's DAC runs ~0.7 % fast against the iPhone *and* its AudioTrack write
         * path throttles to the delivered rate, so the trim saturated at its 1.5 % bound and the
         * leftover overflow was absorbed by dropping a packet a second — an audible tick. 3 %
         * still stays well inside a musical semitone (5.9 %).
         */
        const val MAX_TRIM = 0.03
        const val KP = 0.03
        /** Farthest the queue level may push the controller; see [error]. */
        const val MAX_CONTROL_ERROR = 0.25
        /** Per second, per unit of level error. */
        const val KI = 0.001
        const val AVERAGE_NS = 5_000_000_000.0
        const val UPDATE_NS = 1_000_000_000L
        /** Longer than the 0.4 s between the iPhone's bursts over Wi-Fi: a longer silence is a pause or a stall. */
        const val STALE_NS = 1_000_000_000L
        const val MAX_STEP_SECONDS = 2.0
        const val MEASURE_HALF_NS = 1_500_000_000L
        const val HALVES_AGREE_SECONDS = 0.2
        /** A packet backlog longer than this is nonsense from a timestamp reset, not audio. */
        const val MAX_BACKLOG_SECONDS = 16L
        /** At the level that overflowed, a third above the target so the trim clears the backlog. */
        const val MAX_TARGET_OF_CEILING = 0.75

        /** The drift the last music stream settled on. Each process plays to one head unit. */
        @Volatile var learnedTrim = 0.0
    }
}

/** The text of the report line about the level the clock trim holds: numbers and fixed words only. */
object MediaClockTrimLines {
    /**
     * A measurement ended (#1177): the level the trim now steers to, the start threshold, and how
     * far below it the writes left the level, which was added to the target.
     */
    fun measured(targetFrames: Long, startFrames: Long, shortfallFrames: Long) =
        "Audio: clock trim measured targetFrames=$targetFrames startFrames=$startFrames shortfallFrames=$shortfallFrames"
}
