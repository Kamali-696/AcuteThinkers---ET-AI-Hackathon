package com.alertsphere.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.alertsphere.app.service.ProtectionService

// ---------------------------------------------------------------- palette
// Mirrors the web console design system exactly.
private val Bg = Color(0xFF0A0E1A)
private val Panel = Color(0xFF111726)
private val PanelLine = Color(0xFF232C45)
private val TextPrimary = Color(0xFFE6EAF5)
private val TextMuted = Color(0xFF7D87A3)
private val Accent = Color(0xFF4F6EF7)
private val Safe = Color(0xFF10B981)
private val Warn = Color(0xFFF59E0B)
private val Danger = Color(0xFFEF4444)

/**
 * Two states:
 *  - Setup wizard: shown until every required permission/setting is granted.
 *  - Console: guardian status, analysis server, diagnostics, privacy.
 * Opening this screen also (re)starts the persistent guardian service —
 * the foreground context is the only reliably allowed place to start it.
 */
class MainActivity : ComponentActivity() {

    private var refresh by mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme(colorScheme = darkColorScheme()) { Root() } }
    }

    override fun onResume() {
        super.onResume()
        refresh++  // re-check all permissions whenever we come back
        startGuardianIfReady()
    }

    private fun startGuardianIfReady() {
        if (SetupChecker.allGranted(this)) {
            ContextCompat.startForegroundService(
                this, Intent(this, ProtectionService::class.java))
        }
    }

    /** Converts the ws:// analysis URL to the /health endpoint and pings it,
     *  so the user can verify phone-to-laptop connectivity BEFORE a real call. */
    private fun testConnection(wsUrl: String, done: (Boolean, String) -> Unit) {
        val healthUrl = wsUrl
            .replace("wss://", "https://").replace("ws://", "http://")
            .substringBefore("/ws/") + "/health"
        val client = okhttp3.OkHttpClient.Builder()
            .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val req = okhttp3.Request.Builder().url(healthUrl).build()
        client.newCall(req).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) =
                done(false, e.message ?: "unreachable")
            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) =
                response.use { done(it.isSuccessful, "HTTP ${it.code}") }
        })
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh++
        startGuardianIfReady()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        refresh++
        startGuardianIfReady()
    }

    // ---------------------------------------------------------------- root
    @Composable
    fun Root() {
        refresh // read so recomposition happens on permission changes
        val allDone = SetupChecker.allGranted(this)
        Surface(Modifier.fillMaxSize(), color = Bg) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 18.dp)
            ) {
                Spacer(Modifier.height(20.dp))
                TopBar(allDone)
                Spacer(Modifier.height(6.dp))
                HorizontalDivider(color = PanelLine, thickness = 1.dp)
                Spacer(Modifier.height(16.dp))
                if (allDone) Console() else SetupWizard()
            }
        }
    }

    @Composable
    fun TopBar(allDone: Boolean) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row {
                    Text("ALERT", fontSize = 19.sp, letterSpacing = 3.sp,
                        fontWeight = FontWeight.ExtraBold, color = TextPrimary)
                    Text("SPHERE", fontSize = 19.sp, letterSpacing = 3.sp,
                        fontWeight = FontWeight.ExtraBold, color = Accent)
                }
                Text("REAL-TIME CALL FRAUD INTELLIGENCE", fontSize = 9.sp,
                    letterSpacing = 2.sp, color = TextMuted)
            }
            val guardianUp = ProtectionService.isRunning
            val (dotColor, label) = when {
                allDone && guardianUp -> Safe to "GUARDIAN ACTIVE"
                allDone -> Warn to "STARTING…"
                else -> Warn to "SETUP REQUIRED"
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .border(1.dp, PanelLine, RoundedCornerShape(99.dp))
                    .padding(horizontal = 12.dp, vertical = 7.dp),
            ) {
                Box(Modifier.size(7.dp).background(dotColor, CircleShape))
                Spacer(Modifier.width(7.dp))
                Text(label, color = TextMuted, fontSize = 10.sp, letterSpacing = 1.sp)
            }
        }
    }

    // ---------------------------------------------------------------- setup
    @Composable
    fun SetupWizard() {
        val ctx = this
        Text("Complete each step below. Protection activates automatically " +
            "when everything is granted.",
            color = TextMuted, fontSize = 13.sp)
        Spacer(Modifier.height(14.dp))
        // isGranted() reads system state Compose can't observe. Snapshot all
        // states keyed on `refresh` so returning from Settings recomputes
        // them and the rows actually update.
        val granted = remember(refresh) { SetupChecker.items.map { it.isGranted(ctx) } }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            itemsIndexed(SetupChecker.items) { index, item ->
                val ok = granted[index]
                Card(
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = Panel),
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp, if (ok) Safe.copy(alpha = .45f) else PanelLine),
                ) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(10.dp).background(
                            if (ok) Safe else Color(0xFF64748B), CircleShape))
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(item.title, color = TextPrimary,
                                fontWeight = FontWeight.Bold, fontSize = 14.5.sp)
                            Text(item.why, color = TextMuted, fontSize = 12.sp,
                                lineHeight = 16.sp)
                        }
                        if (!ok) {
                            Spacer(Modifier.width(8.dp))
                            Button(
                                onClick = { item.request(ctx) },
                                colors = ButtonDefaults.buttonColors(containerColor = Accent),
                                shape = RoundedCornerShape(10.dp),
                            ) { Text("Enable", fontSize = 13.sp) }
                        }
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- console
    @Composable
    fun Console() {
        val prefs = getSharedPreferences("alertsphere", MODE_PRIVATE)
        var url by remember {
            mutableStateOf(prefs.getString("server_url", ProtectionService.DEFAULT_URL)!!)
        }
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // ---- status card
            Card(
                Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Panel),
                border = androidx.compose.foundation.BorderStroke(1.dp, Safe.copy(alpha = .5f)),
            ) {
                Column(Modifier.padding(20.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(10.dp).background(Safe, CircleShape))
                        Spacer(Modifier.width(10.dp))
                        Text("PROTECTED", color = Safe, letterSpacing = 2.sp,
                            fontWeight = FontWeight.ExtraBold, fontSize = 17.sp)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "When an unknown number calls, a guardian sphere appears on " +
                        "your call screen. Answer normally — the moment the caller " +
                        "asks for an OTP, PIN, password or money, you get an instant " +
                        "red alert with the scam identified by name.",
                        color = Color(0xFFB9C4DE), fontSize = 13.sp, lineHeight = 19.sp)
                    Spacer(Modifier.height(10.dp))
                    Text("COVERAGE — 18 SCAM PATTERNS",
                        color = TextMuted, fontSize = 9.5.sp, letterSpacing = 1.5.sp)
                    Text(
                        "Digital arrest · KYC · card fraud · UPI refund · courier/customs · " +
                        "remote access · utility · lottery · job tasks · investment · loan apps · " +
                        "family emergency · sextortion · romance · tax schemes · SIM swap · " +
                        "marketplace · insurance",
                        color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
                }
            }

            // ---- server card
            Card(
                Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Panel),
                border = androidx.compose.foundation.BorderStroke(1.dp, PanelLine),
            ) {
                Column(Modifier.padding(20.dp)) {
                    Text("ANALYSIS SERVER", color = TextMuted, fontSize = 10.sp,
                        letterSpacing = 1.5.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(10.dp))

                    var findState by remember { mutableStateOf<Pair<String, Color>?>(null) }
                    Button(
                        onClick = {
                            findState = "Searching this network…" to TextMuted
                            Thread {
                                val found = com.alertsphere.app.net.ServerDiscovery.discover()
                                runOnUiThread {
                                    if (found != null) {
                                        url = found
                                        prefs.edit().putString("server_url", found).apply()
                                        findState = "Found: $found" to Safe
                                    } else {
                                        findState = "No AlertSphere server found on this " +
                                            "Wi-Fi — enter the address manually below" to Danger
                                    }
                                }
                            }.start()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = Accent),
                        shape = RoundedCornerShape(10.dp),
                    ) { Text("Find server on this network", fontSize = 13.5.sp) }
                    findState?.let { (msg, color) ->
                        Spacer(Modifier.height(6.dp))
                        Text(msg, color = color, fontSize = 11.5.sp, lineHeight = 15.sp)
                    }

                    Spacer(Modifier.height(14.dp))
                    Text("OR ENTER MANUALLY", color = TextMuted, fontSize = 9.sp,
                        letterSpacing = 1.5.sp)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = url, onValueChange = {
                            url = it
                            prefs.edit().putString("server_url", it).apply()
                        },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        textStyle = androidx.compose.ui.text.TextStyle(
                            fontSize = 13.sp, fontFamily = FontFamily.Monospace),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Accent,
                            unfocusedBorderColor = PanelLine),
                    )
                    Spacer(Modifier.height(10.dp))
                    var testState by remember { mutableStateOf<Pair<String, Color>?>(null) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            onClick = {
                                testState = "Checking…" to TextMuted
                                testConnection(url) { ok, detail ->
                                    runOnUiThread {
                                        testState = if (ok) "Connected — brain is ready" to Safe
                                        else "Failed: $detail" to Danger
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Accent),
                            shape = RoundedCornerShape(10.dp),
                        ) { Text("Test connection", fontSize = 13.sp) }
                        Spacer(Modifier.width(12.dp))
                        testState?.let { (msg, color) ->
                            Text(msg, color = color, fontSize = 12.sp)
                        }
                    }
                }
            }

            // ---- diagnostics card
            Card(
                Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Panel),
                border = androidx.compose.foundation.BorderStroke(1.dp, PanelLine),
            ) {
                Column(Modifier.padding(20.dp)) {
                    refresh // recompute log lines whenever we resume
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("DIAGNOSTICS", color = TextMuted, fontSize = 10.sp,
                            letterSpacing = 1.5.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f))
                        TextButton(onClick = { refresh++ }) {
                            Text("Refresh", color = Accent, fontSize = 12.sp) }
                        TextButton(onClick = { EventLog.clear(this@MainActivity); refresh++ }) {
                            Text("Clear", color = TextMuted, fontSize = 12.sp) }
                    }
                    val events = EventLog.read(this@MainActivity)
                    if (events.isEmpty()) {
                        Text("No events yet. Make a test call from an unknown " +
                            "number and check back here.",
                            color = Warn, fontSize = 12.sp)
                    } else {
                        events.take(14).forEach { line ->
                            Text(line, color = Color(0xFFAEB8D6), fontSize = 10.5.sp,
                                lineHeight = 15.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }

            // ---- privacy card
            Card(
                Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Panel),
                border = androidx.compose.foundation.BorderStroke(1.dp, PanelLine),
            ) {
                Column(Modifier.padding(20.dp)) {
                    Text("PRIVACY", color = TextMuted, fontSize = 10.sp,
                        letterSpacing = 1.5.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    listOf(
                        "Calls from saved contacts are never monitored",
                        "Audio is analyzed live and never stored",
                        "A visible notification is always shown while protecting",
                        "Runs entirely on your own device and server",
                    ).forEach {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(4.dp).background(TextMuted, CircleShape))
                            Spacer(Modifier.width(8.dp))
                            Text(it, color = TextMuted, fontSize = 12.sp, lineHeight = 19.sp)
                        }
                    }
                }
            }
        }
    }
}
