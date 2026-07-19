package com.alertsphere.app.sms

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * On-device SMS spam/fraud classifier. Runs ENTIRELY on the phone — message
 * text never leaves the device and it works with no server and no network.
 *
 * It's a bag-of-words logistic regression whose weights ship as a small asset
 * (assets/sms_model.json) trained by server/training/train_sms_ondevice.py. The
 * tokenizer here is byte-for-byte identical to the Python one — keep in sync.
 *
 * The model does the heavy lifting; the rules below only (a) UPGRADE to fraud on
 * a few high-precision scam signals the model must never miss, and (b) DOWNGRADE
 * model-fraud that is really a legitimate delivery/ride code or a message from a
 * registered business header. This is what stops legit Ekart/bank/store SMS from
 * being flagged as fraud.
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

    // --- signal patterns (matched against the lower-cased body) ---------------
    private val URL = Regex(
        "(https?://|www\\.)\\S+|\\b[a-z0-9-]+\\.(co|xyz|info|top|online|club|link)\\b\\S*" +
        "|(bit\\.ly|tinyurl|rb\\.gy|short\\.ly|t\\.me|fkrt\\.it|swgy\\.app|amzn\\.to)/\\S+")
    private val DELIVERY = Regex(
        "deliver|shipment|parcel|courier|open box|wishmaster|tracking id|out for delivery" +
        "|dispatch|consignment|ekart|delhivery|bluedart|xpressbees|shadowfax")
    private val RIDE = Regex("\\b(ride|cab|driver|trip|uber|ola)\\b")
    // Paying a fee to claim/release, or a "you won ... pay" lottery scam.
    private val FEE_CLAIM = Regex(
        "(processing|clearance|redelivery|registration|customs) (fee|charge)" +
        "|pay\\s+rs\\.?\\s*[\\d,]+.{0,25}(claim|release|receive|disburse|unlock|customs|clearance|processing|fee|charge|avoid)" +
        "|pay.{0,15}(fee|charge|gst).{0,25}(claim|release|receive|disburse)" +
        "|(won|winner|lucky winner|lottery|prize|jackpot).{0,45}(pay|fee|processing|gst|registration|claim)")
    // Asking for card / CVV / UPI PIN — banks never do this.
    private val CREDENTIAL = Regex(
        "(share|enter|verify|update|give|confirm).{0,25}(cvv|upi pin|atm pin|card number|net ?banking password)" +
        "|\\b(cvv|upi pin|atm pin)\\b.{0,25}(share|enter|verify)")
    // Share an OTP to verify/unblock an ACCOUNT (theft) — vs sharing a delivery code.
    private val ACCOUNT_OTP = Regex(
        "(share|send|give|tell|enter|forward)\\b.{0,30}\\b(otp|code|password)\\b.{0,45}" +
        "(verify|unblock|reactivate|activate|secure|kyc|suspend|block|account|access)" +
        "|(verify|unblock|reactivate|secure|kyc)\\b.{0,45}(share|send|enter)\\b.{0,15}\\b(otp|code)\\b")
    private val KYC = Regex(
        "kyc|account (is |will |)?(blocked|block|suspend|on hold|deactivat)" +
        "|update (your )?(pan|aadhaar)|netbanking.{0,10}suspend|sim.{0,15}deactivat")
    private val HAS_LETTER = Regex("[A-Za-z]")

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

    /** Model probabilities [ham, spam, fraud] for a message body. */
    private fun predict(body: String): DoubleArray {
        val scores = intercept.copyOf()
        val present = HashSet<Int>()
        for (g in analyze(body)) vocab[g]?.let { present.add(it) }
        for (j in present) for (c in scores.indices) scores[c] += coef[c][j]
        var mx = scores[0]
        for (s in scores) if (s > mx) mx = s
        val exps = DoubleArray(scores.size) { Math.exp(scores[it] - mx) }
        var tot = 0.0
        for (e in exps) tot += e
        return DoubleArray(exps.size) { exps[it] / tot }
    }

    /** Classify a message in place, filling label / reason. */
    fun classify(m: Sms) {
        if (!ready || coef.isEmpty()) { m.label = "?"; return }
        val probs = predict(m.body)
        val pham = probs.getOrElse(0) { 0.0 }
        val pspam = probs.getOrElse(1) { 0.0 }
        val pfr = probs.getOrElse(2) { 0.0 }

        val low = m.body.lowercase()
        val hasLink = URL.containsMatchIn(low)
        val deliveryCtx = DELIVERY.containsMatchIn(low)
        val rideCtx = RIDE.containsMatchIn(low)
        val feeToClaim = FEE_CLAIM.containsMatchIn(low)
        val credentialAsk = CREDENTIAL.containsMatchIn(low)
        val accountOtp = ACCOUNT_OTP.containsMatchIn(low) && !deliveryCtx && !rideCtx
        val kycPhish = KYC.containsMatchIn(low) && hasLink
        val senderIsHeader = HAS_LETTER.containsMatchIn(m.sender)  // DLT business header

        // base: model argmax, safe-by-default (ham unless clearly not)
        var id = when {
            pfr >= 0.55 -> 2
            pspam >= 0.50 -> 1
            else -> 0
        }

        val explicitScam = feeToClaim || credentialAsk || accountOtp || kycPhish
        if (explicitScam) {
            id = 2
        } else if (id == 2 && (deliveryCtx || rideCtx || senderIsHeader)) {
            // A delivery/ride code, or a registered business header, with NO
            // explicit scam ask — trust it's legitimate, not fraud.
            id = if (pspam >= pham) 1 else 0
        }

        m.label = labels.getOrElse(id) { "ham" }
        m.category = null
        m.reason = reasonFor(id, low, hasLink, feeToClaim, accountOtp, credentialAsk, kycPhish)
    }

    private fun reasonFor(
        id: Int, low: String, hasLink: Boolean, feeToClaim: Boolean,
        accountOtp: Boolean, credentialAsk: Boolean, kycPhish: Boolean,
    ): String? {
        if (id == 2) return when {
            credentialAsk ->
                "Asks for your card number / CVV / UPI PIN — banks never ask this. Do not share."
            accountOtp ->
                "Asks you to share an OTP to 'verify' or 'unblock' your account — that's account theft. Never share an OTP."
            kycPhish ->
                "Fake KYC / account-block link — banks never ask this by SMS. Do not click."
            feeToClaim && Regex("won|winner|lottery|prize|jackpot").containsMatchIn(low) ->
                "Lottery / prize scam — real prizes never need a fee first."
            feeToClaim && Regex("customs|parcel|courier|redelivery|shipping").containsMatchIn(low) ->
                "Fake delivery / customs fee — couriers don't collect fees via links."
            feeToClaim && Regex("\\bloan\\b").containsMatchIn(low) ->
                "Loan scam — never pay a fee to receive a loan."
            feeToClaim ->
                "Asks you to pay a fee to claim or release money — a classic scam."
            Regex("aadhaar|\\bcbi\\b|police|arrest|warrant|narcotics").containsMatchIn(low) ->
                "Digital-arrest scam — agencies never demand money or action by SMS."
            Regex("earn.{0,12}day|work from home|part.?time job").containsMatchIn(low) ->
                "Job scam — a real job never asks you to pay to join."
            hasLink -> "Suspicious request with a link — do not click."
            else -> "Matches known fraud patterns — do not respond."
        }
        if (id == 1) return "Unsolicited promotional / marketing message."
        return null
    }
}
