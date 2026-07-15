package com.alertsphere.app.net

import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WebSocket client for the AlertSphere brain (/ws/analyze).
 * Sends raw PCM (16-bit LE mono 16 kHz) binary frames; receives JSON analysis.
 *
 * Reliability contract for live calls:
 *  - auto-reconnects with backoff if the socket drops mid-call
 *  - audio sent while disconnected is buffered (last ~10 s) and flushed on
 *    reconnect, so a Wi-Fi hiccup doesn't blind the detector
 *  - all failures degrade to onState() callbacks, never exceptions on the
 *    capture thread
 */
class AnalysisClient(
    private val serverUrl: String,
    private val onAnalysis: (Analysis) -> Unit,
    private val onState: (String) -> Unit,
) {
    data class Alert(val type: String, val title: String, val message: String,
                     val evidence: String)
    data class Analysis(val risk: String, val transcript: String,
                        val stages: List<String>, val alerts: List<Alert>,
                        val scamType: String?)

    private val http = OkHttpClient.Builder()
        .pingInterval(10, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .build()
    private val main = Handler(Looper.getMainLooper())

    private var ws: WebSocket? = null
    private val connected = AtomicBoolean(false)
    private val ended = AtomicBoolean(false)
    private var retries = 0

    // ~10 s of audio at 16 kHz mono 16-bit = 320 kB; buffer in 200 ms packets
    private val pending = ArrayDeque<ByteArray>()
    private val maxPending = 50

    fun connect() {
        if (ended.get()) return
        val req = Request.Builder().url(serverUrl).build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connected.set(true)
                retries = 0
                onState("connected")
                flushPending(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val o = JSONObject(text)
                    when (o.optString("type")) {
                        "ready" -> onState("ready")
                        "analysis" -> onAnalysis(parse(o))
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "bad message", e)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, r: Response?) {
                connected.set(false)
                Log.e(TAG, "ws failure", t)
                onState("error: ${t.message}")
                scheduleReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                connected.set(false)
                onState("closed")
                if (!ended.get()) scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (ended.get() || retries >= MAX_RETRIES) {
            if (retries >= MAX_RETRIES) onState("gave up reconnecting")
            return
        }
        val delay = (500L * (1 shl retries)).coerceAtMost(4000L) // 0.5,1,2,4,4...
        retries++
        onState("reconnecting in ${delay}ms (attempt $retries)")
        main.postDelayed({ if (!ended.get()) connect() }, delay)
    }

    private fun flushPending(socket: WebSocket) {
        synchronized(pending) {
            while (pending.isNotEmpty()) {
                socket.send(pending.removeFirst().toByteString())
            }
        }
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

    /** Safe to call from the capture thread at any connection state. */
    fun sendAudio(pcm: ByteArray, len: Int) {
        if (ended.get()) return
        val socket = ws
        if (connected.get() && socket != null) {
            socket.send(pcm.toByteString(0, len))
        } else {
            synchronized(pending) {
                if (pending.size >= maxPending) pending.removeFirst()
                pending.addLast(pcm.copyOf(len))
            }
        }
    }

    fun end() {
        ended.set(true)
        ws?.send("""{"type":"end"}""")
        ws?.close(1000, "call ended")
        ws = null
    }

    companion object {
        private const val TAG = "AlertSphere.WS"
        private const val MAX_RETRIES = 8
    }
}
