package com.alertsphere.app.overlay

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Floating guardian sphere shown over the call screen.
 *
 * States:
 *  - ARMED (call ringing/answered, unknown number): indigo sphere + slim pill
 *    "Unknown call · AlertSphere guarding".
 *  - SAFE: sphere ring green, pill green.
 *  - SUSPICIOUS: amber ring, pill amber.
 *  - DANGER: red pulsing sphere + expanded alert banner naming the scam and
 *    the exact demand, with END CALL / DISMISS actions.
 *
 * Built with plain views (no Compose) so it can live inside a Service.
 */
class AlertOverlay(
    private val context: Context,
    private val onEndCall: () -> Unit,
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var root: LinearLayout? = null
    private lateinit var sphere: View
    private lateinit var statusText: TextView
    private lateinit var hintText: TextView
    private lateinit var alertTitle: TextView
    private lateinit var alertMsg: TextView
    private lateinit var alertBox: LinearLayout
    private var pulse: ObjectAnimator? = null

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    /** Returns false when the overlay cannot be shown (permission revoked,
     *  OEM restriction) so the caller can fall back to notifications. */
    fun show(): Boolean {
        if (root != null) return true
        return try {
            buildAndAttach()
            true
        } catch (e: Exception) {
            android.util.Log.w("AlertSphere.Overlay", "cannot show overlay", e)
            root = null
            false
        }
    }

    private fun buildAndAttach() {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP; y = dp(48) }

        root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(14), dp(6), dp(14), dp(6))

            // --- guardian sphere + status pill
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            sphere = View(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                background = sphereDrawable(INDIGO)
                elevation = dp(6).toFloat()
            }
            statusText = TextView(context).apply {
                text = "AlertSphere guarding this call"
                setTextColor(Color.WHITE)
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(dp(16), dp(9), dp(16), dp(9))
                background = pill(PANEL)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.marginStart = dp(10)
                layoutParams = lp
                elevation = dp(6).toFloat()
            }
            row.addView(sphere); row.addView(statusText)
            addView(row)

            // --- hint line (e.g. "Turn on Speaker"), hidden by default
            hintText = TextView(context).apply {
                visibility = View.GONE
                setTextColor(Color.parseColor("#FFE8B3"))
                textSize = 12.5f
                setPadding(dp(16), dp(6), dp(16), dp(6))
                background = pill(Color.parseColor("#B45309"), radius = 18)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.topMargin = dp(6)
                layoutParams = lp
            }
            addView(hintText)

            // --- alert banner (hidden until an alert fires)
            alertBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                setPadding(dp(18), dp(14), dp(18), dp(12))
                background = pill(DANGER_RED, radius = 16)
                elevation = dp(8).toFloat()
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.topMargin = dp(8)
                layoutParams = lp

                alertTitle = TextView(context).apply {
                    setTextColor(Color.WHITE); textSize = 16.5f
                    typeface = Typeface.DEFAULT_BOLD
                    letterSpacing = 0.01f
                }
                alertMsg = TextView(context).apply {
                    setTextColor(Color.parseColor("#FFE4E6")); textSize = 13.5f
                    setPadding(0, dp(4), 0, dp(10))
                }
                val btnRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                val end = Button(context).apply {
                    text = "END CALL"
                    setTextColor(Color.parseColor("#DC2626"))
                    typeface = Typeface.DEFAULT_BOLD
                    background = pill(Color.WHITE, radius = 12)
                    setPadding(dp(18), dp(4), dp(18), dp(4))
                    setOnClickListener { onEndCall() }
                }
                val ignore = Button(context).apply {
                    text = "DISMISS"
                    setTextColor(Color.WHITE)
                    background = pill(Color.parseColor("#7F1D1D"), radius = 12)
                    setPadding(dp(18), dp(4), dp(18), dp(4))
                    val lp2 = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT)
                    lp2.marginStart = dp(10)
                    layoutParams = lp2
                    setOnClickListener { alertBox.visibility = View.GONE }
                }
                btnRow.addView(end); btnRow.addView(ignore)
                addView(alertTitle); addView(alertMsg); addView(btnRow)
            }
            addView(alertBox)
        }
        wm.addView(root, params)
    }

    /** Shown the instant an unknown call is sensed (still ringing). */
    fun setArmed(number: String) {
        val r = root ?: return
        r.post {
            statusText.text = "Unknown call · AlertSphere guarding"
            statusText.background = pill(PANEL)
            sphere.background = sphereDrawable(INDIGO)
        }
    }

    fun setRisk(risk: String, scamType: String? = null) {
        val r = root ?: return
        r.post {
            when (risk) {
                "danger" -> {
                    statusText.text = scamType?.let { "FRAUD · $it" }
                        ?: "FRAUD RISK · Do not share anything"
                    statusText.background = pill(DANGER_RED)
                    sphere.background = sphereDrawable(DANGER_RED)
                    startPulse()
                }
                "suspicious" -> {
                    statusText.text = "Suspicious call · Be careful"
                    statusText.background = pill(WARN_AMBER)
                    sphere.background = sphereDrawable(WARN_AMBER)
                    stopPulse()
                }
                else -> {
                    statusText.text = "Protected · Conversation looks normal"
                    statusText.background = pill(SAFE_GREEN)
                    sphere.background = sphereDrawable(SAFE_GREEN)
                    stopPulse()
                }
            }
        }
    }

    fun showAlert(title: String, message: String) {
        val r = root ?: return
        r.post {
            alertTitle.text = title
            alertMsg.text = message
            alertBox.visibility = View.VISIBLE
            vibrate()
        }
    }

    /** Persistent guidance line under the status pill; null hides it. */
    fun setHint(text: String?) {
        val r = root ?: return
        r.post {
            if (text == null) {
                hintText.visibility = View.GONE
            } else {
                hintText.text = text
                hintText.visibility = View.VISIBLE
            }
        }
    }

    /** Short vibration nudge to draw attention back to an unresolved hint —
     *  a silent amber pill is easy to miss while looking at the caller. */
    fun pulseHint() {
        if (root == null) return
        vibrate()
    }

    fun hide() {
        stopPulse()
        root?.let { runCatching { wm.removeView(it) } }
        root = null
    }

    // ------------------------------------------------------------ visuals
    private fun startPulse() {
        if (pulse != null) return
        pulse = ObjectAnimator.ofPropertyValuesHolder(sphere,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.18f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.18f),
        ).apply {
            duration = 420
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun stopPulse() {
        pulse?.cancel(); pulse = null
        if (root != null) { sphere.scaleX = 1f; sphere.scaleY = 1f }
    }

    /** Radial-gradient circle with a colored ring — the guardian sphere. */
    private fun sphereDrawable(ringColor: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        gradientType = GradientDrawable.RADIAL_GRADIENT
        gradientRadius = dp(26).toFloat()
        colors = intArrayOf(lighten(ringColor), PANEL_DARK)
        setStroke(dp(2), ringColor)
    }

    private fun lighten(color: Int): Int {
        val r = (Color.red(color) + 70).coerceAtMost(255)
        val g = (Color.green(color) + 70).coerceAtMost(255)
        val b = (Color.blue(color) + 70).coerceAtMost(255)
        return Color.rgb(r, g, b)
    }

    private fun pill(color: Int, radius: Int = 22) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun vibrate() {
        val v: Vibrator = if (Build.VERSION.SDK_INT >= 31) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE)
                as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 250, 100, 250), -1))
    }

    private companion object {
        val SAFE_GREEN = Color.parseColor("#10B981")
        val WARN_AMBER = Color.parseColor("#D97706")
        val DANGER_RED = Color.parseColor("#DC2626")
        val INDIGO = Color.parseColor("#4F6EF7")
        val PANEL = Color.parseColor("#1A2138")
        val PANEL_DARK = Color.parseColor("#0E1426")
    }
}
