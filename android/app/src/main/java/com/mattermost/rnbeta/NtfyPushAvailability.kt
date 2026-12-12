package com.mattermost.rnbeta

import android.content.Context
import android.util.Log
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability

/**
 * Single source of truth for "can FCM reach this device".
 *
 * Both the React Native bridge and [MainApplication] need the answer: the bridge picks the
 * transport, and the application decides whether the UnifiedPush keep-alive service has to
 * be started before React Native is even up.
 */
object NtfyPushAvailability {
    private const val TAG = "NtfyPush"

    fun hasGooglePlayServices(context: Context): Boolean {
        return try {
            val status = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)
            status == ConnectionResult.SUCCESS
        } catch (e: Throwable) {
            Log.w(TAG, "Could not query Google Play Services, assuming it is absent", e)
            false
        }
    }
}