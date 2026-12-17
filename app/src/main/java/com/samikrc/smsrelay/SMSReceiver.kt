package com.samikrc.smsrelay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

/**
 * Entry point for incoming SMS.
 *
 * Manifest-registered for [Telephony.Sms.Intents.SMS_RECEIVED_ACTION], which is
 * on Android's implicit-broadcast exemption list — meaning this receiver fires
 * even when the app process is cold or in the background (spec §6.2). This is
 * passive observation only: the broadcast is also delivered to the user's SMS
 * app; nothing here intercepts, blocks, or deletes the message.
 *
 * The receiver does no real work itself beyond extracting the message; all
 * processing is delegated to [RelayController].
 */
class SMSReceiver : BroadcastReceiver() {

    /**
     * Extracts sender and concatenated body from the SMS_RECEIVED broadcast and
     * forwards them to the controller.
     *
     * Multipart messages arrive as multiple PDUs in one broadcast;
     * [Telephony.Sms.Intents.getMessagesFromIntent] already reassembles them
     * per-sender, so concatenating the bodies yields the full text.
     *
     * The handoff is asynchronous (settings read, disk writes, SMS send), so it is
     * kept alive with `goAsync()`: returning from `onReceive` without it lets the
     * system reclaim a cold-started process mid-relay and silently drop the OTP.
     *
     * @param context receiver context, may be short-lived — only used to reach
     *        the application context
     * @param intent the SMS_RECEIVED broadcast; non-SMS intents are ignored
     */
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (messages.isEmpty()) return

        val sender = messages.first().originatingAddress ?: return
        val body = messages.joinToString(separator = "") { it.messageBody ?: "" }
        if (body.isEmpty()) return

        val pending = goAsync()
        RelayController.instance.onSmsReceived(context.applicationContext, sender, body) {
            pending.finish()
        }
    }
}
