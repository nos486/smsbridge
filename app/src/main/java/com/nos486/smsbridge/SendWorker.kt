package com.nos486.smsbridge

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Fallback sender used when the in-process sender failed or the process may have been killed. */
class SendWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        when (Outbox.drain(applicationContext) { isStopped }) {
            // BUSY: the in-process sender is already on it and schedules us again if it fails.
            Outbox.Result.DONE, Outbox.Result.BUSY -> Result.success()
            Outbox.Result.RETRY, Outbox.Result.STOPPED -> Result.retry()
        }
    }
}

/** Periodic safety net: recover missed SMS, keep the service alive, retry, and trim the database. */
class MaintenanceWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        val prefs = Prefs(ctx)
        if (!prefs.enabled) return@withContext Result.success()
        InboxScanner.scan(ctx)
        ForwarderService.start(ctx)

        val now = System.currentTimeMillis()
        if (now - prefs.lastPurgeAt > PURGE_INTERVAL_MS) {
            runCatching { SmsDatabase.get(ctx).purge(SENT_RETENTION_MS, FAILED_RETENTION_MS) }
            prefs.lastPurgeAt = now
        }

        // Caps the wait between retries at 15 minutes even when WorkManager's own backoff has grown to hours.
        if (SmsDatabase.get(ctx).hasPending()) {
            Outbox.resetBackoff()
            if (Outbox.drain(ctx) { isStopped } == Outbox.Result.RETRY) Scheduler.ensureFlush(ctx, Outbox.currentBackoffMs)
        }
        Result.success()
    }

    companion object {
        private const val DAY_MS = 24L * 60 * 60 * 1000
        private const val PURGE_INTERVAL_MS = 60L * 60 * 1000
        /** Delivered messages are kept 3 days (≈150k rows at 50k SMS/day) — enough for dedup and the history list. */
        const val SENT_RETENTION_MS = 3 * DAY_MS
        const val FAILED_RETENTION_MS = 30 * DAY_MS
    }
}
