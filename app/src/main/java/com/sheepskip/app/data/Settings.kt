package com.sheepskip.app.data
import com.sheepskip.app.data.RunLog

import android.content.Context
import android.content.SharedPreferences
import com.sheepskip.app.engine.GlobalSplashPolicy
import com.sheepskip.app.engine.Rule
import com.sheepskip.app.engine.SkipType

/** 应用设置 */
class Settings private constructor(
    private val context: Context?,
    private val sp: SharedPreferences,
    private val packageName: String,
    private val hasDedicatedSplash: (String) -> Boolean,
    private val hasDedicatedTeen: (String) -> Boolean,
    private val hasGlobalSplash: (String) -> Boolean = { false },
    private val defaultSystemWhitelisted: (String) -> Boolean = { false },
    private val subscribedTypeDefault: (String) -> Boolean?,
    private val hasGlobalSplashCandidate: (String) -> Boolean = hasGlobalSplash,
) {
    constructor(context: Context) : this(
        context,
        context.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE),
        context.packageName,
        { (context.applicationContext as? com.sheepskip.app.SkipApp)?.repo?.hasDedicatedSplashRule(it) == true },
        { (context.applicationContext as? com.sheepskip.app.SkipApp)?.repo?.hasDedicatedTeenRule(it) == true },
        { pkg ->
            val prefs = context.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE)
            val off = prefs.getStringSet("disabled_groups_$pkg", emptySet()).orEmpty()
            val on = prefs.getStringSet("enabled_groups_$pkg", emptySet()).orEmpty()
            (context.applicationContext as? com.sheepskip.app.SkipApp)?.repo?.hasGlobalSplashRule(pkg) { rule ->
                rule.groupName !in off && (rule.groupName in on || rule.defaultEnabled != false)
            } == true
        },
        { (context.applicationContext as? com.sheepskip.app.SkipApp)?.repo?.isDefaultWhitelistedSystemApp(it) == true },
        { com.sheepskip.app.engine.RuleRepository.subscribedTypeDefault(it) },
        { (context.applicationContext as? com.sheepskip.app.SkipApp)?.repo?.hasGlobalSplashCandidate(it) == true }
    )

    internal constructor(
        sp: SharedPreferences,
        packageName: String,
        hasDedicatedSplash: (String) -> Boolean = { true },
        hasDedicatedTeen: (String) -> Boolean = { false },
        hasGlobalSplash: (String) -> Boolean = { false },
        defaultSystemWhitelisted: (String) -> Boolean = { false },
        hasGlobalSplashCandidate: (String) -> Boolean = hasGlobalSplash,
        subscribedTypeDefault: (String) -> Boolean? = { com.sheepskip.app.engine.RuleRepository.subscribedTypeDefault(it) },
    ) : this(null, sp, packageName, hasDedicatedSplash, hasDedicatedTeen, hasGlobalSplash,
        defaultSystemWhitelisted, subscribedTypeDefault, hasGlobalSplashCandidate)

    /**
     * 设置变更版本号。
     *
     * 为什么需要它: 界面上的开关直接读 `settings.xxx` —— 那是普通函数调用,
     * Compose 无法感知它变了, 于是点完开关要等下一次其它重组 (比如 1.5 秒的轮询
     * 把别的 state 改了) 才刷新, 表现为「点了没反应, 过一会儿才跳」。
     *
     * 同一份偏好文件的设置实例共享版本号：界面写入后，服务的规则缓存也要失效。
     * Compose 页面读取 `settings.revision.intValue` 就会订阅这些变更。
     */
    private val sharedRevision = synchronized(revisionsByPreferences) {
        revisionsByPreferences.getOrPut(sp) { androidx.compose.runtime.mutableIntStateOf(0) }
    }
    val revision: androidx.compose.runtime.IntState get() = sharedRevision

    init {
        /*
         * 运行日志默认关（2026-11-16 用户定）。
         *
         * 改了默认值只对「全新安装」生效 —— 已经在用的人 sp 里存着 true，
         * 升级后还在记。这里一次性把它压回关闭：日志本来就是排查具体问题时才开的，
         * 不该默认在后台记着。想要的人自己再打开。
         */
        if (!sp.getBoolean("run_log_default_off_v1", false)) {
            sp.edit()
                .putBoolean("run_log_default_off_v1", true)
                .putBoolean("run_log_enabled", false)
                .commit()
        }
        // 分组开关改为「按应用」后，旧的全局黑名单一次性清掉（2026-11-18）
        migrateGlobalGroupsIfNeeded()
        // 品牌兜底名单迁移（含 v4：清掉 BRAND-AUTO 误点亮的无广告应用，2026-11-19）
        migrateBrandAdaptIfNeeded()
        /*
         * 【2026-11-19 用户定板】隐藏「大类开关」之后的一次性数据清理。
         *
         * 口径由用户明确选定：**只清旧数据，不改引擎默认值**。
         *  - 旧版本存下的三个大类布尔值（cat_gkd_splash / cat_gkd_popup /
         *    cat_gkd_inapp）曾经是「一处开启、全应用生效」的总闸；现在引擎已经
         *    不读它们（读取恒 true、写入丢弃，仅备份文件兼容用），但旧值 true
         *    仍会随设置导入/导出被带出去，看起来像「我没开过却全开着」。
         *  - `global_on_types` 是规则页的跨应用类型总开关，同样属于「大类」层，
         *    一次性清空。
         *  - `enabled_types` / `disabled_types`（用户逐应用点开的细项）**保留**。
         *
         * 不改 DEFAULT_ON_TYPES、不改 isTypeEnabled 的默认值逻辑 —— 用户要求
         * 「默认值不动」。真正抑制误触靠规则层的 GKD 对齐闸门（搜索页、输入框、
         * 列表、尺寸、全局组作用域），不靠改默认值。
         */
        if (!sp.getBoolean("big_category_off_v1", false)) {
            sp.edit()
                .putBoolean("cat_gkd_splash", false)
                .putBoolean("cat_gkd_popup", false)
                .putBoolean("cat_gkd_inapp", false)
                .remove("global_on_types")
                .putBoolean("big_category_off_v1", true)
                .commit()
            bump()
        }
    }

    private fun bump() {
        synchronized(sharedRevision) { sharedRevision.intValue++ }
    }

    /*
     * 所有写入都用 commit() 而不是 apply()。
     *
     * apply() 是异步落盘: bump() 只是把版本号 +1, 触发的那次重组有可能在值写进去之前
     * 就读了一遍 —— 于是「开关滑块动了, 但列表上的『已开启 N 个』没变」, 甚至点进详情页
     * 又看到旧状态。这类设置都是几十字节的小数据, 同步写一次的代价远小于状态对不上。
     */

    /** Independent from rule switches and the rule whitelist. Empty means no app is selected. */
    fun companionPausedApps(): Set<String> = sp.getStringSet("companion_paused_apps", emptySet()).orEmpty().toSet()

    fun setCompanionPaused(pkg: String, paused: Boolean): Boolean {
        if (pkg.isBlank()) return false
        val saved = synchronized(sp) {
            val previous = companionPausedApps()
            val next = if (paused) previous + pkg else previous - pkg
            next == previous || sp.edit().putStringSet("companion_paused_apps", next).commit()
        }
        if (saved) {
            bump()
            context?.let { com.sheepskip.app.PureCompanionController.onScopeChanged(it) }
        }
        return saved
    }

    // 未设置时由已开启的类别决定；手动暂停优先于开屏、青少年专属规则的默认。
    fun appEnabledOverride(pkg: String): Boolean? =
        if (sp.contains("app_$pkg")) sp.getBoolean("app_$pkg", false) else null

    /** 属于内置默认未启用名单；仅在没有 [appEnabledOverride] 时生效。 */
    fun isDefaultDisabled(pkg: String): Boolean = pkg in DEFAULT_DISABLED_APPS

    fun isAppEnabled(pkg: String): Boolean = pkg.isNotEmpty() && pkg != packageName && !isWhitelisted(pkg) &&
        (appEnabledOverride(pkg) ?: (pkg !in DEFAULT_DISABLED_APPS &&
            hasEnabledAppCategory(pkg, enabledSet(), disabledSet())))

    /*
     * 内置默认关闭的类别也要算进「关」，否则会出现总闸显示开着、实际没有任何类别可跑。
     * 这里用 in 判断而不是合并集合：列表页会高频调用，避免每次分配新 Set。
     */
    private fun hasEnabledAppCategory(pkg: String, on: Set<String>, off: Set<String>): Boolean {
        // 显式开启优先于内置默认：key 在 on 里就不算被默认关掉。
        fun isOff(key: String) = key in off || (key !in on && isDefaultDisabledType(key))
        return (hasDedicatedSplash(pkg) && !isOff("$pkg|${SkipType.SPLASH.key}")) ||
            (!isOff("$pkg|$GLOBAL_SPLASH_TYPE") &&
                canUseGlobalSplashScope(pkg, "$pkg|$GLOBAL_SPLASH_TYPE" in on)) ||
            (hasDedicatedTeen(pkg) && !isOff("$pkg|${SkipType.TEEN.key}")) ||
            SkipType.entries.any { type ->
                val key = "$pkg|${type.key}"
                key in on && !isOff(key)
            }
    }

    private fun canUseGlobalSplashScope(pkg: String,
        manuallyEnabled: Boolean = typeEnabledOverride(pkg, GLOBAL_SPLASH_TYPE) == true): Boolean =
        fallbackEnabled && (if (manuallyEnabled) hasGlobalSplashCandidate(pkg) else hasGlobalSplash(pkg)) &&
            pkg !in textFallbackExcluded() && !isBrandAdaptOff(pkg)

    /** 原生 GKD 的 !appId 显式纳入，只取用户实际开启值，不把默认开启当成覆盖。 */
    internal fun explicitGlobalSplashApps(): Set<String> = enabledSet().asSequence()
        .filter { it.endsWith("|$GLOBAL_SPLASH_TYPE") && it !in disabledSet() }
        .map { it.substringBefore('|') }.toSet()

    fun isGlobalSplashEnabled(pkg: String): Boolean =
        pkg.isNotEmpty() && pkg != packageName && !isWhitelisted(pkg) &&
            (appEnabledOverride(pkg) ?: (pkg !in DEFAULT_DISABLED_APPS)) &&
            canUseGlobalSplashScope(pkg) && typeEnabledOverride(pkg, GLOBAL_SPLASH_TYPE) != false

    fun canUseBrandFallback(pkg: String): Boolean = isGlobalSplashEnabled(pkg)

    /** 全局开屏独立于专属开屏；主动开启覆盖本包的订阅默认，页面与版本限制仍由原生核对。 */
    fun setGlobalSplashEnabledFromAppDetail(pkg: String, on: Boolean) {
        if (pkg.isEmpty()) return
        updateTypePreferences(setOf("$pkg|$GLOBAL_SPLASH_TYPE"), disabled = !on, detailPkg = pkg)
    }

    /** 恢复继承默认，仅移除应用总闸覆盖，不改类别、分组或白名单。 */
    fun resetAppToDefault(pkg: String) {
        if (pkg.isEmpty()) return
        sp.edit().remove("app_$pkg").remove("app_touched_$pkg").commit()
        bump()
    }

    /** 小程序属于宿主专属路径，不继承通用组对宿主的包名排除。 */
    fun canUseMiniProgramFallback(pkg: String): Boolean =
        pkg.isNotEmpty() && pkg != packageName &&
            (appEnabledOverride(pkg) ?: (pkg !in DEFAULT_DISABLED_APPS)) &&
            fallbackEnabled && pkg !in textFallbackExcluded() &&
            typeEnabledOverride(pkg, SkipType.SPLASH.key) != false

    fun setAppEnabled(pkg: String, enabled: Boolean) {
        val e = sp.edit()
            .putBoolean("app_$pkg", enabled)
            .putBoolean("app_touched_$pkg", true)
        if (enabled) restorePausedTypes(setOf(pkg), e)
        e.commit()
        bump()
    }

    /** 恢复旧版本暂停时移走的显式类型；新总闸不再改写类别选择。 */
    private fun restorePausedTypes(pkgs: Set<String>, e: SharedPreferences.Editor) {
        val paused = HashSet(sp.getStringSet("paused_types", emptySet()) ?: emptySet())
        val restored = paused.filter { it.substringBefore('|') in pkgs }
        if (restored.isEmpty()) return
        val on = enabledTypeKeys()
        val off = disabledTypeKeys()
        for (rawKey in restored) {
            val key = normalizeTypePreferenceKey(rawKey) ?: continue
            if (key !in off) on.add(key)
        }
        paused.removeAll(restored.toSet())
        e.putStringSet("enabled_types", on)
            .putStringSet("paused_types", paused)
    }

    /** 用户是否显式碰过这个应用的总开关。 */
    fun isAppTouched(pkg: String): Boolean = sp.getBoolean("app_touched_$pkg", false)

    fun setAllApps(pkgs: List<String>, enabled: Boolean) {
        if (pkgs.isEmpty()) return
        val e = sp.edit()
        for (p in pkgs) e.putBoolean("app_$p", enabled)
        if (enabled) restorePausedTypes(pkgs.toSet(), e)
        e.commit()
        bump()
    }

    // ---- 应用白名单 (整包不碰) ----
    /*
     * 白名单整包免扫描；应用总闸暂停时保留类别选择。
     * 普通系统应用按已缓存身份派生默认白名单，明确的全局开屏例外除外。
     * 用户手动加入优先；移出默认白名单只解除免扫描，不扩大规则的原生范围。
     */

    /** 用户正向白名单；系统默认白名单由回调派生，不批量写入偏好。 */
    fun whitelist(): MutableSet<String> {
        migrateWhitelistIfNeeded()
        val stored = sp.getStringSet("whitelist_pkgs", null)
        if (stored != null) return HashSet(stored)
        val seed = HashSet(DEFAULT_WHITELIST)
        sp.edit().putStringSet("whitelist_pkgs", seed).commit()
        return seed
    }

    /** 保留历史默认名单的一次性迁移；已经迁移后的用户手动选择不再改写。 */
    private fun migrateWhitelistIfNeeded() {
        if (!sp.getBoolean("whitelist_no_wechat_v1", false)) {
            removeFromWhitelist(setOf("com.tencent.mm"))
            sp.edit().putBoolean("whitelist_no_wechat_v1", true).commit()
        }
        if (!sp.getBoolean("whitelist_no_camera_v1", false)) {
            removeFromWhitelist(LEGACY_MEDIA_WHITELIST)
            sp.edit().putBoolean("whitelist_no_camera_v1", true).commit()
        }
    }

    private fun removeFromWhitelist(pkgs: Set<String>) {
        val stored = sp.getStringSet("whitelist_pkgs", null) ?: return
        val next = HashSet(stored)
        if (!next.removeAll(pkgs)) return
        sp.edit().putStringSet("whitelist_pkgs", next).commit()
        bump()
    }

    fun isWhitelisted(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        /*
         * 带缓存 —— 这个方法站在引擎最热的路径上: 每一条窗口事件都会问一次
         * (用户在应用里翻页时一秒能来几十条), 每次都读一遍 SharedPreferences
         * 再复制一个 HashSet 是白费。用设置版本号做失效标记, 改了自然重读。
         */
        val rev = revision.intValue
        var c = whitelistCache
        if (c == null || whitelistStamp != rev) {
            c = sp.getStringSet("whitelist_pkgs", null) ?: DEFAULT_WHITELIST
            systemWhitelistExcludedCache = sp.getStringSet("system_whitelist_excluded", emptySet()).orEmpty()
            whitelistCache = c
            whitelistStamp = rev
        }
        return pkg in c || (pkg !in systemWhitelistExcludedCache && defaultSystemWhitelisted(pkg))
    }

    fun setWhitelisted(pkg: String, on: Boolean) {
        if (pkg.isEmpty()) return
        val set = whitelist()
        val excluded = HashSet(sp.getStringSet("system_whitelist_excluded", emptySet()).orEmpty())
        if (on) {
            set.add(pkg)
            excluded.remove(pkg)
        } else {
            set.remove(pkg)
            excluded.add(pkg)
        }
        sp.edit().putStringSet("whitelist_pkgs", set)
            .putStringSet("system_whitelist_excluded", excluded).commit()
        bump()
    }

    /** [isWhitelisted] 的缓存 (见那里的说明) */
    @Volatile private var whitelistCache: Set<String>? = null
    @Volatile private var systemWhitelistExcludedCache: Set<String> = emptySet()
    @Volatile private var whitelistStamp = -1

    fun whitelistCount(): Int = whitelist().size

    // ---- 全屏品牌广告兜底 (逐应用开关, 2026-11-11 晚起改为「按需开启」) ----
    /*
     * 这个开关回答的是: 「这个应用允许引擎用通用兜底为它现场尝试、并把结果学成规则吗」。
     *
     * 背景: 订阅停在 2026-02, 而开屏广告这两年越做越花 —— 同一款应用每次打开的跳过按钮位置
     * 都可能不同, 有的干脆整块画在画布上。规则库对这类应用基本失效 (规则还在, 但选择器对不上),
     * 只能靠通用兜底每次重新猜。
     *
     * 2026-11-11 白天先改成了**全局默认开** (只记用户关掉的)。当天晚上用户看到
     * Clash、OPCameraPro 这类根本没有广告的应用也顶着「已开启（全局默认）」, 提出质疑:
     * 「连内置广告都没有的应用, 检测不到开屏和全屏广告, 为啥还默认开兜底?」
     *
     * 于是改成**按需开启**:
     *   - 默认关, 只记「明确开启的」(brand_adapt_on);
     *   - 引擎真的在某一屏看见全屏广告容器 / 整屏广告 WebView / 强开屏语义的跳过按钮时,
     *     自己把这个应用点亮 (RuleEngine 里的 BRAND-AUTO), 并用这一次机会把广告跳掉;
     *   - 用户当然也可以在应用详情页手工开/关。
     * 这正好落回用户最初的说法 ——「只要识别到新安装应用有开屏广告, 并且没有对应的 gkd 规则,
     * 就可以兜底」。没有广告的应用永远停在关闭状态, 界面上不再有假的授权。
     *
     * 零误触不靠这道授权, 靠引擎里那一整串闸门 (强开屏语义 / 内容页 / 表单页 / 滚动列表 /
     * 落地热区 / 冷却 / 点击后验证)。授权只决定「这个应用要不要参与兜底」。
     */
    fun brandAdaptOnSet(): MutableSet<String> {
        migrateBrandAdaptIfNeeded()
        return HashSet(sp.getStringSet("brand_adapt_on", emptySet()) ?: emptySet())
    }

    /**
     * 「全屏品牌广告」**默认开着**，与全局总闸一致；用户显式关掉的才关。
     *
     * 2026-11-16 用户口径：「中国移动的全屏品牌广告默认为啥是关闭的，正常应该和全局开启一致」。
     * 引擎那一侧的判据其实早就按「默认全开」写了（见 RuleEngine 里 2026-11-11 那段注释：
     * 「isBrandAdapt 对谁都返回 true」），只是存储还停在 2026-11-11 的「只记明确开启过的」，
     * 于是界面显示关、实际逻辑按开走 —— 两边对不上。
     *
     * 存储从「记开启过的」翻成「记关掉的」：默认开 = 不在关掉名单里。
     * 旧的 [brandAdaptOnSet]（记开启过的）不再参与判断，留着只作历史痕迹。
     *
     * 防误触不靠这个开关 —— 靠的是引擎那一串闸门（内容页/列表/编辑页/看图页排除、
     * 落地热区、冷却、让位、点击后验证），见 RuleEngine 的兜底分支。
     */
    fun brandAdaptOffSet(): MutableSet<String> {
        migrateBrandAdaptIfNeeded()
        return HashSet(sp.getStringSet("brand_adapt_off_v2", emptySet()) ?: emptySet())
    }

    /** 用户显式关掉了这个应用的「全屏品牌广告」。 */
    fun isBrandAdaptOff(pkg: String): Boolean =
        pkg.isNotEmpty() && brandAdaptOffSet().contains(pkg)

    /** 专属品牌规则和本机固化仍归应用总闸；全局兜底独立判断。 */
    fun isBrandAdapt(pkg: String): Boolean = isAppEnabled(pkg)

    fun setBrandAdapt(pkg: String, on: Boolean) {
        if (pkg.isEmpty()) return
        val set = brandAdaptOnSet()
        if (on) set.add(pkg) else set.remove(pkg)
        sp.edit().putStringSet("brand_adapt_on", set).commit()
        bump()
    }

    /**
     * 一次性把「历史证据」里的应用点亮 (2026-11-11 改成按需开启时的迁移)。
     *
     * 旧口径是「记关掉的」, 里面没有「谁被真的用过」的信息; 直接翻成新口径会让所有人一夜之间
     * 全部失效。所以用证据重建种子:
     *   - [DEFAULT_BRAND_ADAPT] —— 历史上点名要特调的 22 个;
     *   - 记录里「靠兜底 / 文字跳成功过」的应用 —— 实测有广告;
     *   - 本机已经固化了开屏规则的应用 —— 同上有广告。
     * 其余应用一律关闭, 等引擎真的撞见广告再自己点亮。
     */
    fun seedBrandAdapt(evidence: Collection<String>) {
        if (sp.getBoolean("brand_seed_v1", false)) return
        val set = HashSet(sp.getStringSet("brand_adapt_on", emptySet()) ?: emptySet())
        set.addAll(DEFAULT_BRAND_ADAPT)
        for (p in evidence) if (p.isNotBlank()) set.add(p)
        sp.edit()
            .putStringSet("brand_adapt_on", set)
            .putBoolean("brand_seed_v1", true)
            .commit()
        bump()
        RunLog.i("BRAND-SEED 点亮 ${set.size} 个应用 (默认名单+历史证据)")
    }

    /** rules_brand.json 里「有品牌专属规则」的应用包名 —— 权威的「有广告」证据 */
    private fun brandRuleApps(): Set<String> {
        return try {
            val text = requireNotNull(context).assets.open("rules_brand.json").use { istr ->
                istr.readBytes().decodeToString()
            }
            val obj = org.json.JSONObject(text)
            val apps = obj.getJSONArray("apps")
            buildSet {
                for (index in 0 until apps.length()) add(apps.getJSONObject(index).getString("id"))
            }
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun migrateBrandAdaptIfNeeded() {
        /*
         * v5（2026-11-19 用户定板，修正 v4）：BRAND-AUTO 自动点亮已移除（对齐 GKD），
         * 但名单要包含「确有开屏/全屏广告」的应用，而不是只有 DEFAULT_BRAND_ADAPT。
         *
         * v4 只留了 DEFAULT_BRAND_ADAPT，把 123云盘（com.mfcloudcalculate.networkdisk）、
         * 优酷、微博、京东这类「有品牌专属规则、真有广告」的应用一起关掉了 —— 用户反馈
         * 「123云盘明明有开屏/全屏广告，为啥也被关了」。
         *
         * 正确的口径：全屏品牌广告开启 = 有广告证据。证据两个来源：
         *   1) DEFAULT_BRAND_ADAPT —— 历史上点名要特调、有实测广告的；
         *   2) rules_brand.json 里有专属规则的应用 —— 每条品牌规则都是手工为真有广告的
         *      应用写的，这就是「有广告」的权威标识。
         * 取并集，其余（无广告的系统/工具应用）一律关，等用户手动开。
         */
        if (!sp.getBoolean("brand_adapt_v5", false)) {
            val seed = HashSet(DEFAULT_BRAND_ADAPT)
            seed.addAll(brandRuleApps())
            sp.edit()
                .putStringSet("brand_adapt_on", seed)
                .putBoolean("brand_adapt_v5", true)
                .commit()
            bump()
        }
        if (sp.getBoolean("brand_adapt_on_v1", false)) {
            /*
             * v2（2026-11-16）：口径从「默认关、只记开启过的」改成「默认开、只记关掉的」。
             * 旧数据里 brand_adapt_off 是 2026-11-11 之前的另一套含义，清掉重来。
             */
            if (!sp.getBoolean("brand_adapt_v2", false)) {
                sp.edit()
                    .remove("brand_adapt_off")
                    .putBoolean("brand_adapt_v2", true)
                    .commit()
            }
            /*
             * v3（2026-11-16）：清掉旧证据判定下自动点亮的名单。
             *
             * 旧版 BRAND-AUTO 的证据判定太宽，实测把 **41 个**应用点亮了 ——
             * 里面有 com.coloros.alarmclock、com.coloros.gallery3d、com.oplus.camera、
             * 一指禅（me.app.xad）这类**本身没有广告**的工具和系统应用。
             * 用户看到的就是「GKD、瞬启、AI 扫一扫这些没有广告的，怎么都给开了」。
             *
             * 现在的证据判定严得多（整树可读跳过按钮 + 位置闸门 + 内容页排除），
             * 会按需重新点亮，所以这一次把旧名单清空重来。
             */
            if (!sp.getBoolean("brand_adapt_v3", false)) {
                sp.edit()
                    .remove("brand_adapt_on")
                    .remove("brand_adapt_off_v2")
                    .putBoolean("brand_adapt_v3", true)
                    .commit()
            }
            return
        }
        sp.edit()
            .remove("brand_adapt_pkgs")
            .remove("brand_adapt_off")
            .putBoolean("brand_adapt_on_v1", true)
            .commit()
    }

    @Volatile private var brandAdaptCache: Set<String>? = null
    @Volatile private var brandAdaptStamp = -1

    /**
     * 开屏固化的「连续成功次数」。
     *
     * 固化 = 兜底点中之后, 把那个控件/坐标写成一条自定义规则, 下次直接命中。
     * 它把一次**猜测**变成了永久行为 —— 实测极空间就是这样被固化成 `[text="关闭"]` 的:
     * 任何界面上的关闭按钮都会命中, 于是"个别页面操作时突然被跳"。
     *
     * 现在要求连续两次不同会话都成功才写。第一次只记数, 不落规则。
     */
    fun bumpSplashStreak(pkg: String): Int {
        if (pkg.isEmpty()) return 0
        val k = "splash_streak_$pkg"
        val n = (sp.getInt(k, 0) + 1).coerceAtMost(9)
        // 不用 bump(): 这是引擎的运行时状态, 界面不显示它, 没必要触发重组
        sp.edit().putInt(k, n).commit()
        return n
    }

    fun resetSplashStreak(pkg: String) {
        if (pkg.isEmpty()) return
        sp.edit().remove("splash_streak_$pkg").commit()
    }

    /** 应用页的批量开关只暂停或恢复应用，不覆盖类别或分组选择。 */
    @Suppress("UNUSED_PARAMETER")
    fun setAllAppsAndTypes(pkgs: List<String>, types: Collection<String>, enabled: Boolean) {
        setAllApps(pkgs, enabled)
    }

    // ---- 规则大类开关 (已废弃, 恒为 true) ----
    /*
     * 旧版本用过「开屏 / 弹窗 / 应用内」三个粗分类开关。它们与「跳过类型」的类型开关
     * 语义重叠, 而且会互相打架 —— 实测踩到的就是这种:
     * 用户在应用详情页把「更新提示」打开, 界面上明明写着「2 条规则」, 却一条都不跑,
     * 因为这里的大类关着。界面上看不出任何原因, 是最难排查的那类问题。
     *
     * GKD 自己也是按分类逐个控制, 没有大类开关。所以规则是否生效现在**只**由
     * SkipType 的类型开关决定, 这三个属性保留只为兼容旧备份文件 (读取恒 true,
     * 写入直接丢弃)。真正省电的那道闸在 `hasPostWindowTypes()` 与类型默认值上,
     * 不靠这三个开关。
     */
    var gkdSplash: Boolean
        get() = true
        set(value) { /* 废弃, 不再写入 */ }

    var gkdPopup: Boolean
        get() = true
        set(value) { /* 废弃, 不再写入 */ }

    var gkdInapp: Boolean
        get() = true
        set(value) { /* 废弃, 不再写入 */ }

    var lttEnabled: Boolean
        get() = sp.getBoolean("cat_ltt", true)
        set(v) { sp.edit().putBoolean("cat_ltt", v).commit(); bump() }

    // ---- 学习与记录 ----
    /**
     * 「自动学习」已取消（2026-11-11 按用户要求）。
     *
     * 原来引擎会自己猜「这一屏像开屏/青少年弹窗」→ 布防 → 用户碰巧点一下就记成
     * 待确认候选。结果「允许」「底部 tab」「列表第一项」这类与跳广告无关的点击
     * 被塞进待确认，确认后还会变成在正常界面乱点的规则。用户无法预期哪一下会被记住。
     *
     * 现在**只有用户点「开始录制」才记录**。这个属性保留只为兼容旧备份文件，
     * 读取恒 false、写入丢弃；引擎里那条布防链路已整段删除。
     */
    var learningEnabled: Boolean
        get() = false
        set(_) { /* 废弃, 不再写入 */ }

    /**
     * 录制式学习开关（**默认关**）。
     *
     * 自动学习（[learningEnabled]）的前提是引擎先「布防」——只在开屏、青少年弹窗
     * 这两种场景里布防，且要求这个应用还没有这类规则。这套条件拦掉了绝大多数噪声，
     * 也拦掉了绝大多数真实需求：用户在一个普通的「发现新版本」弹窗上点「稍后再说」，
     * 根本不会触发布防，学不到任何东西。
     *
     * 录制模式把因果关系倒过来：**用户先声明"我现在要教你"，引擎才开始记。**
     * 打开后不再要求场景、不再要求 25 秒窗口、不再要求这个应用没有规则，
     * 在目标应用里点的每一下都进待确认列表，回到牛跳跳逐条确认。
     *
     * 代价是噪声，所以它必须由用户手动开关，且默认关闭。
     */
    var captureEnabled: Boolean
        get() = sp.getBoolean("capture_enabled", false)
        set(v) { sp.edit().putBoolean("capture_enabled", v).commit(); bump() }

    /** 录制目标应用；空串表示"不限应用"（录所有前台应用里的点击） */
    var capturePkg: String
        get() = sp.getString("capture_pkg", "") ?: ""
        set(v) { sp.edit().putString("capture_pkg", v).commit(); bump() }

    /** 录制开始时刻，用于超时保护（用户忘了关不会一直录下去） */
    var captureSince: Long
        get() = sp.getLong("capture_since", 0L)
        set(v) { sp.edit().putLong("capture_since", v).commit(); bump() }

    /** 本次录制已经采集到的条数（仅用于界面展示与上限判断，落盘在 Store） */
    var captureCount: Int
        get() = sp.getInt("capture_count", 0)
        set(v) { sp.edit().putInt("capture_count", v).commit(); bump() }

    /**
     * 内核层开机脚本装过没有。
     *
     * 存本地而不是每次去 `test -f /data/adb/service.d/...`，因为那个判断需要 root ——
     * 用户撤销 root 授权之后，脚本其实还在、守护还在跑，但探测不到了，
     * 首页会误显示成「未安装」（2026-11-06 用户降权后实测到这一点）。
     */
    var bootHealInstalled: Boolean
        get() = sp.getBoolean("boot_heal", false)
        set(v) { sp.edit().putBoolean("boot_heal", v).commit(); bump() }

    /*
     * ---- 用户手动的「这条规则以后别用」清单（2026-11-20）----
     *
     * 起因：误触之后，用户只想关掉**那一条**规则，而不是整个应用。
     * 存储格式 `包名|规则id`（gkd id 里没有 `|`，不会歧义）。
     * 引擎侧由 RuleRepository.userDisabled 钩子读取，物理解析不受影响。
     */
    private val userDisabledRules: Set<String>
        get() = sp.getStringSet("disabled_rules", emptySet()) ?: emptySet()

    fun isRuleDisabled(pkg: String, ruleId: String): Boolean =
        "$pkg|$ruleId" in userDisabledRules

    fun setRuleDisabled(pkg: String, ruleId: String, disabled: Boolean) {
        val cur = userDisabledRules.toMutableSet()
        val key = "$pkg|$ruleId"
        if (disabled) cur.add(key) else cur.remove(key)
        sp.edit().putStringSet("disabled_rules", cur).commit()
        bump()
    }

    fun disabledRulesOf(pkg: String): Set<String> =
        userDisabledRules.filter { it.startsWith("$pkg|") }.map { it.substringAfter('|') }.toSet()

    /*
     * ---- GKD 订阅（2026-11-20，按 2.0 设计文档）----
     *
     * 设计口径：单订阅，保存 id / version / url；版本判据「同 id 才比 version」。
     * 默认链接取上游 667（国内可直连的 pages.dev 镜像，失败时用户可换成 raw.githubusercontent）。
     * 订阅文件落在 files/sheepskip/gkd_subscription.json5，本机增量层不受影响。
     */
    var subUrl: String
        get() = sp.getString("sub_url", DEFAULT_SUB_URL) ?: DEFAULT_SUB_URL
        set(v) { sp.edit().putString("sub_url", v).commit(); bump() }

    /**
     * 备用订阅源（2026-11-23 用户要求）。
     *
     * 主链接（[subUrl]）访问失败时自动改用这一条 —— 上游仓库有时会临时不可达，
     * 而 GKD 订阅的 raw 地址在境内经常被墙，多一条镜像链可用性高很多。
     * 置空表示不启用备用源。
     */
    var subUrlBackup: String
        get() = sp.getString("sub_url_backup", DEFAULT_SUB_URL_BACKUP) ?: DEFAULT_SUB_URL_BACKUP
        set(v) { sp.edit().putString("sub_url_backup", v).commit(); bump() }

    var subId: Long
        get() = sp.getLong("sub_id", 0L)
        set(v) { sp.edit().putLong("sub_id", v).commit(); bump() }

    var subVersion: Int
        get() = sp.getInt("sub_version", 0)
        set(v) { sp.edit().putInt("sub_version", v).commit(); bump() }

    var subUpdatedAt: Long
        get() = sp.getLong("sub_updated_at", 0L)
        set(v) { sp.edit().putLong("sub_updated_at", v).commit(); bump() }

    var subEnabled: Boolean
        get() = sp.getBoolean("sub_enabled", true)
        set(v) { sp.edit().putBoolean("sub_enabled", v).commit(); bump() }

    /*
     * 毛玻璃效果（2026-11-22 起默认开启）。
     *
     * 历史：2026-11-21 曾因切页黑屏把它默认关掉。后来查明黑屏真因不是模糊本身，
     * 而是服务重绑时 onServiceConnected 在主线程做五项磁盘 IO（v79 修），
     * 以及 buildEngine 主线程构建（v81 修）；同时 LSCard/LSGlassCard 模糊已加
     * Lifecycle RESUMED 门控（切后台不重建 RenderEffect）。两项根因修完后
     * 毛玻璃在实测中稳定（切换 18-22ms、PSS 46.7MB），故恢复默认开启。
     * 用户仍可在设置页关掉（v80 已支持实时切换，无需重启）。
     */
    var glassBlur: Boolean
        get() = sp.getBoolean("glass_blur", true)
        set(v) { sp.edit().putBoolean("glass_blur", v).commit(); bump() }

    /** List presentation only; save each user choice without changing any rule/app switch. */
    var appsSortOrder: String
        get() = sp.getString("apps_sort_order", "NAME").orEmpty()
            .takeIf { it in setOf("NAME", "RECENT_INSTALL", "ENABLED_FIRST") } ?: "NAME"
        set(v) {
            require(v in setOf("NAME", "RECENT_INSTALL", "ENABLED_FIRST"))
            sp.edit().putString("apps_sort_order", v).commit()
            bump()
        }

    var appsShowSystem: Boolean
        get() = sp.getBoolean("apps_show_system", true)
        set(v) { sp.edit().putBoolean("apps_show_system", v).commit(); bump() }

    var appsShowUser: Boolean
        get() = sp.getBoolean("apps_show_user", true)
        set(v) { sp.edit().putBoolean("apps_show_user", v).commit(); bump() }

    var recordEnabled: Boolean
        get() = sp.getBoolean("record", true)
        set(v) { sp.edit().putBoolean("record", v).commit(); bump() }

    /**
     * 检查更新用的 JSON 源（2026-11-22）。
     *
     * 留空就用 [com.sheepskip.app.engine.UpdateChecker.DEFAULT_UPDATE_URL]；
     * 给用户/自己留一个可改的口子，换站或临时用本地文件调试时不用重新打包。
     */
    var updateUrl: String
        get() = sp.getString("update_url", "") ?: ""
        set(v) { sp.edit().putString("update_url", v).commit(); bump() }

    /** 上次检查更新的时间戳（0 = 从没检查过）；只用于界面显示，不参与判断。 */
    var updateCheckedAt: Long
        get() = sp.getLong("update_checked_at", 0L)
        set(v) { sp.edit().putLong("update_checked_at", v).commit(); bump() }

    /**
     * 跳过时是否轻微振动。
     *
     * 默认**关**。跳过是一个自动动作, 用户常常连着跳好几个应用; 每一下都震一次,
     * 开会 / 安静场合里反而是打扰。想要反馈的人自己去「记录」页打开。
     */
    var vibrateEnabled: Boolean
        get() = sp.getBoolean("vibrate", false)
        set(v) { sp.edit().putBoolean("vibrate", v).commit(); bump() }

    // ---- 跳过提示 ----
    /** 跳过时是否在屏幕下方显示提示语 */
    var toastEnabled: Boolean
        get() = sp.getBoolean("toast_enabled", true)
        set(v) { sp.edit().putBoolean("toast_enabled", v).commit(); bump() }

    /** 独立于底部提示；关闭时同时撤回当前实时通知。 */
    var fluidCloudEnabled: Boolean
        get() = sp.getBoolean("fluid_cloud_enabled", false)
        set(v) {
            sp.edit().putBoolean("fluid_cloud_enabled", v).commit()
            bump()
            if (!v && context != null) FluidCloudNotification.cancel(context)
        }

    /** 提示语文案 (默认「🌱翻篇吧！🌱」) */
    var toastText: String
        get() {
            val v = sp.getString("toast_text", null)
            /*
             * 旧默认是「翻篇吧」，没有表情。未自定义过的用户不该被留在旧文案上，
             * 否则改了默认值只有新装用户看得到。这里把「空」和「旧默认」一起当作未设置。
             */
            if (v.isNullOrBlank() || v == TOAST_LEGACY_DEFAULT) return TOAST_DEFAULT
            return v
        }
        set(v) { sp.edit().putString("toast_text", v).commit(); bump() }

    // ---- 外观 ----
    /** 主题模式: system(跟随系统) / light(始终浅色) / dark(始终深色) */
    var themeMode: String
        get() = sp.getString("theme_mode", "system") ?: "system"
        set(v) { sp.edit().putString("theme_mode", v).commit(); bump() }

    // ---- 扫描节奏 (ColorOS 后台策略适配) ----
    /** 界面扫描间隔 (毫秒): 33 灵敏 / 120 标准 / 300 省电 */
    /**
     * 被「全局开启」的类型键（原本属于 [DEFAULT_OFF_TYPES] 的那些）。
     *
     * 2026-11-08：「规则」页的分组开关原来对默认关的组是灰的、不可点，
     * 只能去每个应用的详情页单独开。用户要求能直接开，于是加这一层 ——
     * 写在这里的类型对所有应用生效，优先级高于"默认关 + 逐应用开启"。
     */
    @Volatile private var globalOnCache: Set<String>? = null
    @Volatile private var globalOnStamp = -1

    fun globalOnTypeKeys(): Set<String> {
        val rev = revision.intValue
        var c = globalOnCache
        if (c == null || globalOnStamp != rev) {
            c = sp.getStringSet("global_on_types", emptySet()) ?: emptySet()
            globalOnCache = c
            globalOnStamp = rev
        }
        return c
    }

    fun setTypeGlobal(key: String, on: Boolean) {
        val s = HashSet(globalOnTypeKeys())
        if (on) s.add(key) else s.remove(key)
        sp.edit().putStringSet("global_on_types", s).commit()
        bump()
    }

    /**
     * 前台服务（常驻通知栏）—— 保活效果最强，默认关闭。
     *
     * 无障碍服务是系统绑定的，但 ROM 的后台清理按「进程优先级」整片回收，
     * 绑也一起断。前台服务是应用能给自己的最高一档，配合常驻通知能显著降低被清概率。
     */
    var foregroundService: Boolean
        get() = sp.getBoolean("foreground_service", false)
        set(v) { sp.edit().putBoolean("foreground_service", v).commit(); bump() }

    /**
     * 静默（暂停）—— 首页那个大开关控制的**只有规则**，不是无障碍服务。
     *
     * 2026-11-10 用户明确：首页开关点一下会连无障碍服务一起关掉，但他要的是
     * 「规则不运行、服务照常在」。服务被摘掉之后要重新授权、要重新绑，
     * 而且 ColorOS 上重新绑定经常失败（`Crashed services` 残留），
     * 一次误触就变成「跳不了还不能一键恢复」。
     *
     * 所以现在：开关关 = 写这个标记，引擎一条规则都不跑；
     * 服务仍在 Bound 状态，状态栏/设置页看到的仍是「已启用」，
     * 用户再把开关拨回来就立刻恢复，没有任何权限往返。
     *
     * 实现上它比「关服务」更彻底：不只是不点击，连事件处理、抓树、开屏定时器
     * 全部在入口就返回（见 RuleEngine.run / onWindowStateChanged、SkipService.onAccessibilityEvent）。
     */
    var silentMode: Boolean
        get() = sp.getBoolean("silent_mode", false)
        set(v) { sp.edit().putBoolean("silent_mode", v).commit(); bump() }

    /**
     * 角落盲点探测（probe:corner）—— **已停用**。
     *
     * 2026-11-08 用户明确「我不要盲点」：引擎里 startCornerProbe() 的调用点已整条删除，
     * 改由「每个应用的专属位置规则」接手（rules_brand.json 里带 pt 的规则）。
     * 这个开关与探测代码仅为兼容老配置保留，不会再被读取去启动盲点。
     */
    var probeEnabled: Boolean
        get() = sp.getBoolean("probe_enabled", false)
        set(v) { sp.edit().putBoolean("probe_enabled", v).commit(); bump() }

    /** 统一全局开屏总闸，默认开启；原生作用域和现有逐应用排除继续生效，不影响专属规则。 */
    var fallbackEnabled: Boolean
        get() = sp.getBoolean("fallback_enabled", true)
        set(v) { sp.edit().putBoolean("fallback_enabled", v).commit(); bump() }

    fun customSplashLabels(): Set<String> =
        sp.getStringSet("custom_splash_labels", null).orEmpty().toSet()

    fun setCustomSplashLabels(labels: Collection<String>): Boolean {
        val normalized = LinkedHashSet<String>()
        for (label in labels) {
            val value = GlobalSplashPolicy.normalizeCustomLabel(label) ?: return false
            normalized.add(value)
            if (normalized.size > GlobalSplashPolicy.MAX_CUSTOM_LABELS) return false
        }
        if (!sp.edit().putStringSet("custom_splash_labels", normalized).commit()) return false
        bump()
        return true
    }

    /**
     * 「这个应用不要文字兜底」的排除名单。
     *
     * 文字兜底是按文字猜的，总有某个应用猜得不对。用户可以在记录页长按一条
     * 来源为「文字」的记录，只关掉这个应用的文字兜底 —— 不必把整个开关关掉，
     * 也不影响规则库对这一层的精确匹配。
     */
    fun textFallbackExcluded(): Set<String> =
        sp.getStringSet("text_fallback_excluded", emptySet()) ?: emptySet()

    fun setTextFallbackExcluded(pkg: String, excluded: Boolean) {
        val s = HashSet(textFallbackExcluded())
        if (excluded) s.add(pkg) else s.remove(pkg)
        sp.edit().putStringSet("text_fallback_excluded", s).commit()
        bump()
    }

    /**
     * 后台隐藏：从最近任务列表里移除本任务。
     *
     * 与「前台锁定」是同一件事的两种做法 —— 锁定的卡片不在列表里了就无处可锁，
     * 但也因此滑不掉。两者都靠"不进清理名单"来保活，选一个即可。
     */
    var hideFromRecents: Boolean
        get() = sp.getBoolean("hide_from_recents", false)
        set(v) { sp.edit().putBoolean("hide_from_recents", v).commit(); bump() }

    var scanIntervalMs: Int
        get() {
            val v = sp.getInt("scan_interval", SCAN_INTERVAL_DEFAULT)
            /*
             * 2026-11-08 默认由 120（标准）改为 300（省电）。
             * 用户实测 200 节点上限下，疑难应用照样能跳 —— 说明留下的是余量，
             * 不是必需。间隔从 120 拉到 300，抓树次数直接少六成。
             * 老用户存着的 120 是旧默认，视为未自定义、跟着新默认走。
             */
            if (v == LEGACY_SCAN_INTERVAL_DEFAULT && sp.getInt("scan_interval_ver", 0) < 1) {
                return SCAN_INTERVAL_DEFAULT
            }
            return v
        }
        set(v) {
            sp.edit()
                .putInt("scan_interval", v)
                .putInt("scan_interval_ver", 1)
                .commit()
            bump()
        }

    /**
     * 单次界面树节点上限。
     *
     * 开屏广告的控件树非常浅 (整屏一张图 + 一个「跳过」), 200 个节点就覆盖得住;
     * 而节点上限直接决定每次抓树要跨进程读多少个节点 —— 这是扫描成本里最贵的一项。
     * 演变：900 → 300 → 200（2026-11-08 用户反馈日常操作有卡顿感）。
     */
    var nodeLimit: Int
        get() {
            val v = sp.getInt("node_limit", NODE_LIMIT_DEFAULT)
            /*
             * 2026-11-08 默认由 300 降到 200（用户反馈日常操作有卡顿感）。
             * 每读一个节点是一次跨进程 binder 调用，上限直接决定单次抓树耗时。
             *
             * 只认界面上提供的四档：历史遗留值（旧版的 400 / 800，或 150~500 之间
             * 的任意数）一律回到默认 —— 800 是旧选项的上限，留着它等于让"更卡"
             * 一直生效。300 是旧默认，未自定义过的也一并回到 200。
             */
            if (v != 100 && v != 300 && v != 500 && v != 600 && v != NODE_LIMIT_DEFAULT) {
                return NODE_LIMIT_DEFAULT
            }
            if (v == LEGACY_NODE_LIMIT_DEFAULT && sp.getInt("node_limit_ver", 0) < 1) {
                return NODE_LIMIT_DEFAULT
            }
            return v
        }
        set(v) {
            sp.edit()
                .putInt("node_limit", v.coerceIn(NODE_LIMIT_MIN, NODE_LIMIT_MAX))
                .putInt("node_limit_ver", 1)
                .commit()
            bump()
        }

    /**
     * 扫描窗口 (秒)。
     *
     * 从应用被打开算起, 只在这段时间内主动扫描界面。开屏广告和首屏弹窗基本都在这十几秒里
     * 出完; 过了之后界面还在变, 但那是用户在正常用应用, 继续抓控件树纯属空转。
     * 默认 5 秒（广告 1~2 秒就能点掉，3 秒后点不掉的基本没救）。
     * 广告加载慢的 App 可以在首页「扫描节奏」里调大。
     *
     * 注意它**不影响**「新窗口出现」那条路径 (TYPE_WINDOWS_CHANGED): 晚到的弹窗
     * 依然会跳, 只是不再为「内容变化」反复扫描。
     */
    var scanWindowSec: Int
        get() {
            val v = sp.getInt("scan_window_sec", SCAN_WINDOW_DEFAULT)
                .coerceIn(SCAN_WINDOW_MIN, SCAN_WINDOW_MAX)
            /*
             * 2026-11-08 默认由 15 秒收到 5 秒。
             *
             * 用户实测：开屏广告正常 1~2 秒就能点掉，超过 3 秒还点不掉的基本没救了，
             * 再往后扫 10 秒只是白耗电。老用户存着的 15 是旧默认，视为未自定义、
             * 跟着新默认走；在设置页显式改过一次（写入 scan_window_ver）之后就不再干预。
             */
            if (v == LEGACY_SCAN_WINDOW_DEFAULT && sp.getInt("scan_window_ver", 0) < 1) {
                return SCAN_WINDOW_DEFAULT
            }
            return v
        }
        set(v) {
            sp.edit()
                .putInt("scan_window_sec", v.coerceIn(SCAN_WINDOW_MIN, SCAN_WINDOW_MAX))
                .putInt("scan_window_ver", 1)
                .commit()
            bump()
        }

    // ---- 跳过策略 ----
    /**
     * 开屏跳过按钮位置: auto / tr 右上 / br 右下 / bl 左下 / tl 左上。
     *
     * **界面上已经不再暴露这个设置**（首页那张「跳过策略」卡片删掉了）。
     * 原因是它名不副实: 叫「跳过策略」, 实际只影响通用兜底里的两件小事 ——
     * 语义查找给该象限加 25 分、角落探测只打那一个角。用户真正想调的
     * 「这个应用怎么跳」在规则库和应用详情页里, 不在这里。
     *
     * 值保留给引擎用 (恒为 auto): auto 只打右上, 因为需要探测的那几个应用
     * (豆瓣 / 京东 / 百度网盘) 的徽标都在右上, 而依次试四个角会把豆瓣的侧边栏点开。
     */
    var skipZone: String
        get() = sp.getString("skip_zone", "auto") ?: "auto"
        set(v) { sp.edit().putString("skip_zone", v).commit(); bump() }

    // ---- 自启动状态 ----
    /**
     * 自启动是否已确认。
     * ColorOS 的自启动白名单没有公开读取接口, 因此只有两种可信证据:
     * 1) 无障碍服务在开机后几分钟内自动拉起 (说明系统允许自启);
     * 2) 用户点「去设置」后返回 (人工确认)。
     */
    var autoStartConfirmed: Boolean
        get() = sp.getBoolean("auto_start_confirmed", false)
        set(v) { sp.edit().putBoolean("auto_start_confirmed", v).commit(); bump() }

    /**
     * 支付保护白名单是否已确认。
     * `com.coloros.securepay` 那一页整页静默：不读文字、不查 Activity、不跑规则，
     * 所以没有可信接口能反查系统里的信任状态。只在用户主动去过一次设置后记下，
     * 之后固定显示「已设置」——这个白名单本来就是一次设置长期生效，不该每次都催。
     */
    var paymentGuardConfirmed: Boolean
        get() = sp.getBoolean("payment_guard_confirmed", false)
        set(v) { sp.edit().putBoolean("payment_guard_confirmed", v).commit(); bump() }

    /**
     * 运行日志：**默认关**，按需开启。
     *
     * 2026-11-16 用户定：日志是用来排查具体问题时才开的，不该默认在后台记。
     * 只记判断过程、界面文字脱敏，静止时零 IO —— 但默认不记。
     */
    var runLogEnabled: Boolean
        get() = sp.getBoolean("run_log_enabled", false)
        set(v) { sp.edit().putBoolean("run_log_enabled", v).commit(); bump() }

    /**
     * ADB（无线调试）通道开关：**默认关**，开了才连。
     *
     * 这条通道要在设备上维持一条到 adbd 的长连接，不该常驻；
     * 只有用户自己打开这个开关时才连，关掉立刻断开。
     */
    var adbChannelEnabled: Boolean
        get() = sp.getBoolean("adb_channel_enabled", false)
        set(v) { sp.edit().putBoolean("adb_channel_enabled", v).commit(); bump() }

    // ---- 每应用 x 每类型 的开关 (禁用集合) ----
    /*
     * 必须复制成新的 HashSet 再交给调用方。
     *
     * SharedPreferences.getStringSet() 返回的是内部集合的引用, 在 ColorOS / Android 14+
     * 上它是只读的 —— 直接 add/remove 会抛
     * `UnsupportedOperationException: Operation is not supported for read-only collection`,
     * 也就是「点一下开关应用就闪退」。之前这些开关是灰的、点不动, 所以这个雷一直没被踩到。
     */
    fun disabledTypeKeys(): MutableSet<String> = HashSet(disabledSet())

    /** 用户显式打开过的类别；与当前默认值无关。 */
    fun enabledTypeKeys(): MutableSet<String> = HashSet(enabledSet())

    /*
     * 读路径的缓存 —— 只在 [revision] 变化时重建。
     *
     * 为什么需要：应用列表页每次设置变更都要把 145 个应用 × 12 类重算一遍
     * （`AppsPage` 的 shown / enabledCount / fallbackOnlyCount / whitelistCount 四处各遍历一次）。
     * 而 `isTypeEnabled` 每调一次就 `HashSet(getStringSet(...))` 复制一遍整个集合 ——
     * 上千次复制直接体现为点一下开关卡一下（2026-11-08 用户反馈"操作很卡"，
     * dumpsys gfxinfo 实测卡顿帧 17.8%，99 分位 1.4 秒）。
     *
     * 写路径仍然走 [disabledTypeKeys]/[enabledTypeKeys] 拿副本，不受影响。
     */
    private var disabledCache: Set<String>? = null
    private var disabledCacheRev = -1
    private var enabledCache: Set<String>? = null
    private var enabledCacheRev = -1

    private fun disabledSet(): Set<String> {
        val rev = revision.intValue
        val c = disabledCache
        if (c != null && disabledCacheRev == rev) return c
        val fresh = (sp.getStringSet("disabled_types", emptySet()) ?: emptySet())
            .mapNotNull(::normalizeTypePreferenceKey).toSet()
        disabledCache = fresh
        disabledCacheRev = rev
        return fresh
    }

    private fun enabledSet(): Set<String> {
        val rev = revision.intValue
        val c = enabledCache
        if (c != null && enabledCacheRev == rev) return c
        val fresh = (sp.getStringSet("enabled_types", emptySet()) ?: emptySet())
            .mapNotNull(::normalizeTypePreferenceKey).toSet()
        enabledCache = fresh
        enabledCacheRev = rev
        return fresh
    }

    private fun isDefaultOff(type: String): Boolean = SkipType.normalize(type) in DEFAULT_OFF_TYPES

    /** 这个应用的这一类是否「默认就该跑」——全局默认 + 应用白名单 + 订阅分类默认，之一即可 */
    fun isTypeDefaultOn(pkg: String, type: String): Boolean {
        val n = SkipType.normalize(type)
        if (n in DEFAULT_ON_TYPES) return true
        if (DEFAULT_ON_BY_APP[n]?.contains(pkg) == true) return true
        // F-114（2026-11-18）：订阅 categories[].enable 是订阅作者标注的默认值（GKD 语义），
        // 作为第三来源。订阅标注 false 不强制关闭——默认关的行为与旧硬编码一致，是 no-op。
        if (subscribedTypeDefault(n) == true) return true
        return false
    }

    /** 单应用的显式类别选择；null 表示继承默认值，不受应用总闸影响。 */
    fun typeEnabledOverride(pkg: String, type: String): Boolean? {
        val key = normalizeTypePreferenceKey("$pkg|$type") ?: return null
        return when (key) {
            in disabledSet() -> false
            in enabledSet() -> true
            // 用户显式开启优先于内置默认；未选择时继承默认关闭。
            else -> if (isDefaultDisabledType(key)) false else null
        }
    }

    fun isTypeEnabled(pkg: String, type: String): Boolean {
        if (!isAppEnabled(pkg)) return false
        if (type.isEmpty()) return true
        val key = SkipType.normalize(type)
        return typeEnabledOverride(pkg, key) ?: (key in globalOnTypeKeys() || isTypeDefaultOn(pkg, key))
    }

    /** 这一类只是内置默认关闭，用户还没有做过显式选择；用于详情页提示。 */
    fun isTypeDefaultDisabled(pkg: String, type: String): Boolean {
        val key = normalizeTypePreferenceKey("$pkg|$type") ?: return false
        return isDefaultDisabledType(key) && key !in disabledSet() && key !in enabledSet()
    }

    fun setTypeEnabled(pkg: String, type: String, enabled: Boolean) {
        setTypeEnabledBulk(setOf("$pkg|$type"), disabled = !enabled)
    }

    /** 详情中的主动开启可解除暂停；导入备份只恢复类别，不解除暂停。 */
    fun setTypeEnabledFromAppDetail(pkg: String, type: String, enabled: Boolean) {
        updateTypePreferences(setOf("$pkg|$type"), disabled = !enabled, detailPkg = pkg)
    }

    /** 批量设置显式选择，也用于备份导入；不随默认值丢弃同方向的选择。 */
    fun setTypeEnabledBulk(keys: Set<String>, disabled: Boolean) =
        updateTypePreferences(keys, disabled)

    private fun updateTypePreferences(keys: Set<String>, disabled: Boolean, detailPkg: String? = null) {
        val normalized = keys.mapNotNull(::normalizeTypePreferenceKey).toSet()
        if (normalized.isEmpty()) return
        val off = disabledTypeKeys()
        val on = enabledTypeKeys()
        if (disabled) {
            off.addAll(normalized)
            on.removeAll(normalized)
        } else {
            off.removeAll(normalized)
            on.addAll(normalized)
        }
        val e = sp.edit()
            .putStringSet("disabled_types", off)
            .putStringSet("enabled_types", on)
        if (detailPkg != null && !disabled && "$detailPkg|$GLOBAL_SPLASH_TYPE" in normalized) {
            e.putStringSet("text_fallback_excluded", HashSet(textFallbackExcluded()).apply { remove(detailPkg) })
                .putStringSet("brand_adapt_off_v2", brandAdaptOffSet().apply { remove(detailPkg) })
        }
        val paused = HashSet(sp.getStringSet("paused_types", emptySet()) ?: emptySet())
        val pausedChanged = paused.removeAll { normalizeTypePreferenceKey(it) in normalized }
        when {
            detailPkg != null && !disabled && appEnabledOverride(detailPkg) != true &&
                (appEnabledOverride(detailPkg) == false || detailPkg in DEFAULT_DISABLED_APPS) -> {
                // 默认未启用的应用删除覆盖会再次落回未启用，必须写成显式开启。
                if (detailPkg in DEFAULT_DISABLED_APPS) {
                    e.putBoolean("app_$detailPkg", true).putBoolean("app_touched_$detailPkg", true)
                } else {
                    e.remove("app_$detailPkg")
                }
                // 保留旧版暂停时暂存的其它类别；当前编辑的类别以新值为准。
                val restore = paused.filter { it.substringBefore('|') == detailPkg }
                for (rawKey in restore) {
                    val key = normalizeTypePreferenceKey(rawKey) ?: continue
                    if (key !in off) on.add(key)
                }
                paused.removeAll(restore.toSet())
                e.putStringSet("enabled_types", on)
                e.putStringSet("paused_types", paused)
            }
            detailPkg != null && disabled && appEnabledOverride(detailPkg) == true &&
                !hasEnabledAppCategory(detailPkg, on, off) -> e.remove("app_$detailPkg")
        }
        if (pausedChanged) e.putStringSet("paused_types", paused)
        e.commit()
        bump()
    }

    private fun normalizeTypePreferenceKey(key: String): String? {
        val pkg = key.substringBefore('|')
        val type = key.substringAfter('|', "")
        return if (pkg.isEmpty() || type.isEmpty()) null else "$pkg|${SkipType.normalize(type)}"
    }

    /**
     * 一次性清掉「按分组关闭」里的历史条目。
     *
     * 那批数据是「类型开关」之前的产物: 当时只有三档粗分类, 用户想掐掉信息流,
     * 只能按分组名关。现在同一件事由「分段广告 / 局部广告 / 功能类」三个类型开关表达
     * (而且默认就是关的), 分组层却还留着一堆看不见的闸 —— 实测踩到的是这种:
     * 详情页把「全屏广告」打开、显示着「1 条规则」, 那条规则的组名却叫「弹窗广告」,
     * 正好在禁用名单里, 于是依旧一条都不跑。类型开着、组被关着, 界面上完全看不出来。
     *
     * 只清一次 (标记 groups_reset_v2), 之后用户仍然可以按分组关 —— 那是显式的「高级」操作,
     * 规则页会挑明「有 N 组被全局关闭, 会盖过类型开关」并给一键恢复。
     */
    init {
        if (!sp.getBoolean("groups_reset_v2", false)) {
            sp.edit()
                .remove("disabled_groups")
                .putBoolean("groups_reset_v2", true)
                .commit()
        }
        /*
         * 把自己补进白名单（2026-11-08 用户要求）。
         *
         * 老用户的白名单是早期写下的，不含自己。引擎虽然早就有「不处理自己」的短路，
         * 但界面上看不到，等于这件事无从核对。只补一次：之后用户手动移出，不会被改回来。
         */
        /*
         * 品牌适配名单修订 rev3（2026-11-08）。
         *
         * 用户明确要求「不要把酷安移出去」—— 酷安的**名单**必须保留，
         * 要取消的是在它正常页面上乱点角落的盲点（引擎里已整条路径删除）。
         * 顺带把中国电信、测测补进默认名单：这两家的开屏跳过按钮是自绘的，
         * 现在有专属位置规则，默认就该跟着「全屏品牌广告」一起开。
         * 旧版 rev2 曾把酷安移出，这里一次性补回来；之后用户手动关掉不再被改回。
         */
        if (!sp.getBoolean("brand_adapt_rev3", false)) {
            // 2026-11-11 起「全屏品牌广告」全局默认开，这里不再需要维护名单，
            // 只保留版本标记，让老设备的这次迁移正常走完。
            sp.edit().putBoolean("brand_adapt_rev3", true).apply()
        }
        /*
         * 让这批「专属位置规则」默认真的生效（只做一次）。
         *
         * 实测设备上：中国电信 / 测测 的**应用总开关**是关的，中国电信连
         * 「开屏广告」这个类型也被关掉了 —— 规则写得再准，这两道闸一关就一条都跑不了。
         * 用户点名要这几家能跳，所以一次性把它们的总开关与开屏类型恢复到默认（开）。
         * 之后用户再手动关掉，不会被改回来。
         */
        if (!sp.getBoolean("brand_pos_enable_rev1", false)) {
            val e = sp.edit()
            for (p in DEFAULT_BRAND_ADAPT) {
                if (!sp.getBoolean("app_$p", true)) e.putBoolean("app_$p", true)
            }
            val off = HashSet(disabledTypeKeys())
            var offChanged = false
            for (p in DEFAULT_BRAND_ADAPT) {
                offChanged = off.remove("$p|${SkipType.SPLASH.key}") || offChanged
            }
            if (offChanged) e.putStringSet("disabled_types", off)
            e.putBoolean("brand_pos_enable_rev1", true).commit()
            bump()
        }
        /*
         * rev5（2026-11-09）：天猫精灵 / 迅雷 加入「全屏品牌广告」默认名单并让规则生效。
         *
         * 天猫精灵在本机的应用总开关是关的 —— 规则写得再准，那道闸一关就一条都不跑。
         * 豆瓣「又跳不了了」也是同一类问题的反面：它一直在名单里，但删掉盲点之后
         * 没有专属位置规则可打，所以补规则即可，不需要动开关。
         * 只做一次；之后用户手动关掉不再被改回。
         */
        if (!sp.getBoolean("brand_pos_rev5", false)) {
            val newly = listOf(
                "com.alibaba.ailabs.tg", "com.xunlei.downloadprovider",
                "com.douban.frodo", "com.coolapk.market"
            )
            val e = sp.edit()
            for (p in newly) if (!sp.getBoolean("app_$p", true)) e.putBoolean("app_$p", true)
            val off = HashSet(disabledTypeKeys())
            var offChanged = false
            for (p in newly) {
                offChanged = off.remove("$p|${SkipType.SPLASH.key}") || offChanged
            }
            if (offChanged) e.putStringSet("disabled_types", off)
            e.putBoolean("brand_pos_rev5", true).commit()
            bump()
        }
        /*
         * rev6（2026-11-09）：宝宝树孕育 / 京东 加入「全屏品牌广告」默认名单。
         * 测测本来就在名单里，这次只为它补了新的跳过位置规则。
         * 同时把总开关与「开屏广告」类型的禁用清掉，确保规则真的会跑。
         */
        if (!sp.getBoolean("brand_pos_rev6", false)) {
            val newly = listOf(
                "com.babytree.apps.pregnancy", "com.jingdong.app.mall", "com.xxwolo.cc5"
            )
            val e = sp.edit()
            for (p in newly) if (!sp.getBoolean("app_$p", true)) e.putBoolean("app_$p", true)
            val off = HashSet(disabledTypeKeys())
            var offChanged = false
            for (p in newly) {
                offChanged = off.remove("$p|${SkipType.SPLASH.key}") || offChanged
            }
            if (offChanged) e.putStringSet("disabled_types", off)
            e.putBoolean("brand_pos_rev6", true).commit()
            bump()
        }
        /*
         * rev7（2026-11-09）：撤销图2 那条猜测。
         * 用户确认「京东省心购」截图的宿主既不是京东也不是豆瓣、且已记不清是哪个 App，
         * 要求取消。老用户名单里被 rev6 写入的京东在这里一次性移出。
         * 天猫精灵 / 迅雷仍留在名单里（用户点名要加过），但它们的**预置坐标规则已删除**：
         * 实测按猜测位置点会点出广告 / 负反馈弹窗，宁可漏跳也不能误触。
         */
        if (!sp.getBoolean("brand_pos_rev7", false)) {
            // 新口径下「全屏品牌广告」全局默认开，名单已不存在；
            // 京东这次要的是「从默认名单里移出」，等价于写进关闭集合。
            val off = HashSet(sp.getStringSet("brand_adapt_off", emptySet()) ?: emptySet())
            if (off.add("com.jingdong.app.mall")) {
                sp.edit().putStringSet("brand_adapt_off", off).commit()
            }
            sp.edit().putBoolean("brand_pos_rev7", true).apply()
        }
        /*
         * rev8（2026-11-09）：大麦加入「全屏品牌广告」默认名单。
         *
         * 订阅里那条开屏规则只认 vid=homepage_advert_pb，换一套素材（AromeManpo 香水）
         * 树里就没有这个 id，于是一次也跳不掉。现在给它补了文案规则 + 位置规则，
         * 顺手把总开关与「开屏广告」类型放开，否则规则写得再准也一条不跑。
         * 只做一次；之后用户手动关掉不再改回。
         */
        if (!sp.getBoolean("brand_pos_rev8", false)) {
            val newly = listOf("cn.damai")
            val e = sp.edit()
            for (p in newly) if (!sp.getBoolean("app_$p", true)) e.putBoolean("app_$p", true)
            val off = HashSet(disabledTypeKeys())
            var offChanged = false
            for (p in newly) {
                offChanged = off.remove("$p|${SkipType.SPLASH.key}") || offChanged
            }
            if (offChanged) e.putStringSet("disabled_types", off)
            e.putBoolean("brand_pos_rev8", true).commit()
            bump()
        }
        /*
         * rev9（2026-11-09）：小寻加入「全屏品牌广告」默认名单。
         *
         * 它只在绑定设备之后才出开屏广告，用户本机没绑定、复现不了，所以按截图
         * 补了「文案 + 左上专属位置」两条规则。这里同样要把总开关与「开屏广告」
         * 类型放开，否则规则写得再准也一条不跑。一次性迁移，之后手动关掉不再改回。
         */
        if (!sp.getBoolean("brand_pos_rev9", false)) {
            val newly = listOf("com.xiaoxun.xun")
            val e = sp.edit()
            for (p in newly) if (!sp.getBoolean("app_$p", true)) e.putBoolean("app_$p", true)
            val off = HashSet(disabledTypeKeys())
            var offChanged = false
            for (p in newly) {
                offChanged = off.remove("$p|${SkipType.SPLASH.key}") || offChanged
            }
            if (offChanged) e.putStringSet("disabled_types", off)
            e.putBoolean("brand_pos_rev9", true).commit()
            bump()
        }
        /*
         * rev10（2026-11-09）：什么值得买加入「全屏品牌广告」默认名单。
         *
         * 规则库里它只有 6 条弹窗规则、没有开屏规则，用户反馈「刚开始能跳、
         * 现在跳不了」—— 之前是角落盲点跳的，盲点删掉后就没人点了。
         * 实测开屏树只有 5 个节点，tv_skip「跳过 N」可读，补了 id 规则 + 位置兜底。
         * 同样一次性放开总开关与开屏类型，之后手动关掉不再改回。
         */
        if (!sp.getBoolean("brand_pos_rev10", false)) {
            val newly = listOf("com.smzdm.client.android")
            val e = sp.edit()
            for (p in newly) if (!sp.getBoolean("app_$p", true)) e.putBoolean("app_$p", true)
            val off = HashSet(disabledTypeKeys())
            var offChanged = false
            for (p in newly) {
                offChanged = off.remove("$p|${SkipType.SPLASH.key}") || offChanged
            }
            if (offChanged) e.putStringSet("disabled_types", off)
            e.putBoolean("brand_pos_rev10", true).commit()
            bump()
        }
        /*
         * rev11（2026-11-09）：百度贴吧加入「全屏品牌广告」默认名单。
         *
         * 用户反馈小米 17 Pro / 15 Ultra 上贴吧、豆瓣开屏「老点到广告然后跳到京东」。
         * 原因是位置规则按屏幕百分比存，长宽比不同的机型上会整体偏低；
         * 现在全部改成「锚点 + dp 边距」，贴吧补一条右上 53.5dp / 67.9dp 的兜底。
         */
        if (!sp.getBoolean("brand_pos_rev11", false)) {
            val newly = listOf("com.baidu.tieba")
            val e = sp.edit()
            for (p in newly) if (!sp.getBoolean("app_$p", true)) e.putBoolean("app_$p", true)
            val off = HashSet(disabledTypeKeys())
            var offChanged = false
            for (p in newly) {
                offChanged = off.remove("$p|${SkipType.SPLASH.key}") || offChanged
            }
            if (offChanged) e.putStringSet("disabled_types", off)
            e.putBoolean("brand_pos_rev11", true).commit()
            bump()
        }
        /*
         * 爱奇艺加入默认名单（2026-11-10）。
         *
         * 它的开屏跳过按钮写的是「关闭」而不是「跳过」，规则库里一条开屏规则都没有，
         * 之前完全靠通用兜底在猜（而且兜底默认关着）。补了专属规则 + dp 兜底之后，
         * 需要把应用本身和「全屏品牌广告」类型一起放开。
         */
        if (!sp.getBoolean("brand_pos_rev12", false)) {
            val newly = listOf("com.qiyi.video")
            val e = sp.edit()
            for (p in newly) if (!sp.getBoolean("app_$p", true)) e.putBoolean("app_$p", true)
            val off = HashSet(disabledTypeKeys())
            var offChanged = false
            for (p in newly) {
                offChanged = off.remove("$p|${SkipType.SPLASH.key}") || offChanged
            }
            if (offChanged) e.putStringSet("disabled_types", off)
            e.putBoolean("brand_pos_rev12", true).commit()
            bump()
        }
        /*
         * 搜书大师 / PU口袋校园加入默认名单（2026-11-10）。
         *
         * 搜书大师的开屏跳过写「立即进入」、爱奇艺写「关闭」—— 规则库里全是按
         * 「跳过」关键词写的，这两家一条都命中不了，之前完全靠通用兜底在猜。
         * PU口袋校园本机停在登录页拿不到开屏证据，先进名单让文字兜底有机会处理。
         */
        if (!sp.getBoolean("brand_pos_rev13", false)) {
            val newly = listOf("com.flyersoft.seekbooks", "com.xyhui")
            val e = sp.edit()
            for (p in newly) if (!sp.getBoolean("app_$p", true)) e.putBoolean("app_$p", true)
            val off = HashSet(disabledTypeKeys())
            var offChanged = false
            for (p in newly) {
                offChanged = off.remove("$p|${SkipType.SPLASH.key}") || offChanged
            }
            if (offChanged) e.putStringSet("disabled_types", off)
            e.putBoolean("brand_pos_rev13", true).commit()
            bump()
        }
        /*
         * 文字兜底转为默认开启（2026-11-10）。
         * 老版本的默认值是 false，且这个键在设置页里没有入口 —— 老用户升级上来
         * 会停在 false，等于这一整层白加。这里只写一次。
         */
        if (!sp.getBoolean("fallback_on_rev1", false)) {
            sp.edit()
                .putBoolean("fallback_enabled", true)
                .putBoolean("fallback_on_rev1", true)
                .commit()
            bump()
        }
        if (!sp.getBoolean("self_whitelisted_v1", false)) {
            val w = whitelist()
            val self = packageName
            if (self !in w) {
                w.add(self)
                sp.edit().putStringSet("whitelist_pkgs", w).commit()
            }
            sp.edit().putBoolean("self_whitelisted_v1", true).commit()
        }
        // 默认值变更只影响未配置的类别，不清除已有的显式开启或关闭记录。
        if (sp.getInt("types_default_v", 0) < TYPE_DEFAULT_VERSION) {
            sp.edit().putInt("types_default_v", TYPE_DEFAULT_VERSION).commit()
        }
    }

    /**
     * 显式重置类别偏好；默认值版本迁移不调用此方法。
     * [clearDisabled] 为 false 时只清显式开启，保留已有关闭选择。
     * 不影响应用总闸、白名单和分组偏好。
     */
    fun resetTypesToDefault(
        bumpRevision: Boolean = true,
        clearDisabled: Boolean = true
    ) {
        val e = sp.edit().remove("enabled_types").remove("paused_types")
        if (clearDisabled) e.remove("disabled_types")
        e.putInt("types_default_v", TYPE_DEFAULT_VERSION).commit()
        if (bumpRevision) bump()
    }

    // ---- 细分类别开关 (GKD 分组名) ----
    /*
     * 2026-11-18：分组开关改成**按应用**存（键 `disabled_groups_<pkg>`）。
     *
     * 原来的实现是一个全局集合：在 A 应用详情页关掉「分段广告-信息流广告」，
     * 会在**所有应用**里把它关掉 —— 界面上却是按应用展开的，看起来像单应用开关。
     * 用户随后在别的应用打开「分段广告」类型仍然不生效，根因就在这里，而且界面上
     * 完全看不出来。顶层那张「按分组关闭（高级）」卡片已按用户要求隐藏，
     * 分组粒度只保留在应用详情页，语义必须真的是「这个应用的这一组」。
     *
     * 旧的全局 `disabled_groups` 由 [migrateGlobalGroupsIfNeeded] 一次性清掉。
     */
    fun disabledGroups(pkg: String): MutableSet<String> =
        if (pkg.isEmpty()) HashSet()
        else HashSet(sp.getStringSet("disabled_groups_$pkg", emptySet()) ?: emptySet())

    /** 分组的显式选择；null 表示继承类别或订阅默认值。 */
    fun groupEnabledOverride(pkg: String, groupName: String): Boolean? {
        if (pkg.isEmpty() || groupName.isEmpty()) return null
        if (groupName in disabledGroups(pkg)) return false
        return if (groupName in (sp.getStringSet("enabled_groups_$pkg", emptySet()) ?: emptySet())) true else null
    }

    fun isGroupEnabled(pkg: String, groupName: String, defaultEnabled: Boolean = true): Boolean =
        isAppEnabled(pkg) && (groupEnabledOverride(pkg, groupName) ?: defaultEnabled)

    /** 分组界面与候选准入共用；全局开屏不借应用的其它类别扩大权限。 */
    internal fun isRuleGroupEnabled(pkg: String, rule: Rule): Boolean {
        if (rule.isUnifiedGlobalSplash) {
            return canUseBrandFallback(pkg) &&
                (groupEnabledOverride(pkg, rule.groupName) ?: rule.defaultEnabled ?: true)
        }
        if (!isAppEnabled(pkg)) return false
        val type = SkipType.normalize(rule.skipType)
        val typeOverride = typeEnabledOverride(pkg, rule.skipType)
        if (typeOverride == false) return false
        groupEnabledOverride(pkg, rule.groupName)?.let { return it }
        if (rule.skipType.isEmpty()) return rule.defaultEnabled ?: true
        return typeOverride
            ?: if (type in globalOnTypeKeys()) true else rule.defaultEnabled ?: isTypeDefaultOn(pkg, type)
    }

    /** 显式开关分组，保留旧组名黑名单，并记录覆盖订阅默认关闭的开启选择。 */
    fun setGroupEnabled(pkg: String, name: String, enabled: Boolean) {
        if (pkg.isEmpty() || name.isEmpty()) return
        val off = disabledGroups(pkg)
        val on = HashSet(sp.getStringSet("enabled_groups_$pkg", emptySet()) ?: emptySet())
        if (enabled) {
            off.remove(name)
            on.add(name)
        } else {
            off.add(name)
            on.remove(name)
        }
        sp.edit()
            .putStringSet("disabled_groups_$pkg", off)
            .putStringSet("enabled_groups_$pkg", on)
            .commit()
        bump()
    }

    /**
     * 某个类别下的分组开关是否已经「初始化」过（2026-11-22）。
     *
     * 背景：分组是黑名单模型（不在 disabled_groups 里就生效），所以用户第一次
     * 打开某个子项时，必须把同类别其它项写进黑名单，否则它们会一起跑起来（误触）。
     * 但这只能做**一次** —— 之后用户再开别的子项就是"多开"，绝不能再关兄弟。
     *
     * 一开始我用「该类别里是否已有项在黑名单中」当判据，结果**只有两个子组的类别**
     * 会翻车：开 A 关 B、再开 B 时黑名单被清空 → 判据认为"没配置过" → 又把 A 关掉，
     * 永远只能二选一。所以必须存一个真正的初始化标记。
     */
    fun initedGroupTypes(pkg: String): MutableSet<String> =
        if (pkg.isEmpty()) HashSet()
        else HashSet(sp.getStringSet("groups_inited_$pkg", emptySet()) ?: emptySet())

    fun markGroupTypeInited(pkg: String, typeKey: String) {
        if (pkg.isEmpty()) return
        val set = initedGroupTypes(pkg)
        if (set.add(typeKey)) {
            sp.edit().putStringSet("groups_inited_$pkg", set).commit()
        }
    }

    /**
     * 一次性清掉旧的**全局**分组黑名单（2026-11-18）。
     *
     * 它现在既不生效（分组判据改成按应用读），也没有界面入口；留着只会在
     * 备份文件里继续传播一份语义已经错位的配置。
     */
    private fun migrateGlobalGroupsIfNeeded() {
        if (sp.getBoolean("groups_scoped_v1", false)) return
        if (sp.contains("disabled_groups")) {
            val n = sp.getStringSet("disabled_groups", emptySet())?.size ?: 0
            sp.edit().remove("disabled_groups").commit()
            if (n > 0) {
                com.sheepskip.app.data.RunLog.i(
                    "MIGRATE 清掉 $n 个旧的全局分组黑名单（分组开关已改为按应用）"
                )
            }
        }
        sp.edit().putBoolean("groups_scoped_v1", true).commit()
    }

    // ---- 统计 ----
    fun statDate(): String = sp.getString("stat_date", "") ?: ""
    fun setStatDate(d: String) = sp.edit().putString("stat_date", d).commit()

    var todayCount: Int
        get() = sp.getInt("today_count", 0)
        set(v) { sp.edit().putInt("today_count", v).commit(); bump() }

    var totalCount: Int
        get() = sp.getInt("total_count", 0)
        set(v) { sp.edit().putInt("total_count", v).commit(); bump() }

    /*
     * 本月已跳（2026-11-20 首页统计改版新增）。
     *
     * 与 todayCount 同一套「标记 + 计数」的最小方案（设计文档 12.5）：
     * monthKey 记 "yyyy-MM"，跨月时由写入点清零 —— 不新增表、服务、轮询，
     * 复用 handleSkip 里既有的「跳过成功 +1」处，静止零扫描不受影响。
     * 不从跳过记录里倒推：记录有 300 条上限、用户还能整个关掉，不可靠。
     */
    fun monthKey(): String = sp.getString("stat_month", "") ?: ""
    fun setMonthKey(k: String) = sp.edit().putString("stat_month", k).commit()

    var monthCount: Int
        get() = sp.getInt("month_count", 0)
        set(v) { sp.edit().putInt("month_count", v).commit(); bump() }

    companion object {
        const val GLOBAL_SPLASH_TYPE = "global_splash"

        /**
         * 内置「默认未启用」名单。
         *
         * 这批应用里没有开屏广告，但有大量「跳过 / 关闭 / 完成」之类的流程按钮：
         * 输入法候选页、系统恢复与会员页、红外遥控、手机管家、GKD 与 Shizuku 自身的
         * 授权与调试界面。自动点它们只会干扰用户，新装就该保持关闭。
         *
         * 只在没有显式 `app_<pkg>` 覆盖时生效：用户在详情页打开即覆盖，
         * 「恢复默认」再回到未启用（见 [isAppEnabled]）。
         */
        val DEFAULT_DISABLED_APPS: Set<String> = setOf(
            "com.baidu.input",
            "com.coloros.backuprestore",
            "com.oneplus.member",
            "com.oplus.consumerIRApp",
            "com.oplus.phonemanagerlite",
            "com.qihoo.smart",
            "li.songe.gkd",
            "moe.shizuku.privileged.api",
        )

        /**
         * 内置默认关闭的「应用 x 类别」（2026-12-04 按用户实机选择固化为默认）。
         *
         * 来源：用户在详情页逐个关掉的 76 条，绝大多数是「开屏广告-全局」。
         * 目的是让新装用户默认获得同样的防误触保护，同时不影响专属规则照常运行。
         *
         * 语义与 [DEFAULT_DISABLED_APPS] 一致，只是粒度到类别：
         * 用户在某类上显式开启即写入 `enabled_types` 覆盖，恢复默认回到关闭。
         */
        private fun isDefaultDisabledType(key: String): Boolean = key in DEFAULT_DISABLED_TYPES ||
            (key.substringAfter('|', "") == GLOBAL_SPLASH_TYPE &&
                key.substringBefore('|').contains("gkd", ignoreCase = true))

        val DEFAULT_DISABLED_TYPES: Set<String> = setOf(
            "com.tencent.wework|global_splash",          // 企业微信
            "com.alibaba.android.rimet|global_splash",   // 钉钉
            "com.ss.android.lark|global_splash",         // 飞书
            "com.ss.android.auto|global_splash",         // 懂车帝
            "io.github.hexue3.oupao|global_splash",      // 欧泡小窗优化
            "com.lianjia.beike|global_splash",           // 贝壳
            "com.wzwh.bzpaipan|global_splash",           // 问真八字排盘
            "com.taobao.idlefish|global_splash",         // 闲鱼
            "com.mymoney|global_splash",                 // 随手记
            "hk.alipay.wallet|global_splash",            // AlipayHK
            "com.lab.tag|global_splash",
            "com.fenbi.megrez.parent|global_splash",     // 小猿智能设备
            "com.ss.android.ugc.aweme.lite|global_splash", // 抖音极速版
            "com.ss.android.ugc.aweme|global_splash",    // 抖音
            "com.ss.android.ugc.aweme.mobile|global_splash", // 抖音订阅中的另一包名
            "com.unionpay|global_splash",                // 云闪付
            "andes.oplus.documentsreader|global_splash",
            "cn.TuHu.android|global_splash",
            "cn.gov.tax.its|global_splash",
            "cn.wps.moffice.lite|global_splash",
            "cn.wps.moffice_eng|global_splash",
            "cn.wps.note|global_splash",
            "com.aryareadprod.app|global_splash",
            "com.coloros.alarmclock|global_splash",
            "com.coloros.calendar|global_splash",
            "com.coloros.familyguard|global_splash",
            "com.coloros.favorite|global_splash",
            "com.coloros.filemanager|global_splash",
            "com.coloros.note|global_splash",
            "com.coloros.ocrscanner|global_splash",
            "com.coloros.translate|global_splash",
            "com.didjdk.adbhelper|global_splash",
            "com.eno.xyzq.page|global_splash",
            "com.esscard.esscardapp|global_splash",
            "com.geelygalaxy.customer|global_splash",
            "com.heytap.health|global_splash",
            "com.heytap.smarthome|global_splash",
            "com.hpbr.bosszhipin|global_splash",
            "com.huawei.photoassistant|global_splash",
            "com.huawei.smarthome|global_splash",
            "com.larus.nova|global_splash",
            "com.lemon.lv|global_splash",
            "com.luqiao.xmmetro|global_splash",
            "com.meitu.meiyancamera|global_splash",
            "com.metanoteglobal.app|global_splash",
            "com.miHoYo.Yuanshen|global_splash",
            "com.midea.ai.appliances|global_splash",
            "com.nearme.gamecenter|global_splash",
            "com.oneplus.bbs|global_splash",
            "com.oneplus.brickmode|global_splash",
            "com.oplus.aipaper|global_splash",
            "com.oplus.consumerIRApp|global_splash",
            "com.oplus.melody|global_splash",
            "com.oplus.riderMode|global_splash",
            "com.oplus.tips|global_splash",
            "com.oupao.wiz|global_splash",
            "com.playerdeveloper.yuanshenget|global_splash",
            "com.rs.explorer.filemanager|global_splash",
            "com.sanjixiuxue.app|global_splash",
            "com.sankuai.moviepro|global_splash",
            "com.sgcc.wsgw.cn|global_splash",
            "com.shunqi.gkdx|global_splash",
            "com.smhy.android|global_splash",
            "com.sohu.inputmethod.sogouoem|global_splash",
            "com.tailg.run.intelligence|global_splash",
            "com.tencent.androidqqmail|global_splash",
            "com.tencent.ima|global_splash",
            "com.tencent.mp|global_splash",
            "com.tencent.timeroot|global_splash",
            "com.tencent.wemeet.app|global_splash",
            "com.tencent.weread|global_splash",
            "com.tencent.workbuddy.app|global_splash",
            "com.tlsu.opluscamerapro|global_splash",
            "com.umetrip.android.msky.app|global_splash",
            "com.unionpay.tsmservice|global_splash",
            "com.wpengapp.lightstart|global_splash",
            "com.xianbei.app|global_splash",
            "com.xiaomi.hm.health|global_splash",
            "com.xmgov.xmapp|global_splash",
            "com.yuque.mobile.android.app|global_splash",
            "com.zte.smarthome|global_splash",
            "com.zz.douyin|global_splash",
            "io.github.nuke.oss|global_splash",
            "me.app.xad|global_splash",
            "net.evecom.android.mztapp|global_splash",
            "org.gushiwen.gushiwen|global_splash",
            // 非全局开屏：用户同时关掉的专属开屏/局部广告/分段广告/更新提示
            "com.mfcloudcalculate.networkdisk|local_ad",
            "com.mfcloudcalculate.networkdisk|segment_ad",
            "com.phoenix.read|splash",
            "com.qihoo.smart|splash",
            "com.qihoo.smart|update",
            "com.wpengapp.lightstart|splash",
        )

        private val revisionsByPreferences = java.util.WeakHashMap<SharedPreferences, androidx.compose.runtime.MutableIntState>()

        /** 默认提示语（带表情，2026-11-07 按用户要求调整） */
        const val TOAST_DEFAULT = "🌱翻篇吧！🌱"

        /** 旧版本默认值；读到它说明用户没自定义过，应跟着升级到新文案 */
        private const val TOAST_LEGACY_DEFAULT = "翻篇吧"

        /** 开屏扫描窗口默认秒数（2026-11-08 由 15 收到 5） */
        /**
         * 扫描窗口默认值。
         *
         * 2026-11-15 由 5 提到 10：中国移动/微博这类开屏，应用启动后 2~4 秒广告才加载出来，
         * 再走 5 秒倒计时 —— 5 秒窗口在广告播到一半就结束了，用户看到的现象就是
         * 「读完秒数自己进首页」。窗口只在开屏期生效，加长的代价可以忽略。
         */
        const val SCAN_WINDOW_DEFAULT = 10

        /** 扫描窗口可选范围：5 / 10 / 15 三档 */
        const val SCAN_WINDOW_MIN = 5
        const val SCAN_WINDOW_MAX = 15

        /** 单次抓树的节点上限：100 / 200 / 300 / 500 四档，默认 200 */
        /**
         * 节点上限默认值（2026-11-20 用户定板由 200 提到 600）。
         *
         * 背景：GKD 的界面树**没有节点数上限**（它能读到排在首页 120 多个节点之后的
         * 广告层，我们之前读不到，就是因为 200 这一刀）。200 是 2026-11-08 为了
         * 「日常操作不卡」临时降的默认值，权威来源（GKD）本身是 600 量级、不设上限。
         * 提到 600 后单次抓树耗时上升约 100~200ms，只在需要遍历树的轮次发生；
         * 索引快路径（规则锚点 / 系统文字索引）不抓树，不受影响。
         */
        const val NODE_LIMIT_DEFAULT = 600
        const val NODE_LIMIT_MIN = 100
        const val NODE_LIMIT_MAX = 500

        /** 旧的节点上限默认值，用于把未自定义的老用户迁到 200 */
        private const val LEGACY_NODE_LIMIT_DEFAULT = 300

        /** 扫描间隔默认值（2026-11-08 由 120 改为 300 省电档） */
        const val SCAN_INTERVAL_DEFAULT = 300

        /** 旧的扫描间隔默认值 */
        private const val LEGACY_SCAN_INTERVAL_DEFAULT = 120

        /** 旧的扫描窗口默认值，用于把未自定义的老用户迁到新默认 */
        private const val LEGACY_SCAN_WINDOW_DEFAULT = 15

        /**
         * 类型默认值基线版本。
         *
         * 每次改 [DEFAULT_ON_TYPES] 都要 +1 —— 旧版本写下的 per-应用开关是按旧基线记的，
         * 不升版本就不会迁移，界面上就会出现「默认值和约定不符」（2026-11-06 全开问题）。
         */
        const val TYPE_DEFAULT_VERSION = 5

        /**
         * 默认开着、不需要用户逐个点头的类型。
         *
         * 2026-11-22 v4：全屏广告移出全局默认 —— 用户反馈「自动取消会员弹窗」：
         * GKD 全屏广告组里混着会员开通/续费弹窗，默认跑会把它们点掉，
         * 有的用户希望保留这些弹窗。改为**全局默认关**，只对两个应用单独默认开
         * （见 [DEFAULT_ON_BY_APP] 的 FULL_AD 条目：123 云盘 / 彩云天气），
         * 这两个是用户点名的「全屏广告确实烦、关掉不心疼」。
         *
         * 2026-12-03 v5：按用户定板，青少年模式提示加入默认开启。
         *   开：开屏广告、青少年弹窗；仅有对应规则时参与。
         *   关：其余类型沿用原有默认与逐应用例外。
         *
         * 存储语义：显式开启写 `enabled_types`，显式关闭写 `disabled_types`，
         * 与当前默认值无关；两边都没有记录时才继承默认值。
         * 升 TYPE_DEFAULT_VERSION 到 4：老用户此前全屏广告是默认开，没有记录 = 关；
         * 但有用户显式开过（enabled_types 里有）的仍然生效 —— 尊重用户选择。
         */
        val DEFAULT_ON_TYPES = setOf(
            SkipType.SPLASH.key,
            SkipType.TEEN.key
        )

        /** 其余类型默认关，用户显式打开才跑 */
        val DEFAULT_OFF_TYPES: Set<String> = SkipType.entries
            .map { it.key }
            .filter { it !in DEFAULT_ON_TYPES }
            .toSet()

        /**
         * 全局默认关、但对个别应用默认开的类型。
         *
         * 2026-11-08 用户要求：局部广告从全局默认里拿掉（它在信息流里，点错是跳商品页，
         * 和"关掉挡在眼前的弹窗"不是一回事），但夸克和 123 云盘的弹窗太烦，
         * 这两个应用单独默认开。
         *
         * 用户在详情页把它关掉后，走 disabled_types，以用户的选择为准。
         */
        private val DEFAULT_ON_BY_APP: Map<String, Set<String>> = mapOf(
            SkipType.LOCAL_AD.key to setOf(
                "com.quark.browser",
                "com.mfcloudcalculate.networkdisk"
            ),
            /*
             * 全屏广告全局默认关后，这两个应用单独默认开（2026-11-22 用户点名）：
             * 123 云盘（com.mfcloudcalculate.networkdisk）/ 彩云天气（com.nowcasting.activity）。
             * 这两个应用的全屏广告是纯广告弹窗，关掉不心疼；其余应用的会员弹窗保留。
             */
            SkipType.FULL_AD.key to setOf(
                "com.mfcloudcalculate.networkdisk",
                "com.nowcasting.activity"
            )
        )

        /**
         * 「回到前台会再弹一次品牌广告」的名单（2026-11-11 起只用于这一件事）。
         *
         * 「全屏品牌广告」本身已经改成全局默认开（见 [brandAdaptOffSet]），这里不再是
         * 授权名单。它现在回答的是另一个更窄的问题: 从后台切回来时, 哪些应用需要
         * **重开一次开屏会话窗口**（B站 / 酷安 / 豆瓣 / 美团系实测会二次弹广告）。
         *
         * 其余应用切回来只是普通翻页, 不该重新进开屏流程 —— 那会白扫 10 秒。
         */
        /**
         * 默认订阅链接（2026-11-20）。
         *
         * 667 是 Lin-arm/瞬启那条订阅线（id=667），pages.dev 是国内可直连的镜像；
         * 若镜像失效，用户可在订阅卡里改成 raw.githubusercontent 的原始地址。
         */
        const val DEFAULT_SUB_URL = "https://gkd-subscription-667.pages.dev/gkd.json5"

        /**
         * 备用订阅源（2026-11-23 用户指定）：xget 镜像的 Lin-arm/GKD_subscription。
         * 主链接失败时自动尝试这条。
         */
        const val DEFAULT_SUB_URL_BACKUP =
            "https://xget.xi-xu.me/gh/Lin-arm/GKD_subscription/raw/main/dist/gkd.json5"

        val DEFAULT_BRAND_ADAPT: Set<String> = setOf(
            "com.douban.frodo",                  // 豆瓣
            "com.baidu.BaiduMap",                // 百度地图
            "com.baidu.netdisk",                 // 百度网盘
            "com.sankuai.meituan.takeoutnew",    // 美团外卖
            "com.sankuai.meituan",               // 美团
            "tv.danmaku.bili",                   // 哔哩哔哩
            "com.netease.cloudmusic",            // 网易云音乐
            "com.MobileTicket",                  // 铁路 12306
            "com.Qunar",                         // 去哪儿
            "ctrip.android.view",                // 携程
            "com.ct.client",                     // 中国电信（开屏「跳过 3s」画在图里，位置在右下角）
            "com.xxwolo.cc5",                    // 测测（开屏「跳过」圆角/圆形两种样式）
            /*
             * 酷安保留（2026-11-08 用户明确要求不要移出去）。
             *
             * 它之前在私信列表、回复评论里被误点，是「角落盲点」造成的，不是名单造成的：
             * 盲点不看语义、只挨个角落试。现在盲点整条路径删掉了，
             * 酷安只跑它自己的 `[text^="跳过"]` 规则，正常页面不会被碰。
             */
            "com.coolapk.market",                // 酷安
            "com.alibaba.ailabs.tg",             // 天猫精灵（开屏跳过在左上「跳过 5」，右上那排是小程序胶囊）
            "com.xunlei.downloadprovider",       // 迅雷（右上角「N | 跳过」胶囊，两套素材位置不同）
            "com.babytree.apps.pregnancy",       // 宝宝树孕育（右上深色「跳过」胶囊）
            "cn.damai",                          // 大麦（开屏右上「跳过」；首页「天天抽奖」弹窗用返回关）
            "com.xiaoxun.xun",                   // 小寻（绑定设备后才有开屏，左上「5S | 跳过」）
            "com.smzdm.client.android",          // 什么值得买（开屏 tv_skip「跳过 N」，右上 89%/8.1%）
            "com.baidu.tieba",                   // 百度贴吧（开屏右上「跳过」，dp 边距兜底）
            "com.qiyi.video",                    // 爱奇艺（开屏跳过按钮写的是「关闭」，右上）
            "com.flyersoft.seekbooks",           // 搜书大师（开屏跳过写的是「立即进入」，右上）
            "com.xyhui",                         // PU口袋校园（未拿到开屏证据，先进名单让文字兜底有机会处理）
            /*
             * 万达影城 (2026-11-11 用户点名)。
             *
             * 实测它的开屏（儒意电影 / 双11 素材）对无障碍**完全不透明**：
             * 窗口是普通的 BASE_APPLICATION、可见、已绘制，但 `rootInActiveWindow` 与
             * `service.windows[i].root` 全部返回 null，连 `uiautomator dump` 都报
             * "null root node returned by UiTestAutomationBridge"（连测 3 次）。
             * 也就是说树里既没有「跳过 3s」也没有任何可点节点 —— 现阶段的固化/兜底
             * 都对它无效，只有「按固定位置盲点」能碰，而那被用户明令禁止。
             * 先进名单：一旦哪天换回可读控件（或系统放开），兜底与固化立刻能接手。
             */
            "com.wandafilm.app",                 // 万达影城（开屏窗口对无障碍不透明，暂无规则可写）
            /*
             * 京东已移除（2026-11-09）：那张「京东省心购」截图的宿主不是京东也不是豆瓣，
             * 用户记不清是哪个应用，明确要求取消为它补的规则。
             */
        )

        /**
         * 默认白名单。
         *
         * **现在只剩自己**（2026-11-18 用户要求清空其它条目）。
         *
         * 相机 / 相册原来放进来，是因为它们「树里节点少、全屏看图」会被旧版的自绘开屏
         * 判据当成广告，引擎去四个角落轻点 —— 那套四角探测与坐标记忆已经整套删除，
         * 而且全局规则现在在系统应用里默认不跑（`RuleEngine.isSystemApp` + `isGlobal`），
         * 相机、相册不会再被全局开屏规则误点。
         *
         * 反过来，留在白名单里有实际代价：订阅里相册是有规则的
         * （v637 `com.coloros.gallery3d` 的「更新提示」「功能类-开启相册同步弹窗」），
         * 白名单 = 整包不扫描，等于把用户想要的功能挡死。
         *
         * 用户随时可以在应用详情页把任意应用加回白名单 —— 这只是默认值，不是硬编码排除。
         */
        val DEFAULT_WHITELIST: Set<String> = setOf(
            /*
             * 自己（2026-11-08 用户要求）。
             *
             * 引擎本来就有一层 `pkg == service.packageName` 的短路，这里写进白名单
             * 是为了让它在界面上**看得见** —— 否则"牛跳跳不处理自己"没有任何可核对的地方。
             */
            "com.sheepskip.app",
        )

        private val LEGACY_MEDIA_WHITELIST: Set<String> = setOf(
            "com.oplus.camera",
            "com.android.camera",
            "com.google.android.camera",
            "com.google.android.GoogleCamera",
            "com.coloros.gallery3d",
            "com.android.gallery3d",
            "com.google.android.apps.photos",
        )
    }
}
