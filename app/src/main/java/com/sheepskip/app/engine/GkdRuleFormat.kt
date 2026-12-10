package com.sheepskip.app.engine

import org.json.JSONArray
import org.json.JSONObject

/**
 * 历史牛跳跳短格式兼容适配器（不是 GKD 官方自定义规则格式）。
 * 新本地存储和导入统一由 GkdRuleDocument + 原生 RawSubscriptionParser 处理。
 * 以下长篇说明保留为历史实现记录，不作为新执行链规范。
 *
 * 旧实现说明（2026-11-17）：
 *
 * ## 为什么要统一
 *
 * GKD 有两套 JSON 形态，字段名不同但语义相同：
 *
 * | 语义 | 订阅包（gkd.json5） | 自定义规则（`{apps:{pkg:[…]}}`） |
 * |---|---|---|
 * | 规则 id | `id`（拼出来的） | `i` |
 * | 分类 | 组上的 `category` | `c` |
 * | 匹配器 | `matches`（数组） | `m`（字符串） |
 * | 生效页面 | `activityIds` | `a` |
 * | 单条动作上限 | `actionMaximum` | `n` |
 * | 匹配窗口 | `matchTime` | `t` |
 * | 动作冷却 | `actionCd` | `cd` |
 * | 动作延迟 | `actionDelay` | `d` |
 * | 上下文前置键 | `preKeys` | `p` |
 * | 组内 key | `key` | `k` |
 * | 排除选择器 | `excludeMatches` | `x` |
 * | 落点 | `position` | `pos` |
 * | 重置时机 | `resetMatch` | `resetMatch` |
 *
 * 以前牛跳跳这两套各写一份字段映射（`RuleRepository.gkdRule` 与 `GkdNativeLoader`），
 * 加一个字段要改两处、漏一处就静默失效；而且**本机规则、品牌特调、订阅**各走各的
 * 加载路径，用户在本机调好的规则根本没进过匹配链路。
 *
 * 现在统一到这里：
 *  - [fromCustom] —— 短名格式。**品牌特调、本机增量、以后联网来的订阅增量都用它**。
 *  - [fromSubscription] —— 长名格式（只有内置订阅包走），内部转成同一批 Rule 字段。
 *
 * 两套格式只是**别名不同**，字段语义与动作映射各只有一份。
 *
 * ## 合并时的优先级
 *
 * 调用方按「基线 → 品牌 → 本机增量」的顺序加载，同 id **后者覆盖前者**：
 * 订阅更新不会盖掉用户在本机调好的规则（本机层最后加载且优先）。
 */
object GkdRuleFormat {

    // ---------- 短名格式：自定义规则 / 品牌特调 / 本机增量 ----------

    /**
     * 解析一条短名格式的 GKD 规则。
     *
     * `m` 支持两种写法：
     *  - 字符串 → 单个选择器
     *  - 数组 → GKD 官方 `matches` 语义：**全部命中才动作，点最后一个**，
     *    前面几段只作上下文证据（`contextSelectors`）
     */
    fun fromCustom(o: JSONObject, defaultSource: RuleSource = RuleSource.GKD): Rule {
        val sel = parseSelectors(o.opt("m"))
        val position = o.optJSONObject("pos")?.let { p ->
            RulePosition(
                left = p.optString("left").ifEmpty { null },
                top = p.optString("top").ifEmpty { null },
                right = p.optString("right").ifEmpty { null },
                bottom = p.optString("bottom").ifEmpty { null }
            )
        }?.takeIf { it.left != null || it.top != null || it.right != null || it.bottom != null }

        // 专属位置规则: "ak":"coord" + "pt":[fx,fy]，没有选择器，只有落点
        val pt = o.optJSONArray("pt")?.let { a ->
            if (a.length() < 2) null else {
                val fx = a.optDouble(0, Double.NaN).toFloat()
                val fy = a.optDouble(1, Double.NaN).toFloat()
                if (fx in 0f..1f && fy in 0f..1f) fx to fy else null
            }
        }
        // 多机型坐标：锚点 + dp 边距（优先于 pt 比例）
        val edge = o.optString("edge").ifEmpty { null }
        val dxDp = if (o.has("dx")) o.optDouble("dx").toFloat() else null
        val dyDp = if (o.has("dy")) o.optDouble("dy").toFloat() else null

        val rule = Rule(
            id = o.optString("i").ifEmpty { o.optString("id") },
            /*
             * 来源：GKD 自定义规则格式本身没有这个字段（都是用户自己的东西）。
             * 牛跳跳用它区分「录化学到的」与「手工建的」，靠 id 前缀兜底，
             * 旧格式里显式存过 `src` 就优先用它。
             */
            source = o.optString("src").takeIf { it.isNotEmpty() }?.let {
                runCatching { RuleSource.valueOf(it) }.getOrNull()
            } ?: defaultSource,
            category = mapCategory(o.optString("c", "popup")),
            matchSelector = sel.first,
            contextSelectors = sel.second,
            coordPoint = pt,
            edge = edge,
            dxDp = dxDp,
            dyDp = dyDp,
            groupName = o.optString("g", ""),
            skipType = SkipType.normalize(o.optString("ty", "")),
            excludeSelector = o.optString("x").ifEmpty { null },
            activityIds = o.optJSONArray("a")?.let { a -> List(a.length()) { a.getString(it) } }
                ?: o.optJSONArray("activityIds")?.let { a -> List(a.length()) { a.getString(it) } },
            preKeys = o.optJSONArray("p")?.let { a -> List(a.length()) { a.getInt(it) } } ?: emptyList(),
            key = if (o.has("k")) o.getInt("k") else null,
            matchTimeMs = o.optLong("t", 0),
            actionMax = o.optInt("n", 0),
            groupMax = o.optInt("gn", 0),
            position = position,
            disableIfAppGroupMatch = o.optString("dgm", ""),
            actionDelayMs = o.optLong("d", 0),
            actionCdS = o.optInt("cd", 0),
            nativeActionCdMs = if (o.has("cd")) o.optLong("cd") * 1000L else null,
            nativeActionMaximum = if (o.has("n")) o.optInt("n") else null,
            actionMaximumKey = if (o.has("nkey")) o.getInt("nkey") else null,
            actionCdKey = if (o.has("cdkey")) o.getInt("cdkey") else null,
            priorityTimeMs = o.optLong("pt", 0),
            forcedTimeMs = o.optLong("ft", 0),
            fastQuery = o.optBoolean("fq", false),
            resetMatch = o.optString("resetMatch", "activity"),
            disabledApps = o.optJSONArray("dis")?.let { a ->
                HashSet(List(a.length()) { a.getString(it) })
            } ?: emptySet(),
            actionKind = mapAction(o.optString("ak", "click")),
            /*
             * 牛跳跳特有的扩展字段（GKD 官方格式没有，读到就用、读不到就忽略，
             * 不影响这份文件同时也是一份合法的 GKD 自定义规则）。
             */
            actionSelector = o.optString("asel").ifEmpty { null },
            gestureBounds = o.optJSONArray("gb")?.let { b ->
                if (b.length() < 4) null else IntArray(4) { b.getInt(it) }
            },
            clickTimes = o.optInt("times", 1),
            forceClick = o.optBoolean("force", false),
            appName = o.optString("appName", ""),
            note = o.optString("note").ifEmpty { o.optString("n2") }
        )
        /*
         * 必须编译选择器 —— 引擎匹配时读的是 compiled，不编译的话这条规则永远不命中。
         *
         * 这一步原来在 RuleRepository.gkdRule 的末尾，搬迁时漏掉过一次：
         * 结果是「规则加载了、候选里有、就是永远不匹配」，日志里表现为
         * `invalid=36`（全部无效）。2026-11-17 靠这行日志发现。
         */
        rule.compile()
        /*
         * `none` / 未知动作：只做匹配、不动手。标成无效让它彻底不进匹配链路，
         * 免得白耗一次树遍历，也避免触发反馈与去重状态。
         */
        if (rule.actionKind == ActionKind.NONE) rule.valid = false
        return rule
    }

    /**
     * 解析选择器：返回「点击目标 + 上下文前置」。
     *
     * 官方语义（gkd.li/api/interfaces/RawRuleProps）：所有选择器都能匹配上节点时，
     * 才点击最后一个选择器的目标节点；前面这些段只是上下文证据，不产生点击。
     */
    fun parseSelectors(v: Any?): Pair<String, List<String>> {
        val list = strList(v)
        if (list.isEmpty()) return "" to emptyList()
        if (list.size == 1) return list[0] to emptyList()
        return list.last() to list.dropLast(1)
    }

    // ---------- 长名格式：内置订阅包 ----------

    /**
     * 解析一条长名格式的 GKD 规则（订阅包里的 `rules[]` 元素）。
     *
     * 组级字段（`activityIds` / `matchTime` / `actionMaximum` …）由调用方从组上取好
     * 放进 [ctx]，规则自身的字段优先。
     */
    fun fromSubscription(
        o: JSONObject,
        id: String,
        pkg: String?,
        category: RuleCategory,
        groupName: String,
        groupDesc: String,
        skipType: String,
        sel: Pair<String, List<String>>,
        ctx: SubscriptionContext,
        /** GKD 分组 key：详情页按组统计命中状态要用（默认 -1 = 未知） */
        groupKey: Int = -1,
        /** 组级版本门控（规则级会覆盖组级，见下面的 parseVerCode） */
        groupVerCodeMin: Int = Int.MIN_VALUE,
        groupVerCodeMax: Int = Int.MAX_VALUE,
        groupVerName: String = ""
    ): Rule {
        // 规则级 versionCode 优先于组级：订阅里两者都出现过，GKD 语义是「规则级覆盖组级」
        val ownVer = parseVerCode(o.opt("versionCode"))
        val verMin = ownVer?.first ?: groupVerCodeMin
        val verMax = ownVer?.second ?: groupVerCodeMax
        val verName = parseVerName(o.opt("versionName")).ifEmpty { groupVerName }
        val action = o.optString("action", "").ifEmpty { null }
        val sw = parseSwipeArg(o.opt("swipeArg"))
        // matchDelay：规则级优先，回落组级（ctx 里带过来）
        val mDelay = o.optLong("matchDelay", 0L).takeIf { it > 0 } ?: ctx.matchDelay
        val actIds = strList(o.opt("activityIds")).ifEmpty { ctx.activityIds }
        val rule = Rule(
            id = id,
            source = RuleSource.GKD,
            category = category,
            pkg = pkg ?: "",
            matchSelector = sel.first,
            contextSelectors = sel.second,
            groupName = groupName,
            groupDesc = groupDesc,
            groupKey = groupKey,
            verCodeMin = verMin,
            verCodeMax = verMax,
            verNameRegex = verName,
            skipType = skipType,
            anyContextSelectors = if (strList(o.opt("matches")).isNotEmpty()) {
                strList(o.opt("anyMatches"))
            } else emptyList(),
            activityIds = actIds.ifEmpty { null },
            preKeys = intList(o.opt("preKeys")),
            key = o.opt("key")?.let { (it as? Number)?.toInt() },
            matchTimeMs = o.optLong("matchTime", 0).takeIf { it > 0 } ?: ctx.matchTime,
            actionMax = o.optInt("actionMaximum", 0).takeIf { it > 0 } ?: ctx.actionMax,
            actionCdS = o.optInt("actionCd", 0).takeIf { it > 0 } ?: ctx.actionCd,
            actionDelayMs = o.optLong("actionDelay", 0).takeIf { it > 0 } ?: ctx.actionDelay,
            resetMatch = o.optString("resetMatch", "").takeIf { it.isNotEmpty() } ?: ctx.resetMatch,
            actionMaximumKey = nullableInt(o.opt("actionMaximumKey")) ?: ctx.actionMaxKey,
            actionCdKey = nullableInt(o.opt("actionCdKey")) ?: ctx.actionCdKey,
            priorityTimeMs = o.optLong("priorityTime", 0).takeIf { it > 0 } ?: ctx.priorityTime,
            forcedTimeMs = o.optLong("forcedTime", 0).takeIf { it > 0 } ?: ctx.forcedTime,
            fastQuery = o.optBoolean("fastQuery", ctx.fastQuery),
            actionKind = if (sw != null && action == "swipe") ActionKind.SWIPE_ARG
            else mapAction(action),
            swipeStartX = sw?.get(0) ?: "",
            swipeStartY = sw?.get(1) ?: "",
            swipeEndX = sw?.get(2) ?: "",
            swipeEndY = sw?.get(3) ?: "",
            swipeDurationMs = sw?.get(4)?.toLongOrNull() ?: 300L,
            matchDelayMs = mDelay,
            position = parsePosition(o.opt("position")),
            /*
             * 【2026-11-25 修正：组上的 actionMaximum 不是整组预算】
             *
             * 原来这里写 `groupMax = ctx.actionMax`，把组级 `actionMaximum` 当成
             * 「整组在一次启动里最多点几次」。GKD 里它只是**组内每条规则的默认值**
             * （等价于给每条 rule 写一遍 actionMaximum），跨规则共享配额要靠
             * `actionMaximumKey` —— 全局组同时写了 actionMaximum:2 和
             * actionMaximumKey:0，前者是每条规则的默认值，后者才是那 2 次的共享额度。
             *
             * 当成整组预算的后果，豆瓣实测（16:45）：
             *   该组是「点击坐标①②③④」四级链，actionMaximum=2 被当成整组 2 次，
             *   ① 点两下用光预算 → 整组 13 条规则全部 candidates=0，
             *   ②③④ 永远轮不到。而这版开屏真正的「跳过」在 y≈225，
             *   ① 的落点 (width*0.10=144) 在按钮上方 —— 点了当然没反应，
             *   必须靠 ②(width*0.135=194) 才能命中。
             *
             * 置 0 = 不设整组预算，判重仍由每条规则的 actionMax / actionCd /
             * actionMaximumKey 负责（GKD 原生语义）。自有品牌格式的 `gn` 字段
             * 仍然可以显式指定整组预算，不受影响。
             */
            groupMax = 0,
            disableIfAppGroupMatch = o.optString("disableIfAppGroupMatch", "")
                .ifEmpty { null } ?: ctx.disableIfAppGroupMatch,
            disabledApps = ctx.disabledApps,
            excludeActivityIds = strList(o.opt("excludeActivityIds")).ifEmpty { ctx.excludeActivityIds },
            // GKD v1.13.2: either exclusion list vetoes the entire rule on any hit.
            excludeAllMatches = strList(o.opt("excludeMatches")) +
                strList(o.opt("excludeAllMatches")).ifEmpty { ctx.excludeAllMatches },
            appName = "",
            note = groupName
        )
        if (rule.actionKind == ActionKind.NONE) rule.valid = false
        return rule
    }

    /** 订阅包的组级上下文（组上的字段下发给组内每条规则）。 */
    data class SubscriptionContext(
        val activityIds: List<String> = emptyList(),
        val excludeActivityIds: List<String> = emptyList(),
        val excludeAllMatches: List<String> = emptyList(),
        val matchTime: Long = 0,
        val actionMax: Int = 0,
        val actionCd: Int = 0,
        val actionDelay: Long = 0,
        val matchDelay: Long = 0,
        val resetMatch: String = "activity",
        val actionMaxKey: Int? = null,
        val actionCdKey: Int? = null,
        val priorityTime: Long = 0,
        val forcedTime: Long = 0,
        val fastQuery: Boolean = false,
        val disableIfAppGroupMatch: String = "",
        val disabledApps: Set<String> = emptySet()
    )

    // ---------- 共用映射（两套格式各一份别名，语义只有这里一份） ----------

    /** GKD 分类名 → 本地分类。 */
    /**
     * GKD `versionCode: {minimum, maximum, include, exclude}` → (min, max)。
     *
     * 订阅里实测只用到 minimum；maximum 一并支持，include/exclude 是枚举列表，
     * 用 (min,max) 表达不了，这里按「include 视为单值集合」退化为 min=max? 不行——
     * 保守做法：有 include 时取其中最小/最大做区间（宁可多放行，也不误封）。
     */
    fun parseVerCode(v: Any?): Pair<Int, Int>? {
        val o = v as? org.json.JSONObject ?: return null
        val inc = o.optJSONArray("include")
        if (inc != null && inc.length() > 0) {
            var lo = Int.MAX_VALUE; var hi = Int.MIN_VALUE
            for (i in 0 until inc.length()) {
                val n = inc.optInt(i, Int.MIN_VALUE)
                if (n != Int.MIN_VALUE) { if (n < lo) lo = n; if (n > hi) hi = n }
            }
            if (lo != Int.MAX_VALUE) return lo to hi
        }
        val hasMin = o.has("minimum")
        val hasMax = o.has("maximum")
        if (!hasMin && !hasMax) return null
        val min = if (hasMin) o.optInt("minimum", Int.MIN_VALUE) else Int.MIN_VALUE
        val max = if (hasMax) o.optInt("maximum", Int.MAX_VALUE) else Int.MAX_VALUE
        return min to max
    }

    /** GKD `versionName: {pattern: "..."}` → 正则字符串（空 = 不限） */
    fun parseVerName(v: Any?): String {
        val o = v as? org.json.JSONObject ?: return ""
        val p = o.optString("pattern", "")
        return p.trim()
    }

    /**
     * GKD `swipeArg` → (startX, startY, endX, endY, duration)。
     *
     * 实测格式两种：`{x,y}` 与 `{left,top}`；坐标都是算式字符串
     * （`width * 0.15`、`screenWidth/2`），求值放到执行时做。
     */
    fun parseSwipeArg(v: Any?): Array<String>? {
        val o = v as? org.json.JSONObject ?: return null
        val st = o.optJSONObject("start") ?: return null
        val en = o.optJSONObject("end") ?: st
        fun px(p: org.json.JSONObject): String =
            p.optString("x", "").ifEmpty { p.optString("left", "") }
        fun py(p: org.json.JSONObject): String =
            p.optString("y", "").ifEmpty { p.optString("top", "") }
        val sx = px(st); val sy = py(st)
        val ex = px(en).ifEmpty { sx }; val ey = py(en).ifEmpty { sy }
        if (sx.isEmpty() || sy.isEmpty()) return null
        val dur = o.optLong("duration", 300L).coerceIn(50L, 2000L)
        return arrayOf(sx, sy, ex, ey, dur.toString())
    }

    fun mapCategory(s: String): RuleCategory = when (s) {
        "splash" -> RuleCategory.SPLASH
        "inapp" -> RuleCategory.INAPP
        else -> RuleCategory.POPUP
    }

    /** GKD 动作名 → 本地动作。未知一律 NONE（不执行），绝不退化成点击。 */
    fun mapAction(a: String?): ActionKind = when (a) {
        null, "click" -> ActionKind.CLICK
        "clickCenter", "longClickCenter" -> ActionKind.CLICK_CENTER
        "back" -> ActionKind.BACK
        "longClick" -> ActionKind.LONG_CLICK
        "swipe", "swipeLeft" -> ActionKind.SWIPE_LEFT
        // 专属位置规则：按记住的相对坐标点一下
        "coord" -> ActionKind.GESTURE
        else -> ActionKind.NONE
    }

    fun parsePosition(v: Any?): RulePosition? {
        val o = v as? JSONObject ?: return null
        val p = RulePosition(
            left = o.optString("left").ifEmpty { null },
            top = o.optString("top").ifEmpty { null },
            right = o.optString("right").ifEmpty { null },
            bottom = o.optString("bottom").ifEmpty { null }
        )
        return if (p.left == null && p.top == null && p.right == null && p.bottom == null) null else p
    }

    fun strList(v: Any?): List<String> = when (v) {
        null -> emptyList()
        is String -> if (v.isBlank()) emptyList() else listOf(v)
        is JSONArray -> (0 until v.length()).mapNotNull { i ->
            v.opt(i)?.let { x -> (x as? String)?.takeIf { it.isNotBlank() } }
        }
        else -> emptyList()
    }

    fun intList(v: Any?): List<Int> = when (v) {
        null -> emptyList()
        is JSONArray -> (0 until v.length()).mapNotNull { i -> v.opt(i)?.let { (it as? Number)?.toInt() } }
        is String -> v.split(",").mapNotNull { it.trim().toIntOrNull() }
        else -> emptyList()
    }

    fun nullableInt(v: Any?): Int? = (v as? Number)?.toInt()
}
