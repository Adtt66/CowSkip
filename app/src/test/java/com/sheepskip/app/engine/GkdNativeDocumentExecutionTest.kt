package com.sheepskip.app.engine

import kotlinx.coroutines.runBlocking
import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.matching.MatchWork
import li.gkd.app.matching.diagnostics.MatchDiagnostics
import li.gkd.app.matching.input.MatchTimingPolicy
import li.gkd.app.matching.query.RuleQueryNodes
import li.gkd.app.matching.query.queryRules
import li.gkd.app.model.ActionResult
import li.gkd.app.rule.*
import org.junit.Assert.*
import org.junit.Test

class GkdNativeDocumentExecutionTest {
    private val raw = """{id:-2,name:'用户本地规则',version:1,apps:[{id:'app.test',groups:[
        {key:7,name:'分段广告-local',scopeKeys:[8],rules:[{key:0,anyMatches:['[text="ad"]','[text="广告"]']},
            {key:25,preKeys:[0],matches:'[text="close"]'}]},
        {key:8,name:'分段广告-next',scopeKeys:[7],rules:[{key:50,preKeys:[25],matches:'[text="done"]'}]}
    ]}]}"""
    private fun loaded() = GkdRuleDocument.load(GkdRuleDocument.parse(raw))
    private fun catalog(document: GkdRuleDocument.Loaded = loaded()) = GkdExecutionCatalog(emptyList(), emptyList(),
        RuleRuntime(now = { 10000 }), { null }, { _, _ -> true }, nativeDocuments = listOf(document))

    @Test fun persistedNativeObjectsReachExecutionWithoutRuleReconstruction() {
        val document = loaded()
        val catalog = catalog(document)
        val rules = catalog.summary("app.test").appIdToRules.getValue("app.test")
        assertEquals(3, rules.size)
        rules.forEach { rule ->
            val group = document.subscription.apps.single().groups.single { it.key == rule.g.group.key }
            assertSame(group.rules[rule.index], rule.rule)
            assertFalse(catalog.isSupplement(rule)) // local chains use the normal native traversal
            assertEquals(RuleSource.USER, catalog.identities.getValue(rule).source)
        }
        assertEquals(2, rules[0].anyMatches.size)
    }

    @Test fun persistedLocalThreeStepChainCompletesInOneNativePass() = runBlocking {
        val catalog = catalog()
        val actions = arrayListOf<Int?>()
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root() = 1
            override fun appId(node: Int) = "app.test"
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int) = node.takeIf { rule.key == listOf(0, 25, 50).getOrNull(actions.size) }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                actions.add(rule.key)
                return ActionResult("clickNode", true)
            }
        }
        queryRules(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true },
            ForegroundRuleSnapshot(TopActivity("app.test"), false, catalog.summary("app.test")), nodes,
            null, false, { true }, { _, _, _ -> fail("No invented inter-step delay") }, {}, { r, _, _ -> r.trigger() })
        assertEquals(listOf(0, 25, 50), actions)
    }

    @Test fun localAndExternalSameGroupNamesDoNotReplaceOrShareScopes() {
        val local = loaded()
        val external = GkdNativeLoader.load(raw.replace("id:-2", "id:667"))
        val catalog = GkdExecutionCatalog(listOf(external.subscription), external.byApp.values.flatten(),
            RuleRuntime(now = { 10000 }), { null }, { _, _ -> true }, nativeDocuments = listOf(local))
        val rules = catalog.summary("app.test").appIdToRules.getValue("app.test")
        assertEquals(6, rules.size)
        rules.single { it.subsItem.id == 667L && it.key == 0 }.trigger()
        assertEquals(RuleStatus.PrerequisitePending, rules.single { it.subsItem.id == -2L && it.key == 25 }.status)
        assertEquals(RuleStatus.Ready, rules.single { it.subsItem.id == 667L && it.key == 25 }.status)
    }

    @Test fun nativeBrandAndLocalAllUseTheSameDefinitionGraphWithoutConverters() {
        val brand = GkdRuleDocument.load(GkdRuleDocument.parse(java.io.File("src/main/assets/rules_brand.json").readText()), RuleSource.GKD)
        val catalog = GkdExecutionCatalog(emptyList(), emptyList(), RuleRuntime(now = { 10000 }),
            { null }, { _, _ -> true }, nativeDocuments = listOf(brand, loaded()))
        val summary = catalog.definitions
        val rules = summary.appIdToRules.values.flatten()
        assertEquals(65, rules.size)
        assertEquals(62, rules.count { catalog.isSupplement(it) })
        rules.filter { catalog.isSupplement(it) }.forEach { rule ->
            val app = brand.subscription.apps.single { it.id == rule.appId }
            val group = app.groups.single { it.key == rule.g.group.key }
            assertSame(group.rules[rule.index], rule.rule)
        }
        val source = java.io.File("src/main/java/com/sheepskip/app/engine/GkdExecutionCatalog.kt").readText()
        assertFalse(source.contains("GkdSupplementRules"))
        assertFalse(source.contains("fromModels("))
    }

    @Test fun nativeLocalRuleDisablingOneStepDoesNotUnbindItsSuccessor() {
        val document = loaded()
        val first = document.models.first { it.key == 0 }.id
        val catalog = GkdExecutionCatalog(emptyList(), emptyList(), RuleRuntime(now = { 10000 }),
            { null }, { _, rule -> rule.id != first }, nativeDocuments = listOf(document))
        val rules = catalog.summary("app.test").appIdToRules.getValue("app.test")
        assertEquals(2, rules.size)
        assertEquals(RuleStatus.PrerequisitePending, rules.first().status)
    }

    @Test fun hostCapturesNativeDefinitionsAndIdentitiesTogether() {
        val source = java.io.File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        val prepare = source.substringAfter("private fun prepareCatalog(").substringBefore("private fun update()")
        assertTrue(prepare.contains("repo.nativeSnapshot()"))
        assertTrue(prepare.contains("nativeDocuments = listOfNotNull(source.local, source.brand)"))
        assertFalse(prepare.contains("supplements()"))
        val repository = java.io.File("src/main/java/com/sheepskip/app/engine/RuleRepository.kt").readText()
        val local = repository.substringAfter("private fun loadLocalLayer()").substringBefore("fun localLearned()")
        assertTrue(local.contains("GkdRuleDocument.load"))
        assertFalse(local.contains("parseGkdText"))
        assertFalse(local.contains("skipDuplicateSelectors"))
    }
}
