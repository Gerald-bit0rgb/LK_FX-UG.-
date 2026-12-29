package com.example

import android.app.Service
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.example.core.MarketMonitorService
import com.example.core.SignalNotificationHelper
import com.example.data.ai.AiOrchestrator
import com.example.data.ai.GeminiSmcEngine
import com.example.data.local.AiSignalStore
import com.example.data.local.PreferencesStore
import com.example.ui.viewmodel.TradingViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StartupCrashSmokeTest {

    @Test
    fun `MainActivity launches without throwing`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNotNull(activity)
            }
        }
    }

    @Test
    fun `TradingViewModel, GeminiSmcEngine, AiOrchestrator, and AiSignalStore construct cleanly`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val engine = GeminiSmcEngine()
        assertNotNull(engine)
        val orch = AiOrchestrator()
        assertNotNull(orch)
        val store = AiSignalStore(ctx, "user_123")
        assertNotNull(store.loadHistory())
        val vm = TradingViewModel(PreferencesStore(ctx), ctx)
        try {
            vm.setUserScope("user_123")
            assertNotNull(vm)
        } finally {
            vm.clearForTest()
        }
    }

    @Test
    fun `MarketMonitorService uses monochrome icon and handles lifecycle safely`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        SignalNotificationHelper.ensureChannel(ctx)
        val notif = SignalNotificationHelper.buildSentinelNotification(ctx, "Active", 2)
        assertNotNull(notif)
        assertEquals(R.drawable.ic_stat_lkfx, notif.smallIcon.resId)

        // Null intent should exit safely without sticky restart loop
        val nullController = Robolectric.buildService(MarketMonitorService::class.java, null)
        val nullSvc = nullController.create().get()
        assertEquals(Service.START_NOT_STICKY, nullSvc.onStartCommand(null, 0, 1))
        assertFalse(MarketMonitorService.isRunning.value)
        nullController.destroy()

        // Normal start intent returns START_NOT_STICKY and handles timeout gracefully
        val controller = Robolectric.buildService(
            MarketMonitorService::class.java,
            Intent(ctx, MarketMonitorService::class.java).apply { action = MarketMonitorService.ACTION_START }
        )
        val svc = controller.create().get()
        assertEquals(
            Service.START_NOT_STICKY,
            svc.onStartCommand(
                Intent(ctx, MarketMonitorService::class.java).apply { action = MarketMonitorService.ACTION_START },
                0,
                2
            )
        )
        svc.onTimeout(2, 1)
        assertFalse(MarketMonitorService.isRunning.value)
        controller.destroy()
    }
}
