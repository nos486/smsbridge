package com.nos486.smsbridge

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log

data class SmsRecord(
    val id: String,
    val sender: String,
    val body: String,
    val receivedAt: Long,
    val simSlot: Int?,
    val status: Int,
    val attempts: Int,
    val lastError: String?,
)

data class OutboxStats(val pending: Int, val failed: Int, val sentLast24h: Int)

/**
 * Durable outbox. Every SMS is written here *before* any network activity, so nothing is lost
 * if the process dies, the phone reboots, or the internet is down for days.
 *
 * Built for tens of thousands of messages per day: every hot query is backed by an index,
 * delivered rows are purged in small chunks after a few days, and the file is compacted
 * once if a purge frees a lot of space.
 */
class SmsDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "smsbridge.db", null, VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE messages (
                id TEXT PRIMARY KEY,
                sender TEXT NOT NULL,
                body TEXT NOT NULL,
                received_at INTEGER NOT NULL,
                sim_slot INTEGER,
                status INTEGER NOT NULL DEFAULT 0,
                attempts INTEGER NOT NULL DEFAULT 0,
                last_error TEXT,
                last_attempt INTEGER,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_status ON messages(status, created_at)")
        db.execSQL("CREATE INDEX idx_dedup ON messages(sender, received_at)")
        db.execSQL("CREATE INDEX idx_created ON messages(created_at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v2: the "recent messages" list used to sort the whole table on every UI refresh.
        if (oldVersion < 2) db.execSQL("CREATE INDEX IF NOT EXISTS idx_created ON messages(created_at)")
    }

    fun insert(id: String, sender: String, body: String, receivedAt: Long, simSlot: Int?) {
        val cv = ContentValues().apply {
            put("id", id)
            put("sender", sender)
            put("body", body)
            put("received_at", receivedAt)
            if (simSlot != null) put("sim_slot", simSlot) else putNull("sim_slot")
            put("status", STATUS_PENDING)
            put("created_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("messages", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun exists(id: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM messages WHERE id = ? LIMIT 1", arrayOf(id)).use { it.moveToFirst() }

    fun inTransaction(block: () -> Unit) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            block()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** True if an identical message (same sender + body) was already stored within [windowMs] of [receivedAt]. */
    fun existsSimilar(sender: String, body: String, receivedAt: Long, windowMs: Long): Boolean {
        readableDatabase.rawQuery(
            "SELECT 1 FROM messages WHERE sender = ? AND received_at BETWEEN ? AND ? AND body = ? LIMIT 1",
            arrayOf(sender, (receivedAt - windowMs).toString(), (receivedAt + windowMs).toString(), body)
        ).use { return it.moveToFirst() }
    }

    fun nextPending(limit: Int): List<SmsRecord> = query(
        "SELECT * FROM messages WHERE status = $STATUS_PENDING ORDER BY created_at ASC LIMIT $limit"
    )

    fun recent(limit: Int): List<SmsRecord> = query(
        "SELECT * FROM messages ORDER BY created_at DESC LIMIT $limit"
    )

    /** Writes the outcome of a whole batch in one transaction (one disk sync instead of one per message). */
    fun applyResults(results: List<Pair<String, SendResult>>) {
        if (results.isEmpty()) return
        val now = System.currentTimeMillis()
        val db = writableDatabase
        val stmt = db.compileStatement(
            "UPDATE messages SET status = ?, last_error = ?, attempts = attempts + 1, last_attempt = ? WHERE id = ?"
        )
        inTransaction {
            for ((id, r) in results) {
                stmt.clearBindings()
                when (r) {
                    SendResult.Ok -> { stmt.bindLong(1, STATUS_SENT.toLong()); stmt.bindNull(2) }
                    is SendResult.Reject -> { stmt.bindLong(1, STATUS_FAILED.toLong()); stmt.bindString(2, r.reason) }
                    is SendResult.Retry -> { stmt.bindLong(1, STATUS_PENDING.toLong()); stmt.bindString(2, r.reason) }
                }
                stmt.bindLong(3, now)
                stmt.bindString(4, id)
                stmt.executeUpdateDelete()
            }
        }
        stmt.close()
    }

    fun retryFailed(): Int {
        val cv = ContentValues().apply { put("status", STATUS_PENDING) }
        return writableDatabase.update("messages", cv, "status = ?", arrayOf(STATUS_FAILED.toString()))
    }

    fun count(status: Int): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM messages WHERE status = ?", arrayOf(status.toString()))
            .use { if (it.moveToFirst()) it.getInt(0) else 0 }

    fun hasPending(): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM messages WHERE status = $STATUS_PENDING LIMIT 1", null)
            .use { it.moveToFirst() }

    /** Cheap numbers for the dashboard: every query walks only a small slice of an index. */
    fun stats(): OutboxStats {
        val since = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        val sent = readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM messages WHERE status = $STATUS_SENT AND created_at >= ?", arrayOf(since.toString())
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        return OutboxStats(count(STATUS_PENDING), count(STATUS_FAILED), sent)
    }

    /**
     * Keep the DB small: drop delivered messages older than [sentMaxAgeMs] and rejected ones older
     * than [failedMaxAgeMs]. Pending ones are never deleted. Deletes in small chunks so the
     * receiver is never blocked for long, even on the first run after an upgrade.
     */
    fun purge(sentMaxAgeMs: Long, failedMaxAgeMs: Long): Int {
        val now = System.currentTimeMillis()
        var total = 0
        for ((status, maxAge) in listOf(STATUS_SENT to sentMaxAgeMs, STATUS_FAILED to failedMaxAgeMs)) {
            val args = arrayOf(status.toString(), (now - maxAge).toString())
            while (true) {
                val n = writableDatabase.delete(
                    "messages",
                    "rowid IN (SELECT rowid FROM messages WHERE status = ? AND created_at < ? LIMIT $PURGE_CHUNK)",
                    args
                )
                total += n
                if (n < PURGE_CHUNK) break
            }
        }
        if (total > 0) compactIfBloated()
        return total
    }

    /** SQLite never shrinks the file by itself; rebuild it once if most of it is free pages. */
    private fun compactIfBloated() {
        try {
            val db = writableDatabase
            val pages = DatabaseUtils.longForQuery(db, "PRAGMA page_count", null)
            val free = DatabaseUtils.longForQuery(db, "PRAGMA freelist_count", null)
            val pageSize = DatabaseUtils.longForQuery(db, "PRAGMA page_size", null)
            if (free * pageSize > 32L * 1024 * 1024 && free * 2 > pages) {
                Log.i(TAG, "Compacting database (${free * pageSize / 1024 / 1024} MB free)")
                db.execSQL("VACUUM")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Compaction skipped", t)
        }
    }

    private fun query(sql: String): List<SmsRecord> =
        readableDatabase.rawQuery(sql, null).use { c ->
            val out = ArrayList<SmsRecord>(c.count)
            if (c.count == 0) return@use out
            val iId = c.getColumnIndexOrThrow("id")
            val iSender = c.getColumnIndexOrThrow("sender")
            val iBody = c.getColumnIndexOrThrow("body")
            val iAt = c.getColumnIndexOrThrow("received_at")
            val iSlot = c.getColumnIndexOrThrow("sim_slot")
            val iStatus = c.getColumnIndexOrThrow("status")
            val iAttempts = c.getColumnIndexOrThrow("attempts")
            val iErr = c.getColumnIndexOrThrow("last_error")
            while (c.moveToNext()) {
                out += SmsRecord(
                    id = c.getString(iId),
                    sender = c.getString(iSender),
                    body = c.getString(iBody),
                    receivedAt = c.getLong(iAt),
                    simSlot = if (c.isNull(iSlot)) null else c.getInt(iSlot),
                    status = c.getInt(iStatus),
                    attempts = c.getInt(iAttempts),
                    lastError = if (c.isNull(iErr)) null else c.getString(iErr),
                )
            }
            out
        }

    companion object {
        private const val TAG = "SmsDatabase"
        private const val VERSION = 2
        private const val PURGE_CHUNK = 2_000

        const val STATUS_PENDING = 0
        const val STATUS_SENT = 1
        const val STATUS_FAILED = 2

        @Volatile private var instance: SmsDatabase? = null

        fun get(context: Context): SmsDatabase =
            instance ?: synchronized(this) { instance ?: SmsDatabase(context).also { instance = it } }
    }
}
