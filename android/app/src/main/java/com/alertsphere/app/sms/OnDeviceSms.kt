package com.alertsphere.app.sms

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * On-device SMS spam/fraud classifier. Runs ENTIRELY on the phone — message
 * text never leaves the device and it works with no server and no network.
 *
 * It's a bag-of-words logistic regression whose weights are shipped as a small
 * asset (assets/sms_model.json, ~45 KB) trained by
 * server/training/train_sms_ondevice.py. The tokenizer below is byte-for-byte
 * identical to the Python one used at training time — they MUST stay in sync or
 * features won't line up.
 */
object OnDeviceSms {
    private const val TAG = "AlertSphere.OnDeviceSms"

    private var labels: List<String> = listOf("ham", "spam", "fraud")
    private var intercept: DoubleArray = DoubleArray(0)
    private var vocab: HashMap<String, Int> = HashMap()
    private var coef: Array<DoubleArray> = arrayOf()
    @Volatile var ready = false
        private set

    // Tokenizer — MUST match train_sms_ondevice.py `analyze()`.
    private val TOK = Regex("[a-z0-9]{2,}")
    // Explainability signals (not part of the trained model).
    private val URL = Regex(
        "(https?://|www\\.)\\S+|[a-z0-9-]+\\.(co|xyz|info|top|ly|gy|link|online|club)\\b\\S*" +
        "|(bit\\.ly|tinyurl|rb\\.gy|short\\.ly|t\\.me)/\\S+", RegexOption.IGNORE_CASE)
    private val OTP_ASK = Regex(
        "share[^.?!]{0,30}\\b(otp|code|pin|password)\\b" +
        "|\\b(otp|code|pin)\\b[^.?!]{0,20}(send|share|forward|give)", RegexOption.IGNORE_CASE)
    private val ADVISORY = Regex("(do\\s*not|don'?t|never)\\s+\\w{0,6}\\s*share", RegexOption.IGNORE_CASE)

    fun ensureLoaded(ctx: Context) {
        if (ready) return
        synchronized(this) {
            if (ready) return
            try {
                val json = ctx.assets.open("sms_model.json")
                    .bufferedReader().use { it.readText() }
                val o = JSONObject(json)
                val labArr = o.getJSONArray("labels")
                labels = (0 until labArr.length()).map { labArr.getString(it) }
                val ic = o.getJSONArray("intercept")
                intercept = DoubleArray(ic.length()) { ic.getDouble(it) }
                val vArr = o.getJSONArray("vocab")
                val vmap = HashMap<String, Int>(vArr.length() * 2)
                for (i in 0 until vArr.length()) vmap[vArr.getString(i)] = i
                vocab = vmap
                val cArr = o.getJSONArray("coef")
                coef = Array(cArr.length()) { r ->
                    val row = cArr.getJSONArray(r)
                    DoubleArray(row.length()) { row.getDouble(it) }
                }
                ready = true
                Log.i(TAG, "loaded model: ${vocab.size} features")
            } catch (e: Exception) {
                Log.e(TAG, "failed to load sms_model.json", e)
            }
        }
    }

    private fun analyze(text: String): List<String> {
        val toks = TOK.findAll(text.lowercase()).map { it.value }.toList()
        val grams = ArrayList<String>(toks.size * 2)
        grams.addAll(toks)
        for (i in 0 until toks.size - 1) grams.add(toks[i] + " " + toks[i + 1])
        return grams
    }

    /** Classify a message in place, filling label / reason. */
    fun classify(m: Sms) {
        if (!ready || coef.isEmpty()) { m.label = "?"; return }
        val scores = intercept.copyOf()
        val present = HashSet<Int>()
        for (g in analyze(m.body)) vocab[g]?.let { present.add(it) }
        for (j in present) for (c in scores.indices) scores[c] += coef[c][j]

        var mx = scores[0]
        for (s in scores) if (s > mx) mx = s
        val exps = DoubleArray(scores.size) { Math.exp(scores[it] - mx) }
        var tot = 0.0
        for (e in exps) tot += e
        val probs = DoubleArray(exps.size) { exps[it] / tot }
        val pspam = probs.getOrElse(1) { 0.0 }
        val pfr = probs.getOrElse(2) { 0.0 }

        val hasLink = URL.containsMatchIn(m.body)
        val otpAsk = OTP_ASK.containsMatchIn(m.body) && !ADVISORY.containsMatchIn(m.body)

        var id = when {
            pfr >= 0.50 -> 2
            pspam >= 0.50 -> 1
            else -> 0
        }
        if (otpAsk) id = 2
        else if (hasLink && pfr >= 0.30 && id < 2) id = 2

        m.label = labels.getOrElse(id) { "ham" }
        m.category = null
        m.reason = reasonFor(id, m.body.lowercase(), hasLink, otpAsk)
    }

    private fun reasonFor(id: Int, t: String, hasLink: Boolean, otpAsk: Boolean): String? {
        if (id == 2) return when {
            otpAsk -> "Asks you to share an OTP — never share an OTP with anyone."
            hasLink && Regex("kyc|block|suspend|deactivat|verify your account").containsMatchIn(t) ->
                "Fake KYC / account-block link — banks never do this by SMS."
            Regex("won|winner|lottery|prize|lucky").containsMatchIn(t) ->
                "Lottery / prize scam — real prizes never need a fee first."
            Regex("refund|cashback").containsMatchIn(t) ->
                "Fake refund link — genuine refunds are automatic, never need a form."
            Regex("\\bloan\\b").containsMatchIn(t) ->
                "Loan scam — never pay a fee to receive a loan."
            hasLink && Regex("parcel|customs|courier|delivery").containsMatchIn(t) ->
                "Fake parcel / customs fee — couriers don't collect fees via links."
            hasLink -> "Contains a suspicious link — do not click."
            else -> "Matches known fraud patterns — do not respond."
        }
        if (id == 1) return "Unsolicited promotional / marketing message."
        return null
    }
}
