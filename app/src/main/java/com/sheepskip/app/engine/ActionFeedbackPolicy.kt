package com.sheepskip.app.engine

/** 只消费动作执行结果，不为证明广告消失而读取窗口或节点；提示条件不参与动作准入。 */
internal object ActionFeedbackPolicy {
    private val adTypes = setOf("splash", "full_ad", "local_ad", "segment_ad")
    fun isAd(category: RuleCategory, skipType: String, brandFallback: Boolean): Boolean {
        val type = SkipType.normalize(skipType)
        // 明确的组别优先；更新/青少年/功能等不能仅因属于弹窗而算广告。
        return if (type.isNotBlank()) type in adTypes || type == "global_splash"
        else category == RuleCategory.SPLASH || brandFallback
    }

    fun shouldPrompt(category: RuleCategory, skipType: String): Boolean =
        category == RuleCategory.SPLASH && isAd(category, skipType, false)

    /** 这里只决定广告跳过明细；所有成功物理动作另行更新规则命中汇总。 */
    fun isRecordable(rule: Rule): Boolean = rule.actionKind != ActionKind.NONE &&
        isRecordable(rule.category, rule.skipType, rule.groupName == RuleEngine.BRAND_GROUP)

    fun isRecordable(category: RuleCategory, skipType: String, brandFallback: Boolean): Boolean =
        isAd(category, skipType, brandFallback)

    fun isAutomaticClickEcho(now: Long, lastAutoActionAt: Long): Boolean =
        lastAutoActionAt > 0L && now - lastAutoActionAt in 0 until 900L

    fun shouldShow(isAd: Boolean, verified: Boolean, inputUnchanged: Boolean): Boolean =
        isAd && verified && inputUnchanged

    fun brandPrerequisiteReady(rule: Rule, previous: Rule?, pkg: String): Boolean =
        rule.preKeys.isEmpty() || (previous != null && rule.pkg == pkg && previous.pkg == pkg &&
            previous.id.startsWith("brand_") && rule.groupName.isNotEmpty() &&
            previous.groupName == rule.groupName && previous.key in rule.preKeys)

    fun confirmsOnClick(rule: Rule, owner: String, targetIsSkip: Boolean): Boolean =
        owner == "com.tencent.qqmusic" && rule.pkg == owner && targetIsSkip &&
            rule.category == RuleCategory.SPLASH && SkipType.normalize(rule.skipType) != "feature" &&
            rule.actionKind in setOf(ActionKind.CLICK, ActionKind.CLICK_CENTER) &&
            rule.actionSelector == null && rule.position == null && rule.coordPoint == null

    fun terminalAdStep(ruleId: String, hasClosePanel: Boolean): Boolean = when (ruleId) {
        "brand_wxmp_moment_ad_tag", "brand_wxmp_article_ad_tag" -> false
        "brand_wxmp_moment_ad_close" -> !hasClosePanel
        else -> true
    }

    fun canCommitActionState(rule: Rule, sameSession: Boolean, quotaEpoch: Long,
        actionActivity: String?, currentActivity: String?,
        countResetVersion: Long = rule.actionState.countResetVersion): Boolean =
        sameSession && rule.actionState.quotaEpoch == quotaEpoch &&
            rule.actionState.countResetVersion == countResetVersion &&
            (rule.resetMatch != "activity" || actionActivity == currentActivity)

    // 不再为区分朋友圈两步/三步路径额外抓树；不明确的菜单入口不计广告关闭。
    fun terminalOnActionResult(ruleId: String): Boolean =
        ruleId != "brand_wxmp_moment_ad_close" && terminalAdStep(ruleId, false)

    fun duplicateSplash(category: String, pkg: String, previousPkg: String, elapsedMs: Long): Boolean =
        category == "splash" && pkg == previousPkg && elapsedMs in 0 until 3_000L

    fun splashConfirmed(
        blind: Boolean, landedInContent: Boolean, splashStill: Boolean,
        sameWindow: Boolean, activityChanged: Boolean, targetGone: Boolean,
        screenChanged: Boolean, landedOnHome: Boolean,
    ): Boolean = !blind && !landedInContent && !splashStill && (
        (sameWindow && (targetGone || (!activityChanged && screenChanged))) ||
            (landedOnHome && (targetGone || activityChanged))
        )
}

/** 单次动作的回调交接：串行引擎使用，取消/重复回调不会提交配额、前置或记录。 */
internal class ActionCompletion {
    var awaitingCompletion = false
        private set
    private var finished: Boolean? = null
    private var listener: ((Boolean) -> Unit)? = null

    fun submitted() {
        awaitingCompletion = true
    }

    /** GKD 节点长按仅在系统接受后等待 500ms；不把等待当成手势回执。 */
    fun waitForNodeLongClick(schedule: (Long, () -> Unit) -> Unit) {
        submitted()
        schedule(500L) { complete(true) }
    }

    fun onResult(block: (Boolean) -> Unit) {
        check(listener == null)
        val result = finished
        if (result == null) listener = block else block(result)
    }

    fun complete(success: Boolean) {
        if (finished != null) return
        finished = success
        val block = listener
        listener = null
        block?.invoke(success)
    }
}
