package com.mattermost.rnbeta

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * The UnifiedPush distributor, embedded.
 *
 * Until now this app was only a connector, so a distributor (the ntfy Android app) had to
 * be installed before an endpoint existed at all. That app does two things: hold a
 * long-lived connection to an ntfy server, and hand what arrives to whoever subscribed.
 * Both fit in here — a topic is generated locally, subscribed over ntfy's WebSocket API,
 * and messages go straight into [NtfyPushService.render], the same path FCM uses.
 *
 * With this in place the only remaining external piece is the server that publishes, which
 * is why the gateway still exists; nothing has to be installed on the phone.
 *
 * The connection lives as long as [NtfyPushForegroundService]: a process the OS reclaims
 * has no socket to receive on, and ntfy has no wake-up mechanism to bring it back.
 */
object NtfyDirect {
    private const val TAG = "NtfyPush"
    private const val PREFS = "mattermost_ntfy_push"
    private const val KEY_TOPIC = "embedded_topic"
    private const val KEY_LAST_TIME = "embedded_last_time"
    private const val TOPIC_LENGTH = 20
    private const val FIRST_SINCE = "10m"
    private const val MAX_BACKOFF_SECONDS = 60L

    /**
     * How old a message may be before it counts as backlog rather than a live push.
     *
     * A live notification arrives within a second or two of the post, so anything older than
     * this was published while the socket was down. Those are still replayed in full — the
     * app needs them to show unread messages — but they are handed to the renderer in silent
     * mode so a reconnect never turns into a burst of stale notifications.
     */
    private const val BACKLOG_AGE_SECONDS = 120L
    private const val ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"

    private val handler = Handler(Looper.getMainLooper())
    private val random = SecureRandom()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var running = false
    @Volatile private var attempt = 0

    private var pendingReconnect: Runnable? = null
    private var httpClient: OkHttpClient? = null
    private var appContext: Context? = null

    /**
     * Starts the connection if it is not up yet and returns the endpoint to report to the
     * server, in the `https://host/topic` form the gateway publishes to.
     */
    @Synchronized
    fun ensureStarted(context: Context): String {
        val application = context.applicationContext
        appContext = application
        val endpoint = endpointFor(application)

        if (running) {
            return endpoint
        }

        running = true
        attempt = 0
        connect(application)
        return endpoint
    }

    @Synchronized
    fun stop() {
        running = false
        pendingReconnect?.let { handler.removeCallbacks(it) }
        pendingReconnect = null
        try {
            socket?.close(1000, "stopped")
        } catch (e: Throwable) {
            Log.w(TAG, "Could not close the socket cleanly", e)
        }
        socket = null
        Log.i(TAG, "Embedded distributor stopped")
    }

    fun endpointFor(context: Context): String = "${baseUrl(context)}/${topic(context)}"

    private fun baseUrl(context: Context): String {
        val configured = context.getString(R.string.ntfy_push_server_url).trim().trimEnd('/')
        return configured.ifEmpty { "https://ntfy.sh" }
    }

    private fun authToken(context: Context): String =
        context.getString(R.string.ntfy_push_auth_token).trim()

    private fun topic(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_TOPIC, null)
        if (!stored.isNullOrEmpty()) {
            return stored
        }

        val generated = StringBuilder(TOPIC_LENGTH)
        repeat(TOPIC_LENGTH) {
            generated.append(ALPHABET[random.nextInt(ALPHABET.length)])
        }
        val topic = generated.toString()
        prefs.edit().putString(KEY_TOPIC, topic).apply()
        Log.i(TAG, "Generated topic $topic")
        return topic
    }

    private fun since(context: Context): String {
        val last = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_LAST_TIME, 0L)
        return if (last > 0L) last.toString() else FIRST_SINCE
    }

    private fun socketUrl(context: Context): String {
        val base = baseUrl(context)
        val root = when {
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
            base.startsWith("http://") -> "ws://" + base.removePrefix("http://")
            else -> "wss://$base"
        }
        return "$root/${topic(context)}/ws?since=${since(context)}"
    }

    private fun okHttpClient(): OkHttpClient {
        httpClient?.let { return it }
        val created = OkHttpClient.Builder()

            // The server sends a keepalive event on its own; the ping is the client side
            // check that the connection is still there after a network change.
            .pingInterval(45, TimeUnit.SECONDS)
            .connectTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
        httpClient = created
        return created
    }

    private fun connect(context: Context) {
        val url = try {
            socketUrl(context)
        } catch (e: Throwable) {
            Log.e(TAG, "Could not build the subscription URL", e)
            running = false
            return
        }

        val request = try {
            Request.Builder().url(url).apply {
                val token = authToken(context)
                if (token.isNotEmpty()) {
                    header("Authorization", "Bearer $token")
                }
            }.build()
        } catch (e: Throwable) {
            // A malformed server URL is a configuration mistake, not a crash.
            Log.e(TAG, "Could not build the request for $url", e)
            running = false
            return
        }

        Log.i(TAG, "Subscribing to $url")
        try {
            socket = okHttpClient().newWebSocket(request, Listener())
        } catch (e: Throwable) {
            Log.e(TAG, "Could not open the subscription", e)
            running = false
        }
    }

    private class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            NtfyDirect.attempt = 0
            Log.i(NtfyDirect.TAG, "Subscribed, connection open")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            NtfyDirect.handle(text)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            Log.w(NtfyDirect.TAG, "Subscription failed: ${t.javaClass.simpleName}: ${t.message}")
            NtfyDirect.scheduleReconnect()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            Log.i(NtfyDirect.TAG, "Subscription closed: $code $reason")
            NtfyDirect.scheduleReconnect()
        }
    }

    private fun handle(text: String) {
        val event = try {
            JSONObject(text)
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring a frame that is not JSON")
            return
        }

        when (event.optString("event")) {
            "message" -> {
                val context = appContext ?: return
                val payload = event.optString("message")
                if (payload.isEmpty()) {
                    Log.w(TAG, "Ignoring a message with no body")
                    return
                }

                val time = event.optLong("time")
                if (time > 0L) {
                    // Store time + 1: ntfy treats `since` inclusively, so replaying from the
                    // bare timestamp hands the same message back on every reconnect.
                    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit()
                        .putLong(KEY_LAST_TIME, time + 1)
                        .apply()
                }

                val age = if (time > 0L) System.currentTimeMillis() / 1000L - time else 0L
                val backlog = age > BACKLOG_AGE_SECONDS

                Log.i(TAG, "Message received (${payload.length} chars, age=${age}s, backlog=$backlog)")
                NtfyPushState.saveLastMessage(context, EVENT_INSTANCE, payload)
                NtfyPushService.render(context, payload, silent = backlog)

                NtfyPushState.listener?.invoke(
                    JSONObject()
                        .put("type", NtfyPushService.EVENT_MESSAGE)
                        .put("instance", EVENT_INSTANCE)
                        .put("data", JSONObject()
                            .put("payload", payload)
                            .put("silent", backlog))
                        .toString(),
                )
            }

            "keepalive", "open" -> Unit

            else -> Log.i(TAG, "Ignoring ntfy event ${event.optString("event")}")
        }
    }

    @Synchronized
    private fun scheduleReconnect() {
        if (!running) {
            return
        }

        pendingReconnect?.let { handler.removeCallbacks(it) }

        attempt = (attempt + 1).coerceAtMost(6)
        val delaySeconds = (1L shl (attempt - 1)).coerceAtMost(MAX_BACKOFF_SECONDS)
        val retry = Runnable {
            val context = appContext
            if (running && context != null) {
                Log.i(TAG, "Reconnecting")
                connect(context)
            }
        }

        pendingReconnect = retry
        Log.i(TAG, "Reconnect in ${delaySeconds}s")
        handler.postDelayed(retry, delaySeconds * 1000)
    }

    private const val EVENT_INSTANCE = "embedded"
}