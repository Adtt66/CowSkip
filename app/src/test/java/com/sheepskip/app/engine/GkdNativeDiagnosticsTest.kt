package com.sheepskip.app.engine

import com.sheepskip.app.data.SkipRecord
import com.sheepskip.app.data.StructuredRunLog
import java.io.File
import kotlinx.coroutines.runBlocking
import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.matching.MatchWork
import li.gkd.app.matching.diagnostics.MatchDiagnostics
import li.gkd.app.matching.diagnostics.NodeReadOperation
import li.gkd.app.matching.input.MatchTimingPolicy
import li.gkd.app.matching.query.RuleQueryNodes
import li.gkd.app.model.ActionResult
import li.gkd.app.rule.*
import org.junit.Assert.*
import org.junit.Test

class GkdNativeDiagnosticsTest {
    @Test fun routeUsesObservedReadsAndKeepsActionsDistinct() {
        val route = GkdQueryRoute()
        assertEquals("节点匹配 · 返回", route.description("back"))
        route.record(NodeReadOperation.Child)
        assertEquals("节点树查询 · 节点点击", route.description("clickNode"))
        route.record(NodeReadOperation.FindId)
        assertEquals("ID索引查询 · 坐标点击", route.description("clickCenter"))
        route.record(NodeReadOperation.FindText)
        assertEquals("ID/文字索引查询 · 节点长按", route.description("longClickNode"))
        assertEquals("node_match", GkdQueryRoute().code)
    }

    @Test fun oldDescriptionsSurviveButDuplicateGroupDoesNotInventAChannel() {
        fun record(desc: String) = SkipRecord("app", "应用", 1, "splash", desc, "rule", groupName = "开屏广告")
        for (description in listOf("文案模糊", "文案精确", "控件ID", "索引命中 跳过"))
            assertEquals(description, record(description).channelLabel())
        assertEquals("历史通道未记录", record("开屏广告").channelLabel())
        assertEquals("历史通道未记录", record("").channelLabel())
    }

    private fun observe(hit: Boolean, result: Boolean = true, missingRoot: Boolean = false,
        raw: String = "{matches:'[text=\"skip\"]'}"): Pair<List<String>, Int> = runBlocking {
        val loaded = GkdNativeLoader.load("""{id:667,name:'test',version:1,apps:[{id:'app.test',groups:[
            {key:0,name:'开屏广告',rules:[$raw]}]}]}""")
        val catalog = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            RuleRuntime(now = { 10000L }), { null }, { _, _ -> true })
        val snapshot = ForegroundRuleSnapshot(TopActivity("app.test"), false, catalog.summary("app.test"))
        val observations = arrayListOf<String>()
        var completions = 0
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root(): Int? = if (missingRoot) null else 1
            override fun appId(node: Int) = "app.test"
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int) = node.takeIf { hit }
            override suspend fun perform(rule: ResolvedRule, node: Int) = ActionResult("clickNode", result)
        }
        queryGkdWithSupplements(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true },
            catalog.tier(snapshot, false), catalog.tier(snapshot, true), nodes, null,
            { true }, { _, _, _ -> }, {}, { _, _, _ -> completions++ },
            observed = { _, reason, _, action -> observations.add("$reason:${action?.result}") })
        observations to completions
    }

    @Test fun nativeSplashCanRetryAfterInitialFailureWithoutConsumingSuccessQuota() = runBlocking {
        for (pkg in listOf("com.nowcasting.activity", "com.alibaba.ailabs.tg", "com.xunlei.downloadprovider")) {
        assertFalse(SplashNodeClickPolicy.applies(pkg, RuleCategory.SPLASH))
        val loaded = GkdNativeLoader.load("""{id:667,name:'test',version:1,apps:[{id:'$pkg',groups:[
            {key:0,name:'开屏广告',actionMaximum:1,actionCd:1000,rules:[{matches:'[text="跳过"]'}]}]}]}""")
        var now = 10000L
        var ready = false
        var attempts = 0
        var commits = 0
        val catalog = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            RuleRuntime(now = { now }), { null }, { _, _ -> true })
        val snapshot = ForegroundRuleSnapshot(TopActivity(pkg), false, catalog.summary(pkg))
        val rule = snapshot.appRules.single()
        rule.resetState(now)
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root() = 1
            override fun appId(node: Int) = pkg
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int) = node
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                attempts++
                return ActionResult("clickCenter", ready)
            }
        }
        suspend fun query(id: Long) = queryGkdWithSupplements(
            MatchWork(id, MatchTimingPolicy(), MatchDiagnostics()) { true }, catalog.tier(snapshot, false),
            catalog.tier(snapshot, true), nodes, null, { true }, { _, _, _ -> }, {},
            { matched, _, _ -> matched.trigger(); commits++ })
        query(1)
        assertEquals(0, commits)
        assertEquals(RuleStatus.Ready, rule.status)
        now += 1200
        ready = true
        query(2)
        assertEquals(1, commits)
        assertEquals(RuleStatus.ActionLimitReached, rule.status)
        query(3)
        assertEquals(2, attempts)
        assertEquals(1, commits)
        }
    }

    @Test fun failedPhysicalActionIsObservableWithoutCompletingOrConsumingQuota() {
        val (observations, completed) = observe(hit = true, result = false)
        assertEquals(listOf("action_finished:false"), observations)
        assertEquals(0, completed)
    }

    @Test fun selectorMissAndUnavailableRootAreSeparatelyObservable() {
        assertEquals(listOf("not_matched:null"), observe(hit = false).first)
        assertEquals(listOf("node_unavailable:null"), observe(hit = false, missingRoot = true).first)
    }

    @Test fun explicitZeroQuotaIsObservableAndDoesNotDispatch() {
        val (observations, completed) = observe(hit = true, raw = "{actionMaximum:0,matches:'[text=\"skip\"]'}")
        assertTrue(observations.any { it.startsWith("ActionLimitReached:") })
        assertEquals(0, completed)
    }

    @Test fun successfulObservationDoesNotDuplicateCompletion() {
        assertEquals(listOf("action_finished:true") to 1, observe(hit = true))
    }

    @Test fun diagnosticSamplingRemainsBoundedAndRejectsContentFields() {
        val log = StructuredRunLog(timeMs = { 1000 }, monotonicMs = { 1000 })
        repeat(10000) { log.sampleEvent("same-rule", 2000, "native.rule", arrayOf(
            "reason" to "not_matched", "text" to "private message", "desc" to "private image")) }
        val snapshot = log.snapshot()
        assertEquals(1, snapshot.diagnostics.records.size)
        assertEquals(9999L, snapshot.sampledOut)
        assertFalse(snapshot.diagnostics.jsonl().contains("private"))
        assertTrue(snapshot.diagnostics.jsonl().contains("not_matched"))
    }

    @Test fun nativeHostExportsFailuresAndReadReasonsWithoutEnablingDetailedNodeCapture() {
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertTrue(host.contains("if (!result.result) RunLog.event(\"action.result\""))
        assertTrue(host.contains("observedRule(rule, reason, matched, result"))
        assertTrue(host.contains("error.reason.wireValue"))
        assertFalse(host.contains("startDiagnostics("))
        assertTrue(host.contains("currentCatalog.diagnosticModelsFor(pkg)"))
        val engine = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        assertTrue(engine.contains("matchDesc = route"))
        val service = File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
        assertTrue(service.contains("\"native.ingress\""))
    }
}
