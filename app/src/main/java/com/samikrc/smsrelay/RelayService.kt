package com.samikrc.smsrelay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service forming the reliability backbone of the app (spec §6.3).
 *
 * The service does little itself: it pins the process in memory with a
 * low-importance persistent notification, restores engine state on (re)start,
 * and runs the once-a-minute watchdog loop that closes expired windows and
 * retries failed sends. The persistent notification is a deliberate trade-off —
 * without it Android 12+ eventually kills the process or hibernates the app,
 * and relays would silently stop.
 */
class RelayService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var watchdog: Job? = null

    /**
     * Transitions to foreground, restores state, and starts the watchdog loop.
     *
     * Every `startForegroundService` call lands here, so both the loop and the
     * restore are made idempotent: a repeated start must not add a second timer.
     * If the master toggle is off (a boot-time start cannot check it) the service
     * stops itself rather than idling behind a misleading notification.
     *
     * @param intent unused; the service has no commands
     * @param flags unused
     * @param startId unused
     * @return [START_STICKY] so the system recreates the service if it has to
     *         kill it under memory pressure
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundWithNotification()
        RelayController.instance.restoreIfNeeded(applicationContext)
        stopIfDisabled()
        if (watchdog?.isActive != true) {
            watchdog = scope.launch {
                while (isActive) {
                    delay(WATCHDOG_INTERVAL_MILLIS)
                    RelayController.instance.tick(applicationContext)
                }
            }
        }
        return START_STICKY
    }

    /**
     * This service is started, not bound.
     *
     * @param intent unused
     * @return always null — binding is unsupported
     */
    override fun onBind(intent: Intent?): IBinder? = null

    /** Cancels the watchdog coroutine scope when the service is destroyed. */
    override fun onDestroy() {
        watchdog?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Stops the service when the master toggle is off.
     *
     * Reads settings asynchronously because boot-time starts cannot check the
     * toggle before [onStartCommand] returns.
     */
    private fun stopIfDisabled() {
        scope.launch {
            if (!SettingsRepository(applicationContext).current().serviceEnabled) stopSelf()
        }
    }

    private fun startForegroundWithNotification() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            description = getString(R.string.notification_channel_description)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )

        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "relay_service"
        private const val NOTIFICATION_ID = 1
        private const val WATCHDOG_INTERVAL_MILLIS = 60 * 1000L

        /**
         * Starts the service.
         *
         * Safe to call redundantly — starting an already-running foreground
         * service is cheap, and [onStartCommand] keeps itself idempotent. Boot-time
         * callers cannot suspend to read settings, so they start unconditionally;
         * a disabled service stops itself right after.
         *
         * @param context any context
         */
        fun start(context: Context) {
            context.startForegroundService(Intent(context, RelayService::class.java))
        }

        /**
         * Stops the service, removing its persistent notification (spec §5).
         *
         * @param context any context
         */
        fun stop(context: Context) {
            context.stopService(Intent(context, RelayService::class.java))
        }
    }
}
