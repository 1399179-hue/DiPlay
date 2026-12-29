package com.shilapi.xcertplay.media

import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Runs microphone starts and stops, and the audio mode changes that go with them, one at a time and
 * in the order they were asked for, on a thread of their own (upstream DiPlay #1471 / #1172).
 *
 * TEARDOWN runs on the AirPlay control thread; waiting inline for AudioRecord release and audio-mode
 * restore can exceed the iPhone's ~10 s timeout and drop CarPlay. One process-wide worker preserves
 * ordering across consecutive sessions without blocking control messages.
 */
internal object MicrophoneLifecycleWorker {
    private const val TAG = "xcertplay-usb"
    private const val THREAD_NAME = "carplay-mic-lifecycle"
    private const val IDLE_SECONDS = 30L

    private val onWorker = ThreadLocal<Boolean>()
    private val executor = ThreadPoolExecutor(1, 1, IDLE_SECONDS, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread(task, THREAD_NAME).apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    fun execute(task: () -> Unit) {
        executor.execute {
            onWorker.set(true)
            try {
                task()
            } catch (error: Throwable) {
                Log.w(TAG, "microphone work failed", error)
            } finally {
                onWorker.remove()
            }
        }
    }

    fun runAndWait(timeoutMillis: Long, task: () -> Unit = {}): Boolean {
        if (onWorker.get() == true) {
            task()
            return true
        }
        val done = CountDownLatch(1)
        execute {
            try {
                task()
            } finally {
                done.countDown()
            }
        }
        return try {
            done.await(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }
}
