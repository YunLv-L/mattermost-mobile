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
 * broadcast to land, which is why it is started both when the app comes up and whenever
 * a message arrives.
 *
 * Type is `specialUse`: `dataSync` would be the closest fit semantically, but Android 15+
 * caps it at six hours per day, which defeats an always-on push channel.
 */
class NtfyPushForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification(this)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Throwable) {
            // Missing permission, or the type is not declared in the manifest.
            Log.w(TAG, "Could not promote the service to foreground", e)
            stopSelf()
            return START_NOT_STICKY
        }

        return START_STICKY
    }

    override fun onDestroy() {
        Log.i(TAG, "Foreground service stopped")
        super.onDestroy()
    }

    companion object {
        private const val TAG = "NtfyPushService"
        private const val CHANNEL_ID = "mattermost_ntfy_service"
        private const val NOTIFICATION_ID = 0x4E5446

        /**
         * Best effort: Android 12+ forbids starting a foreground service from the
         * background, and a distributor broadcast does not grant an exemption. Failing
         * here is expected on a cold start and must not break message handling.
         */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, NtfyPushForegroundService::class.java))
            } catch (e: Throwable) {
                Log.i(TAG, "Foreground service not allowed to start right now", e)
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, NtfyPushForegroundService::class.java))
            } catch (e: Throwable) {
                Log.w(TAG, "Could not stop the foreground service", e)
            }
        }

        private fun createNotificationChannel(context: Context) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.ntfy_service_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.ntfy_service_channel_description)
                setShowBadge(false)
            }
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }

        private fun buildNotification(context: Context): Notification {
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(context.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.stat_notify_sync)
                .setContentTitle(context.getString(R.string.ntfy_service_title))
                .setContentText(context.getString(R.string.ntfy_service_text))
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setSilent(true)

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