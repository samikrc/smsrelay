package com.samikrc.smsrelay

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * User-facing history of relayed SMS (spec §6.2 item 8).
 *
 * Stored as JSON-lines in internal storage — one [Entry] per line, oldest first.
 * Never leaves the device. Volume is trivially low for personal use, so reads
 * load the whole file and writes append; correctness beats cleverness here.
 */
object HistoryStore {

    /**
     * How a relay attempt resolved. Intermediate failures are not recorded —
     * retries are invisible here (they live in the diagnostic log); only the
     * final outcome becomes history.
     */
    enum class Outcome {
        /** All SMS parts accepted for sending. */
        SENT,

        /** Window expired before the send ever succeeded. */
        DROPPED,
    }

    /**
     * One relayed (or attempted) SMS.
     *
     * @property timestamp epoch millis when the relay outcome was decided
     * @property recipient normalized number the OTP was forwarded to
     * @property originalSender sender of the OTP message (bank shortcode etc.)
     * @property body verbatim forwarded body — contains the OTP itself; see the
     *           privacy rationale in spec §6.2 item 8
     * @property outcome final outcome of this relay
     */
    @Serializable
    data class Entry(
        val timestamp: Long,
        val recipient: String,
        val originalSender: String,
        val body: String,
        val outcome: String,
    )

    private const val FILE_NAME = "relay_history.jsonl"
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    /**
     * Appends one entry to the history.
     *
     * @param context any context; used to locate internal storage
     * @param entry the completed relay record
     */
    suspend fun append(context: Context, entry: Entry) = withContext(Dispatchers.IO) {
        mutex.withLock {
            file(context).appendText(json.encodeToString(Entry.serializer(), entry) + "\n")
        }
    }

    /**
     * Reads all entries for display.
     *
     * @param context any context
     * @return entries oldest-first; corrupt lines are skipped rather than fatal
     */
    suspend fun readAll(context: Context): List<Entry> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val f = file(context)
            if (!f.exists()) return@withLock emptyList()
            f.readLines().mapNotNull { line ->
                runCatching { json.decodeFromString(Entry.serializer(), line) }.getOrNull()
            }
        }
    }

    /**
     * Deletes every entry older than the given age — backing the UI's
     * "clear history older than a week" button.
     *
     * @param context any context
     * @param olderThanMillis age threshold; entries whose timestamp is more than
     *        this many milliseconds in the past are removed
     * @return number of entries removed
     */
    suspend fun pruneOlderThan(context: Context, olderThanMillis: Long): Int = withContext(Dispatchers.IO) {
        mutex.withLock {
            val f = file(context)
            if (!f.exists()) return@withLock 0
            val cutoff = System.currentTimeMillis() - olderThanMillis
            val kept = mutableListOf<String>()
            var removed = 0
            f.readLines().forEach { line ->
                val entry = runCatching { json.decodeFromString(Entry.serializer(), line) }.getOrNull()
                if (entry == null || entry.timestamp < cutoff) removed++ else kept.add(line)
            }
            f.writeText(if (kept.isEmpty()) "" else kept.joinToString("\n") + "\n")
            removed
        }
    }

    private fun file(context: Context) = File(context.filesDir, FILE_NAME)
}
