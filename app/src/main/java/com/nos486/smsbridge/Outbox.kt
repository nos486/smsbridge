package com.nos486.smsbridge

import android.content.Context
import android.util.Log
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/**
 * Sends everything in the outbox. One drain runs at a time per process, whether it was started by
 * a new SMS, the foreground service, or WorkManager.
 *
 * Happy path (the service keeps the process alive): a new SMS is stored and [kick] sends it
 * straight away on a background thread — no WorkManager job per message, which at tens of
 * thousands of SMS a day would flood WorkManager's own database and JobScheduler.
 * WorkManager is only used as a fallback when a send fails or the process might die.
 */
object Outbox {
    private const val TAG = "Outbox"
    private const val BATCH = 40
    /** Parallel HTTP requests. Keeps up with bursts without hammering the server. */
    private const val PARALLEL = 4
    private const val MIN_BACKOFF_MS = 15_000L
    private const val MAX_BACKOFF_MS = 5 * 60_000L

    enum class Result { DONE, RETRY, STOPPED, BUSY }

    private val lock = ReentrantLock()
    private val dirty = AtomicBoolean(false)
    private val kicker = Executors.newSingleThreadExecutor { r -> Thread(r, "outbox-kick") }
    private val senders = Executors.newFixedThreadPool(PARALLEL) { r -> Thread(r, "outbox-send") }

    @Volatile private var failures = 0
    @Volatile private var backoffUntil = 0L
    @Volatile private var lastLoggedError = ""

    /** Delay before the next automatic attempt after a failure (0 when healthy). */
    val currentBackoffMs: Long
        get() = (backoffUntil - System.currentTimeMillis()).coerceAtLeast(0)

    /**
     * Ask for a drain on a background thread. While the server is failing, automatic kicks are
     * skipped until the backoff expires; [force] (reconnect, manual retry, settings saved) ignores it.
     */
    fun kick(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        dirty.set(true)
        if (force) resetBackoff()
        kicker.execute {
            if (!force && currentBackoffMs > 0) {
                Scheduler.ensureFlush(app, currentBackoffMs)
                return@execute
            }
            if (drain(app) == Result.RETRY) Scheduler.ensureFlush(app, currentBackoffMs)
        }
    }

    fun resetBackoff() {
        failures = 0
        backoffUntil = 0
    }

    /** Synchronous drain. Returns [Result.BUSY] if another thread is already draining (it will pick up new rows). */
    fun drain(context: Context, isStopped: () -> Boolean = { false }): Result {
        dirty.set(true)
        var result = Result.DONE
        while (dirty.get()) {
            if (!lock.tryLock()) return Result.BUSY
            try {
                dirty.set(false)
                result = drainLocked(context.applicationContext, isStopped)
                if (result != Result.DONE) return result
            } finally {
                lock.unlock()
            }
        }
        return result
    }

    private fun drainLocked(context: Context, isStopped: () -> Boolean): Result {
        val prefs = Prefs(context)
        if (!prefs.enabled) return Result.DONE
        if (!prefs.isConfigured) {
            prefs.lastError = "Server URL is not configured"
            return Result.DONE // Kicked again when the user saves settings.
        }
        val db = SmsDatabase.get(context)
        var sentAny = false
        try {
            while (true) {
                if (isStopped()) return Result.STOPPED
                val batch = db.nextPending(BATCH)
                if (batch.isEmpty()) return Result.DONE

                val results = senders.invokeAll(batch.map { sms -> Callable { sms.id to ApiClient.send(prefs, sms) } })
                    .map { it.get() }
                db.applyResults(results)

                if (results.any { it.second == SendResult.Ok }) {
                    sentAny = true
                    prefs.lastSuccessAt = System.currentTimeMillis()
                }
                val rejected = results.mapNotNull { it.second as? SendResult.Reject }
                val retry = results.firstNotNullOfOrNull { it.second as? SendResult.Retry }
                when {
                    retry != null -> {
                        onFailure(prefs, retry.reason)
                        return Result.RETRY
                    }
                    rejected.isNotEmpty() -> {
                        prefs.lastError = rejected.last().reason
                        logOnce("Server rejected ${rejected.size} message(s): ${rejected.last().reason}")
                    }
                    else -> {
                        prefs.lastError = ""
                        resetBackoff()
                    }
                }
            }
        } finally {
            if (sentAny) lastLoggedError = ""
            ForwarderService.refresh(context)
        }
    }

    private fun onFailure(prefs: Prefs, reason: String) {
        prefs.lastError = reason
        failures++
        val delay = (MIN_BACKOFF_MS shl (failures - 1).coerceAtMost(8)).coerceAtMost(MAX_BACKOFF_MS)
        backoffUntil = System.currentTimeMillis() + delay
        logOnce("Send failed, will retry: $reason")
    }

    /** Log a problem once instead of once per message, so logcat isn't flooded during an outage. */
    private fun logOnce(msg: String) {
        if (msg == lastLoggedError) return
        lastLoggedError = msg
        Log.w(TAG, msg)
    }
}
