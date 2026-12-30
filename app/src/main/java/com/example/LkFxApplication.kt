package com.example

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Process
import android.util.Log
import com.google.firebase.FirebaseApp
import com.example.core.CrashReportActivity
import java.io.PrintWriter
import java.io.StringWriter
import kotlin.system.exitProcess

/**
 * Custom Application entry point that records uncaught exceptions and routes them to
 * [CrashReportActivity] (with an anti-loop guard) so users can inspect or share exact errors.
 */
class LkFxApplication : Application() {

    override fun onCreate() {
        super.onCreate()

        // Initialize the default Firebase app for Auth, Firestore, and App Check services.
        try {
            val firebaseApp = FirebaseApp.getApps(this).firstOrNull()
                ?: FirebaseApp.initializeApp(this)
            if (firebaseApp == null) {
                Log.e(TAG, "Firebase initialization skipped: google-services resources are missing.")
            } else {
                Log.i(TAG, "Firebase initialized: ${firebaseApp.name}")
            }
        } catch (error: Exception) {
            // Keep guest trading features available when Firebase config is absent.
            Log.e(TAG, "Firebase initialization failed; cloud sync and sign-in may be unavailable.", error)
        }

        installCrashReporter()
    }

    private fun installCrashReporter() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val now = System.currentTimeMillis()
                val prefs = getSharedPreferences(CrashReportActivity.PREFS_NAME, Context.MODE_PRIVATE)
                val lastCrashMs = prefs.getLong(CrashReportActivity.KEY_LAST_CRASH_MS, 0L)

                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val rawTrace = buildString {
                    appendLine("Thread: ${thread.name}")
                    appendLine("Error: ${throwable.javaClass.name}: ${throwable.message.orEmpty()}")
                    appendLine()
                    append(sw.toString().take(6_000))
                }
                val fullTrace = com.example.core.SecretRedactor.sanitize(rawTrace)

                Log.e(TAG, fullTrace)

                prefs.edit()
                    .putString(CrashReportActivity.KEY_LAST_TRACE, fullTrace)
                    .putLong(CrashReportActivity.KEY_LAST_CRASH_MS, now)
                    .commit()

                // Anti-loop guard: if we already crashed < 2s ago, hand off to the OS handler.
                if (now - lastCrashMs > 2_000L) {
                    val intent = Intent(this, CrashReportActivity::class.java).apply {
                        putExtra(CrashReportActivity.EXTRA_TRACE, fullTrace)
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                    }
                    startActivity(intent)
                    Process.killProcess(Process.myPid())
                    exitProcess(10)
                }
            } catch (secondary: Throwable) {
                Log.e(TAG, "Crash reporter failed", secondary)
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    val sharedMarketDataService: com.example.data.network.MarketDataService by lazy {
        com.example.data.network.MarketDataService(applicationContext)
    }

    companion object {
        private const val TAG = "LkFxApplication"

        fun marketDataService(context: Context?): com.example.data.network.MarketDataService {
            val app = context?.applicationContext as? LkFxApplication
            return app?.sharedMarketDataService ?: com.example.data.network.MarketDataService(context?.applicationContext)
        }
    }
}
