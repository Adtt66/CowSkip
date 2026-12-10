package com.sheepskip.app

import android.app.Application
import com.sheepskip.app.data.AppState
import com.sheepskip.app.data.RunLog
import com.sheepskip.app.data.Settings
import com.sheepskip.app.engine.RuleRepository

class SkipApp : Application() {
    val repo by lazy { RuleRepository(this) }
    val settingsReady = kotlinx.coroutines.CompletableDeferred<Settings>()

    /** 牛跳跳自己的界面是否在前台（决定要不要把自己排除出无障碍监听范围） */
    @Volatile
    var uiForeground = false

    override fun onCreate() {
        super.onCreate()
        // Secondary guard must not initialize repositories, migrations or the recovery ledger.
        if (KeepAliveDiagnostics.processName(this).endsWith(":guard")) return
        KeepAliveDiagnostics.record(this, "process_created")
        KeepAliveRuntime.initialize(this)
        A11yRestore.registerSettingsObserver(this)
        A11yRestore.recordAppStart(this)
        com.sheepskip.app.priv.AutomationRuntime.initialize(this)
        PureCompanionController.onScopeChanged(this)
        com.sheepskip.app.priv.PrivilegedTouch.initialize()
        /*
         * 调试总闸的运行时开关在这里就刷新一次。
         *
         * 规则库是在这个类的后台线程里加载的，那时候如果 verbose 还没开，
         * 「NATIVE / GKD[…] / PARSE」这些加载日志只会进内存缓冲、不会写 logcat ——
         * 命令打开调试后恰恰最想看的就是这几行。
         */
        /*
         * 后台预加载规则库 (1.5MB / 1.4 万条，解析 + 编译选择器要几百毫秒)。
         *
         * 必须压到后台 cgroup：Android 上普通 Thread 默认继承主线程的优先级，
         * 冷启动时会和 MainActivity 的首次组合抢 CPU，实测首帧被拖到 1200ms。
         * 2026-11-09 gfxinfo：1 帧 / 1200ms / Slow UI thread 1。
         */
        Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            try {
                com.sheepskip.app.data.DebugGate.refresh(this)
                val settings = Settings(this)
                RunLog.setEnabled(settings.runLogEnabled)
                BootJobService.schedule(this)
                settingsReady.complete(settings)
                /*
                 * Shizuku 已经授权、但还缺 WRITE_SECURE_SETTINGS 时自动补一次。
                 * 放在这里而不是界面上：用户装完 Shizuku 授权过牛跳跳，就不该再
                 * 被要求去「特权服务」页手动点一遍。没有 Shizuku 时这一行直接返回。
                 */
                com.sheepskip.app.priv.Privilege.autoGrantWriteSecure(this, "app_start")
            } catch (error: Exception) {
                settingsReady.completeExceptionally(error)
                RunLog.e("STARTUP settings initialization failed: ${error.javaClass.simpleName}")
                return@Thread
            }
            com.sheepskip.app.engine.UpdateChecker.cleanupInstalledApks(this)
            AccessibilityShortcut.migrateOwnedShortcut(this)
            pruneLegacyCoordRules()
            normalizeLearnedSkipTexts()
            purgeAmbiguousSplashRules()
            // 白名单的存量迁移（把微信摘掉）不能等引擎第一次调用 ——
            // 启动后前台就是自己，`isWhitelisted` 根本轮不到被调，迁移会一直挂着。
            runCatching { com.sheepskip.app.data.Settings(this).whitelist() }
            seedBrandAdapt()
            val t0 = System.currentTimeMillis()
            repo.loadBlocking()
            RunLog.i("STARTUP rules ${System.currentTimeMillis() - t0}ms (background)"
            )
            AppState.rulesLoaded.value = true
            AppState.gkdVersion.value = repo.gkdVersion
        }.apply {
            name = "sheepskip-rules"
            priority = Thread.MIN_PRIORITY
        }.start()
        // 已开启过的服务在后台自检；用户明确关闭与首次未授权仍保持原样。
    }

    /**
     * 把「兜底授权」从「默认全开」迁到「按需开启」（2026-11-11 晚）。
     *
     * 新口径下默认一个都不开，只把有证据的应用点亮：内置的 22 个特调名单 +
     * 记录里靠兜底/文字跳成功过的 + 本机已经固化了开屏规则的。
     * 判据全在本机文件里，不需要联网，也不猜。
     */
    private fun seedBrandAdapt() {
        val sp = getSharedPreferences("sheepskip_settings", MODE_PRIVATE)
        if (sp.getBoolean("brand_seed_v1", false)) return
        try {
            val store = com.sheepskip.app.data.Store(this)
            val ev = HashSet<String>()
            /*
             * 不再拿「文字方式跳成功过」当证据（2026-11-20 修）。
             *
             * 原来的判据是 `category == "splash" && source != "rule"` ——
             * 只要有一条文字索引/文字兜底的记录，就把该应用的「全屏品牌广告」
             * 永久点亮。问题在于：文字跳的"成功"可能本身就是一次误触
             * （微信搜"跳过"被点），于是一次误触 → 点亮该应用 → 下次还会点，
             * 自我强化，越跳越错。
             *
             * 现在只保留两条**结构性证据**：默认点名名单 + 本机固化了开屏规则
             * （后者是用户手动添加或学习出来的，确定性高）。
             */
            for (r in store.loadRecords()) {
                if (r.category == "splash" && r.source == "rule") ev.add(r.pkg)
            }
            // 2) 已经有本机固化的开屏规则 —— 说明这个应用确实有开屏广告
            for (r in store.loadUserRules()) {
                if (r.pkg.isNotEmpty() && r.category == com.sheepskip.app.engine.RuleCategory.SPLASH) {
                    ev.add(r.pkg)
                }
            }
            com.sheepskip.app.data.Settings(this).seedBrandAdapt(ev)
        } catch (_: Exception) {
        }
    }

    /**
     * 一次性清掉旧版「记忆落点」规则（2026-11-11）。
     *
     * 引擎已经不再执行它们：没有选择器 + GESTURE 的记录会直接 continue。但文件里留着
     * 会带来两个真问题：
     *   1. 应用详情页按 `note.startsWith("开屏自动固化")` 统计，会显示「已记住 N 条」，
     *      用户以为学到了，其实一条都跑不了；
     *   2. 固化入口用 `userRules.any { pkg && skipType == "splash" }` 判"已经有一条"，
     *      这些死规则会把位置占住 —— 百度网盘 / 爱奇艺再也没法被学成 GKD 规则。
     *
     * 只删「匹配器为空」的那些（真正的死规则），带选择器的 GKD 规则一条不动。
     */
    private fun pruneLegacyCoordRules() {
        val sp = getSharedPreferences("sheepskip_settings", MODE_PRIVATE)
        if (sp.getBoolean("coord_rules_pruned_v1", false)) return
        try {
            val store = com.sheepskip.app.data.Store(this)
            fun dead(r: com.sheepskip.app.engine.Rule) =
                r.matchSelector.isBlank() &&
                    (r.coordPoint != null || r.edge != null || r.gestureBounds != null ||
                        r.actionKind == com.sheepskip.app.engine.ActionKind.GESTURE)
            val user = store.loadUserRules()
            val userKept = user.filterNot(::dead)
            if (userKept.size != user.size) {
                store.saveUserRules(userKept)
                AppState.userRules.value = userKept
            }
            val learned = store.loadLearnedRules()
            val learnedKept = learned.filterNot(::dead)
            if (learnedKept.size != learned.size) store.saveLearnedRules(learnedKept)
            sp.edit().putBoolean("coord_rules_pruned_v1", true).commit()
            RunLog.i("MIGRATE 清掉旧版坐标规则 user=${user.size - userKept.size} " +
                    "learned=${learned.size - learnedKept.size}"
            )
        } catch (_: Exception) {
        }
    }

    /**
     * 把老版学到的 `[text="跳过 05"]` 改成前缀匹配（2026-11-11）。
     *
     * 旧版固化直接把当次读到的整串文案写进规则，倒计时一变就不命中：
     * 设备上百度网盘记的是「跳过 05」、百度贴吧记的是「跳过 03」，两条都只在
     * 倒计时恰好走到 5 / 3 秒那一下才生效。新版固化已经改成前缀匹配，
     * 这里把历史数据一并纠正，省得用户再等一次「学不会」。
     */
    private fun normalizeLearnedSkipTexts() {
        val sp = getSharedPreferences("sheepskip_settings", MODE_PRIVATE)
        if (sp.getBoolean("skip_text_norm_v2", false)) return
        try {
            val store = com.sheepskip.app.data.Store(this)
            val exact = Regex("""^\[text="(跳过|跳過|跳 过)\s*\d{1,2}"\]$""")
            /*
             * 注意 Rule.equals 只比 id（见 RuleModels.kt:230），
             * 所以「列表内容有没有变」不能靠 `newList != oldList` 判断 —— 那样永远是 false，
             * 改了也存不下去。这里直接用变更计数。
             */
            fun fix(src: MutableList<com.sheepskip.app.engine.Rule>):
                Pair<Int, MutableList<com.sheepskip.app.engine.Rule>> {
                var n = 0
                val out = src.map { r ->
                    // Native definitions are authoritative; do not rewrite them via old UI fields.
                    val m = if (r.nativeRuleJson != null) null else exact.find(r.matchSelector.trim())
                    if (m == null) r else {
                        n++
                        r.copy(
                            matchSelector = "[text^=\"${m.groupValues[1]}\"]" +
                                "[text.length<10][width<500][height<300]"
                        ).also { it.compile() }
                    }
                }.toMutableList()
                return n to out
            }
            val user = store.loadUserRules()
            val (userChanged, fixedUser) = fix(user)
            if (userChanged > 0) {
                store.saveUserRules(fixedUser)
                AppState.userRules.value = fixedUser
            }
            val learned = store.loadLearnedRules()
            val (learnedChanged, fixedLearned) = fix(learned)
            if (learnedChanged > 0) store.saveLearnedRules(fixedLearned)
            if (userChanged + learnedChanged > 0) {
                RunLog.i("MIGRATE 倒计时文案改前缀匹配 user=$userChanged learned=$learnedChanged"
                )
            }
            sp.edit().putBoolean("skip_text_norm_v2", true).commit()
        } catch (_: Exception) {
        }
    }

    /**
     * 清掉「用混淆资源名做选择器」的开屏规则（2026-11-11）。
     *
     * 爱奇艺被兜底点了一下首页的 `unused_res_a`，界面变化被判成「跳过成功」，
     * 连续两次后写成 `[vid="unused_res_a"]`。这个名字在爱奇艺首页成片出现，
     * 规则一旦跑起来就是随机点推荐卡片 / 底部导航 —— 属于必须回收的坏数据。
     *
     * 同时清掉对应的连续成功计数，让这个应用重新从「猜」开始，
     * 新版固化会因「同名节点不唯一」而拒绝再学这一条。
     */
    private fun purgeAmbiguousSplashRules() {
        val sp = getSharedPreferences("sheepskip_settings", MODE_PRIVATE)
        if (sp.getBoolean("ambiguous_splash_purged_v1", false)) return
        try {
            val store = com.sheepskip.app.data.Store(this)
            val bad = listOf("unused_res", "unused_", "undefined", "placeholder", "no_id", "noname")
            fun isBad(r: com.sheepskip.app.engine.Rule): Boolean {
                if (r.skipType != "splash") return false
                val sel = r.matchSelector.lowercase()
                return bad.any { sel.contains(it) }
            }
            val user = store.loadUserRules()
            val userKept = user.filterNot(::isBad)
            val removedPkgs = user.filter(::isBad).map { it.pkg }.toSet()
            if (userKept.size != user.size) {
                store.saveUserRules(userKept)
                AppState.userRules.value = userKept
            }
            val learned = store.loadLearnedRules()
            val learnedKept = learned.filterNot(::isBad)
            if (learnedKept.size != learned.size) store.saveLearnedRules(learnedKept)
            // 计数归零，避免「删了规则但 streak 还在」导致下一次一点就立刻重写
            val ed = sp.edit()
            for (p in removedPkgs + learned.filter(::isBad).map { it.pkg }) {
                ed.remove("splash_streak_$p")
            }
            ed.putBoolean("ambiguous_splash_purged_v1", true).commit()
            RunLog.i("MIGRATE 清掉混淆名开屏规则 user=${user.size - userKept.size} " +
                    "learned=${learned.size - learnedKept.size} pkgs=$removedPkgs"
            )
        } catch (_: Exception) {
        }
    }
}
