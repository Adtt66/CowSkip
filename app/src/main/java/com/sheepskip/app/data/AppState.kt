package com.sheepskip.app.data

import com.sheepskip.app.engine.Rule
import kotlinx.coroutines.flow.MutableStateFlow

/** 全局 UI 状态 (服务与界面共享) */
object AppState {
    val serviceRunning = MutableStateFlow(false)
    val todayCount = MutableStateFlow(0)
    val monthCount = MutableStateFlow(0)
    val totalCount = MutableStateFlow(0)
    val ruleCount = MutableStateFlow(0)
    val coveredApps = MutableStateFlow(0)
    val gkdVersion = MutableStateFlow(0)
    val records = MutableStateFlow<List<SkipRecord>>(emptyList())
    internal val ruleHits = MutableStateFlow<List<RuleHitSummary>>(emptyList())
    val pendingLearns = MutableStateFlow<List<LearnCandidate>>(emptyList())
    val learnedRules = MutableStateFlow<List<Rule>>(emptyList())
    val userRules = MutableStateFlow<List<Rule>>(emptyList())
    val lastSkip = MutableStateFlow<SkipRecord?>(null)
    /** 规则数据加载完成后 bump, UI 刷新计数 */
    val rulesLoaded = MutableStateFlow(false)
    /**
     * 规则集合有增删时置位, UI 侧的轮询看到它才重算统计。
     * 没有它, 界面只能每 2 秒无条件重算一遍 —— 那是 JSON 解析 + 全规则遍历, 会拖慢滚动。
     */
    val ruleDirty = MutableStateFlow(false)
}
