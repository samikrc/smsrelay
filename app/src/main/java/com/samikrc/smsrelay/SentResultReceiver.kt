package com.samikrc.smsrelay

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.SmsManager

/**
 * Receives per-part SMS send results produced by [SMSSender]'s PendingIntents.
 *
 * Each multipart segment reports independently; this receiver forwards every
 * result to [RelayController], which aggregates them into one verdict per
 * token. Declared in the manifest so results are delivered even if the
 * process was frozen.
 */
class SentResultReceiver : BroadcastReceiver() {

    /**
     * Handles one segment's send result.
     *
     * A part counts as sent only for [Activity.RESULT_OK]. Any other result
     * code (no service, no balance, radio off, null PDU — see
     * [SmsManager] RESULT_ERROR_* constants) is treated as failure.
     *
     * @param context receiver context
     * @param intent must carry [SMSSender.EXTRA_TOKEN], [SMSSender.EXTRA_PART]
     *        and [SMSSender.EXTRA_PART_COUNT]; malformed intents are dropped
     */
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SMSSender.ACTION_SENT) return
        val token = intent.getStringExtra(SMSSender.EXTRA_TOKEN) ?: return
        val part = intent.getIntExtra(SMSSender.EXTRA_PART, -1)
        val partCount = intent.getIntExtra(SMSSender.EXTRA_PART_COUNT, -1)
        if (part < 0 || partCount <= 0) return

        val success = resultCode == Activity.RESULT_OK
        RelayController.instance.onSendPartResult(context, token, part, partCount, success)
    }
}
