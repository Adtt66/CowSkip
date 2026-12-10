package com.sheepskip.app.engine

internal object NetdiskSplashTarget {
    const val PACKAGE = "com.baidu.netdisk"
    const val VIEW_ID = "$PACKAGE:id/vilon_close_text"

    fun isMainPage(activityPackage: String?, activity: String?): Boolean =
        activityPackage == PACKAGE && activity?.startsWith("$PACKAGE.") == true &&
            (activity.endsWith(".MainActivity") || activity == "$PACKAGE.ui.DefaultMainActivity")

    fun matchesLabel(id: String?, text: String?, description: String?): Boolean =
        id == VIEW_ID && GlobalSplashPolicy.evidence(text, description, null) == GlobalSplashPolicy.Evidence.TEXT

    fun <N> belongsToScope(leaf: N, scope: N, parent: (N) -> N?, safe: (N) -> Boolean): Boolean {
        var node = leaf
        repeat(16) {
            val ancestor = parent(node) ?: return false
            if (ancestor == node || !safe(ancestor)) return false
            if (ancestor == scope) return true
            node = ancestor
        }
        return false
    }
}

/** 已复现误触的开屏宿主只允许稳定、明确的跳过叶节点，不回退触摸或祖先。 */
internal object SplashNodeClickPolicy {
    // 2026-12-10：用户撤销天猫、迅雷及彩云的额外误触限制，全部走原生动作。
    // 保留旧验证源码用于历史对照，不再对任何应用启用。
    private val packages = emptySet<String>()
    fun applies(pkg: String, category: RuleCategory): Boolean = pkg in packages && category == RuleCategory.SPLASH

    data class Target(val pkg: String?, val windowId: Int, val id: String?, val bounds: GlobalSplashPolicy.Box,
        val text: String?, val desc: String?, val childCount: Int, val visible: Boolean,
        val enabled: Boolean, val clickable: Boolean, val editable: Boolean, val scrollable: Boolean,
        val supportsClick: Boolean)

    fun accepts(before: Target, fresh: Target, pkg: String, windowId: Int, screenWidth: Int, screenHeight: Int): Boolean =
        fresh.pkg == pkg && fresh.windowId == windowId && windowId >= 0 && before.pkg == pkg &&
            before.windowId == windowId && before.id == fresh.id && before.bounds == fresh.bounds &&
            screenWidth > 0 && screenHeight > 0 && fresh.bounds.area > 0 &&
            GlobalSplashPolicy.Box(0, 0, screenWidth, screenHeight).contains(fresh.bounds) &&
            fresh.bounds.area <= screenWidth.toLong() * screenHeight / 20 && fresh.childCount == 0 &&
            fresh.visible && fresh.enabled && fresh.clickable && !fresh.editable && !fresh.scrollable &&
            fresh.supportsClick && XunleiSplashClick.hasSkipLabel(before.text, before.desc) &&
            XunleiSplashClick.hasSkipLabel(fresh.text, fresh.desc)

    /** 天猫自绘跳过文字不可点时，只接受直接父级的纯跳过/倒计时小胶囊。 */
    fun acceptsCapsule(beforeLeaf: Target, freshLeaf: Target, before: Target, fresh: Target,
        beforeChildren: List<Target>, children: List<Target>, pkg: String, windowId: Int,
        screenWidth: Int, screenHeight: Int): Boolean {
        if (pkg != "com.alibaba.ailabs.tg" || freshLeaf.clickable ||
            !accepts(beforeLeaf.copy(clickable = true, supportsClick = true),
                freshLeaf.copy(clickable = true, supportsClick = true), pkg, windowId, screenWidth, screenHeight)) return false
        if (fresh.childCount !in 1..3 || children.size != fresh.childCount || beforeChildren.size != children.size ||
            before.childCount != fresh.childCount || before.id != fresh.id || before.bounds != fresh.bounds ||
            before.pkg != pkg || before.windowId != windowId || fresh.pkg != pkg || fresh.windowId != windowId ||
            !fresh.visible || !fresh.enabled || !fresh.clickable || !fresh.supportsClick || fresh.editable || fresh.scrollable ||
            !GlobalSplashPolicy.Box(0, 0, screenWidth, screenHeight).contains(fresh.bounds) ||
            !fresh.bounds.contains(freshLeaf.bounds) || fresh.bounds.width >= screenWidth / 3 ||
            fresh.bounds.height >= screenHeight / 12 || fresh.bounds.area > screenWidth.toLong() * screenHeight / 40) return false
        if (children.none { it == freshLeaf }) return false
        for ((old, child) in beforeChildren.zip(children)) {
            if (old.pkg != pkg || child.pkg != pkg || old.windowId != windowId || child.windowId != windowId ||
                old.id != child.id || old.bounds != child.bounds || child.childCount != 0 || !child.visible ||
                !child.enabled || child.editable || child.scrollable || !fresh.bounds.contains(child.bounds)) return false
            if ((!XunleiSplashClick.hasSkipLabel(old.text, old.desc) &&
                    !GlobalSplashPolicy.isCountdown(old.text, old.desc)) ||
                (!XunleiSplashClick.hasSkipLabel(child.text, child.desc) &&
                    !GlobalSplashPolicy.isCountdown(child.text, child.desc))) return false
        }
        fun safeLabel(target: Target) = (target.text.isNullOrBlank() && target.desc.isNullOrBlank()) ||
            XunleiSplashClick.hasSkipLabel(target.text, target.desc) ||
            GlobalSplashPolicy.isCountdown(target.text, target.desc)
        return safeLabel(before) && safeLabel(fresh)
    }

    suspend fun perform(action: String?, hasPosition: Boolean, hasSwipe: Boolean,
        refreshAndValidate: suspend () -> Boolean, current: () -> Boolean, click: suspend () -> Boolean): li.gkd.app.model.ActionResult {
        if (action !in listOf(null, "click", "clickNode") || hasPosition || hasSwipe)
            return li.gkd.app.model.ActionResult("clickNode", false)
        if (!refreshAndValidate() || !current()) return li.gkd.app.model.ActionResult("clickNode", false)
        return li.gkd.app.model.ActionResult("clickNode", click())
    }
}

internal object GlobalSplashPolicy {
    const val MAX_READ_NODES = 48
    const val MAX_PROBES = 2
    const val MAX_CUSTOM_LABELS = 30
    const val MAX_CUSTOM_LABEL_LENGTH = 24
    /** 仅展示规则中正向 text/desc 条件，不解释为可脱离结构执行的独立词库。 */
    fun keywordConditions(selectors: List<String>): List<String> {
        val result = linkedSetOf<String>()
        fun property(value: li.gkd.selector.property.PropertyExpression) {
            when (value) {
                is li.gkd.selector.property.ComparisonExpression -> {
                    val name = (value.left as? li.gkd.selector.property.ValueExpression.Identifier)?.name
                    val literal = (value.right as? li.gkd.selector.property.ValueExpression.StringLiteral)?.value
                    if (name in setOf("text", "desc") && literal != null &&
                        value.operator.key in setOf("=", "*=", "^=", "$=", "~="))
                        result.add("$name ${value.operator.key} $literal")
                }
                is li.gkd.selector.property.LogicalExpression -> { property(value.left); property(value.right) }
                is li.gkd.selector.property.NotExpression -> Unit
            }
        }
        fun selector(value: li.gkd.selector.engine.SelectorExpression) {
            when (value) {
                is li.gkd.selector.engine.UnitSelectorExpression ->
                    value.propertySelectors.forEach { it.filters.forEach(::property) }
                is li.gkd.selector.engine.LogicalSelectorExpression -> { selector(value.left); selector(value.right) }
                is li.gkd.selector.engine.NotSelectorExpression -> Unit
            }
        }
        selectors.forEach { raw -> runCatching { selector(li.gkd.selector.syntax.SelectorParser(raw).readSelector()) } }
        return result.toList()
    }

    /** 用户关键词按字面包含匹配，原生选择器转义；不把它当正则或 GKD 表达式执行。 */
    fun customLabelSelector(labels: Set<String>): String? {
        val normalized = labels.mapNotNull(::normalizeCustomLabel).distinct().sorted()
        if (normalized.isEmpty()) return null
        val pattern = "(?isu).*(?:" + normalized.joinToString("|") { Regex.escape(it) } + ").*"
        val literal = kotlinx.serialization.json.JsonPrimitive(pattern).toString()
        return "[childCount=0][visibleToUser=true][width<500 && height<300][text~=$literal || desc~=$literal]"
    }

    enum class Evidence { TEXT, VIEW_ID, UNLABELED }

    // 仅标记已核实的宽分支；广告上下文、SDK结构及应用专属规则不按文字兜底处理。
    internal const val BROAD_TEXT_SELECTOR = """[text*="跳过"][text.length<10][width<500 && height<300][visibleToUser=true]"""
    internal const val BROAD_SKIP_SELECTOR = """[childCount=0][visibleToUser=true][width<500 && height<300][(text.length<10 && (text*="跳过" || text*="跳 过" || text*="跳過" || text~="(?is).*skip.*") && text!*="视频" && text!*="片头" && text!*="片尾") || (vid~="(?is).*skip.*" && vid!~="(?is).*video.*" && vid!~="(?is).*head.*" && vid!~="(?is).*tail.*" && !(text="帮助") && !(text="取消") && !(text*="退出")) || id$="tt_splash_skip_btn" || (desc.length<10 && (desc*="跳过" || desc*="跳過" || desc~="(?is).*skip.*"))]"""

    fun guardsBroadTarget(rule: Rule): Boolean = rule.isUnifiedGlobalSplash &&
        rule.nativeSubscriptionId == 667L && rule.groupKey == 0 && rule.key == 0 &&
        (rule.matchSelector == BROAD_TEXT_SELECTOR || rule.matchSelector == BROAD_SKIP_SELECTOR ||
            rule.id.contains(":label:"))

    private val broadBusinessCopy = listOf("跳过休息", "跳過休息", "跳过复习", "跳過複習", "跳过復習",
        "跳转", "跳轉", "发送", "發送", "片头", "片頭", "片尾", "skip intro", "skip credits")

    /** 纯快照准入，不读窗口、不抓树；负文案也不能被 skip ID 覆盖。 */
    fun broadTargetRejection(rule: Rule, screenWidth: Int, screenHeight: Int, target: Box?,
        text: String?, description: String?, id: String?): String? {
        if (!guardsBroadTarget(rule)) return null
        if (broadBusinessCopy.any { word ->
                text?.contains(word, ignoreCase = true) == true || description?.contains(word, ignoreCase = true) == true
            }) return "business_copy"
        // 同一宽分支中的精确SDK ID仍由原选择器约束，不能把任意含skip的ID都当例外。
        if (id?.substringAfterLast('/') == "tt_splash_skip_btn") return null
        return broadGeometryRejection(screenWidth, screenHeight, target)
    }

    fun broadGeometryRejection(screenWidth: Int, screenHeight: Int, target: Box?): String? {
        if (screenWidth <= 0 || screenHeight <= 0 || target == null || target.area == 0L) return "unknown_bounds"
        if (!Box(0, 0, screenWidth, screenHeight).contains(target)) return "outside_screen"
        if ((target.width < 20 && target.height < 20) || target.width.toLong() * 2 >= screenWidth ||
            target.height >= 325) return "button_size"
        // 用整数比例避免边界浮点舍入；中心坐标保留半像素。
        val cx2 = target.left.toLong() + target.right
        val cy2 = target.top.toLong() + target.bottom
        if (cx2 * 5 >= screenWidth.toLong() * 4 && cx2 * 5 <= screenWidth.toLong() * 6) return "horizontal_center"
        if (cy2 * 5 >= screenHeight.toLong() * 3 && cy2 <= screenHeight.toLong()) return "vertical_center"
        return null
    }

    private const val DISMISS = "(?:跳[过過](?:广告|廣告)?|关闭广告|關閉廣告|skip)"
    private const val COUNTDOWN = "[0-9]{1,2}\\s*(?:s|秒)?"
    private const val SEPARATOR = "\\s*[|｜]?\\s*"
    private val skipLabel = Regex(
        "(?:$DISMISS(?:$SEPARATOR$COUNTDOWN)?|$COUNTDOWN$SEPARATOR$DISMISS)",
        RegexOption.IGNORE_CASE
    )
    private val skipIds = setOf("tt_splash_skip_btn", "tobid_splash_skip_text", "wm_splash_jump_tv",
        "sdm_myoffer_splash_skip", "splash_skip", "splash_skip_btn", "splash_skip_button", "ad_splash_skip")
    private val adLayerIds = setOf("splash_ad", "splash_ad_container", "main_splash_ad", "ad_splash",
        "splash_ads", "tt_splash_ad", "tt_splash_ad_view", "fl_ad_container", "splash_ad_layout")
    private val adBadges = setOf("广告", "廣告", "开屏广告", "開屏廣告", "品牌广告", "品牌廣告", "ad")
    private val protectedLabels = setOf("搜索历史", "热门搜索", "下一步", "开始使用", "完成设置", "隐私政策",
        "用户协议", "选择兴趣", "跳过片头", "跳过片尾", "skip intro", "skip credits")

    fun isAdLayer(id: String?) = id?.substringAfterLast('/')?.lowercase() in adLayerIds
    fun isSpecificAdLayer(id: String?): Boolean = isAdLayer(id) &&
        !id.orEmpty().substringAfterLast('/').equals("fl_ad_container", ignoreCase = true)

    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val height get() = bottom - top
        val area get() = width.coerceAtLeast(0).toLong() * height.coerceAtLeast(0)
        fun contains(other: Box) = other.area > 0 && other.left >= left && other.top >= top &&
            other.right <= right && other.bottom <= bottom
        fun intersects(other: Box) = minOf(right, other.right) > maxOf(left, other.left) &&
            minOf(bottom, other.bottom) > maxOf(top, other.top)
        fun coverage(other: Box): Double = if (area == 0L) 0.0 else {
            val w = minOf(right, other.right) - maxOf(left, other.left)
            val h = minOf(bottom, other.bottom) - maxOf(top, other.top)
            w.coerceAtLeast(0).toLong() * h.coerceAtLeast(0) / area.toDouble()
        }
        fun verticalFraction(other: Box) = (other.top - top + other.height / 2f) / height
        fun isSmallCornerTarget(other: Box): Boolean {
            if (!contains(other) || other.area > area / 20 || other.width > width * 0.5f ||
                other.height > height * 0.2f) return false
            val x = (other.left - left + other.width / 2f) / width
            val y = verticalFraction(other)
            return (x < 0.22f || x > 0.78f) && (y < 0.20f || y > 0.80f)
        }
    }

    fun permitsAdLayer(host: Box, layer: Box, id: String?) = host.intersects(layer) && isAdLayer(id) &&
        (isSpecificAdLayer(id) || host.coverage(layer) >= 0.70)

    fun isAdBadge(text: String?, description: String?) =
        text?.trim()?.lowercase() in adBadges || description?.trim()?.lowercase() in adBadges

    // ID-only buttons do not trigger the legacy setup guard, which requires skip text.
    fun isProtectedLabel(text: String?, description: String?) =
        text?.trim()?.lowercase() in protectedLabels || description?.trim()?.lowercase() in protectedLabels

    fun isDefaultLabel(input: String): Boolean = skipLabel.matches(input.trim())

    fun normalizeCustomLabel(input: String): String? {
        val normalized = input.trim().lowercase()
        return normalized.takeIf {
            it.length in 1..MAX_CUSTOM_LABEL_LENGTH && input.none { char -> char.isISOControl() }
        }
    }

    fun evidence(text: String?, description: String?, id: String?, custom: Set<String> = emptySet()): Evidence? {
        val label = text?.trim().orEmpty()
        val desc = description?.trim().orEmpty()
        fun matches(value: String) = skipLabel.matches(value) || value.lowercase() in custom
        val labelHit = matches(label)
        val descHit = matches(desc)
        if (label.isNotEmpty() && !labelHit && !countdown(label)) return null
        if (desc.isNotEmpty() && !descHit && !countdown(desc)) return null
        return when {
            labelHit || descHit -> Evidence.TEXT
            id?.substringAfterLast('/')?.lowercase() in skipIds -> Evidence.VIEW_ID
            label.isEmpty() && desc.isEmpty() && id.isNullOrBlank() -> Evidence.UNLABELED
            else -> null
        }
    }

    fun isAdLandingCopy(text: String?, description: String?): Boolean =
        sequenceOf(text, description).filterNotNull().any { value ->
            listOf("跳转至第三方应用", "跳转至第三方页面", "跳转至第三方详情", "跳转至详情", "点击或滑动跳转").any(value::contains)
        }

    /** A small clickable capsule may contain its own copy and separate countdown children, not arbitrary CTA. */
    fun isDismissalCapsule(labels: List<Pair<String?, String?>>, custom: Set<String>): Boolean {
        var dismissal = false
        for ((text, description) in labels) {
            val values = listOfNotNull(text, description).map(String::trim).filter(String::isNotEmpty)
            if (values.isEmpty()) continue
            val kind = evidence(text, description, null, custom)
            if (kind == Evidence.TEXT) dismissal = true
            else if (!isCountdown(text, description)) return false
        }
        return dismissal
    }

    private val countdownLabel = Regex("[0-9]{1,2}\\s*(?:s|秒)?", RegexOption.IGNORE_CASE)
    private fun countdown(label: String) = countdownLabel.matches(label)

    fun isCountdown(text: String?, desc: String?): Boolean {
        val label = text?.trim().orEmpty()
        val description = desc?.trim().orEmpty()
        return (label.isNotEmpty() || description.isNotEmpty()) &&
            (label.isEmpty() || countdown(label)) && (description.isEmpty() || countdown(description))
    }

    private val textButtonClasses = setOf("android.widget.Button", "androidx.appcompat.widget.AppCompatButton",
        "com.google.android.material.button.MaterialButton")
    private val drawnButtonClasses = setOf("android.view.View", "android.widget.ImageButton",
        "androidx.appcompat.widget.AppCompatImageButton")
    private val restrictedCenterPackages = setOf("com.chinatelecom.bestpayclient", "com.eg.android.AlipayGphone",
        "com.tencent.mm", "com.unionpay", "com.finshell.wallet")
    fun isCenterTapRestrictedPackage(pkg: String) = pkg in restrictedCenterPackages

    /** 自绘节点没有语义时，按钮类或邻近倒计时提供第二份证据。 */
    fun permitsCenterTap(layerId: String?, className: String?, target: Box,
        countdowns: Sequence<Box>, competingTargets: Sequence<Box>): Boolean {
        if (!isSpecificAdLayer(layerId) || target.area == 0L) return false
        val x = target.left + target.width / 2
        val y = target.top + target.height / 2
        if (competingTargets.any { x >= it.left && x < it.right && y >= it.top && y < it.bottom }) return false
        if (className in textButtonClasses) return true
        if (className !in drawnButtonClasses) return false
        return countdowns.any { countdown ->
            val dx = maxOf(0, target.left - countdown.right, countdown.left - target.right)
            val dy = maxOf(0, target.top - countdown.bottom, countdown.top - target.bottom)
            countdown.area > 0L && dx <= target.width / 2 && dy <= target.height / 2
        }
    }

    fun <N> shallowScope(root: N, children: List<N>, isLayer: (N) -> Boolean,
        isBadge: (N) -> Boolean, coversScreen: (N) -> Boolean): N? {
        val layers = children.filter(isLayer)
        return when {
            layers.size == 1 -> layers.single()
            layers.isNotEmpty() -> null
            isLayer(root) || (coversScreen(root) && children.any(isBadge)) -> root
            else -> null
        }
    }

    data class Hit<N>(val node: N, val evidence: Evidence)

    fun <N> select(children: List<N>, classify: (N) -> Evidence?): Hit<N>? {
        var action: Hit<N>? = null
        var unlabeled: Hit<N>? = null
        var ambiguousRegion = false
        for (node in children) {
            val evidence = classify(node) ?: continue
            if (evidence == Evidence.UNLABELED) {
                if (unlabeled != null) ambiguousRegion = true else unlabeled = Hit(node, evidence)
            } else {
                if (action != null) return null
                action = Hit(node, evidence)
            }
        }
        return action ?: unlabeled.takeUnless { ambiguousRegion }
    }

    class Budget {
        private var probes = 0
        private var attempted = false
        val available: Boolean get() = !attempted && probes < MAX_PROBES
        fun reset(enteredForeground: Boolean = true) {
            probes = 0
            attempted = !enteredForeground
        }
        fun takeProbe(): Boolean {
            if (!available) return false
            probes++
            return true
        }
        fun takeAction(): Boolean {
            if (attempted || probes == 0) return false
            attempted = true
            return true
        }
    }
}
