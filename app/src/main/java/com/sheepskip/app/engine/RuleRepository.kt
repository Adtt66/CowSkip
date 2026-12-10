package com.sheepskip.app.engine
import com.sheepskip.app.data.RunLog

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Only verified package metadata is memoized; a package absent before installation must be queried again. */
internal class PackageKindCache(private val read: (String) -> Pair<Boolean, Boolean>?) {
    private val known = java.util.concurrent.ConcurrentHashMap<String, Pair<Boolean, Boolean>>()
    fun get(pkg: String): Pair<Boolean, Boolean>? = known[pkg] ?: read(pkg)?.let {
        known.putIfAbsent(pkg, it) ?: it
    }
    fun clear() = known.clear()
}

/**
 * 规则仓库: 从 assets 解析 GKD / 李跳跳规则, 合并自学习与手动规则。
 */
class RuleRepository(private val context: Context) {

    val gkdByApp = HashMap<String, MutableList<Rule>>()
    val gkdGlobal = mutableListOf<Rule>()
    val lttByApp = HashMap<String, MutableList<Rule>>()
    val lttGlobal = mutableListOf<Rule>()

    /**
     * 本机增量规则（用户在本机调好的：录制的、固化的、手工建的）。
     *
     * 与订阅/品牌**分开存放**，但用**同一套 GKD 语法、同一个解析器**。
     *
     * 分开而不是塞进 [gkdByApp]，是因为引擎里 `learnedRules` / `userRules`
     * 这两个字段承担着匹配、记账、用户增删本机规则等十几处职责
     * （RuleEngine 里 10+ 处引用）—— 同一份规则出现在两个台账里，
     * 会被匹配两次，就是「一轮连点」。
     *
     * 引擎从这张表**派生**出 learned/user 两个列表（见 SkipService.buildEngine），
     * 所以对外行为不变，内部只有一份数据。
     */
    val localByApp = HashMap<String, MutableList<Rule>>()

    /** 通过运行时校验并叠加的下载订阅，不取历史设置里的版本。 */
    private val _activeSubscription = MutableStateFlow<SubscriptionClient.Identity?>(null)
    internal val activeSubscription = _activeSubscription.asStateFlow()
    val localGlobal = mutableListOf<Rule>()
    internal val nativeSubscriptions = mutableListOf<li.gkd.app.subscription.RawSubscription>()
    @Volatile private var nativeLocal: GkdRuleDocument.Loaded? = null
    private var nativeBrand: GkdRuleDocument.Loaded? = null
    @Volatile var localRulesError: String? = null
        private set

    internal data class NativeSnapshot(
        val subscriptions: List<li.gkd.app.subscription.RawSubscription>,
        val models: List<Rule>,
        val local: GkdRuleDocument.Loaded?,
        val brand: GkdRuleDocument.Loaded?,
    )

    /** 与原生执行相同的按组覆盖顺序；只展示正向文字条件，排除条件不混入关键词。 */
    @Synchronized
    internal fun globalSplashKeywordConditions(): List<Pair<String, List<String>>> {
        val groups = linkedMapOf<String, Pair<li.gkd.app.subscription.RawSubscription,
            li.gkd.app.subscription.RawSubscription.RawGlobalGroup>>()
        for (subscription in nativeSubscriptions) for (group in subscription.globalGroups) {
            if (GkdJson5Converter.ruleType(group.name, "") == SkipType.SPLASH.key)
                groups[group.name] = subscription to group
        }
        return groups.values.map { (subscription, group) ->
            "${group.name} · id=${subscription.id} · v${subscription.version}" to
                GlobalSplashPolicy.keywordConditions(group.rules.flatMap {
                    it.matches.orEmpty() + it.anyMatches.orEmpty()
                })
        }
    }

    /** Definitions and their UI identities are captured under the same repository lock. */
    @Synchronized
    internal fun nativeSnapshot() = NativeSnapshot(nativeSubscriptions.toList(),
        gkdByApp.values.flatten() + gkdGlobal, nativeLocal, nativeBrand)

    /**
     * 品牌库头部声明的「要剔除的订阅规则 id」。
     *
     * 用于「订阅那条规则点的是错的位置」的情况 —— 比如搜书大师的
     * `gkd:com.flyersoft.seekbooks:0:2:0` 点的是左下角「立即查看」（广告落地页入口），
     * 点下去会震动并跳进落地页。剔除它，由品牌特调接管。
     */
    private val disabledIds = LinkedHashSet<String>()
    private val brandIds = HashMap<String, Set<String>>()

    /**
     * 订阅 categories[].enable 折算成「类型 key -> 订阅默认开关」（F-114）。
     *
     * GKD 语义：分类是订阅数据，`enable` 是订阅作者标注的默认值（如 v634 只有
     * 开屏默认开，分段/局部等默认关）。它作为 [com.sheepskip.app.data.Settings]
     * 类型默认值的第二来源——用户开关仍可覆盖。品牌库 / 本机层没有 categories，
     * 不写入本表。
     */
    private val categoryTypeDefault = HashMap<String, Boolean>()

    /** 分类名 -> 类型 key 的折算与落表。缓存命中 / 全量解析两条路径都会调用 */
    private fun applyCategoryDefaults(raw: String) {
        categoryTypeDefault.clear()
        mergeCategoryDefaults(GkdNativeLoader.parseCategoriesHeader(raw))
    }

    private fun mergeCategoryDefaults(defaults: Map<String, Boolean>) {
        for ((name, enable) in defaults) {
            val type = GkdJson5Converter.ruleType(name, "")
            if (type.isNotEmpty()) categoryTypeDefault[type] = enable
        }
        // 每次都发布快照；没有分类时也不能残留上次订阅的默认值。
        Companion.categoryDefaults = categoryTypeDefault.toMap()
    }

    @Volatile
    var loaded = false
        private set

    var gkdVersion = 0
        private set

    /** 同步加载, 避免 Application 线程与无障碍服务并发加载导致规则重复入表 */
    @Synchronized
    fun loadBlocking() {
        if (loaded) return
        val tStart = System.currentTimeMillis()
        /*
         * 磁盘缓存优先。
         *
         * 实测拆分：rules_gkd.json 的 JSONObject 解析 950ms、构造+编译选择器 102ms，
         * 整体 2~5 秒。缓存命中时只做二进制反序列化 + compile，通常几百毫秒。
         * 签名（APK 更新时间 + 五份 assets 长度）不变就一直复用，
         * 只有规则库随新版本发版变化时才重新解析并覆盖缓存。
         */
        val tSig0 = System.currentTimeMillis()
        val sig = RuleCache.signature(context)
        val tSig1 = System.currentTimeMillis()
        // 分类默认值只依赖 gkd.json5 头部，两条加载路径都要可用（缓存命中也要）
        val nativeRawForCats = readAssetOrFile("gkd.json5", null)
        applyCategoryDefaults(nativeRawForCats)
        nativeSubscriptions.clear()
        runCatching { li.gkd.app.subscription.RawSubscriptionParser.parse(nativeRawForCats, preservePositions = true) }
            .onSuccess(nativeSubscriptions::add)
            .onFailure { RunLog.w("Native subscription parse failed: ${it.message}") }
        val cachedVersion = nativeSubscriptions.firstOrNull()?.version?.let { expectedVersion ->
            RuleCache.read(context, sig, this, expectedVersion)
        }
        if (cachedVersion != null) {
            gkdVersion = cachedVersion
            loadDynamicLayers()
            loaded = true
            RunLog.i("CACHE hit ${System.currentTimeMillis() - tStart}ms " +
                    "sig=${tSig1 - tSig0}ms read=${System.currentTimeMillis() - tSig1}ms sig=$sig"
            )
            return
        }
        gkdByApp.clear(); gkdGlobal.clear(); lttByApp.clear(); lttGlobal.clear()
        // Keep the last complete local snapshot until its replacement validates.
        disabledIds.clear()
        /*
         * 只读 assets, 不再有「本地更新过的规则优先」。
         *
         * 2026-10-30 按用户要求去掉联网更新: 规则库随应用一起发版,
         * 应用不申请 INTERNET 权限, 想换规则就装新版本。
         */
        /*
         * 2026-11-11：内置规则库改成 GKD 订阅原文（gkd.json5）。
         *
         * 直接按 GKD 原生字段构造 Rule，不再经过 convert_rules.py 生成的缩写
         * 中间格式。订阅换版时只要替换 assets/gkd.json5 即可，转换脚本作废。
         * 解析失败才回退到旧的缩写 JSON，保证任何情况下都有规则可跑（零误触优先）。
         */
        val nativeRaw = nativeRawForCats
        var nativeOk = false
        if (nativeRaw.isNotBlank()) {
            try {
                val native = GkdNativeLoader.load(nativeRaw)
                if (native.ruleCount > 0) {
                    gkdByApp.putAll(native.byApp)
                    gkdGlobal.addAll(native.global)
                    gkdVersion = native.version
                    nativeOk = true
                    RunLog.i("NATIVE gkd.json5 v=${native.version} rules=${native.ruleCount} " +
                            "apps=${native.appCount} global=${native.global.size}"
                    )
                }
            } catch (e: Exception) {
                RunLog.i("NATIVE parse failed: ${e.message}")
            }
        }
        check(nativeOk) { "内置原生 GKD 订阅无法加载；不回退旧执行格式" }
        /* 2026-12-04: legacy fallback disabled; source retained for migration reference.
        if (!nativeOk) {
            // 历史缩写 JSON 路径，不再参与加载
            parseGkdText(
                readAssetOrFile("rules_gkd.json", null),
                gkdByApp, gkdGlobal, "rules_gkd.json"
            )
            val inappByApp = HashMap<String, MutableList<Rule>>()
            val inappGlobal = mutableListOf<Rule>()
            parseGkdText(
                readAssetOrFile("rules_gkd_inapp.json", null),
                inappByApp, inappGlobal, "rules_gkd_inapp.json",
                takeVersion = false
            )
            for ((k, v) in inappByApp) gkdByApp.getOrPut(k) { mutableListOf() }.addAll(v)
            gkdGlobal.addAll(inappGlobal)
        }
        */
        // 缓存仅收录外部随包基线的 UI 模型；品牌、下载订阅、本机原生定义每次独立读取。
        val tGkd = System.currentTimeMillis()
        // Native brand asset is loaded as a dynamic definition snapshot on both cache paths.
        val tBrand = System.currentTimeMillis()
        // 写失败不影响本次加载；必须在合入动态层前写，避免换源或删除后复活旧规则。
        RuleCache.write(context, sig, this)
        RunLog.i("CACHE written ${System.currentTimeMillis() - tBrand}ms sig=$sig")
        loadDynamicLayers()
        val tEnd = System.currentTimeMillis()
        // 李跳跳库已移除，lttByApp / lttGlobal 保持为空。
        RunLog.i("PARSE timing total=${tEnd - tStart}ms gkd=${tGkd - tStart}ms " +
                "brand=${tBrand - tGkd}ms (ltt removed)"
        )
        loaded = true
    }

    @Volatile
    private var dedicatedSplashApps: Set<String> = emptySet()

    fun hasDedicatedSplashRule(pkg: String): Boolean = pkg in dedicatedSplashApps

    @Volatile private var globalSplashRules: List<Rule> = emptyList()
    private val globalAppKinds = PackageKindCache { pkg ->
        runCatching {
            val flags = context.packageManager.getApplicationInfo(pkg, 0).flags
            (flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0) to
                (pkg in launcherPackages)
        }.getOrNull()
    }
    private val launcherPackages: Set<String> by lazy {
        runCatching<Set<String>> {
            context.packageManager.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0
            ).mapTo(HashSet()) { it.activityInfo.packageName }
        }.getOrDefault(emptySet())
    }

    /** 应用类型只在首次查询时走 PackageManager；规则重载后重新判定。 */
    fun hasGlobalSplashRule(pkg: String): Boolean = hasGlobalSplashRule(pkg) { true }

    /** 用于展示与用户手动选择；订阅默认关闭不等于没有规则。 */
    fun globalSplashRulesFor(pkg: String): List<Rule> =
        if (pkg.isEmpty() || pkg == context.packageName) emptyList() else globalSplashRules

    fun hasGlobalSplashCandidate(pkg: String): Boolean = globalSplashRulesFor(pkg).isNotEmpty()

    internal fun hasGlobalSplashRule(pkg: String, enabled: (Rule) -> Boolean): Boolean {
        if (pkg.isEmpty() || pkg == context.packageName || globalSplashRules.isEmpty()) return false
        val kinds = globalAppKind(pkg) ?: return false
        return globalSplashRules.any { it.matchesGlobalApp(pkg, kinds.first, kinds.second) && enabled(it) }
    }

    private fun globalAppKind(pkg: String): Pair<Boolean, Boolean>? = globalAppKinds.get(pkg)

    /** 系统组件默认免扫描；全局开屏的原生逐包例外不加入默认白名单。 */
    fun isDefaultWhitelistedSystemApp(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        val kinds = globalAppKind(pkg) ?: return false
        return kinds.first && globalSplashRules.none {
            it.matchesGlobalApp(pkg, kinds.first, kinds.second)
        }
    }

    @Volatile
    private var dedicatedTeenApps: Set<String> = emptySet()

    fun hasDedicatedTeenRule(pkg: String): Boolean = pkg in dedicatedTeenApps

    private fun loadDynamicLayers() {
        loadBrandMetadata()
        val subscription = loadSubscriptionLayer()
        // 内置功能规则在订阅之后装载，走同一原生解释器，下载订阅不能覆盖本包功能。
        loadBuiltinFeatures()
        // 下载组也必须经过品牌安全禁用；先剔除再计算本机层的重复项。
        applyDisabledRuleIds()
        globalSplashRules = gkdGlobal.filter {
            it.isUnifiedGlobalSplash && it.actionKind != ActionKind.NONE
        }
        globalAppKinds.clear()
        dedicatedSplashApps = buildSet {
            for (source in listOf(gkdByApp, lttByApp)) {
                for ((pkg, rules) in source) {
                    if (rules.any { it.category == RuleCategory.SPLASH && it.actionKind != ActionKind.NONE }) add(pkg)
                }
            }
        }
        dedicatedTeenApps = buildSet {
            for (source in listOf(gkdByApp, lttByApp)) {
                for ((pkg, rules) in source) {
                    if (rules.any { SkipType.normalize(it.skipType) == SkipType.TEEN.key &&
                            it.actionKind != ActionKind.NONE }) add(pkg)
                }
            }
        }
        loadLocalLayer()
        _activeSubscription.value = subscription
    }

    private fun loadBuiltinFeatures() {
        val raw = readAssetOrFile("rules_features.json5", null)
        nativeSubscriptions.add(li.gkd.app.subscription.RawSubscriptionParser.parse(raw, preservePositions = true))
        for ((pkg, builtin) in BuiltinFeatureRules.load(raw)) {
            val list = gkdByApp.getOrPut(pkg) { mutableListOf() }
            val ids = builtin.mapTo(HashSet()) { it.id }
            list.removeAll { it.id in ids }
            list.addAll(0, builtin)
        }
    }

    /** 优先读本地更新的文件, 否则读 assets */
    private fun readAssetOrFile(asset: String, local: File?): String {
        if (local != null && local.exists()) {
            try {
                return local.readText()
            } catch (_: Exception) {}
        }
        return try {
            context.assets.open(asset).bufferedReader().use { it.readText() }
        } catch (_: Exception) { "" }
    }

    /** 重新加载规则 (规则库更新后调用) */
    @Synchronized
    fun reload() {
        loaded = false
        loadBlocking()
        typeIndex = null
    }

    private fun parseGkdText(
        text: String,
        byApp: HashMap<String, MutableList<Rule>>,
        global: MutableList<Rule>,
        label: String,
        takeVersion: Boolean = true,
        defaultSource: RuleSource = RuleSource.GKD,
        prepend: Boolean = false,
        skipDuplicateSelectors: Set<String>? = null
    ) {
        if (text.isBlank()) return
        val tJson = System.currentTimeMillis()
        val root = try { JSONObject(text) } catch (_: Exception) { return }
        val tParsed = System.currentTimeMillis()
        // 只有 GKD 主规则库能定订阅版本号。品牌特调 rules_brand.json 头部也有 "v":1，
        // 但那是它自己的格式版本；2026-11-15 实测它把 native 读到的 634 覆盖成 1，
        // 规则页因此显示 "v1"。附加规则一律不许改这个字段。
        if (takeVersion) gkdVersion = root.optInt("v", gkdVersion)
        var total = 0
        var invalid = 0
        var replaced = 0
        val failSamples = ArrayList<String>()
        fun add(pkg: String?, rule: Rule) {
            total++
            // 专属位置规则没有选择器 (只有相对坐标 / dp 边距)，compiled == null 是设计使然
            if (rule.compiled == null && rule.coordPoint == null && rule.edge == null) {
                invalid++
                if (failSamples.size < 12) failSamples.add(rule.matchSelector)
            }
            val list = if (pkg == null) global else byApp.getOrPut(pkg) { mutableListOf() }
            /*
             * 同 id **后加载的覆盖先加载的**。
             *
             * 加载顺序是「基线 → 品牌 → 本机」，本机在最后 ——
             * 所以用户在本机调好的规则压得住订阅里同名的那条，
             * 订阅更新也永远盖不掉本机的东西。
             */
            /*
             * 与已有规则**选择器相同**的，跳过（2026-11-17）。
             *
             * 「开屏自动固化」会把内置规则再录一遍成本机规则（id 不同、选择器相同），
             * 两条同时进候选 → 同屏可能匹配两次 → 连点。
             *
             * 保留**已有的那条**（订阅/品牌层）：它带正确的 activityIds、落点与实测备注；
             * 本机那条往往是自动固化时录下来的，activityIds 会记成当时正在看的那个窗口
             * （实测：京东的规则记成了微博的 Activity、B站记成了 WorkBuddy 的 Activity）。
             */
            if (skipDuplicateSelectors != null && pkg != null) {
                val key = "$pkg|${rule.matchSelector}"
                if (skipDuplicateSelectors.contains(key)) {
                    RunLog.i("GKD[$label] 跳过与内置重复的规则 ${rule.id.take(40)}")
                    return
                }
            }
            val idx = list.indexOfFirst { it.id == rule.id }
            if (idx >= 0) {
                replaced++
                list[idx] = rule
            } else if (prepend) {
                /*
                 * 品牌特调排在订阅规则**前面**。
                 *
                 * 品牌规则是人工精调过的、知道按钮到底在哪个位置；订阅规则只知道
                 * 「某个可点的小方块」。两者都命中时，先试更准的那条。
                 * （顺序错了就会先点到错的位置 —— 搜书大师那一下震动就是这么来的。）
                 */
                list.add(0, rule)
            } else {
                list.add(rule)
            }
            if (pkg == null) {
                // 全局规则要能被引擎认出来 (组级约束 / 目标校验都靠它)
                rule.isGlobal = true
            }
        }
        val apps = root.optJSONObject("apps")
        apps?.keys()?.forEach { pkg ->
            val arr = apps.getJSONArray(pkg)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val rule = GkdRuleFormat.fromCustom(o, defaultSource)
                rule.pkg = pkg
                add(pkg, rule)
            }
        }
        root.optJSONArray("global")?.let { arr ->
            for (i in 0 until arr.length()) {
                add(null, GkdRuleFormat.fromCustom(arr.getJSONObject(i), defaultSource))
            }
        }
        RunLog.i("GKD[$label] total=$total invalid=$invalid replaced=$replaced " +
                "json=${tParsed - tJson}ms rules=${System.currentTimeMillis() - tParsed}ms"
        )
        for (s in failSamples) RunLog.i("FAIL: $s")
    }

    /** 冷热路径均读取品牌禁用清单与身份，防止下载组替换掉同名品牌特调。 */
    private fun loadBrandMetadata() {
        disabledIds.clear()
        brandIds.clear()
        try {
            val loaded = GkdRuleDocument.load(GkdRuleDocument.parse(readAssetOrFile("rules_brand.json", null)), RuleSource.GKD)
            nativeBrand = loaded
            val root = JSONObject(loaded.document.toString()).optJSONObject("_sheepskip") ?: JSONObject()
            root.optJSONArray("disabledRuleIds")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let { disabledIds.add(it) }
                }
            }
            for ((pkg, models) in loaded.models.groupBy { it.pkg }) {
                brandIds[pkg] = models.mapTo(hashSetOf()) { it.id }
                val target = if (pkg.isEmpty()) gkdGlobal else gkdByApp.getOrPut(pkg) { mutableListOf() }
                target.removeAll { it.id in brandIds.getValue(pkg) }
                target.addAll(0, models)
            }
        } catch (e: Exception) {
            throw IllegalStateException("内置补充规则无效，不退回旧格式", e)
        }
    }

    /**
     * 剔除品牌库声明要禁用的订阅规则。
     *
     * 在所有源都加载完之后统一做：品牌清单里写的 id，一律不留在候选里。
     */
    /**
     * 某条规则是否对某个应用被禁用。
     *
     * `disabledRuleIds` 的写法（品牌库头部）：
     *  - `规则id`      —— 全局禁用这一条
     *  - `规则id*`     —— 全局禁用这一「组规则」的所有选择器
     *  - `包名|规则id` —— 只对该应用禁用这一条
     *  - `包名|规则id*`—— 只对该应用禁用这一「组规则」的所有选择器
     *
     * ## 为什么需要通配
     *
     * GKD 的一条规则若带 `anyMatches` 数组，会被拆成**多条独立规则**
     * （`gkd:global:0:1:0` / `gkd:global:0:1:1` / …），**它们指向同一个节点**。
     * 只禁其中一个，其余照样会点上去 —— 实测搜书大师就是被 `gkd:global:0:1:1`
     * 顶着又点了一次左下角那个「立即查看」。
     *
     * 全局规则对所有应用共享同一批 Rule 对象，**不能物理剔除**；
     * 按应用的禁用只能在**候选收集**时逐应用判定。
     */
    /**
     * 用户手动禁用的规则（2026-11-20）。
     *
     * 由 [SkipService] 在 buildEngine 时注入 `{ pkg, ruleId -> settings.isRuleDisabled(...) }`。
     * 放在这里而不是直接读 Settings，是因为引擎层不持有 Context/设置对象 ——
     * 引擎要能在纯 JVM 测试里跑。
     */
    @Volatile
    var userDisabled: ((String, String) -> Boolean)? = null

    fun isDisabledFor(pkg: String, rule: Rule): Boolean =
        isDisabledFor(pkg, rule.id) || rule.legacyDisableId?.let { isDisabledFor(pkg, it) } == true

    private fun isDisabledFor(pkg: String, ruleId: String): Boolean =
        userDisabled?.invoke(pkg, ruleId) == true || matchesBrandDisabledId(disabledIds, pkg, ruleId)

    private fun applyDisabledRuleIds() {
        if (disabledIds.isEmpty()) return
        var removed = 0
        for ((pkg, list) in gkdByApp) {
            val before = list.size
            list.removeAll { isBrandDisabled(disabledIds, pkg, it) }
            removed += before - list.size
        }
        val before = gkdGlobal.size
        gkdGlobal.removeAll { isBrandDisabled(disabledIds, null, it) }
        removed += before - gkdGlobal.size
        if (removed > 0) {
            RunLog.i("GKD disabled ${disabledIds.size} 条订阅规则, 实际剔除 $removed 条")
        }
    }

    private fun readLocalRules(): String = com.sheepskip.app.data.Store(context).nativeRulesText()

    /**
     * 只重载**本机增量层**（用户改了自己的规则时用）。
     *
     * 不用重解析 4000 条订阅 —— 那要 170ms，而本机层只有几十条。
     */
    @Synchronized
    fun reloadLocal() = loadLocalLayer()

    /** 读本机增量层（用户在自己手机上调好的规则）。 */
    /**
     * 订阅层加载（2026-11-22 从 loadBlocking 抽出）。
     *
     * 全量解析路径与缓存命中路径都要走：缓存只存「随版本走」的 assets 基线 +
     * 品牌，订阅文件不在 RuleCache 签名里（用户可随时换链接更新，不能靠
     * APK 签名失效），命中后仍要单独检查下载订阅。
     *
     * 同 ID 的下载版本必须高于内置。允许叠加时，同 (appId, groupName) 的组用下载组替换，
     * 下载里没有的组保留基线。
     */
    private fun loadSubscriptionLayer(): SubscriptionClient.Identity? {
        try {
            val file = SubscriptionClient.subFile(context)
            if (!file.isFile) return null
            val sub = GkdNativeLoader.load(file.readText())
            if (sub.ruleCount <= 0) return null
            val id = SubscriptionClient.Identity(sub.subscriptionId, sub.version)
            val bundled = SubscriptionClient.bundledIdentity(context)?.takeIf { it.version == gkdVersion }
            if (!SubscriptionClient.canOverrideBundled(id, bundled)) {
                RunLog.i("SUBLAYER skip id=${id.id} v${id.version}; using built-in v$gkdVersion")
                return null
            }
            nativeSubscriptions.add(sub.subscription)
            var replacedGroups = 0
            for ((pkg, list) in sub.byApp) {
                replacedGroups += mergeSubscriptionRules(
                    gkdByApp.getOrPut(pkg) { mutableListOf() }, list, brandIds[pkg].orEmpty()
                )
            }
            replacedGroups += mergeSubscriptionRules(gkdGlobal, sub.global, brandIds[""].orEmpty())
            RunLog.i(
                "SUBLAYER loaded id=${id.id} v${id.version} rules=${sub.ruleCount} " +
                    "apps=${sub.appCount} global=${sub.global.size} 替换组=$replacedGroups"
            )
            return id
        } catch (e: Exception) {
            RunLog.i("SUBLAYER parse failed: ${e.message}")
            return null
        }
    }

    private fun loadLocalLayer() {
        val next = try {
            GkdRuleDocument.load(GkdRuleDocument.parse(readLocalRules()))
        } catch (e: Exception) {
            localRulesError = e.message ?: "本地规则读取失败"
            RunLog.w("LOCAL_RULES retained last valid snapshot: $localRulesError", e)
            return
        }
        localByApp.clear()
        localGlobal.clear()
        for (model in next.models) {
            if (model.pkg.isEmpty()) localGlobal.add(model)
            else localByApp.getOrPut(model.pkg) { mutableListOf() }.add(model)
        }
        nativeLocal = next
        localRulesError = null
    }

    /** 本机增量里的「录化学到的」规则。 */
    fun localLearned(): List<Rule> =
        localByApp.values.flatten().filter { it.source == RuleSource.LEARNED }

    /** 本机增量里的「手工建的」规则。 */
    fun localUser(): List<Rule> =
        localByApp.values.flatten().filter { it.source == RuleSource.USER }

    /** 某应用生效的全部规则 ( learned/user 由外部注入 ) */
    fun rulesFor(pkg: String, extraLearned: List<Rule>, extraUser: List<Rule>): List<Rule> {
        val out = ArrayList<Rule>(64)
        for (r in extraLearned) if (r.pkg == pkg) out.add(r)
        for (r in extraUser) if (r.pkg == pkg) out.add(r)
        gkdByApp[pkg]?.let { out.addAll(it) }
        lttByApp[pkg]?.let { out.addAll(it) }
        return out
    }

    fun globalRules(extraLearned: List<Rule>, extraUser: List<Rule>): List<Rule> {
        val out = ArrayList<Rule>(extraLearned.size + extraUser.size + gkdGlobal.size + lttGlobal.size)
        for (r in extraLearned) if (r.pkg.isEmpty()) out.add(r)
        for (r in extraUser) if (r.pkg.isEmpty()) out.add(r)
        out.addAll(gkdGlobal)
        out.addAll(lttGlobal)
        return out
    }

    /** 生效规则总数 (按当前分类开关) */
    fun effectiveCount(
        splash: Boolean, popup: Boolean, inapp: Boolean, ltt: Boolean,
        extraLearned: List<Rule>, extraUser: List<Rule>
    ): Int {
        var n = 0
        fun count(rules: List<Rule>) {
            for (r in rules) {
                if (!r.valid) continue
                n += when (r.source) {
                    RuleSource.GKD -> when (r.category) {
                        RuleCategory.SPLASH -> if (splash) 1 else 0
                        RuleCategory.POPUP -> if (popup) 1 else 0
                        RuleCategory.INAPP -> if (inapp) 1 else 0
                    }
                    RuleSource.LTT -> if (ltt) 1 else 0
                    else -> 1
                }
            }
        }
        for (v in gkdByApp.values) count(v)
        count(gkdGlobal)
        for (v in lttByApp.values) count(v)
        count(lttGlobal)
        count(extraLearned)
        count(extraUser)
        return n
    }

    /** 覆盖规则的应用数 (GKD + LTT + learned + user) */
    fun coveredApps(extraLearned: List<Rule>, extraUser: List<Rule>): Int {
        val set = HashSet<String>()
        set.addAll(gkdByApp.keys)
        set.addAll(lttByApp.keys)
        for (r in extraLearned) if (r.pkg.isNotEmpty()) set.add(r.pkg)
        for (r in extraUser) if (r.pkg.isNotEmpty()) set.add(r.pkg)
        return set.size
    }

    @Volatile
    private var typeIndex: Map<String, List<Triple<String, RuleCategory, RuleSource>>>? = null

    /**
     * 某应用"当前生效规则"的类型分布 (类型 -> 条数)。
     * 只统计分类开关已开启的规则, 与实际可跳过的内容一致。
     *
     * `extraLearned` / `extraUser` 是自学习与自定义规则 —— 必须算进来:
     * 「开屏自动固化」写的就是自定义规则, 不算的话详情页会一直显示「暂无」,
     * 用户也就永远没法把它关掉。
     */
    fun typesFor(
        pkg: String,
        splash: Boolean = true,
        popup: Boolean = true,
        inapp: Boolean = false,
        ltt: Boolean = true,
        extraLearned: List<Rule> = emptyList(),
        extraUser: List<Rule> = emptyList()
    ): Map<String, Int> {
        val out = HashMap<String, Int>(6)
        fun add(type: String, cat: RuleCategory, src: RuleSource) {
            if (type.isEmpty()) return
            val on = when (src) {
                RuleSource.LTT -> ltt
                // 自定义/自学习规则是用户自己的东西, 不受「规则库分类开关」影响
                RuleSource.LEARNED, RuleSource.USER -> true
                // 文字兜底不进规则库索引，这里只为语法完备
                RuleSource.TEXT -> true
                RuleSource.GKD -> when (cat) {
                    RuleCategory.SPLASH -> splash
                    RuleCategory.POPUP -> popup
                    RuleCategory.INAPP -> inapp
                }
            }
            if (!on) return
            out[type] = (out[type] ?: 0) + 1
        }
        val idx = typeIndex ?: buildTypeIndex().also { typeIndex = it }
        idx[pkg]?.forEach { (type, cat, src) -> add(type, cat, src) }
        for (r in extraLearned) if (r.pkg == pkg) add(r.skipType, r.category, RuleSource.LEARNED)
        for (r in extraUser) if (r.pkg == pkg) add(r.skipType, r.category, RuleSource.USER)
        return out
    }

    /** 这个应用在规则库里到底有没有任何规则 (不看分类开关, 也不看类型开关) */
    fun hasAnyRule(pkg: String, extraLearned: List<Rule>, extraUser: List<Rule>): Boolean {
        if (!gkdByApp[pkg].isNullOrEmpty() || !lttByApp[pkg].isNullOrEmpty()) return true
        for (r in extraLearned) if (r.pkg == pkg) return true
        for (r in extraUser) if (r.pkg == pkg) return true
        return false
    }


    private fun buildTypeIndex(): Map<String, List<Triple<String, RuleCategory, RuleSource>>> {
        val out = HashMap<String, MutableList<Triple<String, RuleCategory, RuleSource>>>()
        fun add(pkg: String, r: Rule) {
            if (r.skipType.isEmpty()) return
            out.getOrPut(pkg) { ArrayList() }.add(Triple(r.skipType, r.category, r.source))
        }
        for ((pkg, rules) in gkdByApp) for (r in rules) add(pkg, r)
        for ((pkg, rules) in lttByApp) for (r in rules) add(pkg, r)
        return out
    }

    data class RuleStats(
        val gkdSplash: Int, val gkdPopup: Int, val gkdInapp: Int,
        val gkdApps: Int, val lttRules: Int, val lttApps: Int,
        val lttNotify: Int,
        val groupCounts: List<Pair<String, Int>>
    )

    /** 分类统计 (供 UI 展示) */
    fun stats(): RuleStats {
        var splash = 0; var popup = 0; var inapp = 0
        val groups = HashMap<String, Int>()
        for (v in gkdByApp.values) for (r in v) {
            if (!r.valid) continue
            when (r.category) {
                RuleCategory.SPLASH -> splash++
                RuleCategory.POPUP -> popup++
                RuleCategory.INAPP -> inapp++
            }
            if (r.groupName.isNotEmpty()) groups[r.groupName] = (groups[r.groupName] ?: 0) + 1
        }
        var ltt = 0; var lttNotify = 0
        for (v in lttByApp.values) for (r in v) {
            if (!r.valid) continue
            ltt++
            if (r.matchSelector.contains("通知") || r.matchSelector.contains("接收") ||
                r.matchSelector.contains("权限") || r.matchSelector.contains("推送")
            ) lttNotify++
        }
        return RuleStats(
            splash, popup, inapp, gkdByApp.size, ltt, lttByApp.size, lttNotify,
            groups.entries.sortedByDescending { it.value }.take(8).map { it.key to it.value }
        )
    }

    companion object {
        internal fun mergeSubscriptionRules(
            baseline: MutableList<Rule>, downloaded: List<Rule>, brandRuleIds: Set<String>,
        ): Int {
            val groups = downloaded.mapNotNullTo(HashSet()) { it.groupName.takeIf(String::isNotEmpty) }
            val replaced = baseline.asSequence()
                .filter { it.id !in brandRuleIds && it.groupName in groups }
                .map { it.groupName }.toSet().size
            baseline.removeAll { it.id !in brandRuleIds && it.groupName in groups }
            baseline.addAll(downloaded.filterNot { it.id in brandRuleIds })
            return replaced
        }

        internal fun isBrandDisabled(disabled: Set<String>, pkg: String?, rule: Rule): Boolean =
            matchesBrandDisabledId(disabled, pkg, rule.id) ||
                rule.legacyDisableId?.let { matchesBrandDisabledId(disabled, pkg, it) } == true

        private fun matchesBrandDisabledId(disabled: Set<String>, pkg: String?, id: String): Boolean =
            disabled.any { entry ->
                val scope = entry.substringBefore('|', "")
                val pattern = entry.substringAfter('|')
                ('|' !in entry || scope == pkg) &&
                    (pattern == id || pattern.endsWith('*') && id.startsWith(pattern.dropLast(1)))
            }

        /**
         * 订阅 categories[].enable 折算的「类型 key -> 默认开关」（F-114）。
         * 实例加载（缓存命中 / 全量解析）时写入；Settings（data 层）无本类实例，
         * 经类名访问。规则库未加载时为空表 = 全部返回 null = 回退硬编码默认。
         */
        @Volatile
        private var categoryDefaults: Map<String, Boolean> = emptyMap()

        /** 订阅对某类型的默认开关标注；null = 订阅未标注（品牌/本机层/未识别） */
        fun subscribedTypeDefault(type: String): Boolean? =
            categoryDefaults[SkipType.normalize(type)]
    }
}
