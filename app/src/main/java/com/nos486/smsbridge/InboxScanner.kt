package com.nos486.smsbridge

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.provider.Telephony
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.UUID

/**
 * Reads the system SMS inbox. Used for two things:
 *  - a periodic safety net that picks up SMS the broadcast receiver missed (aggressive OEM ROMs);
 *  - a manual "send older messages" import (last 24h / 7d / 30d).
 *
 * On a gateway phone the system inbox grows by tens of thousands of rows a day. The periodic scan
 * therefore walks the inbox by `_id` (the table's primary key, so only new rows are touched)
 * instead of filtering by `date`, which has no index and would scan the whole inbox every minute.
 * Imports stream the cursor in chunks rather than loading every row into memory.
 */
object InboxScanner {
    private const val TAG = "InboxScanner"
    /** Give the broadcast receiver time to handle a fresh SMS before the scanner looks at it. */
    private const val SETTLE_MS = 60_000L
    private const val DEDUP_WINDOW_MS = 3 * 60_000L
    private const val CHUNK = 500

    private val COLUMNS = arrayOf(
        Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.DATE_SENT,
    )

    data class InboxSms(val rowId: Long, val sender: String, val body: String, val date: Long, val dateSent: Long, val subId: Int?)

    /**
     * Deterministic id for an SMS, so the same message always maps to the same id (and
     * Idempotency-Key) whether it came from the receiver, the scanner or a manual import.
     * Returns a random id when the SMSC timestamp is unknown.
     */
    fun stableId(sender: String, dateSent: Long, body: String): String =
        if (dateSent > 0) UUID.nameUUIDFromBytes("$sender|$dateSent|$body".toByteArray()).toString()
        else UUID.randomUUID().toString()

    fun hasPermission(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED

    @Synchronized
    fun scan(context: Context): Int {
        if (!hasPermission(context)) return 0
        val prefs = Prefs(context)
        return try {
            var lastId = prefs.lastInboxId
            if (lastId < 0) {
                // First run (or upgrade from the date-based scanner): start after what was already covered,
                // never upload the user's whole SMS history.
                val coveredUntil = prefs.lastInboxScan.takeIf { it > 0 } ?: System.currentTimeMillis()
                prefs.lastInboxId = lastIdUpTo(context, coveredUntil)
                return 0
            }
            val until = System.currentTimeMillis() - SETTLE_MS
            val db = SmsDatabase.get(context)
            var added = 0
            // Rows come in _id order; stop at the first one that is still too fresh.
            while (true) {
                val chunk = ArrayList<InboxSms>(CHUNK)
                var tooFresh = false
                query(context, "${Telephony.Sms._ID} > ?", arrayOf(lastId.toString()), "${Telephony.Sms._ID} ASC")?.use { c ->
                    while (chunk.size < CHUNK && c.moveToNext()) {
                        val sms = c.toInboxSms()
                        if (sms.date > until) { tooFresh = true; break }
                        chunk += sms
                    }
                }
                if (chunk.isEmpty()) break
                added += store(context, db, chunk)
                lastId = chunk.last().rowId
                prefs.lastInboxId = lastId
                if (tooFresh || chunk.size < CHUNK) break
            }
            if (added > 0) Log.i(TAG, "Recovered $added SMS missed by the receiver")
            added
        } catch (t: Throwable) {
            Log.w(TAG, "Inbox scan failed", t)
            0
        }
    }

    /** Number of inbox messages received after [since] that are not in our outbox yet. */
    fun countNew(context: Context, since: Long): Int {
        if (!hasPermission(context)) return 0
        val db = SmsDatabase.get(context)
        var n = 0
        forEachSince(context, since) { if (!alreadyStored(db, it)) n++ }
        return n
    }

    /** Queue every inbox message received after [since] that hasn't been forwarded yet. */
    @Synchronized
    fun importSince(context: Context, since: Long): Int {
        if (!hasPermission(context)) return 0
        val db = SmsDatabase.get(context)
        var added = 0
        val chunk = ArrayList<InboxSms>(CHUNK)
        forEachSince(context, since) {
            chunk += it
            if (chunk.size >= CHUNK) { added += store(context, db, chunk); chunk.clear() }
        }
        added += store(context, db, chunk)
        Log.i(TAG, "Imported $added older SMS")
        return added
    }

    private fun alreadyStored(db: SmsDatabase, sms: InboxSms): Boolean {
        val id = stableId(sms.sender, sms.dateSent, sms.body)
        return (sms.dateSent > 0 && db.exists(id)) || db.existsSimilar(sms.sender, sms.body, sms.date, DEDUP_WINDOW_MS)
    }

    private fun store(context: Context, db: SmsDatabase, items: List<InboxSms>): Int {
        if (items.isEmpty()) return 0
        var added = 0
        db.inTransaction {
            for (sms in items) {
                if (alreadyStored(db, sms)) continue
                val slot = sms.subId?.let { SimSlotResolver.fromSubscriptionId(context, it) }
                db.insert(stableId(sms.sender, sms.dateSent, sms.body), sms.sender, sms.body, sms.date, slot)
                added++
            }
        }
        return added
    }

    private inline fun forEachSince(context: Context, since: Long, action: (InboxSms) -> Unit) {
        query(
            context, "${Telephony.Sms.DATE} > ?", arrayOf(since.toString()), "${Telephony.Sms.DATE} ASC"
        )?.use { c -> while (c.moveToNext()) action(c.toInboxSms()) }
    }

    /** Highest inbox `_id` whose date is <= [until] (0 if none). */
    private fun lastIdUpTo(context: Context, until: Long): Long =
        query(context, "${Telephony.Sms.DATE} <= ?", arrayOf(until.toString()), "${Telephony.Sms._ID} DESC")
            ?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } ?: 0L

    private fun query(context: Context, selection: String, args: Array<String>, order: String): Cursor? {
        val resolver = context.contentResolver
        // Some ROMs don't expose sub_id; fall back to the basic columns.
        return runCatching {
            resolver.query(Telephony.Sms.Inbox.CONTENT_URI, COLUMNS + "sub_id", selection, args, order)
        }.getOrNull() ?: resolver.query(Telephony.Sms.Inbox.CONTENT_URI, COLUMNS, selection, args, order)
    }

    private fun Cursor.toInboxSms(): InboxSms {
        val subIdx = getColumnIndex("sub_id")
        return InboxSms(
            rowId = getLong(0),
            sender = getString(1) ?: "unknown",
            body = getString(2) ?: "",
            date = getLong(3),
            dateSent = if (isNull(4)) 0L else getLong(4),
            subId = if (subIdx >= 0 && !isNull(subIdx)) getInt(subIdx) else null,
        )
    }
}
