package com.example

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.core.SignalNotificationHelper
import com.example.data.local.SignalStore
import com.example.data.model.BreakMethod
import com.example.data.model.Candle
import com.example.data.model.FeedStatus
import com.example.data.model.FvgZone
import com.example.data.model.HtfPdArrayRef
import com.example.data.model.MarketBias
import com.example.data.model.MarketQuote
import com.example.data.model.MitigationStatus
import com.example.data.model.MtfConfig
import com.example.data.model.OrderBlock
import com.example.data.model.PdArrayType
import com.example.data.model.PdArrayZoneClass
import com.example.data.model.PremiumDiscountRange
import com.example.data.model.SignalDecision
import com.example.data.model.SmcAnalysisResult
import com.example.data.model.SpreadGuardConfig
import com.example.data.model.StructureEvent
import com.example.data.model.StructureEventType
import com.example.data.model.StructureTier
import com.example.data.model.SwingPoint
import com.example.data.model.SwingType
import com.example.data.model.Timeframe
import com.example.data.model.TimeframeRole
import com.example.domain.engine.EtfDealingRangeAuthority
import com.example.domain.engine.SignalSafetyValidator
import com.example.domain.engine.SmcDecisionEngine
import com.example.domain.engine.SmcEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LkFxPipelineIntegrationTest {

    // Wednesday UTC timestamp (guaranteed FX market open)
    private val baseNowMs = 1_760_529_600_000L // 2025-10-15T12:00:00Z
    private val cfg = MtfConfig(Timeframe.H4, Timeframe.M15, Timeframe.M1, minRiskReward = 1.5)
    private val symbol = "EURUSD"

    private lateinit var context: Context
    private lateinit var notifManager: NotificationManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        Shadows.shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        Shadows.shadowOf(notifManager).setNotificationsEnabled(true)
        SignalNotificationHelper.ensureChannel(context)
        notifManager.cancelAll()
        SignalStore.clearCacheForScope("integration_test")
        context.getSharedPreferences("lkfx_signals_integration_test", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun buildClosedSeries(
        count: Int,
        stepMs: Long,
        basePrice: Double,
        endTimeMs: Long = baseNowMs - 60_000L,
        highFn: (Int) -> Double = { basePrice + 0.00050 },
        lowFn: (Int) -> Double = { basePrice - 0.00050 },
        openFn: (Int) -> Double = { basePrice },
        closeFn: (Int) -> Double = { basePrice },
        closedFn: (Int) -> Boolean = { true }
    ): List<Candle> {
        val start = endTimeMs - count * stepMs
        return (0 until count).map { i ->
            val openMs = start + i * stepMs
            val closeMs = openMs + stepMs - 1L
            val h = highFn(i)
            val l = lowFn(i)
            val o = openFn(i).coerceIn(l, h)
            val c = closeFn(i).coerceIn(l, h)
            Candle(
                openTimeMs = openMs,
                closeTimeMs = closeMs,
                open = o,
                high = h,
                low = l,
                close = c,
                volume = 120.0,
                closed = closedFn(i)
            )
        }
    }

    private fun buildSmc(
        tf: String,
        bias: MarketBias,
        range: PremiumDiscountRange? = null,
        obs: List<OrderBlock> = emptyList(),
        fvgs: List<FvgZone> = emptyList(),
        events: List<StructureEvent> = emptyList(),
        currentPrice: Double,
        atr: Double = 0.00120,
        lastClosedIdx: Int = 34
    ): SmcAnalysisResult = SmcAnalysisResult(
        symbol = symbol,
        timeframe = tf,
        analyzedAtMs = baseNowMs,
        lastCandleTimeMs = baseNowMs - 60_000L,
        currentPrice = currentPrice,
        bias = bias,
        externalSwings = range?.let { pd ->
            buildList {
                if (pd.swingHighIndex >= 0) {
                    add(
                        SwingPoint(
                            index = pd.swingHighIndex,
                            timestampMs = pd.highTimeMs,
                            price = pd.swingHigh,
                            type = SwingType.HIGH,
                            tier = StructureTier.EXTERNAL,
                            confirmed = pd.highConfirmed,
                            timeframe = pd.timeframe.ifBlank { tf }
                        )
                    )
                }
                if (pd.swingLowIndex >= 0) {
                    add(
                        SwingPoint(
                            index = pd.swingLowIndex,
                            timestampMs = pd.lowTimeMs,
                            price = pd.swingLow,
                            type = SwingType.LOW,
                            tier = StructureTier.EXTERNAL,
                            confirmed = pd.lowConfirmed,
                            timeframe = pd.timeframe.ifBlank { tf }
                        )
                    )
                }
            }
        } ?: emptyList(),
        internalSwings = emptyList(),
        structureEvents = events,
        fvgs = fvgs,
        orderBlocks = obs,
        liquidityLevels = emptyList(),
        sweeps = emptyList(),
        premiumDiscount = range,
        displacements = emptyList(),
        consolidation = false,
        summaryExplanation = "$tf $bias",
        atrValue = atr,
        lastClosedCandleIndex = lastClosedIdx
    )

    private fun buildBuyFixture(
        etfObLower: Double = 1.08400,
        etfObUpper: Double = 1.08700,
        etfObMitigation: MitigationStatus = MitigationStatus.UNMITIGATED,
        cetfEventType: StructureEventType = StructureEventType.CHOCH,
        cetfEventDir: MarketBias = MarketBias.BULLISH,
        cetfConfirmHigh: Double = 1.08650,
        cetfConfirmLow: Double = 1.08500,
        cetfConfirmClose: Double = 1.08620,
        cetfClosed: Boolean = true,
        recentKeys: Set<String> = emptySet(),
        confirmationIndex: Int = 34
    ) = run {
        // ETF M15 dealing range: Swing Low 1.08000 (idx 10) -> Swing High 1.10000 (idx 22), EQ = 1.09000
        val etfCandles = buildClosedSeries(
            count = 35,
            stepMs = 15 * 60_000L,
            basePrice = 1.08600,
            highFn = { i -> if (i == 22) 1.10000 else 1.08900 },
            lowFn = { i -> if (i == 10) 1.08000 else 1.08450 },
            openFn = { 1.08550 },
            closeFn = { 1.08600 }
        )
        val dtfCandles = buildClosedSeries(count = 35, stepMs = 4 * 60 * 60_000L, basePrice = 1.08600)
        val cetfCandles = buildClosedSeries(
            count = 36,
            stepMs = 60_000L,
            basePrice = 1.08580,
            highFn = { i -> if (i == confirmationIndex) cetfConfirmHigh else 1.08660 },
            lowFn = { i -> if (i == confirmationIndex) cetfConfirmLow else 1.08500 },
            openFn = { if (it == confirmationIndex) 1.08530 else 1.08560 },
            closeFn = { if (it == confirmationIndex) cetfConfirmClose else 1.08580 },
            closedFn = { i -> if (i == confirmationIndex) cetfClosed else true }
        )
        val etfRange = PremiumDiscountRange(
            swingHigh = 1.10000,
            swingLow = 1.08000,
            highTimeMs = etfCandles[22].openTimeMs,
            lowTimeMs = etfCandles[10].openTimeMs,
            currentPrice = cetfConfirmClose,
            tier = StructureTier.EXTERNAL,
            swingHighIndex = 22,
            swingLowIndex = 10,
            highConfirmed = true,
            lowConfirmed = true,
            timeframe = "M15",
            biasContext = MarketBias.BULLISH,
            invalidated = false
        )
        val etfOb = OrderBlock(
            id = "OB_BUY_1",
            direction = MarketBias.BULLISH,
            originIndex = 14,
            timestampMs = etfCandles[14].openTimeMs,
            timeframe = "M15",
            upper = etfObUpper,
            lower = etfObLower,
            relatedBreakId = "EXT_BOS_1",
            relatedBreakLabel = "Bullish BOS",
            mitigation = etfObMitigation
        )
        val evTs = cetfCandles[confirmationIndex].openTimeMs
        val cetfEvent = StructureEvent(
            id = "CETF_EV_BUY",
            type = cetfEventType,
            direction = cetfEventDir,
            tier = StructureTier.EXTERNAL,
            levelPrice = 1.08590,
            breakPrice = cetfConfirmClose,
            breakCandleIndex = confirmationIndex,
            brokenSwingIndex = 30,
            timestampMs = evTs,
            timeframe = "M1",
            method = BreakMethod.CANDLE_CLOSE,
            hasDisplacement = cetfEventType == StructureEventType.MSS,
            explanation = "Closed-candle ${cetfEventDir.label} ${cetfEventType.label}"
        )
        val quote = MarketQuote(
            symbol = symbol,
            price = cetfConfirmClose,
            bid = cetfConfirmClose - 0.00005,
            ask = cetfConfirmClose + 0.00005,
            spread = 0.00010,
            updatedAtMs = baseNowMs,
            providerName = "TestFeed",
            feedStatus = FeedStatus.LIVE
        )
        SmcDecisionEngine.evaluateAnalyzed(
            symbol = symbol,
            config = cfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = buildSmc("H4", MarketBias.BULLISH, currentPrice = cetfConfirmClose),
            etfSmc = buildSmc("M15", MarketBias.BULLISH, range = etfRange, obs = listOf(etfOb), currentPrice = cetfConfirmClose),
            cetfSmc = buildSmc("M1", cetfEventDir, events = listOf(cetfEvent), currentPrice = cetfConfirmClose, lastClosedIdx = confirmationIndex),
            quote = quote,
            recentApprovedEventKeys = recentKeys,
            nowMs = baseNowMs,
            spreadGuard = SpreadGuardConfig(enabled = false)
        )
    }

    private fun buildSellFixture(
        cetfEventType: StructureEventType = StructureEventType.MSS,
        cetfConfirmHigh: Double = 1.11550,
        cetfConfirmLow: Double = 1.11400,
        cetfConfirmClose: Double = 1.11420
    ) = run {
        // ETF M15 dealing range: Swing High 1.12000 (idx 10) -> Swing Low 1.10000 (idx 22), EQ = 1.11000
        val etfCandles = buildClosedSeries(
            count = 35,
            stepMs = 15 * 60_000L,
            basePrice = 1.11400,
            highFn = { i -> if (i == 10) 1.12000 else 1.11600 },
            lowFn = { i -> if (i == 22) 1.10000 else 1.11200 },
            openFn = { 1.11450 },
            closeFn = { 1.11400 }
        )
        val dtfCandles = buildClosedSeries(count = 35, stepMs = 4 * 60 * 60_000L, basePrice = 1.11400)
        val cetfCandles = buildClosedSeries(
            count = 35,
            stepMs = 60_000L,
            basePrice = 1.11460,
            highFn = { i -> if (i == 34) cetfConfirmHigh else 1.11540 },
            lowFn = { i -> if (i == 34) cetfConfirmLow else 1.11390 },
            openFn = { if (it == 34) 1.11510 else 1.11470 },
            closeFn = { if (it == 34) cetfConfirmClose else 1.11460 }
        )
        val etfRange = PremiumDiscountRange(
            swingHigh = 1.12000,
            swingLow = 1.10000,
            highTimeMs = etfCandles[10].openTimeMs,
            lowTimeMs = etfCandles[22].openTimeMs,
            currentPrice = cetfConfirmClose,
            tier = StructureTier.EXTERNAL,
            swingHighIndex = 10,
            swingLowIndex = 22,
            highConfirmed = true,
            lowConfirmed = true,
            timeframe = "M15",
            biasContext = MarketBias.BEARISH,
            invalidated = false
        )
        val etfOb = OrderBlock(
            id = "OB_SELL_1",
            direction = MarketBias.BEARISH,
            originIndex = 14,
            timestampMs = etfCandles[14].openTimeMs,
            timeframe = "M15",
            upper = 1.11600,
            lower = 1.11300,
            relatedBreakId = "EXT_BOS_2",
            relatedBreakLabel = "Bearish BOS",
            mitigation = MitigationStatus.UNMITIGATED
        )
        val cetfEvent = StructureEvent(
            id = "CETF_EV_SELL",
            type = cetfEventType,
            direction = MarketBias.BEARISH,
            tier = StructureTier.EXTERNAL,
            levelPrice = 1.11450,
            breakPrice = cetfConfirmClose,
            breakCandleIndex = 34,
            brokenSwingIndex = 30,
            timestampMs = cetfCandles[34].openTimeMs,
            timeframe = "M1",
            method = BreakMethod.CANDLE_CLOSE,
            hasDisplacement = cetfEventType == StructureEventType.MSS,
            explanation = "Closed-candle Bearish ${cetfEventType.label}"
        )
        val quote = MarketQuote(
            symbol = symbol,
            price = cetfConfirmClose,
            bid = cetfConfirmClose - 0.00005,
            ask = cetfConfirmClose + 0.00005,
            spread = 0.00010,
            updatedAtMs = baseNowMs,
            providerName = "TestFeed",
            feedStatus = FeedStatus.LIVE
        )
        SmcDecisionEngine.evaluateAnalyzed(
            symbol = symbol,
            config = cfg,
            dtfCandles = dtfCandles,
            etfCandles = etfCandles,
            cetfCandles = cetfCandles,
            dtfSmc = buildSmc("H4", MarketBias.BEARISH, currentPrice = cetfConfirmClose),
            etfSmc = buildSmc("M15", MarketBias.BEARISH, range = etfRange, obs = listOf(etfOb), currentPrice = cetfConfirmClose),
            cetfSmc = buildSmc("M1", MarketBias.BEARISH, events = listOf(cetfEvent), currentPrice = cetfConfirmClose),
            quote = quote,
            nowMs = baseNowMs,
            spreadGuard = SpreadGuardConfig(enabled = false)
        )
    }

    @Test
    fun example1_validBuyChoch_approvesAndDispatchesRealNotification() {
        val snap = buildBuyFixture(cetfEventType = StructureEventType.CHOCH)
        assertTrue("Expected BUY approved, got ${snap.decision} rejections=${snap.rejectionReasons}", snap.isApprovedSignal)
        assertEquals(SignalDecision.BUY, snap.decision)
        assertEquals(1.09000, snap.etfDealingRange!!.equilibrium, 1e-6)
        assertEquals(PdArrayZoneClass.DISCOUNT, snap.htfPdArrayInteraction!!.pdArray.zoneClassification)

        val store = SignalStore(context, "integration_test")
        store.saveSnapshot(snap)
        store.addApprovedEventKey(snap.eventKey)

        val posted = SignalNotificationHelper.notifySmcTradeSignal(context, snap)
        assertTrue("Notification dispatcher must return true on successful notify", posted)
        store.recordNotificationOutcome(snap.eventKey, posted)
        assertTrue(store.markSignalNotificationSent(snap.eventKey))

        val active = Shadows.shadowOf(notifManager).allNotifications
        assertEquals(1, active.size)
        assertEquals("DELIVERED", store.getNotificationDeliveryStatus(snap.eventKey))
    }

    @Test
    fun validBuyMss_approves() {
        val snap = buildBuyFixture(cetfEventType = StructureEventType.MSS)
        assertTrue("Expected BUY MSS approved, rejections=${snap.rejectionReasons}", snap.isApprovedSignal)
        assertEquals(StructureEventType.MSS, snap.confirmationEventType)
    }

    @Test
    fun validSellChoch_approves() {
        val snap = buildSellFixture(cetfEventType = StructureEventType.CHOCH)
        assertTrue("Expected SELL CHoCH approved, rejections=${snap.rejectionReasons}", snap.isApprovedSignal)
        assertEquals(SignalDecision.SELL, snap.decision)
        assertEquals(StructureEventType.CHOCH, snap.confirmationEventType)
    }

    @Test
    fun example2_validSellMss_approvesAndDispatchesRealNotification() {
        val snap = buildSellFixture(cetfEventType = StructureEventType.MSS)
        assertTrue("Expected SELL MSS approved, rejections=${snap.rejectionReasons}", snap.isApprovedSignal)
        assertEquals(SignalDecision.SELL, snap.decision)
        assertEquals(1.11000, snap.etfDealingRange!!.equilibrium, 1e-6)
        assertEquals(PdArrayZoneClass.PREMIUM, snap.htfPdArrayInteraction!!.pdArray.zoneClassification)

        val posted = SignalNotificationHelper.notifySmcTradeSignal(context, snap)
        assertTrue(posted)
        assertEquals(1, Shadows.shadowOf(notifManager).allNotifications.size)
    }

    @Test
    fun example3_etfPdArrayOutsideActiveDealingRange_isRejected() {
        // Bullish OB at [1.07700–1.07900] is BELOW ETF EQ (1.09000) but OUTSIDE [1.08000–1.10000]
        val snap = buildBuyFixture(
            etfObLower = 1.07700,
            etfObUpper = 1.07900,
            cetfConfirmHigh = 1.07850,
            cetfConfirmLow = 1.07720,
            cetfConfirmClose = 1.07820
        )
        assertFalse(snap.isApprovedSignal)
        assertTrue(
            "Expected outside-dealing-range rejection reason, got ${snap.rejectionReasons}",
            snap.rejectionReasons.any { it.contains("outside the active ETF dealing range", ignoreCase = true) }
        )
        assertFalse(SignalNotificationHelper.notifySmcTradeSignal(context, snap))
        assertEquals(0, Shadows.shadowOf(notifManager).allNotifications.size)
    }

    @Test
    fun example4_dtfAndCetfDisagreement_isRejected() {
        val snap = buildBuyFixture(cetfEventDir = MarketBias.BEARISH)
        assertFalse(snap.isApprovedSignal)
        assertEquals(SignalDecision.WAIT, snap.decision)
        assertFalse(SignalNotificationHelper.notifySmcTradeSignal(context, snap))
        assertEquals(0, Shadows.shadowOf(notifManager).allNotifications.size)
    }

    @Test
    fun unclosedCetfConfirmationCandle_isRejected() {
        val snap = buildBuyFixture(cetfClosed = false)
        assertFalse(snap.isApprovedSignal)
        assertEquals(SignalDecision.WAIT, snap.decision)
        assertTrue(
            "Expected unclosed candle rejection, got ${snap.rejectionReasons}",
            snap.rejectionReasons.any { it.contains("unclosed", ignoreCase = true) }
        )
    }

    @Test
    fun invalidatedPdArray_isRejected() {
        val snap = buildBuyFixture(etfObMitigation = MitigationStatus.MITIGATED)
        assertFalse(snap.isApprovedSignal)
        assertEquals(SignalDecision.WAIT, snap.decision)
    }

    @Test
    fun example5_duplicateEvent_isBlocked_andNewEventIsAllowed() {
        val first = buildBuyFixture()
        assertTrue(first.isApprovedSignal)

        // Exact same event timestamp replayed -> blocked by Duplicate-Event Prevention
        val duplicate = buildBuyFixture(recentKeys = setOf(first.eventKey))
        assertFalse(duplicate.isApprovedSignal)
        assertTrue(
            duplicate.safetyValidation.rejectionReasons.any { it.contains("Duplicate", ignoreCase = true) }
        )

        // Distinct newer event timestamp -> approved
        val nextEvent = buildBuyFixture(
            recentKeys = setOf(first.eventKey),
            confirmationIndex = 35
        )
        assertTrue("Expected distinct new confirmation event to be approved", nextEvent.isApprovedSignal)
    }

    @Test
    fun notificationFailure_whenDisabledOrChannelMuted_returnsFalseAndDoesNotMarkSent() {
        val snap = buildBuyFixture()
        assertTrue(snap.isApprovedSignal)
        val store = SignalStore(context, "integration_test")

        // Case A: Notifications disabled at app level
        Shadows.shadowOf(notifManager).setNotificationsEnabled(false)
        val postedWhenDisabled = SignalNotificationHelper.notifySmcTradeSignal(context, snap)
        assertFalse("Must return false when notifications disabled", postedWhenDisabled)
        store.recordNotificationOutcome(snap.eventKey, postedWhenDisabled, "App notifications disabled")
        assertFalse("Must NOT mark sent on failed dispatch", store.hasSentSignalNotification(snap.eventKey))
        assertTrue(store.getNotificationDeliveryStatus(snap.eventKey)?.startsWith("FAILED:") == true)

        // Case B: App enabled, channel muted (IMPORTANCE_NONE)
        Shadows.shadowOf(notifManager).setNotificationsEnabled(true)
        val mutedChannel = NotificationChannel(
            SignalNotificationHelper.CHANNEL_CONFIRMED,
            SignalNotificationHelper.CHANNEL_CONFIRMED_NAME,
            NotificationManager.IMPORTANCE_NONE
        )
        notifManager.createNotificationChannel(mutedChannel)
        val postedWhenMuted = SignalNotificationHelper.notifySmcTradeSignal(context, snap)
        assertFalse("Must return false when target channel is muted", postedWhenMuted)

        // Case C: Runtime POST_NOTIFICATIONS permission revoked (Android 13+)
        val freshChannel = NotificationChannel(
            SignalNotificationHelper.CHANNEL_CONFIRMED,
            SignalNotificationHelper.CHANNEL_CONFIRMED_NAME,
            NotificationManager.IMPORTANCE_HIGH
        )
        notifManager.createNotificationChannel(freshChannel)
        Shadows.shadowOf(context as Application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val postedWithoutPerm = SignalNotificationHelper.notifySmcTradeSignal(context, snap)
        assertFalse("Must return false when POST_NOTIFICATIONS is denied", postedWithoutPerm)
        assertEquals(0, Shadows.shadowOf(notifManager).allNotifications.size)
    }

    @Test
    fun deterministicPdArraySelection_prefersUnmitigatedThenObThenClosest() {
        val obPartial = HtfPdArrayRef(
            id = "ETF_OB_PARTIAL",
            type = PdArrayType.ORDER_BLOCK,
            sourceRole = TimeframeRole.ETF,
            timeframe = "M15",
            direction = MarketBias.BULLISH,
            lower = 1.08400,
            upper = 1.08700,
            timestampMs = 1_000L,
            mitigation = MitigationStatus.PARTIAL
        )
        val fvgFresh = HtfPdArrayRef(
            id = "ETF_FVG_FRESH",
            type = PdArrayType.FVG,
            sourceRole = TimeframeRole.ETF,
            timeframe = "M15",
            direction = MarketBias.BULLISH,
            lower = 1.08400,
            upper = 1.08700,
            timestampMs = 1_000L,
            mitigation = MitigationStatus.UNMITIGATED
        )
        val obFresh = HtfPdArrayRef(
            id = "ETF_OB_FRESH",
            type = PdArrayType.ORDER_BLOCK,
            sourceRole = TimeframeRole.ETF,
            timeframe = "M15",
            direction = MarketBias.BULLISH,
            lower = 1.08400,
            upper = 1.08700,
            timestampMs = 900L,
            mitigation = MitigationStatus.UNMITIGATED
        )
        val chosen = SmcDecisionEngine.selectDeterministicPdArray(
            listOf(obPartial, fvgFresh, obFresh),
            referenceClose = 1.08550
        )
        assertEquals("ETF_OB_FRESH", chosen.id)

        val chosenWithoutOb = SmcDecisionEngine.selectDeterministicPdArray(
            listOf(obPartial, fvgFresh),
            referenceClose = 1.08550
        )
        assertEquals("ETF_FVG_FRESH", chosenWithoutOb.id)
    }

    @Test
    fun smcEngine_computesStrongWeakLevelsAndActiveExternalLegDealingRange() {
        // Two-wave bullish trend with externalLeftBars=3, externalRightBars=3
        val closes = listOf(
            29.0, 29.4, 29.8, 30.1, 30.4,
            30.0, 29.5, 29.0, 28.6, 28.3, 28.1,
            28.7, 29.3, 29.9, 30.4, 30.8, 31.2, 31.5, 31.8, 32.0, 32.2, 32.3, 32.4,
            31.9, 31.5, 31.1, 30.7, 30.3, 29.9, 29.6, 29.3, 29.1, 29.2, 29.1, 29.15, 29.20
        )
        val start = baseNowMs - closes.size * 3_600_000L
        val candles = closes.mapIndexed { i, c ->
            val openMs = start + i * 3_600_000L
            val o = if (i == 0) 28.9 else closes[i - 1]
            val l = if (i == 10) 28.00 else (minOf(o, c) - 0.05)
            val h = when (i) {
                4 -> 30.55
                22 -> 32.55
                else -> maxOf(o, c) + 0.05
            }
            Candle(openMs, openMs + 3_599_999L, o.coerceIn(l, h), h, l, c.coerceIn(l, h), 150.0, closed = true)
        }
        val result = SmcEngine.analyze(
            symbol = "XAGUSD",
            timeframe = "H1",
            allCandles = candles,
            config = com.example.data.model.SmcConfig(externalLeftBars = 3, externalRightBars = 3, internalLeftBars = 2, internalRightBars = 2)
        )
        assertEquals(MarketBias.BULLISH, result.bias)
        val pd = requireNotNull(result.premiumDiscount)
        assertEquals(28.00, pd.swingLow, 1e-6)
        assertEquals(32.55, pd.swingHigh, 1e-6)
        assertTrue(result.strongWeakLevels.any { it.label == "External Strong Low" })
        assertTrue(result.strongWeakLevels.any { it.label == "External Weak High" })
        assertNull(
            EtfDealingRangeAuthority.verifyEtfDealingRange(
                "XAGUSD", "H1", MarketBias.BULLISH, result, candles
            ).failureReasons.firstOrNull()
        )
    }
}
