package com.sheepskip.app

import android.content.ComponentName
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject

internal data class RecoveryDecision(val shouldAttempt: Boolean, val reason: String)

internal object A11yRestorePolicy {
    fun eventToken(name: String, value: Long): String = "$name:$value"
    fun initialConfirmedOn(authorizedNow: Boolean, hasLedger: Boolean): Boolean = !hasLedger && authorizedNow
    fun clearExplicitOff(explicitOff: Boolean, authorizedNow: Boolean): Boolean = explicitOff && authorizedNow

    // token 只标识事件，不能把“当时正常”误当成之后永不再试。
    fun shouldSchedule(token: String, pendingToken: String?, attemptedToken: String?): Boolean =
        pendingToken != token

    fun decide(
        explicitOff: Boolean,
        lastKnownOn: Boolean,
        externalUnknown: Boolean,
        systemEvent: Boolean,
        authorizedNow: Boolean,
        hasWritePermission: Boolean,
    ): RecoveryDecision = when {
        explicitOff -> RecoveryDecision(false, "explicit_user_disable")
        authorizedNow -> RecoveryDecision(false, "already_authorized")
        !lastKnownOn -> RecoveryDecision(false, "not_previously_enabled")
        !hasWritePermission -> RecoveryDecision(false, "write_permission_missing")
        else -> RecoveryDecision(true, if (systemEvent) "system_event_recovery" else "settings_recovery")
    }

    fun shouldRebindDisconnected(authorizedNow: Boolean, connected: Boolean, settledCheck: Boolean): Boolean =
        authorizedNow && !connected && settledCheck

    fun shouldClearPendingAfterSettledCheck(authorizedNow: Boolean, settledCheck: Boolean): Boolean =
        authorizedNow && settledCheck

    fun withoutOwn(entries: List<String>, packageName: String): List<String> = entries.filterNot {
        val normalized = it.trim()
        normalized == "$packageName/com.google.android.accessibility.selecttospeak.SelectToSpeakService" ||
            normalized == "$packageName/com.sheepskip.app.SkipService" || normalized == "$packageName/.SkipService"
    }
}

/** 历史自愈路径：设置观察 + 开机/升级补写 + 持久一次性 Job；台账只记录、不阻止恢复。 */
object A11yRestore {
    private const val PREFS = "a11y_recovery_ledger"
    private const val EVENTS = "events"
    private const val KEY_OFF = "explicit_off"
    private const val KEY_OFF_CONFIRMED = "explicit_off_confirmed"
    private const val KEY_ON = "last_known_on"
    private const val KEY_UNKNOWN = "external_unknown"
    private const val KEY_VERSION = "last_version"
    private const val KEY_BOOT_COUNT = "last_boot_count"
    private const val KEY_PENDING = "pending_system_event_token"
    private const val KEY_ATTEMPTED = "attempted_system_event_token"
    private const val KEY_ENABLED = Settings.Secure.ACCESSIBILITY_ENABLED
    private const val KEY_LIST = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    private const val KEY_EXEMPT = "accessibility_turn_off_skip_package"
    private const val MAIN_SERVICE = "com.google.android.accessibility.selecttospeak.SelectToSpeakService"
    private const val LEGACY_SERVICE = "com.sheepskip.app.SkipService"
    private val worker by lazy { Handler(HandlerThread("a11y-recovery").apply { start() }.looper) }
    private var observerRegistered = false
    private var recoveryQueued = false
    private var retryQueued = false
    @Volatile private var repairing = false
    @Volatile private var stopping = false
    @Volatile private var shortcutOffUntil = 0L
    private var lastObservedAuthorized: Boolean? = null

    fun markShortcutToggle() {
        shortcutOffUntil = SystemClock.elapsedRealtime() + 5_000L
    }
    private var lastRebindAt = 0L
    @Volatile private var bindGeneration = 0L
    private val bootInstallLock = Any()

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun component(context: Context, name: String) = ComponentName(context.packageName, name)
    private fun main(context: Context) = component(context, MAIN_SERVICE).flattenToString()
    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
    private fun currentList(context: Context): List<String>? = runCatching {
        Settings.Secure.getString(context.contentResolver, KEY_LIST).orEmpty().split(':')
            .map { it.trim() }.filter { it.isNotEmpty() && it != "null" }.distinct()
    }.getOrNull()
    private fun enabledFlag(context: Context): Boolean? = runCatching {
        Settings.Secure.getInt(context.contentResolver, KEY_ENABLED, 0) == 1
    }.getOrNull()
    private fun containsMain(context: Context, entries: List<String>) = entries.any {
        ComponentName.unflattenFromString(it) == component(context, MAIN_SERVICE)
    }
    fun isMainAuthorized(context: Context): Boolean = enabledFlag(context) == true &&
        currentList(context)?.let { containsMain(context, it) } == true

    fun isExplicitOff(context: Context): Boolean = prefs(context).getBoolean(KEY_OFF, false)
    fun shouldRun(context: Context): Boolean = !isExplicitOff(context) &&
        (prefs(context).getBoolean(KEY_ON, false) || isMainAuthorized(context))

    fun checkEvent(context: Context, reason: String) {
        if (com.sheepskip.app.priv.AutomationRuntime.isSelected(context)) {
            com.sheepskip.app.priv.AutomationRuntime.checkEvent(context, reason)
            return
        }
        val app = context.applicationContext
        worker.post {
            KeepAliveDiagnostics.record(app, "state_check", reason,
                "authorized=${isMainAuthorized(app)},bound=${SkipService.instance != null},off=${isExplicitOff(app)}")
            com.sheepskip.app.priv.Privilege.autoGrantWriteSecure(app, reason)
            SkipService.instance?.checkConnection(reason)
            requestRecovery(app, reason, delayedCheck = true)
            KeepAliveRuntime.syncGuard()
        }
    }

    private fun append(context: Context, event: String, reason: String, result: String) = synchronized(this) {
        val p = prefs(context)
        val records = runCatching { JSONArray(p.getString(EVENTS, "[]")) }.getOrElse { JSONArray() }
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionCode.toLong() }.getOrDefault(0L)
        records.put(JSONObject().put("event", event).put("reason", reason).put("result", result)
            .put("timeMs", System.currentTimeMillis()).put("elapsedMs", SystemClock.elapsedRealtime())
            .put("pid", android.os.Process.myPid()).put("generation", bindGeneration).put("version", version))
        KeepAliveDiagnostics.record(context, event, reason, result)
        while (records.length() > 128) records.remove(0)
        p.edit().putString(EVENTS, records.toString()).commit()
    }

    @Synchronized
    fun exportLedger(context: Context): String {
        val records = runCatching { JSONArray(prefs(context).getString(EVENTS, "[]")) }.getOrElse { JSONArray() }
        return (0 until records.length()).joinToString("\n") { records.getJSONObject(it).toString() }
    }

    @Synchronized
    fun recordExplicitEnable(context: Context, result: Boolean) {
        if (result) prefs(context).edit().putBoolean(KEY_OFF, false).putBoolean(KEY_ON, true)
            .putBoolean(KEY_UNKNOWN, false).commit()
        append(context, "explicit_user_enable", "user_action", if (result) "success" else "failed")
    }

    @Synchronized
    fun recordExplicitDisable(context: Context, result: Boolean) {
        prefs(context).edit().putBoolean(KEY_OFF, true).putBoolean(KEY_OFF_CONFIRMED, result).remove(KEY_PENDING).commit()
        append(context, "explicit_user_disable", "user_action", if (result) "success" else "failed")
    }

    @Synchronized
    fun recordBind(context: Context, generation: Long = bindGeneration + 1) {
        if (generation < bindGeneration) return
        bindGeneration = generation
        if (isMainAuthorized(context) && !prefs(context).getBoolean(KEY_OFF, false)) {
            prefs(context).edit().putBoolean(KEY_ON, true).putBoolean(KEY_UNKNOWN, false).commit()
        }
        append(context, "bind", "service_connected", "observed")
        KeepAliveRuntime.syncGuard()
        if (SkipService.canWriteSecure(context)) {
            ensureExempt(context)
            AccessibilityShortcut.ensureAutomatic(context)
        }
    }
    fun recordUnbind(context: Context, generation: Long = bindGeneration) {
        if (!KeepAlivePolicy.acceptCallback(bindGeneration, generation)) { append(context, "unbind", "stale_generation", "ignored"); return }
        append(context, "unbind", "service_disconnected", "observed")
        checkAfterDisconnect(context, "service_disconnected")
    }
    fun recordDestroy(context: Context, generation: Long = bindGeneration) {
        if (!KeepAlivePolicy.acceptCallback(bindGeneration, generation)) { append(context, "destroy", "stale_generation", "ignored"); return }
        append(context, "destroy", "service_destroyed", "observed")
        checkAfterDisconnect(context, "service_destroyed")
    }

    /** 自动补授 WSS 的结果入台账 —— 成功与否都要能查，否则判断不了自愈到底有没有条件。 */
    fun recordAutoGrant(context: Context, ok: Boolean, error: String?, channel: String) {
        append(
            context, "auto_grant_wss", "channel_${channel.lowercase()}",
            if (ok) "success" else "failed:" + (error ?: "unknown").take(60)
        )
    }

    private fun checkAfterDisconnect(context: Context, reason: String) {
        val app = context.applicationContext
        val generation = bindGeneration
        worker.postDelayed({
            // 新实例已经绑定则旧实例的退出回调作废，不与正常升级/重绑争抢。
            if (generation != bindGeneration) return@postDelayed
            recover(app, reason, isMainAuthorized(app) && SkipService.instance == null)
            BootJobService.schedule(app)
        }, 8_000L)
    }

    fun recordAppStart(context: Context) {
        if (com.sheepskip.app.priv.AutomationRuntime.isSelected(context)) {
            com.sheepskip.app.priv.AutomationRuntime.checkEvent(context, "app_start")
            return
        }
        val app = context.applicationContext
        worker.post {
            val p = prefs(app)
            val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionCode.toLong() }.getOrDefault(0L)
            val boot = runCatching { Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1)
            val oldVersion = p.getLong(KEY_VERSION, -1)
            val oldBoot = p.getInt(KEY_BOOT_COUNT, -1)
            val entries = currentList(app)
            // A confirmed OFF persisted before this process died. An enabled system state now
            // means the user enabled it externally while the app was not observing changes.
            if (p.getBoolean(KEY_OFF, false) && p.getBoolean(KEY_OFF_CONFIRMED, false) && isMainAuthorized(app)) {
                p.edit().putBoolean(KEY_OFF, false).putBoolean(KEY_OFF_CONFIRMED, false)
                    .putBoolean(KEY_ON, true).commit()
                com.sheepskip.app.data.Settings(app).silentMode = false
                append(app, "explicit_user_enable", "external_enable_after_process_exit", "observed")
            }
            val previouslyEnabled = isMainAuthorized(app) || entries?.any {
                ComponentName.unflattenFromString(it) == component(app, LEGACY_SERVICE)
            } == true
            if (previouslyEnabled && !p.getBoolean(KEY_OFF, false)) p.edit().putBoolean(KEY_ON, true).commit()
            append(app, "app_start", "application_created", "observed")
            when {
                oldVersion >= 0 && version > oldVersion -> markSystemEvent(app, "my_package_replaced:$version")
                oldBoot >= 0 && boot >= 0 && boot != oldBoot -> markSystemEvent(app, "boot:$boot")
                else -> requestRecovery(app, "app_start", delayedCheck = true)
            }
            p.edit().putLong(KEY_VERSION, version).putInt(KEY_BOOT_COUNT, boot).commit()
            BootJobService.schedule(app)
        }
    }

    @Synchronized
    fun markSystemEvent(context: Context, event: String) {
        val token = when (event) {
            "boot" -> A11yRestorePolicy.eventToken("boot", runCatching {
                Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1).toLong()
            }.getOrDefault(-1L))
            "my_package_replaced" -> A11yRestorePolicy.eventToken(event, runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionCode.toLong()
            }.getOrDefault(0L))
            else -> event.takeIf { it.startsWith("boot:") || it.startsWith("my_package_replaced:") } ?: return
        }
        // 即使此刻正常也保留延时复核：系统可能在 boot detected 之后才清名单。
        val p = prefs(context)
        val shouldSchedule = A11yRestorePolicy.shouldSchedule(token, p.getString(KEY_PENDING, null), p.getString(KEY_ATTEMPTED, null))
        p.edit().putString(KEY_PENDING, token).commit()
        append(context, token.substringBefore(':'), "system_event_$token", if (isMainAuthorized(context)) "already_authorized" else "detected_off")
        if (shouldSchedule) requestRecovery(context, token, delayedCheck = true)
        BootJobService.scheduleRetry(context)
    }

    fun onSettingsChanged(context: Context) {
        PureCompanionController.reconcile(context)
        if (com.sheepskip.app.priv.AutomationRuntime.isSelected(context)) return
        if (repairing || stopping) return
        val on = isMainAuthorized(context)
        val p = prefs(context)
        val wasOff = lastObservedAuthorized == false
        lastObservedAuthorized = on
        if (on && (!isExplicitOff(context) || wasOff)) {
            // Only an observed off-to-on edge clears an intentional stop, not a stale ON callback.
            p.edit().putBoolean(KEY_OFF, false).putBoolean(KEY_ON, true).putBoolean(KEY_UNKNOWN, false).commit()
            com.sheepskip.app.data.Settings(context).silentMode = false
        }
        if (!on && SystemClock.elapsedRealtime() < shortcutOffUntil) {
            p.edit().putBoolean(KEY_OFF, true).putBoolean(KEY_OFF_CONFIRMED, true).remove(KEY_PENDING).commit()
            com.sheepskip.app.data.Settings(context).silentMode = true
            BootJobService.cancel(context)
            com.sheepskip.app.priv.PrivilegedKeepAlive.stop()
            KeepAliveRuntime.stopGuardConfirmed()
            KeepAliveService.sync(context, false)
            append(context, "explicit_user_disable", "volume_shortcut", "observed")
            return
        }
        if (!on) p.edit().putBoolean(KEY_UNKNOWN, true).commit()
        append(context, "settings_observed", if (on) "enabled_and_listed" else "external_unknown", if (on) "on" else "off_or_unknown")
        if (!on) requestRecovery(context, "settings_changed")
    }

    @Synchronized
    fun registerSettingsObserver(context: Context) {
        if (observerRegistered) return
        val app = context.applicationContext
        val observer = object : ContentObserver(worker) {
            override fun onChange(selfChange: Boolean, uri: Uri?) = onSettingsChanged(app)
        }
        app.contentResolver.registerContentObserver(Settings.Secure.getUriFor(KEY_ENABLED), false, observer)
        app.contentResolver.registerContentObserver(Settings.Secure.getUriFor(KEY_LIST), false, observer)
        lastObservedAuthorized = isMainAuthorized(app)
        observerRegistered = true
    }

    @Synchronized
    private fun requestRecovery(context: Context, reason: String, delayedCheck: Boolean = false) {
        val app = context.applicationContext
        if (!recoveryQueued) {
            recoveryQueued = true
            worker.post {
                synchronized(this) { recoveryQueued = false }
                recover(app, reason, false)
            }
        }
        if (delayedCheck && !retryQueued) {
            retryQueued = true
            worker.postDelayed({
                synchronized(this) { retryQueued = false }
                recover(app, "${reason}_settled", false)
            }, 8_000L)
        }
    }

    fun restoreAsync(context: Context, onDone: ((Boolean) -> Unit)? = null) {
        val app = context.applicationContext
        worker.post {
            val ok = restore(app)
            if (onDone != null) Handler(Looper.getMainLooper()).post { onDone(ok) }
        }
    }
    fun rebindAsync(context: Context, reason: String = "service_unresponsive") {
        val app = context.applicationContext
        worker.post { recover(app, reason, true) }
    }
    fun restore(context: Context): Boolean = recover(context, "self_check", false)
    fun tryRecover(context: Context): Boolean = recover(context, "persistent_job", false)

    @Synchronized
    private fun recover(context: Context, reason: String, forceRebind: Boolean): Boolean {
        if (com.sheepskip.app.priv.AutomationRuntime.isSelected(context)) {
            com.sheepskip.app.priv.AutomationRuntime.checkEvent(context, reason)
            return false
        }
        val p = prefs(context)
        val list = currentList(context) ?: return false
        val enabled = enabledFlag(context) ?: return false
        val authorized = enabled && containsMain(context, list)
        if (authorized && !p.getBoolean(KEY_OFF, false)) p.edit().putBoolean(KEY_ON, true).commit()
        val needsRebind = forceRebind || A11yRestorePolicy.shouldRebindDisconnected(
            authorized, SkipService.instance != null,
            reason.endsWith("_settled") || reason == "persistent_job" || reason == "self_check")
        val decision = A11yRestorePolicy.decide(p.getBoolean(KEY_OFF, false), p.getBoolean(KEY_ON, false),
            p.getBoolean(KEY_UNKNOWN, false), p.contains(KEY_PENDING), authorized && !needsRebind, SkipService.canWriteSecure(context))
        if (!decision.shouldAttempt) {
            if (decision.reason == "already_authorized") {
                ensureExempt(context)
                if (A11yRestorePolicy.shouldClearPendingAfterSettledCheck(authorized, reason.endsWith("_settled"))) {
                    p.edit().remove(KEY_PENDING).commit()
                }
            }
            append(context, "recovery_check", reason, decision.reason)
            return authorized && !p.getBoolean(KEY_OFF, false)
        }
        if (repairing || (needsRebind && lastRebindAt != 0L && SystemClock.elapsedRealtime() - lastRebindAt < 30_000L)) return false
        repairing = true
        /*
         * 重绑要先把自己从名单里摘掉再写回，中间存在一个空窗：写回失败或进程在这段时间
         * 被杀，名单就永久少了我们。所以摘除前把原名单留一份，失败时立刻写回去。
         */
        var stripped: String? = null
        try {
            val cr = context.contentResolver
            val others = A11yRestorePolicy.withoutOwn(list, context.packageName)
            if (needsRebind) {
                lastRebindAt = SystemClock.elapsedRealtime()
                stripped = list.joinToString(":")
                if (!Settings.Secure.putString(cr, KEY_LIST, others.joinToString(":"))) {
                    stripped = null
                    return false
                }
                // 历史重绑的摘除间隔；只在后台线程执行，绝不删除其它服务。
                Thread.sleep(800L)
            }
            val latestOthers = if (needsRebind) {
                val latest = currentList(context)
                if (latest == null) {
                    restoreStripped(context, stripped, "list_unreadable")
                    return false
                }
                A11yRestorePolicy.withoutOwn(latest, context.packageName)
            } else others
            val next = latestOthers + main(context)
            val wrote = (next == currentList(context) || Settings.Secure.putString(cr, KEY_LIST, next.joinToString(":"))) &&
                (enabledFlag(context) == true || Settings.Secure.putInt(cr, KEY_ENABLED, 1))
            val success = wrote && isMainAuthorized(context)
            if (!success) restoreStripped(context, stripped, "write_failed")
            p.edit().putString(KEY_ATTEMPTED, p.getString(KEY_PENDING, reason)).commit()
            if (success) {
                p.edit().putBoolean(KEY_ON, true).putBoolean(KEY_UNKNOWN, false).remove(KEY_PENDING).commit()
                ensureExempt(context)
            }
            append(context, "recovery_result", if (needsRebind) "rebind_$reason" else reason, if (success) "success" else "failed")
            return success
        } catch (error: Exception) {
            restoreStripped(context, stripped, error.javaClass.simpleName)
            append(context, "recovery_result", reason, "failed_${error.javaClass.simpleName}")
            return false
        } finally {
            repairing = false
        }
    }

    /** 历史安装入口：只允许显式后台调用，不在 Application 或绑定回调里自动探测 root。 */
    fun installBootScript(context: Context): Boolean = synchronized(bootInstallLock) {
        if (Looper.myLooper() == Looper.getMainLooper()) return false
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionCode.toLong() }
            .getOrDefault(0L)
        val p = prefs(context)
        if (p.getLong("boot_script_version", -1L) == version) return true
        val assets = runCatching {
            listOf("boot_heal.sh", "sheepskip_guard.sh").map { asset ->
                context.assets.open(asset).use { it.readBytes() }
            }
        }.getOrElse { return false }
        if (android.os.Process.myUid() / 100000 != 0) return false
        if (!RootShell.available()) return false
        // Do not invent a boot directory on temporary-root-only devices.
        if (!RootShell.exec("test -d /data/adb/service.d && { test -d /data/adb/ksu || test -d /data/adb/magisk || command -v magisk >/dev/null 2>&1; }")) {
            append(context, "boot_script_install", "boot_manager_missing", "unsupported")
            return false
        }
        val dir = "/data/adb/service.d"
        val names = listOf("sheepskip_boot.sh", "sheepskip_guard.sh", "boot_heal.sh")
        val backup = "$dir/.sheepskip_pre21_${System.currentTimeMillis()}"
        val retired = "#!/system/bin/sh\n# 兼容旧入口：实际恢复只由 sheepskip_boot.sh 执行。\nexit 0\n".toByteArray(Charsets.UTF_8)
        val writes = names.zip(assets + listOf(retired)).joinToString(" && ") { (name, bytes) ->
            val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            "printf '%s' '$b64' | base64 -d > $dir/.$name.tmp && chmod 755 $dir/.$name.tmp && mv $dir/.$name.tmp $dir/$name"
        }
        val backups = names.joinToString(" && ") { name ->
            "if [ -f $dir/$name ]; then cp -p $dir/$name $backup/$name; fi"
        }
        val ok = RootShell.exec("mkdir -p $backup && $backups && $writes")
        if (ok) p.edit().putLong("boot_script_version", version).commit()
        append(context, "boot_script_install", "explicit_background_request", if (ok) "success" else "failed")
        ok
    }

    /**
     * 把本包写进 ColorOS 系的「无障碍自动关闭豁免名单」。
     *
     * 两个踩过的坑写在这里：
     *  1. 空值也必须能写。ColorOS **不会**在用户手动开无障碍时自动加名单 ——
     *     那台测试机名单里的一条是 1.0 时期用 adb 写进去的。所以新机器上的首次写入
     *     只能由这里完成，早期 `?: return false` 会让它永远写不进去。
     *  2. 写完必须回读。`putString` 返回 true 不代表系统认，不读一遍就是「以为写进去了」。
     *     结果写进台账，让「到底写没写进去」变成可查的事实。
     */
    fun ensureExempt(context: Context): Boolean = runCatching {
        if (!SkipService.canWriteSecure(context)) return false
        val cr = context.contentResolver
        val existing = Settings.Secure.getString(cr, KEY_EXEMPT)
        // 键不存在且不是 OPPO 系：不创建，避免在别家 ROM 上留一个没人读的键。
        if (existing == null && !isColorOsFamily()) {
            append(context, "exempt", "key_missing", "skipped_non_coloros")
            return false
        }
        val packages = existing.orEmpty().split(':').map { it.trim() }
            .filter { it.isNotEmpty() && it != "null" }
        if (context.packageName in packages) return true
        val next = (packages + context.packageName).joinToString(":")
        val wrote = Settings.Secure.putString(cr, KEY_EXEMPT, next)
        val readBack = Settings.Secure.getString(cr, KEY_EXEMPT).orEmpty()
            .split(':').map { it.trim() }
        val ok = wrote && context.packageName in readBack
        append(context, "exempt", if (existing == null) "created" else "appended",
            if (ok) "success" else "failed")
        ok
    }.getOrDefault(false)

    private fun isColorOsFamily(): Boolean {
        val maker = runCatching { Build.MANUFACTURER }.getOrDefault("").lowercase()
        val brand = runCatching { Build.BRAND }.getOrDefault("").lowercase()
        return listOf(maker, brand).any {
            it.contains("oppo") || it.contains("oneplus") || it.contains("realme")
        }
    }

    /** 重绑中途失败时把摘掉的名单写回去 —— 不写回就是永久缺席。 */
    private fun restoreStripped(context: Context, stripped: String?, reason: String) {
        if (stripped == null) return
        val ok = runCatching {
            Settings.Secure.putString(context.contentResolver, KEY_LIST, stripped)
        }.getOrDefault(false)
        append(context, "recovery_rollback", reason, if (ok) "restored" else "failed")
    }

    @Synchronized
    fun enableByUser(context: Context): Boolean = runCatching {
        prefs(context).edit().putBoolean(KEY_OFF, false).putBoolean(KEY_ON, true).commit()
        if (isMainAuthorized(context)) { recordExplicitEnable(context, true); return true }
        if (!SkipService.canWriteSecure(context)) {
            com.sheepskip.app.priv.Privilege.autoGrantWriteSecure(context, "channel_connected")
            return false
        }
        val existing = currentList(context) ?: return false
        val ours = setOf(component(context, MAIN_SERVICE), component(context, LEGACY_SERVICE))
        val next = existing.filterNot { ComponentName.unflattenFromString(it) in ours } + main(context)
        val written = (if (SkipService.canWriteSecure(context)) Settings.Secure.putString(context.contentResolver, KEY_LIST, next.joinToString(":"))
            else RootShell.exec("settings put secure $KEY_LIST ${quote(next.joinToString(":"))}")) &&
            (enabledFlag(context) == true || if (SkipService.canWriteSecure(context)) Settings.Secure.putInt(context.contentResolver, KEY_ENABLED, 1)
            else RootShell.exec("settings put secure $KEY_ENABLED 1"))
        val ok = written && isMainAuthorized(context)
        recordExplicitEnable(context, ok)
        if (ok) {
            com.sheepskip.app.data.Settings(context).silentMode = false
            ensureExempt(context)
            AccessibilityShortcut.ensureAutomatic(context)
            BootJobService.schedule(context)
            KeepAliveRuntime.syncGuard()
            KeepAliveService.restoreConfigured(context)
        }
        ok
    }.getOrDefault(false)

    fun enableByUserAsync(context: Context, onDone: (Boolean) -> Unit) {
        if (com.sheepskip.app.priv.AutomationRuntime.isSelected(context)) {
            com.sheepskip.app.priv.AutomationRuntime.start(context, done = onDone)
            return
        }
        val app = context.applicationContext
        worker.post { val ok = enableByUser(app); Handler(Looper.getMainLooper()).post { onDone(ok) } }
    }

    fun disableByUserAsync(context: Context, onDone: (Boolean) -> Unit) {
        if (com.sheepskip.app.priv.AutomationRuntime.isSelected(context)) {
            com.sheepskip.app.priv.AutomationRuntime.disableByUser(context, onDone)
            return
        }
        val app = context.applicationContext
        // Commit intent on the serial recovery lane before telling the system to disable us.
        worker.post {
            stopping = true
            prefs(app).edit().putBoolean(KEY_OFF, true).putBoolean(KEY_OFF_CONFIRMED, false).remove(KEY_PENDING).commit()
            com.sheepskip.app.data.Settings(app).silentMode = true
            BootJobService.cancel(app)
            com.sheepskip.app.priv.PrivilegedKeepAlive.stop()
            KeepAliveRuntime.stopGuardConfirmed()
            KeepAliveService.sync(app, false)
            val service = SkipService.instance
            Handler(Looper.getMainLooper()).post {
                if (service != null && SkipService.instance === service) {
                    service.engine?.onSilentModeChanged()
                    service.disableSelf()
                }
                worker.postDelayed({
                    val off = !isMainAuthorized(app)
                    val ok = if (off) true else disableByUser(app)
                    lastObservedAuthorized = isMainAuthorized(app)
                    stopping = false
                    recordExplicitDisable(app, ok)
                    Handler(Looper.getMainLooper()).post { onDone(ok) }
                }, 700L)
            }
        }
    }

    @Synchronized
    fun disableByUser(context: Context): Boolean = runCatching {
        prefs(context).edit().putBoolean(KEY_OFF, true).remove(KEY_PENDING).commit()
        val existing = currentList(context) ?: return false
        val ours = setOf(component(context, MAIN_SERVICE), component(context, LEGACY_SERVICE))
        val next = existing.filterNot { ComponentName.unflattenFromString(it) in ours }
        val ok = (next == existing || if (SkipService.canWriteSecure(context)) Settings.Secure.putString(context.contentResolver, KEY_LIST, next.joinToString(":"))
            else false) &&
            currentList(context)?.none { ComponentName.unflattenFromString(it) in ours } == true
        recordExplicitDisable(context, ok)
        ok
    }.getOrDefault(false)
}
