package com.mattermost.rnbeta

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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Keeps the process alive so a UnifiedPush distributor can still reach the app.
 *
 * Without Google Play Services there is no FCM wake-up path: the distributor delivers
 * messages with a plain broadcast, and an app that has been reclaimed by the OS simply
 * never sees it. A foreground service raises the process priority enough for the
 * broadcast to land.
 *
 * Type is `specialUse`: `dataSync` would be the closest fit semantically, but Android 15+
 * caps it at six hours per day, which defeats an always-on push channel.
 *
 * Every step logs under the `NtfyPush` tag because the failure mode here is silent: the
 * system drops a notification it does not like without telling anyone, and a service that
 * is refused promotion is simply stopped.
 */
class NtfyPushForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "onCreate: sdk=${Build.VERSION.SDK_INT} device=${Build.MANUFACTURER} ${Build.MODEL}")

        // The service owns the subscription: as long as it is up the app is reachable, and
        // when the OS kills the process both go away together.
        try {
            Log.i(TAG, "Embedded endpoint ${NtfyDirect.ensureStarted(this)}")
        } catch (e: Throwable) {
            Log.e(TAG, "Could not start the embedded distributor", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "onStartCommand: startId=$startId restarted=${intent == null}")

        if (promoteToForeground()) {
            return START_STICKY
        }

        // A service started through startForegroundService() that never reaches the
        // foreground is killed with an ANR, so there is nothing left to keep alive.
        Log.e(TAG, "Could not become a foreground service, stopping")
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy")
        super.onDestroy()
    }

    /** @return true when the service is a foreground service and its notification is posted. */
    private fun promoteToForeground(): Boolean {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager == null) {
            Log.e(TAG, "No NotificationManager, cannot post the keep-alive notification")
            return false
        }

        Log.i(TAG, "notificationsEnabled=${manager.areNotificationsEnabled()}")

        val channel = ensureChannel(this, manager)
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        Log.i(
            TAG,
            "channel $CHANNEL_ID importance=${channel.importance} " +
                "existing=${existing != null} existingImportance=${existing?.importance}",
        )

        val notification = try {
            buildNotification(this)
        } catch (e: Throwable) {
            Log.e(TAG, "Could not build the notification", e)
            return false
        }

        if (!tryStartForeground(notification)) {
            postAsPlainNotification(manager, notification)
            return false
        }

        // Turns "startForeground returned" into "a notification actually exists".
        try {
            val visible = manager.activeNotifications.any { it.id == NOTIFICATION_ID }
            Log.i(TAG, "notificationVisible=$visible")
        } catch (e: Throwable) {
            Log.w(TAG, "Could not read back the posted notifications", e)
        }

        return true
    }

    private fun tryStartForeground(notification: Notification): Boolean {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            Log.i(TAG, "startForeground succeeded")
            return true
        } catch (e: Throwable) {
            // Missing permission, a type the platform refuses, or an unusable icon.
            Log.e(TAG, "startForeground failed", e)
        }

        // Older releases validate the manifest-declared type; retrying with an explicit
        // "no type" still yields a valid foreground service on API 29 to 33.
        if (Build.VERSION.SDK_INT in Build.VERSION_CODES.Q..Build.VERSION_CODES.TIRAMISU) {
            try {
                startForeground(NOTIFICATION_ID, notification, 0)
                Log.i(TAG, "startForeground succeeded without a service type")
                return true
            } catch (e: Throwable) {
                Log.e(TAG, "startForeground without a service type failed", e)
            }
        }

        return false
    }

    private fun postAsPlainNotification(manager: NotificationManager, notification: Notification) {
        try {
            manager.notify(NOTIFICATION_ID, notification)
            Log.i(TAG, "Fell back to a plain notification so the failure stays visible")
        } catch (e: Throwable) {
            Log.e(TAG, "The fallback notification failed too", e)
        }
    }

    companion object {
        private const val TAG = "NtfyPush"
        private const val CHANNEL_ID = "mattermost_ntfy_service"
        private const val NOTIFICATION_ID = 0x4E5446

        /**
         * Best effort: Android 12+ forbids starting a foreground service from the
         * background, and a distributor broadcast does not grant an exemption. Failing
         * here is expected on a cold start and must not break message handling.
         */
        fun start(context: Context) {
            Log.i(TAG, "Requesting the keep-alive service")
            try {
                ContextCompat.startForegroundService(context, Intent(context, NtfyPushForegroundService::class.java))
            } catch (e: Throwable) {
                Log.e(TAG, "Could not request the keep-alive service", e)
            }
        }

        fun stop(context: Context) {
            Log.i(TAG, "Stopping the keep-alive service")
            try {
                context.stopService(Intent(context, NtfyPushForegroundService::class.java))
            } catch (e: Throwable) {
                Log.e(TAG, "Could not stop the keep-alive service", e)
            }
        }

        private fun ensureChannel(context: Context, manager: NotificationManager): NotificationChannel {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.ntfy_service_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.ntfy_service_channel_description)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            manager.createNotificationChannel(channel)
            return channel
        }

        private fun buildNotification(context: Context): Notification {
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)

                // Deliberately not applicationInfo.icon: on API 26+ that is an adaptive
                // icon, and the system refuses to render one as a notification icon,
                // which makes the whole notification vanish without an error.
                .setSmallIcon(R.drawable.ic_ntfy_service)
                .setContentTitle(context.getString(R.string.ntfy_service_title))
                .setContentText(context.getString(R.string.ntfy_service_text))
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setSilent(true)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            }

            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launchIntent ->
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                val pendingIntent = PendingIntent.getActivity(
                    context,
                    0,
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                builder.setContentIntent(pendingIntent)
            }

            return builder.build()
        }
    }
}