package com.sheepskip.app

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** 宿主屏幕/掩码顺序的源码契约；不启动Android服务，也不触发设备或取树。 */
class ScreenServiceIntegrationTest {
    private val source = File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
        .replace("\r\n", "\n")

    private fun section(start: String, end: String): String {
        val from = source.indexOf(start)
        assertTrue("缺少入口：$start", from >= 0)
        val until = source.indexOf(end, from + start.length)
        assertTrue("缺少结束标记：$end", until > from)
        return source.substring(from, until)
    }

    @Test fun allThreeBroadcastsReconcileActualInteractiveState() {
        val receiver = section("private val screenReceiver =", "private fun registerScreenReceiver(")
        val register = section("private fun registerScreenReceiver(", "private fun unregisterScreenReceiver(")
        for (action in listOf("ACTION_SCREEN_ON", "ACTION_SCREEN_OFF", "ACTION_USER_PRESENT")) {
            assertTrue(receiver.contains("Intent.$action"))
            assertTrue(register.contains("addAction(Intent.$action)"))
        }
        assertEquals(1, Regex("reconcileScreenState\\(").findAll(receiver).count())
        assertFalse(receiver.contains("setScreenOn("))
        assertFalse(receiver.contains("sleeping ="))
        assertTrue(section("private fun reconcileScreenState(", "private fun applyEventMask(")
            .contains(".isInteractive"))
    }

    @Test fun wakingRestoresMaskBeforeOpeningBothGates() {
        val body = section("private fun reconcileScreenState(", "private fun applyEventMask(")
        val wake = body.substring(body.indexOf("sleeping = false"))
        assertTrue(wake.indexOf("if (applyEventMask(forceMask))") < wake.indexOf("screenWorkAllowed = true"))
        assertTrue(wake.indexOf("screenWorkAllowed = true") < wake.indexOf("engine?.setScreenOn(true)"))
        assertTrue(wake.contains("} else {\n                screenWorkAllowed = false\n                engine?.setScreenOn(false)"))
        assertFalse(body.contains("if (sleeping) return"))
        assertFalse(body.contains("if (!sleeping) return"))
    }

    @Test fun sleepingClosesBothGatesBeforeWritingMask() {
        val body = section("if (!interactive) {", "private fun applyEventMask(")
        val off = body.substringBefore("} else {")
        assertTrue(off.indexOf("screenWorkAllowed = false") < off.indexOf("engine?.setScreenOn(false)"))
        assertTrue(off.indexOf("engine?.setScreenOn(false)") < off.indexOf("sleeping = true"))
        assertTrue(off.indexOf("sleeping = true") < off.indexOf("applyEventMask(forceMask)"))
    }

    @Test fun maskFailureBlocksAndPendingCannotShortCircuitRetry() {
        val body = section("private fun applyEventMask(", "private val screenReceiver =")
        assertTrue(body.contains("): Boolean"))
        val missing = body.substringAfter("if (info == null) {").substringBefore("val fullFlags")
        val failure = body.substringAfter("catch (e: Exception)")
        for (branch in listOf(missing, failure)) {
            assertTrue(branch.contains("maskPending = true"))
            assertTrue(branch.contains("screenWorkAllowed = false"))
            assertTrue(branch.contains("engine?.setScreenOn(false)"))
            assertTrue(branch.contains("return false"))
        }
        assertTrue(body.contains("if (force || maskPending || info.eventTypes != want || info.flags != flags ||"))
        assertTrue(body.indexOf("info.notificationTimeout != NOTIFICATION_TIMEOUT_MS") <
            body.indexOf("info.notificationTimeout = NOTIFICATION_TIMEOUT_MS"))
        assertTrue(body.indexOf("serviceInfo = info") < body.indexOf("maskPending = false"))
        assertTrue(body.contains("sleeping -> 0"))
        assertTrue(body.contains("paymentQuiet -> AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED"))
    }

    @Test fun staleEventsAreRejectedBeforeBlockedWindowEventsRequestReconcile() {
        val body = section("override fun onAccessibilityEvent(", "private var lastEvtDiagAt")
        val guard = body.indexOf("if (sleeping || !screenWorkAllowed)")
        val request = body.indexOf("requestScreenStateCheck(\"blocked-window-event\")")
        assertTrue(body.indexOf("if (instance !== this) return") < guard)
        assertTrue(body.indexOf("if (windowEvent) eventGeneration++") < guard)
        assertTrue(guard < request)
        assertTrue(request < body.indexOf("ensureEngine()"))
        assertTrue(body.substring(0, request).contains("AccessibilityEvent.TYPE_WINDOWS_CHANGED"))
        val blocked = body.substring(guard, body.indexOf("ensureEngine()"))
        assertFalse(blocked.contains("screenWorkAllowed = true"))
        assertFalse(blocked.contains("setScreenOn(true)"))
    }

    @Test fun anyThreadRequestsCoalesceOneRunnableAndThrottleBeforePostingWithoutTimers() {
        assertTrue(source.contains("private val screenCheckQueued = AtomicBoolean(false)"))
        assertTrue(source.contains("private val lastScreenCheckAt = AtomicLong(-2_000L)"))
        assertTrue(source.contains("@Volatile\n    var screenWorkAllowed = false\n        private set"))
        val body = section("private val screenStateCheck = Runnable", "private fun reconcileScreenState(")
        val request = body.substringAfter("fun requestScreenStateCheck(reason: String)")
        assertTrue(request.contains("android.os.SystemClock.elapsedRealtime()"))
        assertTrue(request.contains("now - last < 2_000L"))
        assertTrue(request.contains("screenCheckQueued.compareAndSet(false, true)"))
        assertTrue(request.contains("lastScreenCheckAt.compareAndSet(last, now)"))
        assertTrue(request.indexOf("now - last < 2_000L") < request.indexOf("mainHandler.post(screenStateCheck)"))
        assertTrue(request.indexOf("lastScreenCheckAt.compareAndSet(last, now)") < request.indexOf("mainHandler.post(screenStateCheck)"))
        assertFalse(body.substringBefore("fun requestScreenStateCheck(").contains("elapsedRealtime"))
        assertTrue(body.contains("finally {\n            screenCheckQueued.set(false)"))
        assertFalse(body.contains("postDelayed"))
        assertFalse(body.contains("rootInActiveWindow"))
    }

    @Test fun allMaskMutationsRunOnMainAndHaveOneSystemWriter() {
        for ((start, end) in listOf(
            "fun setContentEvents(" to "fun setWantInputEvents(",
            "fun setWantInputEvents(" to "private var sleeping = true"
        )) {
            val body = section(start, end)
            assertTrue(body.indexOf("mainHandler.post") < body.indexOf("applyEventMask()"))
            assertTrue(body.contains("if (!maskPending) applyEventMask()"))
        }
        for ((start, end) in listOf(
            "private fun reconcileScreenState(" to "private fun applyEventMask(",
            "private fun applyEventMask(" to "private val screenReceiver ="
        )) assertTrue(section(start, end).contains("check(android.os.Looper.myLooper() == mainHandler.looper)"))
        assertEquals(1, Regex("(?m)^\\s*serviceInfo = info$").findAll(source).count())
    }

    @Test fun paymentPausesBeforeMaskAndOnlySuccessfulMaskReleasesPause() {
        val payment = section("private fun setPaymentQuiet(", "private val coreEventTypes:")
        assertTrue(payment.indexOf("mainHandler.post { setPaymentQuiet(on) }") < payment.indexOf("paymentQuiet = on"))
        assertTrue(payment.indexOf("engine?.setPaymentQuiet(true)") < payment.indexOf("if (applyEventMask())"))
        assertTrue(payment.contains("paymentResumePending = true"))
        assertFalse(payment.contains("engine?.setPaymentQuiet(false)"))
        val mask = section("private fun applyEventMask(", "private val screenReceiver =")
        assertTrue(mask.indexOf("serviceInfo = info") < mask.indexOf("engine?.setPaymentQuiet(false)"))
        assertTrue(mask.indexOf("maskPending = false") < mask.indexOf("engine?.setPaymentQuiet(false)"))
        assertTrue(source.contains("if (paymentQuiet || paymentResumePending) return"))
        assertEquals(1, Regex("eng.setPaymentQuiet\\(paymentQuiet \\|\\| paymentResumePending\\)").findAll(source).count())
    }

    @Test fun bestPayAndOrdinaryPaymentsKeepTheirExistingProtection() {
        val pkg = "com.chinatelecom.bestpayclient"
        val main = "$pkg.ui.MainActivity"
        val own = "com.sheepskip.app"
        assertEquals(SkipService.PaymentPage.LAUNCH, SkipService.paymentPage(pkg, main, own))
        for (page in listOf("$pkg.ui.CashierActivity", "$pkg.ui.QrPayActivity", "$pkg.ui.VerifyActivity",
            "com.sdk.payment.PayActivity")) {
            assertEquals(page, SkipService.PaymentPage.SENSITIVE, SkipService.paymentPage(pkg, page, own))
        }
        assertEquals(SkipService.PaymentPage.UNKNOWN_FINANCIAL, SkipService.paymentPage(pkg, "$pkg.ui.MainActivityAlias", own))
        assertEquals(SkipService.PaymentPage.UNKNOWN_FINANCIAL, SkipService.paymentPage("com.unionpay", null, own))
        assertEquals(SkipService.PaymentPage.SENSITIVE,
            SkipService.paymentPage("com.tencent.mm", "com.tencent.mm.ui.CashierActivity", own))
        assertEquals(SkipService.PaymentPage.ORDINARY,
            SkipService.paymentPage("com.eg.android.AlipayGphone", "com.alipay.AlipayLogin", own))
        assertEquals(SkipService.PaymentPage.SENSITIVE,
            SkipService.paymentPage("com.coloros.securepay", null, own))
    }

    @Test fun noisyWindowsDoNotReleasePaymentAndNewBankLaunchCanExitIt() {
        val bank = "cmb.pb"
        val launch = "$bank.app.mainframe.container.PBMainActivity"
        val prev = SkipService.PaymentPage.LAUNCH
        assertTrue(SkipService.keepPaymentProtection(prev, bank, 7, bank, launch, 7, true, true))
        assertTrue(SkipService.keepPaymentProtection(prev, bank, 7, bank, launch, 8, false, true))
        assertFalse(SkipService.keepPaymentProtection(prev, bank, 7, bank, launch, 8, true, true))
        val best = "com.chinatelecom.bestpayclient"
        assertTrue(SkipService.keepPaymentProtection(prev, best, 7, best, "$best.ui.MainActivity", 8, true, true))
        val ordinary = SkipService.PaymentPage.ORDINARY
        assertTrue(SkipService.keepPaymentProtection(ordinary, bank, 7, null, null, -1, false, true))
        assertTrue(SkipService.keepPaymentProtection(ordinary, bank, 7, "com.android.systemui", "android.widget.FrameLayout", 9, false, true))
        assertFalse(SkipService.keepPaymentProtection(ordinary, bank, 7, "com.android.launcher", "com.android.launcher.Launcher", 10, true, true))
        assertTrue(source.contains("if ((paymentQuiet || paymentResumePending) && selectedIme) return"))
        assertTrue(source.contains("if (evPkg == COLOROS_SECUREPAY)"))
    }

    @Test fun bankLaunchIsNotTreatedAsPaymentButSensitiveAndAmbiguousPagesAreBlocked() {
        val pkg = "cmb.pb"
        val own = "com.sheepskip.app"
        val launch = "$pkg.app.mainframe.container.PBMainActivity"
        assertEquals(SkipService.PaymentPage.LAUNCH, SkipService.paymentPage(pkg, launch, own))
        assertEquals(SkipService.PaymentPage.LAUNCH,
            SkipService.paymentPage("com.example.bank", "com.example.bank.SplashActivity", own))
        for (activity in listOf(null, "android.widget.FrameLayout", "$pkg.UnidentifiedActivity", "other.app.SplashActivity")) {
            assertEquals(activity, SkipService.PaymentPage.UNKNOWN_FINANCIAL, SkipService.paymentPage(pkg, activity, own))
        }
        for (activity in listOf("$pkg.CashierActivity", "$pkg.TransferActivity", "$pkg.PaymentVerificationActivity",
            "$pkg.LoginActivity", "$pkg.pay.SplashActivity")) {
            assertEquals(activity, SkipService.PaymentPage.SENSITIVE, SkipService.paymentPage(pkg, activity, own))
        }
    }

    @Test fun reconnectUsesSingleReconcileAndRootReadsLeaveMain() {
        val connect = section("override fun onServiceConnected()", "private var sleepDropAt")
        assertTrue(connect.indexOf("registerScreenReceiver()") < connect.indexOf("reconcileScreenState(\"service-connected\", forceMask = true)"))
        assertEquals(1, Regex("reconcileScreenState\\(").findAll(connect).count())
        assertEquals(1, Regex("eng.setScreenOn\\(screenWorkAllowed\\)").findAll(source).count())
        assertFalse(source.contains("eng.setScreenOn(!sleeping)"))
        val resume = connect.substringAfter("mainHandler.postDelayed({").substringBefore("}, 900L)")
        assertTrue(resume.indexOf("eng.post {") < resume.indexOf("rootInActiveWindow"))
        assertTrue(resume.contains("!isCurrentConnection(connection) || engine !== eng || sleeping"))
        val payment = connect.substringAfter("val paymentGeneration = eventGeneration")
        assertTrue(payment.indexOf("Thread {") < payment.indexOf("rootInActiveWindow"))
        assertEquals(2, Regex("eventGeneration != paymentGeneration").findAll(payment).count())
        assertTrue(payment.indexOf("mainHandler.post {") < payment.indexOf("setPaymentQuiet(true)"))
    }

    @Test fun bindingAndEventsShareOneBackgroundBuildAndOnlyCurrentAttemptPublishes() {
        val connect = section("override fun onServiceConnected()", "private var sleepDropAt")
        val event = section("override fun onAccessibilityEvent(", "private var lastEvtDiagAt")
        assertFalse(connect.contains("store.loadUserRules()"))
        assertFalse(connect.contains("store.saveUserRules("))
        assertTrue(connect.contains("ensureEngine()"))
        assertTrue(event.contains("ensureEngine()"))
        for (entry in listOf(connect, event)) {
            assertFalse(entry.contains("buildEngineInstance("))
            assertFalse(entry.contains("loadBlocking()"))
        }
        val build = section("private fun ensureEngine(", "private fun setPaymentQuiet(")
        val worker = build.indexOf("Thread {")
        val accept = build.indexOf("startup.complete(attempt, success = true)")
        val publish = build.indexOf("engine = eng")
        assertTrue(build.indexOf("startup.request(") in 0 until worker)
        assertTrue(build.indexOf("repo.loadBlocking()") in worker until accept)
        assertTrue(build.indexOf("cleanUser ?: bindingStore.loadUserRules()") in worker until accept)
        assertTrue(build.indexOf("bindingStore.saveUserRules(user)") in worker until accept)
        assertTrue(build.indexOf("buildEngineInstance(") in worker until accept)
        assertTrue(build.indexOf("mainHandler.post {") in worker until accept)
        assertTrue(build.indexOf("!isCurrentConnection(connection) || !startup.complete(attempt, success = true)") in worker until accept)
        assertTrue(build.indexOf("eng.dispose()") in accept until publish)
        assertTrue(build.indexOf("eng.setPaymentQuiet(") in publish until build.indexOf("eng.setScreenOn("))
        assertFalse(build.contains("postDelayed"))
    }

    @Test fun resumeKeepsRecentsAndForegroundServiceWithoutPackageFilterWork() {
        val activity = File("src/main/java/com/sheepskip/app/MainActivity.kt").readText()
        val resume = activity.substringAfter("override fun onResume()").substringBefore("@Composable")
        assertTrue(resume.contains("RecentsVisibility.sync(applicationContext)"))
        assertTrue(resume.contains("syncKeepAlive()"))
        assertFalse(resume.contains("newSingleThreadExecutor"))
        assertFalse(resume.contains("filter="))
        assertFalse(source.contains("refreshPackageFilterIfNeeded"))
        assertFalse(activity.contains("refreshPackageFilterIfNeeded"))
    }

    @Test fun actualScreenTransitionsInvalidatePaymentReadsAndBackgroundGatesAreVolatile() {
        val body = section("private fun reconcileScreenState(", "private fun applyEventMask(")
        assertTrue(body.contains("val targetSleeping = !interactive"))
        assertTrue(body.contains("if (sleeping != targetSleeping) eventGeneration++"))
        assertTrue(body.indexOf("if (sleeping != targetSleeping) eventGeneration++") < body.indexOf("if (!interactive) {"))
        for (field in listOf("sleeping", "paymentQuiet", "paymentResumePending", "eventGeneration")) {
            assertTrue(source.contains("@Volatile private var $field ="))
        }
    }

    @Test fun unbindAndDestroyBlockAndCancelWithoutReconcileLoops() {
        for ((start, end) in listOf(
            "override fun onUnbind(" to "override fun onDestroy()",
            "override fun onDestroy()" to "fun reloadRules()"
        )) {
            val body = section(start, end)
            assertTrue(body.contains("startup.disconnect()"))
            assertTrue(body.contains("screenWorkAllowed = false"))
            assertTrue(body.contains("engine?.setScreenOn(false)"))
            assertTrue(body.contains("engine?.dispose()"))
            assertTrue(body.contains("engine = null"))
            assertTrue(body.contains("mainHandler.removeCallbacks(screenStateCheck)"))
            assertTrue(body.contains("screenCheckQueued.set(false)"))
        }
        val reconcile = section("private val screenStateCheck = Runnable", "private val screenReceiver =")
        assertFalse(reconcile.contains("postDelayed"))
        assertFalse(reconcile.contains("WakeLock"))
        assertFalse(reconcile.contains("rootInActiveWindow"))
    }
}
