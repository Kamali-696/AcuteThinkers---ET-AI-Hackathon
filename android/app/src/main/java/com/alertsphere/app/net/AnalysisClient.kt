package com.alertsphere.app.net

import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Persistent WebSocket link to the AlertSphere brain (/ws/phone).
 *
 * The phone does NOT stream audio. It opens this connection while the app is
 * running and tells the server when a call starts/ends; the server captures
 * the LAPTOP's microphone (call on speaker), runs detection, and pushes
 * analysis + alerts back down this same socket.
 *
 * Design notes that make this reliable during real calls:
 *  - The link is opened while IDLE (no call), over Wi-Fi, UNBOUND. An already
 *    established Wi-Fi TCP socket keeps flowing when the call moves the
 *    *default route* to cellular — the route change only affects NEW sockets,
 *    and the Wi-Fi interface itself stays up. So the connection that matters is
 *    made at the calm moment, not the fragile instant the call is answered.
 *  - The socket factory is chosen PER connect attempt via `socketFactoryProvider`
 *    so a mid-call reconnect can pin itself to Wi-Fi (when the default route has
 *    moved), while the idle connect stays unbound (avoids binding to a stale
 *    Wi-Fi Network handle, which itself causes connect timeouts).
 *  - Reconnects forever with capped backoff — never permanently gives up while
 *    the service lives. The service re-runs discovery if the address changed.
 *  - call_started is re-sent automatically on reconnect so a Wi-Fi hiccup
 *    doesn't stop detection mid-call.
 */
class AnalysisClient(
    private val serverUrl: String,
    private val onAnalysis: (Analysis) -> Unit,
    private val onState: (String) -> Unit,
    private val socketFactoryProvider: () -> javax.net.SocketFactory? = { null },
) {
    data class Alert(val type: String, val title: String, val message: String,
                     val evidence: String)
    data class Analysis(val risk: String, val transcript: String,
                        val stages: List<String>, val alerts: List<Alert>,
                        val scamType: String?)

    // One shared base (thread pools, connection pool). Per-attempt variants are
    // derived with newBuilder() so we can swap the socket factory cheaply.
    private val baseHttp = OkHttpClient.Builder()
        .pingInterval(10, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .build()
    private val main = Handler(Looper.getMainLooper())

    private var ws: WebSocket? = null
    private val connected = AtomicBoolean(false)
    private val ended = AtomicBoolean(false)
    private val callActive = AtomicBoolean(false)  // a call is in progress
    private var retries = 0

    fun isConnected() = connected.get()

    fun connect() {
        if (ended.get()) return
        val http = baseHttp.newBuilder()
            .apply { socketFactoryProvider()?.let { socketFactory(it) } }
            .build()
        val req = Request.Builder().url(serverUrl).build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connected.set(true)
                retries = 0
                onState("connected")
                // Resume detection immediately if we reconnected mid-call.
                if (callActive.get()) webSocket.send("""{"type":"call_started"}""")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val o = JSONObject(text)
                    when (o.optString("type")) {
                        "ready" -> onState("ready")
                        "analysis" -> onAnalysis(parse(o))
                        "listening" -> onState(
                            if (o.optBoolean("active", true)) "listening"
                            else "listen-idle")
                        "listen_error" -> onState("listen_error: ${o.optString("message")}")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "bad message", e)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, r: Response?) {
                connected.set(false)
                Log.e(TAG, "ws failure", t)
                val detail = when {
                    r != null -> "HTTP ${r.code}"
                    else -> "${t.javaClass.simpleName}: ${t.message ?: "no route"}"
                }
                onState("error: $detail")
                scheduleReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                connected.set(false)
                onState("closed")
                if (!ended.get()) scheduleReconnect()
            }
        })
    }

    // Persistent link: retry forever with capped backoff. The owning service
    // re-runs discovery separately if the server's address may have changed.
    private fun scheduleReconnect() {
        if (ended.get()) return
        val delay = (500L * (1 shl retries.coerceAtMost(3))).coerceAtMost(4000L) // 0.5,1,2,4,4…
        retries++
        onState("reconnecting")
        main.postDelayed({ if (!ended.get()) connect() }, delay)
    }

    private fun parse(o: JSONObject): Analysis {
        val alerts = mutableListOf<Alert>()
        val arr = o.optJSONArray("alerts")
        if (arr != null) for (i in 0 until arr.length()) {
            val a = arr.getJSONObject(i)
            alerts += Alert(a.optString("type"), a.optString("title"),
                a.optString("message"), a.optString("evidence"))
        }
        val stages = mutableListOf<String>()
        val st = o.optJSONArray("stages")
        if (st != null) for (i in 0 until st.length()) stages += st.getString(i)
        return Analysis(o.optString("risk", "safe"),
            o.optString("transcript", ""), stages, alerts,
            if (o.isNull("scam_type")) null else o.optString("scam_type"))
    }

    /** Tell the brain a call has started, so it begins listening on the
     *  laptop mic. Safe to call before the socket is open — it will be sent
     *  on connect. */
    fun startCall() {
        callActive.set(true)
        if (connected.get()) ws?.send("""{"type":"call_started"}""")
    }

    /** Tell the brain the call ended, so it stops listening. The socket stays
     *  open (persistent link) ready for the next call. */
    fun endCall() {
        callActive.set(false)
        if (connected.get()) ws?.send("""{"type":"call_ended"}""")
    }

    /** Tear down the connection entirely (service shutting down). */
    fun close() {
        ended.set(true)
        callActive.set(false)
        runCatching { ws?.send("""{"type":"call_ended"}""") }
        ws?.close(1000, "client closing")
        ws = null
    }

    companion object {
        private const val TAG = "AlertSphere.WS"
    }
}
