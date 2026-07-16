package com.alertsphere.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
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
import androidx.core.content.ContextCompat
import com.alertsphere.app.EventLog
import com.alertsphere.app.net.AnalysisClient
import com.alertsphere.app.overlay.AlertOverlay
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Persistent guardian service — started ONCE from the foreground (MainActivity,
 * while the app is open) and stays alive continuously, listening to telephony
 * state internally for the rest of its life.
 *
 * WHY: the original design started a fresh service PER CALL from a
 * BroadcastReceiver/CallScreeningService callback. On real devices this
 * throws ForegroundServiceStartNotAllowedException (Android 12+) — starting
 * a foreground service from a background trigger is not a reliably granted
 * exemption, confirmed by testing on real hardware. Starting the service
 * exactly once, from an Activity the user is actively looking at, sidesteps
 * the restriction entirely: that IS an unconditionally-allowed context. From
 * then on the SAME service instance just watches call state — no further
 * service starts are ever needed, so the restriction never applies again.
 *
 * PhoneStateReceiver still exists as a NUMBER SOURCE (broadcasts reliably
 * deliver the incoming number across API levels via READ_CALL_LOG), writing
 * it to SharedPreferences for this service to read the moment it sees
 * RINGING — it no longer tries to start any service itself.
 *
 * Other reliability notes (each earned by a real failure mode):
 *  - Speakerphone is retried several times AFTER answer, because telecom is
 *    still routing audio in the first moments of a call and an immediate
 *    toggle often gets silently reverted. A watcher then keeps checking and
 *    shows a "Turn on Speaker" hint if an OEM blocked the toggle.
 *  - AudioRecord tries VOICE_RECOGNITION first (cleaner during calls on many
 *    OEMs), then MIC, verifying initialization before use.
 *  - If the overlay can't be shown, alerts fall back to heads-up
 *    notifications so warnings still reach the user during the call.
 */
class ProtectionService : Service() {

    private var overlay: AlertOverlay? = null
    private var overlayVisible = false
    private var client: AnalysisClient? = null
    private var telephony: TelephonyManager? = null
    private var callback: TelephonyCallback? = null      // API 31+
    private var legacyListener: PhoneStateListener? = null // API 29-30
    private val capturing = AtomicBoolean(false)
    private var armed = false           // true = current ring is from an unknown number
    private var callerNumber: String = "unknown"
    private val main = Handler(Looper.getMainLooper())
    private var speakerWatcher: Runnable? = null
    private var alertNotifId = 100
    private var silentChunks = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        EventLog.log(this, "guardian service starting")
        try {
            startAsForeground()
        } catch (e: Exception) {
            // Should not happen — onCreate() only ever runs as a result of
            // MainActivity starting us from the foreground — but log loudly
            // if it ever does, since it means protection is completely down.
            EventLog.log(this, "GUARDIAN FOREGROUND START FAILED: ${e.javaClass.simpleName}: ${e.message}")
            Log.e(TAG, "startForeground failed in guardian onCreate", e)
        }
        watchCallState()
        EventLog.log(this, "guardian listening for calls")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Idempotent: MainActivity may call this every time the Home screen
        // is shown. onCreate() already did all the setup; nothing more to do.
        return START_STICKY
    }

    // ------------------------------------------------------------ call state
    // TelephonyCallback (API 31+) replaced PhoneStateListener, but plenty of
    // real devices in the field still run Android 10/11 (API 29-30), where
    // TelephonyCallback doesn't exist. Using it unconditionally would throw
    // NoClassDefFoundError the instant a call arrives on those phones, so we
    // branch on SDK level and keep both paths. Registered ONCE, for the
    // lifetime of this service — never re-registered per call.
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

        // Show the guardian sphere the moment an unknown call is SENSED —
        // while it is still ringing — so the user sees protection is on
        // before they even answer.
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
    }

    private fun isSavedContact(number: String): Boolean = try {
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        contentResolver.query(
            uri, arrayOf(ContactsContract.PhoneLookup._ID), null, null, null
        )?.use { it.count > 0 } ?: false
    } catch (e: SecurityException) { false }

    // ------------------------------------------------------------ protection
    private fun startProtection() {
        if (capturing.get()) return
        Log.i(TAG, "call answered — protection ON")
        EventLog.log(this, "call ANSWERED ($callerNumber) — starting capture + overlay")

        // Sphere is usually already up from the RINGING state; create it here
        // only if the ring was missed (e.g. call answered from another device).
        if (overlay == null) {
            overlay = AlertOverlay(this, onEndCall = ::endCall)
            overlayVisible = overlay?.show() == true
        }
        if (!overlayVisible) {
            Log.w(TAG, "overlay unavailable — alerts will use notifications")
            EventLog.log(this, "overlay FAILED — using notifications instead")
        }

        val url = getSharedPreferences("alertsphere", MODE_PRIVATE)
            .getString("server_url", DEFAULT_URL)!!
        client = AnalysisClient(
            serverUrl = url,
            onAnalysis = { a ->
                if (overlayVisible) overlay?.setRisk(a.risk, a.scamType)
                // Live transcript visibility: log what was actually heard so
                // the user can confirm audio is reaching the brain, instead
                // of guessing from a risk color alone.
                if (a.transcript.isNotBlank()) {
                    silentChunks = 0
                    EventLog.log(this, "heard: ${a.transcript.take(80)}")
                } else {
                    silentChunks++
                    // ~10s of pure silence while capturing almost always means
                    // the caller's voice never reached the mic — usually a
                    // missing speakerphone. Surface it plainly instead of a
                    // confusing "safe" verdict with no explanation.
                    if (silentChunks == 4 || (silentChunks > 4 && silentChunks % 8 == 0)) {
                        EventLog.log(this, "no speech heard for ~${silentChunks * 25 / 10}s " +
                            "— confirm Speaker is ON so the mic can hear the caller")
                    }
                }
                // Alerts go through BOTH channels: the on-call banner (if the
                // overlay is up) AND a heads-up notification with sound — so a
                // warning still lands even when the overlay is blocked or the
                // user is looking at another screen during the call.
                a.alerts.firstOrNull()?.let {
                    if (overlayVisible) overlay?.showAlert(it.title, it.message)
                    notifyAlert(it.title, it.message)
                    EventLog.log(this, "ALERT: ${it.title}")
                }
            },
            onState = { s ->
                Log.i(TAG, "brain: $s")
                if (s == "ready" || s.startsWith("error") || s.startsWith("gave up"))
                    EventLog.log(this, "brain: $s")
            },
        ).also { it.connect() }

        if (!hasMicPermission()) {
            Log.e(TAG, "RECORD_AUDIO permission missing — cannot capture")
            if (overlayVisible) {
                overlay?.setHint("Microphone permission missing — open AlertSphere to fix")
            } else {
                notifyAlert("AlertSphere cannot hear this call",
                    "Microphone permission is missing. Open the app and complete setup.")
            }
            return
        }

        capturing.set(true)
        scheduleSpeakerEnforcement()
        thread(name = "audio-capture") { captureLoop() }
    }

    private fun hasMicPermission() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun captureLoop() {
        val recorder = createRecorder()
        if (recorder == null) {
            Log.e(TAG, "could not initialize any audio source")
            main.post {
                if (overlayVisible) overlay?.setHint("Cannot access microphone on this device")
                else notifyAlert("AlertSphere cannot hear this call",
                    "The microphone could not be opened during the call.")
            }
            return
        }
        val buf = ByteArray(SAMPLE_RATE / 5 * 2) // 200 ms packets
        // Raw amplitude tracking, independent of the AI pipeline: tells us
        // whether the mic is capturing ANY real sound level at all, which
        // narrows "silence" down to either (a) genuinely no audio reaching
        // the mic — a speaker/OEM-muting problem — or (b) audio IS arriving
        // but something downstream (STT/VAD) isn't recognizing it as speech.
        var peakSinceLog = 0
        var readsSinceLog = 0
        var lastLogAt = System.currentTimeMillis()
        try {
            recorder.startRecording()
            while (capturing.get()) {
                val n = recorder.read(buf, 0, buf.size)
                if (n > 0) {
                    client?.sendAudio(buf, n)
                    var peak = 0
                    var i = 0
                    while (i + 1 < n) {
                        val sample = (buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)
                        val abs = kotlin.math.abs(sample.toShort().toInt())
                        if (abs > peak) peak = abs
                        i += 2
                    }
                    if (peak > peakSinceLog) peakSinceLog = peak
                    readsSinceLog++
                    if (System.currentTimeMillis() - lastLogAt > 5000) {
                        val pct = (peakSinceLog * 100 / 32767)
                        EventLog.log(this, "mic level: peak=$pct% over $readsSinceLog reads " +
                            if (pct < 2) "— essentially silent, mic isn't hearing the caller"
                            else if (pct < 8) "— very quiet, may be too faint to transcribe"
                            else "— audio is present")
                        peakSinceLog = 0; readsSinceLog = 0; lastLogAt = System.currentTimeMillis()
                    }
                } else if (n < 0) { Log.w(TAG, "recorder read=$n"); break }
            }
        } catch (e: Exception) {
            Log.e(TAG, "capture failed", e)
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
        }
    }

    /** MIC first: Samsung and some other OEMs specifically attenuate/mute
     *  VOICE_RECOGNITION during an active call as an anti-eavesdropping
     *  measure, which silently produces near-empty audio even with speaker
     *  on — confirmed by real-device testing here. Plain MIC is the more
     *  "raw" source and less likely to have that OEM-specific suppression.
     *  VOICE_RECOGNITION remains as a fallback for devices where it's fine. */
    @Suppress("MissingPermission")
    private fun createRecorder(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val sources = intArrayOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
        )
        for (source in sources) {
            try {
                val r = AudioRecord(source, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, SAMPLE_RATE))
                if (r.state == AudioRecord.STATE_INITIALIZED) {
                    val name = if (source == MediaRecorder.AudioSource.MIC) "MIC" else "VOICE_RECOGNITION"
                    Log.i(TAG, "audio source $source initialized")
                    EventLog.log(this, "audio source: $name")
                    return r
                }
                r.release()
            } catch (e: Exception) {
                Log.w(TAG, "audio source $source failed: ${e.message}")
            }
        }
        return null
    }

    // ------------------------------------------------------------ speaker
    /** Telecom keeps re-routing audio for the first seconds of a call, so a
     *  single toggle right at answer usually gets reverted. Retry on a
     *  schedule, then keep watching and guide the user if it never sticks. */
    private fun scheduleSpeakerEnforcement() {
        for (delay in longArrayOf(0, 500, 1500, 3000)) {
            main.postDelayed({ if (capturing.get()) trySpeakerOn() }, delay)
        }
        var hintTicks = 0
        val watcher = object : Runnable {
            override fun run() {
                if (!capturing.get()) return
                if (isSpeakerOn()) {
                    hintTicks = 0
                    if (overlayVisible) overlay?.setHint(null)
                } else {
                    trySpeakerOn()
                    if (!isSpeakerOn()) {
                        hintTicks++
                        if (overlayVisible) {
                            val msg = if (hintTicks >= 5)
                                "Still can't hear the caller — TAP Speaker now"
                            else "Turn on Speaker so AlertSphere can hear the caller"
                            overlay?.setHint(msg)
                            // Re-vibrate every ~6s while unresolved — a hint the
                            // user can silently miss otherwise, and without
                            // speaker the mic hears nothing at all.
                            if (hintTicks % 3 == 1) overlay?.pulseHint()
                        }
                        if (hintTicks == 3) {
                            EventLog.log(this@ProtectionService,
                                "speaker still OFF after 6s — this OEM may block " +
                                "auto-enable; tap Speaker manually on the call screen")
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

    /** Ends the CURRENT call's capture/overlay session. The service itself
     *  (and its call-state listener) stays alive for the next call. */
    private fun stopProtection() {
        armed = false
        silentChunks = 0
        if (!capturing.getAndSet(false) && overlay == null) return
        Log.i(TAG, "call ended — protection OFF")
        EventLog.log(this, "call ENDED — protection off")
        speakerWatcher?.let { main.removeCallbacks(it) }
        speakerWatcher = null
        client?.end(); client = null
        overlay?.hide(); overlay = null; overlayVisible = false
    }

    override fun onDestroy() {
        isRunning = false
        capturing.set(false)
        speakerWatcher?.let { main.removeCallbacks(it) }
        overlay?.hide()
        callback?.let { telephony?.unregisterTelephonyCallback(it) }
        legacyListener?.let {
            @Suppress("DEPRECATION")
            telephony?.listen(it, PhoneStateListener.LISTEN_NONE)
        }
        EventLog.log(this, "guardian service destroyed — protection is OFF until app reopens")
        super.onDestroy()
    }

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
            .setContentText("Watching for unknown calls — audio is never stored")
            .setOngoing(true)
            .build()
        // Microphone type ONLY — Android 14 rejects phoneCall for non-dialer
        // apps (validateForegroundServiceType, verified on a real Galaxy A33).
        startForeground(NOTIF_ID, notif,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    }

    /** Heads-up notification fallback when the overlay can't be drawn. */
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
        const val DEFAULT_URL = "ws://10.31.6.85:8000/ws/analyze"
        private const val TAG = "AlertSphere.Protect"
        private const val CHANNEL = "protection"
        private const val CHANNEL_ALERTS = "fraud_alerts"
        private const val NOTIF_ID = 7
        private const val SAMPLE_RATE = 16000
    }
}
