package com.example.core

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.example.MainActivity

/**
 * Lightweight, dependency-free crash display activity (uses only core Android Views,
 * no Compose/Firebase/custom fonts) so unexpected runtime crashes show actionable error
 * details instead of silently closing to the launcher.
 */
class CrashReportActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val rawTrace = intent?.getStringExtra(EXTRA_TRACE)
            ?: getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_LAST_TRACE, null)
            ?: "No crash details recorded."
        val trace = com.example.data.ai.SecretRedactor.sanitize(rawTrace)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#070B12"))
            val pad = dp(20)
            setPadding(pad, dp(48), pad, dp(24))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val title = TextView(this).apply {
            text = "LK_FX Stopped Unexpectedly"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
        }
        root.addView(title)

        val subtitle = TextView(this).apply {
            text = "Please screenshot or copy the error details below so it can be fixed immediately. (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 13f
            setPadding(0, dp(8), 0, dp(14))
        }
        root.addView(subtitle)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }

        val traceText = TextView(this).apply {
            text = trace
            setTextColor(Color.parseColor("#FCA5A5"))
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        scroll.addView(traceText)
        root.addView(scroll)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        }

        val copyBtn = Button(this).apply {
            text = "Copy Error"
            setBackgroundColor(Color.parseColor("#1E293B"))
            setTextColor(Color.parseColor("#F8FAFC"))
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("LK_FX Crash", trace))
                Toast.makeText(this@CrashReportActivity, "Error details copied", Toast.LENGTH_SHORT).show()
            }
        }

        val retryBtn = Button(this).apply {
            text = "Reopen App"
            setBackgroundColor(Color.parseColor("#10B981"))
            setTextColor(Color.parseColor("#041510"))
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginStart = dp(8)
            }
            setOnClickListener {
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putLong(KEY_LAST_CRASH_MS, 0L)
                    .apply()
                startActivity(
                    Intent(this@CrashReportActivity, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                    }
                )
                finish()
            }
        }

        btnRow.addView(copyBtn)
        btnRow.addView(retryBtn)
        root.addView(btnRow)

        setContentView(root)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_TRACE = "extra_crash_trace"
        const val PREFS_NAME = "lkfx_last_crash"
        const val KEY_LAST_TRACE = "last_trace"
        const val KEY_LAST_CRASH_MS = "last_crash_ms"
    }
}
