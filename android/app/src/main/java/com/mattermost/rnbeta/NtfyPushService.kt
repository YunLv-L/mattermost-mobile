package com.mattermost.rnbeta

import android.content.Context
import android.os.Bundle
import android.util.Log
import com.wix.reactnativenotifications.core.notification.PushNotification
import org.json.JSONObject
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.MessagingReceiver
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/**
 * UnifiedPush (ntfy) entry point.
 *
 * On devices without Google Play Services, Mattermost push messages travel through a
 * UnifiedPush distributor (the ntfy Android app) instead of FCM. The distributor
 * delivers NEW_ENDPOINT / MESSAGE / REGISTRATION_FAILED / UNREGISTERED broadcasts,
 * which land here.
 *
 * The connector's own `onReceive` already unwraps the intent, decrypts the payload,
 * acknowledges the message to the distributor and releases the wake lock. Overriding it
 * would bypass all of that, so the four abstract callbacks are overridden instead.
 */
class NtfyPushService : MessagingReceiver() {
    override fun onNewEndpoint(context: Context, endpoint: PushEndpoint, instance: String) {
        Log.i(TAG, "UnifiedPush endpoint received for instance $instance")
        NtfyPushState.saveEndpoint(context, instance, endpoint.url)
        emit(EVENT_NEW_ENDPOINT, instance, JSONObject().put("endpoint", endpoint.url))
    }

    override fun onMessage(context: Context, message: PushMessage, instance: String) {
        val payload = String(message.content, Charsets.UTF_8)
        val type = try {
            JSONObject(payload).optString("type")
        } catch (e: Exception) {
            ""
        }
        Log.i(TAG, "UnifiedPush message received (type=$type, decrypted=${message.decrypted})")
        NtfyPushState.saveLastMessage(context, instance, payload)

        // A distributor broadcast does not wake a reclaimed process the way FCM does, so
        // ask for the keep-alive service before handing the payload off. On Android 12+
        // this is refused from the background; the notification below still goes out.
        NtfyPushForegroundService.start(context)

        render(context, payload)

        emit(
            EVENT_MESSAGE,
            instance,
            JSONObject()
                .put("payload", payload)
                .put("type", type)
                .put("decrypted", message.decrypted),
        )
    }

    override fun onRegistrationFailed(context: Context, reason: FailedReason, instance: String) {
        Log.w(TAG, "UnifiedPush registration failed: $reason")
        NtfyPushState.saveRegistrationError(context, instance, reason.name)
        emit(EVENT_REGISTRATION_FAILED, instance, JSONObject().put("reason", reason.name))
    }

    override fun onUnregistered(context: Context, instance: String) {
        Log.i(TAG, "UnifiedPush unregistered for instance $instance")
        NtfyPushState.clear(context, instance)
        emit(EVENT_UNREGISTERED, instance, JSONObject())
    }

    private fun emit(type: String, instance: String, data: JSONObject) {
        NtfyPushState.listener?.invoke(
            JSONObject()
                .put("type", type)
                .put("instance", instance)
                .put("data", data)
                .toString()
        )
    }

    companion object {
        private const val TAG = "NtfyPushService"

        const val EVENT_NEW_ENDPOINT = "newEndpoint"
        const val EVENT_MESSAGE = "message"
        const val EVENT_REGISTRATION_FAILED = "registrationFailed"
        const val EVENT_UNREGISTERED = "unregistered"

        /**
         * Single rendering entry point, shared by the distributor broadcasts and by
         * [NtfyDirect]'s embedded connection.
         *
         * Hands the payload to the same pipeline FCM messages go through:
         * [PushNotification.get] resolves to [CustomPushNotification] because
         * `MainApplication` implements `INotificationsApplication`. That keeps the existing
         * behaviour for free — receipt ACK, signature check, per-channel grouping, the reply
         * action and the "already looking at this channel" suppression.
         */
        fun render(context: Context, payload: String) {
            val bundle = payloadToBundle(payload) ?: return
            if (bundle.isEmpty) {
                Log.w(TAG, "Push payload carried no data, nothing to render")
                return
            }

            try {
                PushNotification.get(context, bundle).onReceived()
            } catch (e: Throwable) {
                Log.w(TAG, "Could not render the push message", e)
            }
        }

        /**
         * FCM data messages reach this app as a string-only Bundle, and the notification code
         * relies on that (it calls getString("is_crt_enabled") == "true" and friends). Every
         * scalar is therefore flattened to a string here, so a JSON payload with real booleans
         * or numbers cannot throw a ClassCastException deeper in.
         *
         * Servers that wrap the Mattermost payload as {"data": {...}} are unwrapped.
         */
        private fun payloadToBundle(payload: String): Bundle? {
            val root = try {
                JSONObject(payload)
            } catch (e: Exception) {
                Log.w(TAG, "Push payload is not a JSON object", e)
                return null
            }

            val flat = JSONObject(root.toString())
            root.optJSONObject("data")?.let { data ->
                data.keys().forEach { key ->
                    if (!flat.has(key)) {
                        flat.put(key, data.get(key))
                    }
                }
            }

            val bundle = Bundle()
            flat.keys().forEach { key ->
                if (flat.isNull(key)) {
                    return@forEach
                }
                bundle.putString(key, flat.get(key).toString())
            }
            return bundle
        }
    }
}

/**
 * Persistence + in-process event plumbing for [NtfyPushService].
 *
 * The React Native side reads the stored endpoint / last message through the native
 * module added in the bridge step, and can register [listener] for live events.
 */
object NtfyPushState {
    private const val PREFS = "mattermost_ntfy_push"
    private const val KEY_ENDPOINT_PREFIX = "endpoint_"
    private const val KEY_LAST_MESSAGE = "last_message"
    private const val KEY_LAST_MESSAGE_INSTANCE = "last_message_instance"
    private const val KEY_REGISTRATION_ERROR = "registration_error"

    /** Live event sink, set by the React Native native module. */
    var listener: ((String) -> Unit)? = null

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun saveEndpoint(context: Context, instance: String, endpoint: String) {
        prefs(context).edit()
            .putString(KEY_ENDPOINT_PREFIX + instance, endpoint)
            .remove(KEY_REGISTRATION_ERROR)
            .apply()
    }

    fun getEndpoint(context: Context, instance: String): String? =
        prefs(context).getString(KEY_ENDPOINT_PREFIX + instance, null)

    fun saveLastMessage(context: Context, instance: String, payload: String) {
        prefs(context).edit()
            .putString(KEY_LAST_MESSAGE, payload)
            .putString(KEY_LAST_MESSAGE_INSTANCE, instance)
            .apply()
    }

    fun getLastMessage(context: Context): String? = prefs(context).getString(KEY_LAST_MESSAGE, null)

    fun saveRegistrationError(context: Context, instance: String, reason: String) {
        prefs(context).edit()
            .remove(KEY_ENDPOINT_PREFIX + instance)
            .putString(KEY_REGISTRATION_ERROR, reason)
            .apply()
    }

    fun getRegistrationError(context: Context): String? =
        prefs(context).getString(KEY_REGISTRATION_ERROR, null)

    fun clear(context: Context, instance: String) {
        prefs(context).edit()
            .remove(KEY_ENDPOINT_PREFIX + instance)
            .remove(KEY_LAST_MESSAGE)
            .remove(KEY_LAST_MESSAGE_INSTANCE)
            .apply()
    }
}