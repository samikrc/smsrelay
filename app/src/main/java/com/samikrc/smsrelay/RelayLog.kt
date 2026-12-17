package com.samikrc.smsrelay

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Minimal diagnostic log (spec §6.2): a ring-buffer file in internal storage
 * that never leaves the device.
 *
 * Security note: OTP bodies are deliberately NOT logged — only event metadata
 * (timestamps, outcomes, masked numbers). Do not add message-body logging here.
 */
object RelayLog {

    private const val FILE_NAME = "relay_log.txt"
    private const val MAX_LINES = 200
    private val mutex = Mutex()
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    /**
     * Appends one timestamped line to the log, trimming the file to the most
     * recent [MAX_LINES] entries.
     *
     * @param context any context; used to locate internal storage
     * @param message event description — must not contain message bodies or OTPs
     */
    suspend fun log(context: Context, message: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val file = File(context.filesDir, FILE_NAME)
            val line = "${fmt.format(Date())}  $message"
            val existing = if (file.exists()) file.readLines() else emptyList()
            val updated = (existing + line).takeLast(MAX_LINES)
            file.writeText(updated.joinToString("\n") + "\n")
        }
    }

    /**
     * Reads the log for display in the UI.
     *
     * @param context any context; used to locate internal storage
     * @return log lines oldest-first, or an empty list if no log exists yet
     */
    suspend fun read(context: Context): List<String> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val file = File(context.filesDir, FILE_NAME)
            if (file.exists()) file.readLines().filter { it.isNotBlank() } else emptyList()
        }
    }
}
