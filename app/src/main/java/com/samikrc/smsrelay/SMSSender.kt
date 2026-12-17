package com.samikrc.smsrelay

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.telephony.SmsManager

/**
 * SMS sending primitive.
 *
 * Sends through the system default SMS subscription (spec §3.2 — dual-SIM
 * phones use whichever SIM the user configured as default for SMS). Long
 * bodies are split into multipart SMS automatically. Per-part send results are
 * delivered back through [SentResultReceiver] so the controller can tell real
 * failures (no signal/balance) apart from success.
 */
object SMSSender {

    /** Broadcast action used for per-part send results. Internal to the app. */
    const val ACTION_SENT = "com.samikrc.smsrelay.SMS_SENT"

    /** Intent extra: correlates results to one logical send operation. */
    const val EXTRA_TOKEN = "token"

    /** Intent extra: zero-based index of the multipart segment this result is for. */
    const val EXTRA_PART = "part"

    /** Intent extra: total number of segments in the original send. */
    const val EXTRA_PART_COUNT = "part_count"

    /**
     * Sends [body] to [to], splitting into multipart segments if needed.
     *
     * Each segment carries a sent-result PendingIntent tagged with [token], its
     * index, and the total segment count, so [SentResultReceiver] can aggregate
     * them into a single success/failure verdict per token.
     *
     * @param context any context; used for system service and PendingIntent creation
     * @param to destination number, normalized digits-only form preferred
     * @param body verbatim message body to send
     * @param token correlation token echoed back in send-result broadcasts
     * @throws IllegalStateException if no SmsManager is available on the device
     */
    fun send(context: Context, to: String, body: String, token: String) {
        val smsManager = context.getSystemService(SmsManager::class.java)
            ?: error("SmsManager unavailable")
        val parts = smsManager.divideMessage(body)
        val sentIntents = parts.mapIndexed { index, _ ->
            val intent = Intent(ACTION_SENT)
                .setPackage(context.packageName)
                .putExtra(EXTRA_TOKEN, token)
                .putExtra(EXTRA_PART, index)
                .putExtra(EXTRA_PART_COUNT, parts.size)
            // Mutability is a deliberate trade-off: FLAG_IMMUTABLE is the usual
            // recommendation, but sent-intent handling varies across telephony
            // stacks. Containment comes from the explicit action, setPackage and the
            // non-exported SentResultReceiver — nothing outside the app can retarget it.
            PendingIntent.getBroadcast(
                context,
                (token + index).hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
        }
        smsManager.sendMultipartTextMessage(
            to,
            null,
            parts,
            ArrayList(sentIntents),
            null,
        )
    }
}
