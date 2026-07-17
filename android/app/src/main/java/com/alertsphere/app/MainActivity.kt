package com.alertsphere.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.alertsphere.app.service.ProtectionService
import com.alertsphere.app.sms.OnDeviceSms
import com.alertsphere.app.sms.Sms
import com.alertsphere.app.sms.SmsInbox
import kotlinx.coroutines.delay

// ---------------------------------------------------------------- palette
// Mirrors the web console design system exactly.
private val Bg = Color(0xFF0A0E1A)
private val Panel = Color(0xFF111726)
private val Panel2 = Color(0xFF161E31)
private val PanelLine = Color(0xFF232C45)
private val TextPrimary = Color(0xFFE6EAF5)
private val TextSoft = Color(0xFFB9C4DE)
private val TextMuted = Color(0xFF7D87A3)
private val Accent = Color(0xFF4F6EF7)
private val Accent2 = Color(0xFF7C93FF)
private val Safe = Color(0xFF10B981)
private val Warn = Color(0xFFF59E0B)
private val Danger = Color(0xFFEF4444)

// ---------------------------------------------------------------- nav icons
// Drawn (no image assets, no emoji) so the bottom bar matches the brand.
private fun DrawScope.drawShieldIcon(color: Color) {
    val w = size.width; val h = size.height
    val p = Path().apply {
        moveTo(w * 0.5f, h * 0.06f)
        lineTo(w * 0.86f, h * 0.22f)
        lineTo(w * 0.86f, h * 0.5f)
        cubicTo(w * 0.86f, h * 0.76f, w * 0.7f, h * 0.9f, w * 0.5f, h * 0.96f)
        cubicTo(w * 0.3f, h * 0.9f, w * 0.14f, h * 0.76f, w * 0.14f, h * 0.5f)
        lineTo(w * 0.14f, h * 0.22f)
        close()
    }
    drawPath(p, color, style = Stroke(width = w * 0.085f))
    drawLine(color, Offset(w * 0.33f, h * 0.5f), Offset(w * 0.46f, h * 0.63f),
        strokeWidth = w * 0.085f, cap = StrokeCap.Round)
    drawLine(color, Offset(w * 0.46f, h * 0.63f), Offset(w * 0.68f, h * 0.37f),
        strokeWidth = w * 0.085f, cap = StrokeCap.Round)
}

private fun DrawScope.drawEnvelopeIcon(color: Color) {
    val w = size.width; val h = size.height
    val sw = w * 0.08f
    drawRoundRect(
        color = color,
        topLeft = Offset(w * 0.12f, h * 0.24f),
        size = Size(w * 0.76f, h * 0.52f),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.09f, w * 0.09f),
        style = Stroke(width = sw))
    drawLine(color, Offset(w * 0.15f, h * 0.29f), Offset(w * 0.5f, h * 0.54f),
        strokeWidth = sw, cap = StrokeCap.Round)
    drawLine(color, Offset(w * 0.85f, h * 0.29f), Offset(w * 0.5f, h * 0.54f),
        strokeWidth = sw, cap = StrokeCap.Round)
}

/**
 * Two states:
 *  - Setup wizard: shown until every required permission/setting is granted.
 *  - Console: guardian status, live server connection, how-it-works,
 *    diagnostics, privacy.
 * Opening this screen also (re)starts the persistent guardian service — the
 * foreground context is the only reliably allowed place to start it. The
 * service then finds the server and connects on its own.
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
        // Poll the guardian's live state into Compose state so the UI reflects
        // it on its own. Plain @Volatile reads aren't observed by Compose, so we
        // copy them into state each second and pass them down as parameters.
        var link by remember { mutableStateOf(LinkView()) }
        var evTick by remember { mutableStateOf(0) }
        LaunchedEffect(Unit) {
            while (true) {
                link = LinkView(
                    guardianUp = ProtectionService.isRunning,
                    ok = ProtectionService.linkOk,
                    status = ProtectionService.linkStatus,
                    host = ProtectionService.linkServerHost,
                )
                evTick++
                delay(1000)
            }
        }

        var nav by remember { mutableStateOf(0) }
        val allDone = SetupChecker.allGranted(this)
        Surface(Modifier.fillMaxSize(), color = Bg) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 18.dp)
            ) {
                Spacer(Modifier.height(20.dp))
                TopBar(allDone, link)
                Spacer(Modifier.height(10.dp))
                HorizontalDivider(color = PanelLine, thickness = 1.dp)
                if (allDone) {
                    Spacer(Modifier.height(14.dp))
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        when (nav) {
                            0 -> Console(link, evTick)
                            else -> MessagesTab()
                        }
                    }
                    BottomNav(nav) { nav = it }
                } else {
                    Spacer(Modifier.height(16.dp))
                    SetupWizard()
                }
            }
        }
    }

    @Composable
    private fun BottomNav(selected: Int, onSelect: (Int) -> Unit) {
        val items = listOf("Protection", "Messages")
        Column {
            HorizontalDivider(color = PanelLine, thickness = 1.dp)
            Row(
                Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items.forEachIndexed { i, label ->
                    val on = i == selected
                    val tint = if (on) Accent2 else TextMuted
                    Column(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onSelect(i) }
                            .padding(vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Canvas(Modifier.size(22.dp)) {
                            if (i == 0) drawShieldIcon(tint) else drawEnvelopeIcon(tint)
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(label, color = tint, fontSize = 11.sp,
                            fontWeight = if (on) FontWeight.Bold else FontWeight.Medium)
                    }
                }
            }
        }
    }

    /** Request READ_SMS on demand (not part of core call-protection setup). */
    private fun requestSms() {
        ActivityCompat.requestPermissions(
            this, arrayOf(Manifest.permission.READ_SMS), 200)
    }

    private fun smsGranted(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED

    /** Snapshot of the guardian's live connection state for the UI. */
    private data class LinkView(
        val guardianUp: Boolean = false,
        val ok: Boolean = false,
        val status: String = "Starting…",
        val host: String? = null,
    )

    /** Branded shield-check mark, drawn (no image asset, no emoji). */
    @Composable
    fun LogoMark(size: Int = 36) {
        Box(
            Modifier
                .size(size.dp)
                .background(
                    Brush.linearGradient(listOf(Accent, Color(0xFF2A3A8C))),
                    RoundedCornerShape((size / 3).dp)
                ),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size((size * 0.5f).dp)) {
                val w = this.size.width; val h = this.size.height
                val stroke = w * 0.16f
                drawLine(Color.White, Offset(w * 0.12f, h * 0.55f),
                    Offset(w * 0.42f, h * 0.82f), strokeWidth = stroke, cap = StrokeCap.Round)
                drawLine(Color.White, Offset(w * 0.42f, h * 0.82f),
                    Offset(w * 0.9f, h * 0.2f), strokeWidth = stroke, cap = StrokeCap.Round)
            }
        }
    }

    @Composable
    private fun TopBar(allDone: Boolean, link: LinkView) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LogoMark(36)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row {
                    Text("ALERT", fontSize = 19.sp, letterSpacing = 3.sp,
                        fontWeight = FontWeight.ExtraBold, color = TextPrimary)
                    Text("SPHERE", fontSize = 19.sp, letterSpacing = 3.sp,
                        fontWeight = FontWeight.ExtraBold, color = Accent2)
                }
                Text("REAL-TIME CALL FRAUD INTELLIGENCE", fontSize = 8.5.sp,
                    letterSpacing = 2.sp, color = TextMuted)
            }
            val (dotColor, label) = when {
                allDone && link.guardianUp && link.ok -> Safe to "PROTECTED"
                allDone && link.guardianUp -> Warn to "CONNECTING"
                allDone -> Warn to "STARTING"
                else -> Warn to "SETUP"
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
    private fun Console(link: LinkView, evTick: Int) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            StatusCard()
            ServerCard(link)
            HowItWorksCard()
            DiagnosticsCard(evTick)
            PrivacyCard()
        }
    }

    @Composable
    private fun StatusCard() {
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
                    "your call screen. Answer and put the call on SPEAKER — your " +
                    "computer running AlertSphere hears the caller, and the moment " +
                    "they ask for an OTP, PIN, password or money you get an instant " +
                    "red alert with the scam identified by name.",
                    color = TextSoft, fontSize = 13.sp, lineHeight = 19.sp)
                Spacer(Modifier.height(12.dp))
                Text("COVERAGE — 18 SCAM PATTERNS",
                    color = TextMuted, fontSize = 9.5.sp, letterSpacing = 1.5.sp)
                Spacer(Modifier.height(2.dp))
                Text(
                    "Digital arrest · KYC · card fraud · UPI refund · courier/customs · " +
                    "remote access · utility · lottery · job tasks · investment · loan apps · " +
                    "family emergency · sextortion · romance · tax schemes · SIM swap · " +
                    "marketplace · insurance",
                    color = TextMuted, fontSize = 11.sp, lineHeight = 16.sp)
            }
        }
    }

    @Composable
    private fun ServerCard(link: LinkView) {
        var expanded by remember { mutableStateOf(false) }
        var manual by remember {
            mutableStateOf(
                getSharedPreferences("alertsphere", MODE_PRIVATE)
                    .getString("server_url", "") ?: "")
        }
        val ok = link.ok
        val status = link.status
        val host = link.host

        Card(
            Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Panel),
            border = androidx.compose.foundation.BorderStroke(
                1.dp, if (ok) Safe.copy(alpha = .5f) else PanelLine),
        ) {
            Column(Modifier.padding(20.dp)) {
                Text("ANALYSIS SERVER", color = TextMuted, fontSize = 10.sp,
                    letterSpacing = 1.5.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(12.dp))

                // live status row
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).background(if (ok) Safe else Warn, CircleShape))
                    Spacer(Modifier.width(10.dp))
                    Text(if (ok) "CONNECTED" else "CONNECTING",
                        color = if (ok) Safe else Warn, fontWeight = FontWeight.ExtraBold,
                        fontSize = 13.sp, letterSpacing = 1.5.sp)
                    Spacer(Modifier.weight(1f))
                    host?.let {
                        Text(it, color = TextMuted, fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(status, color = TextSoft, fontSize = 12.5.sp, lineHeight = 17.sp)
                Spacer(Modifier.height(6.dp))
                Text("Connects to your AlertSphere computer on this Wi-Fi automatically " +
                    "and stays connected — nothing to set up.",
                    color = TextMuted, fontSize = 11.5.sp, lineHeight = 16.sp)

                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = { ProtectionService.rescan() },
                        colors = ButtonDefaults.buttonColors(containerColor = Accent),
                        shape = RoundedCornerShape(10.dp),
                    ) { Text("Rescan network", fontSize = 13.sp) }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { expanded = !expanded }) {
                        Text(if (expanded) "Hide advanced" else "Advanced",
                            color = Accent2, fontSize = 12.5.sp)
                    }
                }

                if (expanded) {
                    Spacer(Modifier.height(6.dp))
                    Text("ENTER SERVER ADDRESS MANUALLY", color = TextMuted,
                        fontSize = 9.sp, letterSpacing = 1.5.sp)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = manual, onValueChange = { manual = it },
                        placeholder = { Text("ws://192.168.0.100:8000/ws/phone",
                            color = TextMuted, fontSize = 12.sp) },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        textStyle = androidx.compose.ui.text.TextStyle(
                            fontSize = 13.sp, fontFamily = FontFamily.Monospace,
                            color = TextPrimary),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Accent,
                            unfocusedBorderColor = PanelLine),
                    )
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = {
                            val target = manual.trim()
                            if (target.isNotEmpty()) ProtectionService.useServer(target)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = Panel2),
                        shape = RoundedCornerShape(10.dp),
                    ) { Text("Use this address", fontSize = 13.5.sp, color = TextPrimary) }
                }
            }
        }
    }

    @Composable
    private fun HowItWorksCard() {
        Card(
            Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Panel),
            border = androidx.compose.foundation.BorderStroke(1.dp, PanelLine),
        ) {
            Column(Modifier.padding(20.dp)) {
                Text("HOW IT WORKS", color = TextMuted, fontSize = 10.sp,
                    letterSpacing = 1.5.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(14.dp))
                val steps = listOf(
                    "Keep this app open on the same Wi-Fi as your computer — it connects on its own.",
                    "When an unknown number calls, answer it and tap SPEAKER.",
                    "Your computer listens to the caller and flags any fraud instantly on this screen.",
                )
                steps.forEachIndexed { i, text ->
                    Row(verticalAlignment = Alignment.Top) {
                        Box(
                            Modifier.size(24.dp).background(Panel2, CircleShape)
                                .border(1.dp, PanelLine, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("${i + 1}", color = Accent2, fontSize = 12.sp,
                                fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(text, color = TextSoft, fontSize = 12.5.sp, lineHeight = 18.sp,
                            modifier = Modifier.padding(top = 2.dp))
                    }
                    if (i < steps.lastIndex) Spacer(Modifier.height(12.dp))
                }
            }
        }
    }

    @Composable
    private fun DiagnosticsCard(evTick: Int) {
        Card(
            Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Panel),
            border = androidx.compose.foundation.BorderStroke(1.dp, PanelLine),
        ) {
            Column(Modifier.padding(20.dp)) {
                refresh // recompute log lines whenever we resume
                evTick   // and refresh live while the screen is open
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
    }

    @Composable
    private fun PrivacyCard() {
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
                    "The phone never records — your computer listens on speaker",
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

    // ---------------------------------------------------------------- messages
    @Composable
    private fun MessagesTab() {
        val granted = remember(refresh) { smsGranted() }

        val messages = remember { mutableStateOf<List<Sms>>(emptyList()) }
        val loading = remember { mutableStateOf(false) }
        val error = remember { mutableStateOf<String?>(null) }
        val loadedOnce = remember { mutableStateOf(false) }

        fun scan() {
            if (!smsGranted()) return
            loading.value = true; error.value = null
            Thread {
                // Fully on-device: the message text never leaves the phone.
                OnDeviceSms.ensureLoaded(this@MainActivity)
                val list = SmsInbox.read(this@MainActivity, 80)
                if (OnDeviceSms.ready) list.forEach { OnDeviceSms.classify(it) }
                runOnUiThread {
                    loading.value = false
                    error.value = if (OnDeviceSms.ready) null
                                  else "Spam model missing from this build — rebuild the app."
                    messages.value = list.toList()
                    loadedOnce.value = true
                }
            }.start()
        }

        val filter = remember { mutableStateOf(0) }  // 0 all, 1 fraud, 2 spam, 3 safe

        LaunchedEffect(granted) { if (granted && !loadedOnce.value) scan() }

        Column(Modifier.fillMaxSize()) {
            if (!granted) {
                MessagesPermissionCard { requestSms() }
            } else {
                val all = messages.value
                val fraud = all.count { it.label == "fraud" }
                val spam = all.count { it.label == "spam" }
                val safe = all.count { it.label == "ham" }

                // header: title + rescan
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("INBOX PROTECTION", color = TextMuted, fontSize = 10.sp,
                            letterSpacing = 1.5.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(3.dp))
                        Text(
                            if (loading.value) "Scanning your messages…"
                            else "${all.size} scanned on this phone · private",
                            color = TextSoft, fontSize = 12.5.sp)
                    }
                    Button(
                        onClick = { scan() }, enabled = !loading.value,
                        colors = ButtonDefaults.buttonColors(containerColor = Accent),
                        shape = RoundedCornerShape(10.dp),
                    ) { Text(if (loading.value) "Scanning…" else "Rescan", fontSize = 12.5.sp) }
                }
                error.value?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = Danger, fontSize = 12.sp, lineHeight = 16.sp)
                }

                // filter chips with live counts
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val chips = listOf(
                        Triple("All", all.size, Accent2),
                        Triple("Fraud", fraud, Danger),
                        Triple("Spam", spam, Warn),
                        Triple("Safe", safe, Safe))
                    chips.forEachIndexed { i, (label, count, color) ->
                        SmsFilterChip(Modifier.weight(1f), label, count, color,
                            filter.value == i) { filter.value = i }
                    }
                }

                Spacer(Modifier.height(12.dp))
                val shown = when (filter.value) {
                    1 -> all.filter { it.label == "fraud" }
                    2 -> all.filter { it.label == "spam" }
                    3 -> all.filter { it.label == "ham" }
                    else -> all
                }
                if (shown.isEmpty()) {
                    Text(
                        if (loading.value) "Scanning…"
                        else if (all.isEmpty()) "No messages to show yet."
                        else "Nothing in this category.",
                        color = TextMuted, fontSize = 12.5.sp)
                } else {
                    LazyColumn(
                        Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(bottom = 16.dp),
                    ) {
                        items(shown) { m -> SmsRow(m) }
                    }
                }
            }
        }
    }

    @Composable
    private fun SmsFilterChip(
        modifier: Modifier, label: String, count: Int, color: Color,
        on: Boolean, onClick: () -> Unit,
    ) {
        Box(
            modifier
                .clip(RoundedCornerShape(99.dp))
                .background(if (on) color.copy(alpha = .16f) else Panel2)
                .border(1.dp, if (on) color.copy(alpha = .5f) else PanelLine,
                    RoundedCornerShape(99.dp))
                .clickable(onClick = onClick)
                .padding(vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text("$label $count", color = if (on) color else TextMuted,
                fontSize = 11.5.sp,
                fontWeight = if (on) FontWeight.Bold else FontWeight.Medium)
        }
    }

    @Composable
    private fun MessagesPermissionCard(onEnable: () -> Unit) {
        Card(
            Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Panel),
            border = androidx.compose.foundation.BorderStroke(1.dp, PanelLine),
        ) {
            Column(Modifier.padding(20.dp)) {
                Text("SCAN YOUR MESSAGES FOR SPAM & FRAUD", color = TextMuted,
                    fontSize = 10.sp, letterSpacing = 1.5.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(10.dp))
                Text("AlertSphere can read your SMS inbox and flag phishing, fake-KYC, " +
                    "lottery, refund and loan scams — with a clear reason for each. " +
                    "Everything runs on your phone: message text never leaves the " +
                    "device and no internet is needed.",
                    color = TextSoft, fontSize = 13.sp, lineHeight = 19.sp)
                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = onEnable, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Accent),
                    shape = RoundedCornerShape(10.dp),
                ) { Text("Enable message scanning", fontSize = 13.5.sp) }
            }
        }
    }

    @Composable
    private fun SmsRow(m: Sms) {
        val (badgeColor, badgeText) = when (m.label) {
            "fraud" -> Danger to "FRAUD"
            "spam" -> Warn to "SPAM"
            "ham" -> Safe to "SAFE"
            else -> TextMuted to "…"
        }
        val risky = m.label == "fraud" || m.label == "spam"
        Card(
            Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = Panel),
            border = androidx.compose.foundation.BorderStroke(
                1.dp, if (risky) badgeColor.copy(alpha = .4f) else PanelLine),
        ) {
            Column(Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(m.sender, color = TextPrimary, fontWeight = FontWeight.Bold,
                        fontSize = 13.sp, modifier = Modifier.weight(1f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Box(
                        Modifier
                            .background(badgeColor.copy(alpha = .16f), RoundedCornerShape(99.dp))
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(badgeText, color = badgeColor, fontSize = 10.sp,
                            fontWeight = FontWeight.ExtraBold, letterSpacing = 1.sp)
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(m.body, color = TextSoft, fontSize = 12.5.sp, lineHeight = 17.sp,
                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (risky) m.reason?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = badgeColor, fontSize = 11.5.sp, lineHeight = 15.sp)
                }
            }
        }
    }
}
