package com.alertsphere.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.ContactsContract
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import com.alertsphere.app.EventLog
import com.alertsphere.app.net.AnalysisClient
import com.alertsphere.app.net.Net
import com.alertsphere.app.net.ServerDiscovery
import com.alertsphere.app.overlay.AlertOverlay
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Persistent guardian service — started ONCE from the foreground (MainActivity,
 * while the app is open) and stays alive continuously.
 *
 * ARCHITECTURE (important): the phone does NOT record call audio. Android feeds
 * silence to normal apps recording during a cellular call, so instead the user
 * puts the call on SPEAKER and the AlertSphere server — running on a laptop on
 * the same Wi-Fi — hears the caller through the laptop's own microphone,
 * transcribes, detects fraud, and pushes alerts back to this phone over a
 * WebSocket. This service's job is therefore to:
 *   1. auto-discover the server on the Wi-Fi and hold a PERSISTENT link to it,
 *   2. detect when an unknown call starts / ends and tell the server,
 *   3. show the guardian sphere overlay and keep the call on speaker (so the
 *      laptop can hear it),
 *   4. surface the server's alerts on the call screen + as notifications.
 *
 * CONNECTION MODEL (why it's reliable now): the link is established while IDLE,
 * over Wi-Fi, on the default route. An already-established Wi-Fi TCP socket
 * keeps working when answering a call moves the *default route* to cellular —
 * the route change only affects NEW sockets, and Wi-Fi itself stays up. So the
 * connection that carries the call is made at the calm moment, not the fragile
 * instant the call is answered. Discovery + reconnect run continuously in the
 * background, so the app is simply connected whenever the server is reachable —
 * no buttons to press.
 */
class ProtectionService : Service() {

    private var overlay: AlertOverlay? = null
    private var overlayVisible = false
    private var client: AnalysisClient? = null           // persistent brain link
    private var telephony: TelephonyManager? = null
    private var callback: TelephonyCallback? = null      // API 31+
    private var legacyListener: PhoneStateListener? = null // API 29-30
    private val active = AtomicBoolean(false)            // a call is being guarded
    private var armed = false           // true = current ring is from an unknown number
    private var callerNumber: String = "unknown"
    private val main = Handler(Looper.getMainLooper())
    private var speakerWatcher: Runnable? = null
    private var linkWatch: Runnable? = null
    private val discovering = AtomicBoolean(false)
    @Volatile private var disconnectedSince = 0L
    private var alertNotifId = 100
    private var silentChunks = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        instance = this
        EventLog.log(this, "guardian service starting")
        try {
            startAsForeground()
        } catch (e: Exception) {
            EventLog.log(this, "GUARDIAN FOREGROUND START FAILED: ${e.javaClass.simpleName}: ${e.message}")
            Log.e(TAG, "startForeground failed in guardian onCreate", e)
        }
        watchCallState()
        startLink()                        // connect to the server automatically
        EventLog.log(this, "guardian listening for calls")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Idempotent: MainActivity may call this every time it resumes.
        // onCreate() already did all the setup; just make sure the link is alive.
        startLink()
        return START_STICKY
    }

    // ------------------------------------------------------------ call state
    private fun watchCallState() {
        telephony = getSystemService(TelephonyManager::class.java)
        val onState: (Int) -> Unit = { state ->
            when (state) {
                TelephonyManager.CALL_STATE_RINGING -> onRinging()
                TelephonyManager.CALL_STATE_OFFHOOK -> if (armed) startProtection()
                TelephonyManager.CALL_STATE_IDLE -> stopProtection()
            }
        }
        if (Build.VERSION.SDK_INT >= 31) {
            val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) = onState(state)
            }
            callback = cb
            telephony?.registerTelephonyCallback(mainExecutor, cb)
        } else {
            @Suppress("DEPRECATION")
            val listener = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) =
                    onState(state)
            }
            legacyListener = listener
            @Suppress("DEPRECATION")
            telephony?.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
        }
    }

    /** Decide known/unknown for the current ring. PhoneStateReceiver already
     *  wrote the number (if the broadcast delivered it in time); fall back to
     *  treating it as unknown — for a fraud-prevention tool, protecting a
     *  known contact by mistake is far cheaper than missing a scam call. */
    private fun onRinging() {
        val prefs = getSharedPreferences("alertsphere", MODE_PRIVATE)
        val number = prefs.getString("pending_caller_number", null)
        val ts = prefs.getLong("pending_caller_time", 0)
        val fresh = System.currentTimeMillis() - ts < 15_000
        callerNumber = if (fresh) number ?: "unknown" else "unknown"
        armed = if (fresh && number != null) !isSavedContact(number) else true
        EventLog.log(this, "ringing: number=$callerNumber armed=$armed")

        if (armed && overlay == null) {
            overlay = AlertOverlay(this, onEndCall = ::endCall)
            overlayVisible = overlay?.show() == true
            if (overlayVisible) {
                overlay?.setArmed(callerNumber)
                EventLog.log(this, "guardian sphere shown (ringing)")
            } else {
                EventLog.log(this, "overlay FAILED at ring — will use notifications")
            }
        }
        // The persistent link is normally already connected. If it isn't, kick a
        // fresh discovery NOW so it's ready by the time the call is answered.
        if (armed && client?.isConnected() != true && !discovering.get()) {
            if (client == null) startLink() else discoverThenConnect()
        }
    }

    private fun isSavedContact(number: String): Boolean = try {
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        contentResolver.query(
            uri, arrayOf(ContactsContract.PhoneLookup._ID), null, null, null
        )?.use { it.count > 0 } ?: false
    } catch (e: SecurityException) { false }

    // ------------------------------------------------------- persistent link
    /** Bring up (or keep up) the persistent WebSocket link to the server.
     *  Uses the last known address immediately if we have one, otherwise scans
     *  the Wi-Fi for the server. A background watchdog keeps it healthy. */
    private fun startLink() {
        scheduleLinkWatch()
        // Idempotent: once a client exists it manages its own reconnection (and
        // the watchdog re-discovers if the address goes stale), so repeated
        // calls from onStartCommand/onResume don't thrash the connection.
        if (client != null) return
        disconnectedSince = System.currentTimeMillis()
        val stored = storedUrl()
        if (stored != null) connectTo(stored) else discoverThenConnect()
    }

    /** Open a fresh persistent link to a specific server URL. */
    private fun connectTo(url: String) {
        val phone = normalizePhone(url)
        linkServerHost = hostOf(phone)
        client?.close()
        setLink("Connecting to $linkServerHost…", ok = false)
        EventLog.log(this, "connecting to server: $linkServerHost")
        client = AnalysisClient(
            serverUrl = phone,
            onAnalysis = ::onAnalysis,
            onState = ::onLinkState,
            // Idle: unbound (Wi-Fi is the default route). During a call: pin to
            // Wi-Fi in case the default route has moved to cellular.
            socketFactoryProvider = {
                if (active.get()) Net.wifiSocketFactory(this@ProtectionService) else null
            },
        ).also {
            it.connect()
            if (active.get()) it.startCall()   // reconnected mid-call
        }
    }

    /** Scan the Wi-Fi for the server, then connect to whatever answers. */
    private fun discoverThenConnect() {
        if (!discovering.compareAndSet(false, true)) return
        setLink("Searching for the server on Wi-Fi…", ok = false)
        EventLog.log(this, "searching for server on Wi-Fi…")
        Thread {
            val found = ServerDiscovery.discover()
            main.post {
                discovering.set(false)
                if (found != null) {
                    saveUrl(found)
                    EventLog.log(this, "found server: ${hostOf(found)}")
                    connectTo(found)
                } else {
                    val stored = storedUrl()
                    if (stored != null && client == null) {
                        connectTo(stored)   // fall back to the last known address
                    } else {
                        setLink("No server found on this Wi-Fi — is it running?", ok = false)
                        EventLog.log(this, "no server found on this Wi-Fi")
                    }
                }
            }
        }.start()
    }

    /** Periodic health check: if the link is down for a while, the server's
     *  address may have changed — re-scan and reconnect. Runs for the life of
     *  the service. */
    private fun scheduleLinkWatch() {
        if (linkWatch != null) return
        val w = object : Runnable {
            override fun run() {
                if (!isRunning) return
                val connected = client?.isConnected() == true
                if (!connected && !discovering.get()) {
                    if (client == null) {
                        val stored = storedUrl()
                        if (stored != null) connectTo(stored) else discoverThenConnect()
                    } else if (disconnectedSince != 0L &&
                        System.currentTimeMillis() - disconnectedSince > 10_000) {
                        // Same-address reconnect has had 10s; refresh the address.
                        disconnectedSince = System.currentTimeMillis()
                        discoverThenConnect()
                    }
                }
                main.postDelayed(this, 6000)
            }
        }
        linkWatch = w
        main.postDelayed(w, 6000)
    }

    /** Analysis + alerts pushed down the link by the server (only during a
     *  call, since the server's mic only runs while a call is active). */
    private fun onAnalysis(a: AnalysisClient.Analysis) {
        if (overlayVisible) overlay?.setRisk(a.risk, a.scamType)
        if (a.transcript.isNotBlank()) {
            silentChunks = 0
            EventLog.log(this, "heard: ${a.transcript.take(80)}")
        } else {
            silentChunks++
            // Sustained silence means the LAPTOP mic isn't hearing the caller —
            // almost always because the call isn't on speaker (or the phone is
            // too far from the computer).
            if (silentChunks == 4 || (silentChunks > 4 && silentChunks % 8 == 0)) {
                EventLog.log(this, "server hears no speech (~${silentChunks * 25 / 10}s) " +
                    "— put the call on SPEAKER near the computer")
                if (overlayVisible) overlay?.setHint(HINT_SPEAKER)
            }
        }
        a.alerts.firstOrNull()?.let {
            if (overlayVisible) overlay?.showAlert(it.title, it.message)
            notifyAlert(it.title, it.message)
            EventLog.log(this, "ALERT: ${it.title}")
        }
    }

    /** Link state transitions -> user-visible status + overlay hints. */
    private fun onLinkState(s: String) {
        Log.i(TAG, "server: $s")
        when {
            s == "connected" -> {
                disconnectedSince = 0
                EventLog.log(this, "connected to server")
                setLink("Connected — waiting for calls", ok = true)
                if (overlayVisible) overlay?.setHint(null)
            }
            s == "ready" -> setLink("Connected — ready for calls", ok = true)
            s == "listening" -> {
                EventLog.log(this, "server is listening on the computer's microphone")
                setLink("Listening on the computer's microphone", ok = true)
                if (overlayVisible && silentChunks < 4) overlay?.setHint(null)
            }
            s == "listen-idle" -> setLink("Connected — ready for calls", ok = true)
            s.startsWith("listen_error") -> {
                EventLog.log(this, "server can't open its microphone: ${s.substringAfter(": ")}")
                setLink("Computer microphone unavailable — check the server", ok = false)
                if (overlayVisible) overlay?.setHint(
                    "Computer microphone unavailable — check the server")
            }
            s == "closed" || s == "reconnecting" || s.startsWith("error") -> {
                if (disconnectedSince == 0L) disconnectedSince = System.currentTimeMillis()
                setLink("Reconnecting to the server…", ok = false)
                if (overlayVisible && active.get()) overlay?.setHint(
                    "Reconnecting to the AlertSphere computer…")
            }
        }
    }

    private fun setLink(msg: String, ok: Boolean) {
        linkStatus = msg
        linkOk = ok
    }

    // ------------------------------------------------------------ protection
    private fun startProtection() {
        if (active.get()) return
        active.set(true)
        silentChunks = 0
        Log.i(TAG, "call answered — protection ON")
        EventLog.log(this, "call ANSWERED ($callerNumber)")

        if (overlay == null) {
            overlay = AlertOverlay(this, onEndCall = ::endCall)
            overlayVisible = overlay?.show() == true
        }
        if (!overlayVisible) {
            Log.w(TAG, "overlay unavailable — alerts will use notifications")
            EventLog.log(this, "overlay FAILED — using notifications instead")
        }

        // Persistent link is normally already up; make sure, then tell the
        // server to begin listening on the laptop mic.
        if (client == null) startLink()
        client?.startCall()
        EventLog.log(this, "asked server to start listening (put call on SPEAKER)")

        scheduleSpeakerEnforcement()
    }

    // ------------------------------------------------------------ speaker
    /** Telecom keeps re-routing audio for the first seconds of a call, so a
     *  single toggle right at answer usually gets reverted. Retry on a
     *  schedule, then keep watching and guide the user if it never sticks.
     *  Speaker is essential here: it is how the laptop hears the caller. */
    private fun scheduleSpeakerEnforcement() {
        for (delay in longArrayOf(0, 500, 1500, 3000)) {
            main.postDelayed({ if (active.get()) trySpeakerOn() }, delay)
        }
        var hintTicks = 0
        val watcher = object : Runnable {
            override fun run() {
                if (!active.get()) return
                if (isSpeakerOn()) {
                    hintTicks = 0
                    // Speaker is on; clear the speaker hint unless the server is
                    // still reporting silence (handled in onAnalysis).
                    if (overlayVisible && silentChunks < 4) overlay?.setHint(null)
                } else {
                    trySpeakerOn()
                    if (!isSpeakerOn()) {
                        hintTicks++
                        if (overlayVisible) {
                            val msg = if (hintTicks >= 5)
                                "Turn on SPEAKER so the computer can hear the caller"
                            else HINT_SPEAKER
                            overlay?.setHint(msg)
                            if (hintTicks % 3 == 1) overlay?.pulseHint()
                        }
                        if (hintTicks == 3) {
                            EventLog.log(this@ProtectionService,
                                "speaker still OFF after 6s — tap Speaker on the call " +
                                "screen so the computer can hear the caller")
                        }
                    }
                }
                main.postDelayed(this, 2000)
            }
        }
        speakerWatcher = watcher
        main.postDelayed(watcher, 3500)
    }

    private fun trySpeakerOn() {
        val am = getSystemService(AudioManager::class.java)
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                am.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let { am.setCommunicationDevice(it) }
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            }
        } catch (e: Exception) {
            Log.w(TAG, "speaker toggle failed: ${e.message}")
        }
    }

    private fun isSpeakerOn(): Boolean {
        val am = getSystemService(AudioManager::class.java)
        return try {
            if (Build.VERSION.SDK_INT >= 31) {
                am.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn
            }
        } catch (e: Exception) { false }
    }

    // ------------------------------------------------------------ teardown
    private fun endCall() {
        try {
            getSystemService(TelecomManager::class.java).endCall()
        } catch (e: SecurityException) {
            Log.w(TAG, "no permission to end call", e)
        }
    }

    /** Ends the CURRENT call's session. The persistent link and the service
     *  itself stay alive for the next call. */
    private fun stopProtection() {
        armed = false
        silentChunks = 0
        if (!active.getAndSet(false) && overlay == null) return
        Log.i(TAG, "call ended — protection OFF")
        EventLog.log(this, "call ENDED — protection off")
        speakerWatcher?.let { main.removeCallbacks(it) }
        speakerWatcher = null
        client?.endCall()          // keep the persistent link open for next call
        overlay?.hide(); overlay = null; overlayVisible = false
    }

    override fun onDestroy() {
        isRunning = false
        instance = null
        active.set(false)
        speakerWatcher?.let { main.removeCallbacks(it) }
        linkWatch?.let { main.removeCallbacks(it) }
        linkWatch = null
        client?.close(); client = null
        overlay?.hide()
        callback?.let { telephony?.unregisterTelephonyCallback(it) }
        legacyListener?.let {
            @Suppress("DEPRECATION")
            telephony?.listen(it, PhoneStateListener.LISTEN_NONE)
        }
        EventLog.log(this, "guardian service destroyed — protection is OFF until app reopens")
        super.onDestroy()
    }

    // ------------------------------------------------------------ url helpers
    private fun storedUrl(): String? =
        getSharedPreferences("alertsphere", MODE_PRIVATE)
            .getString("server_url", null)?.takeIf { it.isNotBlank() }

    private fun saveUrl(url: String) {
        getSharedPreferences("alertsphere", MODE_PRIVATE).edit()
            .putString("server_url", url).apply()
    }

    /** Normalize any stored/entered URL to the phone control endpoint, so older
     *  installs that saved a /ws/analyze URL keep working. */
    private fun normalizePhone(url: String): String =
        url.substringBefore("/ws/").trimEnd('/') + "/ws/phone"

    private fun hostOf(url: String): String =
        url.substringAfter("://", url).substringBefore("/ws/").trimEnd('/')

    // ------------------------------------------------------------ notifications
    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(
            CHANNEL, "Call protection", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(
            CHANNEL_ALERTS, "Fraud alerts", NotificationManager.IMPORTANCE_HIGH))
        val notif: Notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("AlertSphere protection is running")
            .setContentText("Watching for unknown calls — the phone records nothing")
            .setOngoing(true)
            .build()
        // Microphone type keeps the foreground service in a stable, verified
        // configuration on Android 14. The phone doesn't actually record —
        // detection audio is captured on the laptop.
        startForeground(NOTIF_ID, notif,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    }

    private fun notifyAlert(title: String, message: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val n = Notification.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(Notification.BigTextStyle().bigText(message))
            .setCategory(Notification.CATEGORY_ALARM)
            .build()
        nm.notify(alertNotifId++, n)
    }

    companion object {
        @Volatile var isRunning = false
            private set

        // Live connection state, polled by the UI so the app shows exactly what
        // the guardian is doing (connecting / connected / searching / offline).
        @Volatile var linkStatus: String = "Starting…"
            private set
        @Volatile var linkOk: Boolean = false
            private set
        @Volatile var linkServerHost: String? = null
            private set

        @Volatile private var instance: ProtectionService? = null

        /** UI action: re-scan the Wi-Fi for the server right now. */
        fun rescan() = instance?.let { s -> s.main.post { s.discoverThenConnect() } }

        /** UI action: connect to a manually-entered server address. */
        fun useServer(url: String) = instance?.let { s ->
            s.saveUrl(url); s.main.post { s.connectTo(url) }
        }

        const val DEFAULT_URL = "ws://192.168.0.100:8000/ws/phone"
        private const val TAG = "AlertSphere.Protect"
        private const val CHANNEL = "protection"
        private const val CHANNEL_ALERTS = "fraud_alerts"
        private const val NOTIF_ID = 7
        private const val HINT_SPEAKER =
            "Put the call on SPEAKER so the computer can hear the caller"
    }
}
