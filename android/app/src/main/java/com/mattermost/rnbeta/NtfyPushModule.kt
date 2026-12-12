package com.mattermost.rnbeta

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import org.json.JSONObject
import org.unifiedpush.android.connector.UnifiedPush

/**
 * React Native bridge for the UnifiedPush (ntfy) transport.
 *
 * On devices without Google Play Services the app cannot use FCM, so the push endpoint
 * comes from a UnifiedPush distributor instead. The endpoint is produced asynchronously:
 * [UnifiedPush.register] only sends a broadcast to the distributor, which answers later
 * with NEW_ENDPOINT and lands in [NtfyPushService]. This module therefore keeps the
 * promise pending until the receiver reports back (or the registration times out).
 */
class NtfyPushModule(reactContext: ReactApplicationContext) : ReactContextBaseJavaModule(reactContext) {

    private val handler = Handler(Looper.getMainLooper())
    private val pendingPromises = mutableMapOf<String, Promise>()
    private val pendingTimeouts = mutableMapOf<String, Runnable>()

    init {
        // The receiver can run before this module exists (app cold start from a push),
        // which is why the endpoint is also persisted in SharedPreferences.
        NtfyPushState.listener = { raw -> handleReceiverEvent(raw) }
    }

    override fun getName(): String = NAME

    /** `true` when Google Play Services is installed, enabled and up to date. */
    @ReactMethod
    fun isGooglePlayServicesAvailable(promise: Promise) {
        try {
            val available = NtfyPushAvailability.hasGooglePlayServices(reactApplicationContext)
            Log.i(NAME, "Google Play Services available=$available")
            promise.resolve(available)
        } catch (e: Throwable) {
            promise.reject(E_GMS_CHECK_FAILED, e)
        }
    }

    /** Package names of the installed UnifiedPush distributors (e.g. `io.heckel.ntfy`). */
    @ReactMethod
    fun getDistributors(promise: Promise) {
        try {
            val distributors = UnifiedPush.getDistributors(reactApplicationContext)
                .filter { it != reactApplicationContext.packageName }
            val array = Arguments.createArray()
            distributors.forEach { array.pushString(it) }
            promise.resolve(array)
        } catch (e: Throwable) {
            promise.reject(E_DISTRIBUTOR_LOOKUP_FAILED, e)
        }
    }

    /**
     * Registers [instance] with the distributor and resolves with its endpoint.
     * Resolves immediately with the cached endpoint when one is already stored.
     */
    @ReactMethod
    fun register(instance: String, promise: Promise) {
        val context = reactApplicationContext

        val stored = NtfyPushState.getEndpoint(context, instance)
        Log.i(NAME, "register: instance=$instance cached=${!stored.isNullOrEmpty()}")
        if (!stored.isNullOrEmpty()) {
            promise.resolve(stored)
            return
        }

        val distributors = try {
            UnifiedPush.getDistributors(context).filter { it != context.packageName }
        } catch (e: Throwable) {
            Log.e(NAME, "register: distributor lookup failed", e)
            promise.reject(E_DISTRIBUTOR_LOOKUP_FAILED, e)
            return
        }

        Log.i(NAME, "register: distributors=$distributors")

        if (distributors.isEmpty()) {
            Log.w(NAME, "register: no UnifiedPush distributor installed")
            promise.reject(
                E_NO_DISTRIBUTOR,
                "No UnifiedPush distributor is installed. Install the ntfy app to receive push notifications.",
            )
            return
        }

        // Prefer ntfy, fall back to whatever distributor the user has.
        val distributor = distributors.firstOrNull { it == NTFY_DISTRIBUTOR_PACKAGE } ?: distributors.first()
        Log.i(NAME, "register: using distributor $distributor")

        pendingPromises.remove(instance)?.reject(E_SUPERSEDED, "Superseded by a newer registration")

        try {
            UnifiedPush.saveDistributor(context, distributor)
            pendingPromises[instance] = promise
            UnifiedPush.register(context, instance, MESSAGE_FOR_DISTRIBUTOR)
        } catch (e: Throwable) {
            pendingPromises.remove(instance)
            promise.reject(E_REGISTER_FAILED, e)
            return
        }

        val timeout = Runnable {
            val endpoint = NtfyPushState.getEndpoint(context, instance)
            val pendingPromise = pendingPromises.remove(instance) ?: return@Runnable
            if (!endpoint.isNullOrEmpty()) {
                pendingPromise.resolve(endpoint)
            } else {
                pendingPromise.reject(
                    E_TIMEOUT,
                    "The UnifiedPush distributor did not return an endpoint in time.",
                )
            }
        }
        pendingTimeouts[instance] = timeout
        handler.postDelayed(timeout, REGISTRATION_TIMEOUT_MS)
    }

    /**
     * Embedded distributor: no external app required.
     *
     * The topic is generated locally, so the endpoint exists the moment the connection is
     * opened — there is no distributor to wait on and no 30 second timeout. The registration
     * is persisted under [instance] just like the connector's, so the JavaScript side does
     * not care which transport produced it.
     */
    @ReactMethod
    fun registerEmbedded(instance: String, promise: Promise) {
        try {
            val endpoint = NtfyDirect.ensureStarted(reactApplicationContext)
            NtfyPushState.saveEndpoint(reactApplicationContext, instance, endpoint)
            Log.i(NAME, "registerEmbedded: endpoint=$endpoint")
            promise.resolve(endpoint)
        } catch (e: Throwable) {
            Log.e(NAME, "registerEmbedded failed", e)
            promise.reject(E_EMBEDDED_FAILED, e)
        }
    }

    /** Drops the registration for [instance]; the app server stops getting messages for it. */
    @ReactMethod
    fun unregister(instance: String, promise: Promise) {
        try {
            UnifiedPush.unregister(reactApplicationContext, instance)
            NtfyDirect.stop()
            NtfyPushState.clear(reactApplicationContext, instance)
            NtfyPushForegroundService.stop(reactApplicationContext)
            promise.resolve(true)
        } catch (e: Throwable) {
            promise.reject(E_UNREGISTER_FAILED, e)
        }
    }

    @ReactMethod
    fun getEndpoint(instance: String, promise: Promise) {
        promise.resolve(NtfyPushState.getEndpoint(reactApplicationContext, instance))
    }

    @ReactMethod
    fun getLastMessage(promise: Promise) {
        promise.resolve(NtfyPushState.getLastMessage(reactApplicationContext))
    }

    @ReactMethod
    fun getRegistrationError(promise: Promise) {
        promise.resolve(NtfyPushState.getRegistrationError(reactApplicationContext))
    }

    /**
     * Keeps the process up so the distributor can reach it. Must be called while the app
     * is in the foreground; Android 12+ rejects it from the background.
     */
    @ReactMethod
    fun startForegroundService() {
        Log.i(NAME, "startForegroundService requested from JS")
        NtfyPushForegroundService.start(reactApplicationContext)
    }

    @ReactMethod
    fun stopForegroundService() {
        NtfyPushForegroundService.stop(reactApplicationContext)
    }

    /** No-op, present so the module can be used through NativeEventEmitter if needed. */
    @ReactMethod
    fun addListener(eventName: String) {}

    @ReactMethod
    fun removeListeners(count: Double) {}

    override fun invalidate() {
        pendingPromises.values.forEach { it.reject(E_MODULE_DESTROYED, "Module was destroyed") }
        pendingPromises.clear()
        pendingTimeouts.values.forEach { handler.removeCallbacks(it) }
        pendingTimeouts.clear()
        super.invalidate()
    }

    private fun handleReceiverEvent(raw: String) {
        try {
            val event = JSONObject(raw)
            if (event.optString("type") != NtfyPushService.EVENT_NEW_ENDPOINT) {
                return
            }
            val instance = event.optString("instance")
            val endpoint = event.optJSONObject("data")?.optString("endpoint")
            if (endpoint.isNullOrEmpty()) {
                return
            }
            handler.post {
                pendingTimeouts.remove(instance)?.let { handler.removeCallbacks(it) }
                pendingPromises.remove(instance)?.resolve(endpoint)
            }
        } catch (e: Throwable) {
            Log.w(NAME, "Could not parse the UnifiedPush event", e)
        }
    }

    companion object {
        private const val NAME = "NtfyPush"
        private const val NTFY_DISTRIBUTOR_PACKAGE = "io.heckel.ntfy"
        private const val MESSAGE_FOR_DISTRIBUTOR = "Mattermost"
        private const val REGISTRATION_TIMEOUT_MS = 30_000L

        private const val E_GMS_CHECK_FAILED = "E_GMS_CHECK_FAILED"
        private const val E_EMBEDDED_FAILED = "E_EMBEDDED_FAILED"
        private const val E_DISTRIBUTOR_LOOKUP_FAILED = "E_DISTRIBUTOR_LOOKUP_FAILED"
        private const val E_NO_DISTRIBUTOR = "E_NO_DISTRIBUTOR"
        private const val E_REGISTER_FAILED = "E_REGISTER_FAILED"
        private const val E_UNREGISTER_FAILED = "E_UNREGISTER_FAILED"
        private const val E_SUPERSEDED = "E_SUPERSEDED"
        private const val E_TIMEOUT = "E_TIMEOUT"
        private const val E_MODULE_DESTROYED = "E_MODULE_DESTROYED"
    }
}