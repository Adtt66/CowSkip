package com.sheepskip.app.engine

import com.sheepskip.app.data.Store
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import org.junit.Assert.*
import org.junit.Test

class RepositoryLayerTest {
    @Test fun systemDefaultWhitelistUsesCachedPackageFlagsAndTheSameGlobalScopeAsCandidates() {
        val source = java.io.File("src/main/java/com/sheepskip/app/engine/RuleRepository.kt").readText()
        val policy = source.substringAfter("fun isDefaultWhitelistedSystemApp(")
            .substringBefore("@Volatile")
        assertTrue(policy.contains("val kinds = globalAppKind(pkg) ?: return false"))
        assertTrue(policy.contains("kinds.first && globalSplashRules.none"))
        assertTrue(policy.contains("it.matchesGlobalApp(pkg, kinds.first, kinds.second)"))
        assertTrue(source.contains("globalAppKinds.get(pkg)"))
        assertFalse(source.contains("}.getOrDefault(true)"))
        assertTrue(source.contains("ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP"))
        assertFalse(policy.contains("getInstalledApplications"))
        assertFalse(policy.contains("getRoot"))
    }

    @Test fun missingPackageBeforeInstallationIsNotCachedAsSystemWhitelist() {
        var installed: Pair<Boolean, Boolean>? = null
        var reads = 0
        val cache = PackageKindCache { reads++; installed }
        assertNull(cache.get("com.tencent.djcity"))
        assertNull(cache.get("com.tencent.djcity"))
        assertEquals(2, reads)
        installed = false to false
        assertEquals(false to false, cache.get("com.tencent.djcity"))
        assertEquals(false to false, cache.get("com.tencent.djcity"))
        assertEquals(3, reads)
        installed = true to false
        assertEquals(false to false, cache.get("com.tencent.djcity"))
        cache.clear()
        assertEquals(true to false, cache.get("com.tencent.djcity"))
        assertEquals(4, reads)
    }

    @Test fun onlyManualRuleIdsForTheirOwnPackageAreDeletable() {
        val manual = rule("user:test.app:1795700000000", "", -1).copy(source = RuleSource.USER)
        assertTrue(Store.isManualRule(manual))
        assertFalse(Store.isManualRule(manual.copy(pkg = "other.app")))
        assertFalse(Store.isManualRule(manual.copy(source = RuleSource.GKD)))
        assertFalse(Store.isManualRule(manual.copy(source = RuleSource.LEARNED)))
        assertFalse(Store.isManualRule(manual.copy(id = "user:splash:test.app")))
        assertFalse(Store.isManualRule(manual.copy(id = "user:test.app:imported")))
        assertFalse(Store.isManualRule(manual.copy(note = "开屏自动固化 · 文案")))
    }

    @Test fun downloadedGroupsReplaceByNameNotByNumericKeyAndKeepBrandRules() {
        val brand = rule("brand_safe", "同名组", 10)
        val unrelated = rule("other", "另一组", 10)
        val baseline = mutableListOf(brand, rule("old", "同名组", 1), unrelated)
        val downloaded = rule("new", "同名组", 99)

        assertEquals(1, RuleRepository.mergeSubscriptionRules(baseline, listOf(downloaded), setOf(brand.id)))
        assertEquals(listOf(brand, unrelated, downloaded), baseline)
    }

    @Test fun appScopesDoNotReplaceAnotherAppsSameGroup() {
        val first = mutableListOf(rule("first", "同名组", 1))
        val second = mutableListOf(rule("second", "同名组", 1, pkg = "other.app"))
        RuleRepository.mergeSubscriptionRules(first, listOf(rule("download", "同名组", 2)), emptySet())
        assertEquals(listOf("download"), first.map { it.id })
        assertEquals(listOf("second"), second.map { it.id })
    }

    @Test fun omittedAndUnnamedBaselineGroupsRemainIncremental() {
        val omitted = rule("omitted", "保留组", 2)
        val unnamed = rule("unnamed", "", -1)
        val baseline = mutableListOf(omitted, unnamed)
        RuleRepository.mergeSubscriptionRules(baseline, listOf(rule("new", "新增组", 2)), emptySet())
        assertEquals(listOf("omitted", "unnamed", "new"), baseline.map { it.id })
    }

    @Test fun downloadedIdentityCannotOverwriteABrandFix() {
        val brand = rule("brand_safe", "同名组", -1)
        val downloaded = brand.copy(matchSelector = "[text=\"错误落点\"]")
        val baseline = mutableListOf(brand)
        RuleRepository.mergeSubscriptionRules(baseline, listOf(downloaded), setOf(brand.id))
        assertEquals(listOf(brand), baseline)
    }

    @Test fun coldAndCachedBaselinesProduceTheSameDynamicLayers() {
        val brand = rule("brand_safe", "开屏广告", -1)
        val baseline = listOf(brand, rule("baseline", "开屏广告", 0), rule("retained", "其他组", 2))
        val downloaded = listOf(rule("downloaded", "开屏广告", 5), rule("unsafe", "新组", 6))
        val disabled = setOf("unsafe*")
        fun overlay(rules: List<Rule>): List<List<Any?>> {
            val merged = rules.toMutableList()
            RuleRepository.mergeSubscriptionRules(merged, downloaded, setOf(brand.id))
            merged.removeAll { RuleRepository.isBrandDisabled(disabled, "test.app", it) }
            return merged.map { listOf(it.id, it.pkg, it.groupName, it.groupKey, it.source, it.matchSelector, it.nativeSubscriptionId, it.nativeScopeId) }
        }
        val cold = overlay(baseline)
        val cached = overlay(cacheRoundTrip(baseline))
        assertEquals(cold.size, cached.size)
        assertEquals(cold, cached)
        assertEquals(listOf("brand_safe", "retained", "downloaded"), cold.map { it.first() })
    }

    @Test fun deletingOrSwitchingSubscriptionStartsFromTheBaselineCache() {
        val baseline = listOf(rule("baseline", "内置组", 0))
        val previousLoad = cacheRoundTrip(baseline)
        RuleRepository.mergeSubscriptionRules(previousLoad, listOf(rule("old_sub", "旧订阅独有组", 8)), emptySet())
        assertTrue(previousLoad.any { it.id == "old_sub" })

        val afterDelete = cacheRoundTrip(baseline)
        assertEquals(listOf("baseline"), afterDelete.map { it.id })
        val afterSwitch = cacheRoundTrip(baseline)
        RuleRepository.mergeSubscriptionRules(afterSwitch, listOf(rule("new_sub", "新订阅组", 8)), emptySet())
        assertEquals(listOf("baseline", "new_sub"), afterSwitch.map { it.id })
        assertFalse(afterSwitch.any { it.id == "old_sub" })
    }

    @Test fun brandDeniesRespectWildcardsLegacyAliasesAndAppScope() {
        val global = rule("gkd:global:-1:0:1", "全局组", -1, pkg = "")
            .copy(legacyDisableId = "gkd:global:0:0:1")
        assertTrue(RuleRepository.isBrandDisabled(setOf("gkd:global:0:*"), null, global))
        assertTrue(RuleRepository.isBrandDisabled(setOf("test.app|gkd:global:0:*"), "test.app", global))
        assertFalse(RuleRepository.isBrandDisabled(setOf("test.app|gkd:global:0:*"), "other.app", global))
        assertFalse(RuleRepository.isBrandDisabled(setOf("test.app|gkd:global:0:*"), null, global))
        assertFalse(RuleRepository.isBrandDisabled(setOf("gkd:global:0:0:0"), null, global))
    }

    @Test fun subscriptionUpdatesKeepGlobalExclusionsWithoutBroadeningUntouchedApplications() {
        fun load(version: Int, scope: String) = GkdNativeLoader.load("""{
            id:1,name:'测试',version:$version,globalGroups:[{
                key:0,name:'开屏广告-全局',$scope,rules:[{matches:'[text="跳过"]'}]
            }]}""").global
        val baseline = load(1, "apps:[{id:'excluded',enable:false}]")
        val downloaded = load(2, "matchAnyApp:false,apps:[{id:'allowed',enable:true},{id:'excluded',enable:false}]")
        fun merge(source: List<Rule>): List<Rule> = source.toMutableList().also {
            RuleRepository.mergeSubscriptionRules(it, downloaded, emptySet())
        }
        for (merged in listOf(merge(baseline), merge(cacheRoundTrip(baseline)))) {
            val rule = merged.single()
            assertFalse(rule.matchesGlobalApp("excluded", false, false))
            assertFalse(rule.matchesGlobalApp("ordinary", false, false))
            assertFalse(rule.matchesGlobalApp("system", true, false))
            assertTrue(rule.matchesGlobalApp("allowed", true, true))
        }
    }

    @Test fun supportedCategoryHeaderKeepsExistingDefaults() {
        val raw = """{id:1,name:'测试',version:1,categories:[
            {key:0,name:'开屏广告',enable:true},{key:1,name:'局部广告'}
        ],apps:[]}"""
        assertEquals(GkdNativeLoader.load(raw).categoryEnable, GkdNativeLoader.parseCategoriesHeader(raw))
        assertTrue(GkdNativeLoader.parseCategoriesHeader("").isEmpty())
    }

    @Test fun sameSubscriptionKeepsExistingGroupKeyIncrementalPolicy() {
        withSubscriptionFile { file ->
            file.writeText(subscription(1, 1, """
                {key:7,name:'旧组名',rules:'[text=\"old\"]'},
                {key:8,name:'保留组',rules:'[text=\"kept\"]'}
            """))
            val merged = SubscriptionClient.mergeIncremental(file, subscription(1, 2, """
                {key:7,name:'重命名组',rules:'[text=\"new\"]'}
            """))
            val loaded = GkdNativeLoader.load(merged.text)
            assertEquals(1L, loaded.subscriptionId)
            assertEquals(2, loaded.version)
            assertEquals(listOf(7, 8), loaded.byApp.getValue("test.app").map { it.groupKey })
            assertEquals(listOf("重命名组", "保留组"), loaded.byApp.getValue("test.app").map { it.groupName })
            assertEquals(1, merged.replaced)
            assertEquals(1, merged.kept)
        }
    }

    @Test fun validJson5CommentBesideGroupKeyDoesNotLoseRetainedGroups() {
        withSubscriptionFile { file ->
            val old = subscription(1, 1, """
                {key:7/* 保留原分组编号 */,name:'旧组名',rules:'[text="old"]'},
                {key:8/* 下次未下发 */,name:'保留组',rules:'[text="kept"]'},
            """)
            file.writeText(old)
            assertEquals(listOf(7, 8), GkdNativeLoader.load(old).byApp.getValue("test.app").map { it.groupKey })
            val fresh = subscription(1, 2, """{key:7,name:'新组名',rules:'[text="new"]'}""")
            val merged = SubscriptionClient.mergeIncremental(file, fresh)
            val groups = GkdNativeLoader.load(merged.text).byApp.getValue("test.app")
            assertEquals(listOf(7 to "新组名", 8 to "保留组"), groups.map { it.groupKey to it.groupName })
            assertEquals(1, merged.replaced)
            assertEquals(1, merged.kept)
        }
    }

    @Test fun anotherSubscriptionCannotInheritOldSourceGroups() {
        withSubscriptionFile { file ->
            file.writeText(subscription(1, 9, """
                {key:8,name:'旧源同key',rules:'[text="old"]'},
                {key:9,name:'旧源独有',rules:'[text="stale"]'}
            """))
            val fresh = subscription(2, 1, "{key:8,name:'新源',rules:'[text=\"new\"]'}")
            val merged = SubscriptionClient.mergeIncremental(file, fresh)
            assertEquals(fresh, merged.text)
            val loaded = GkdNativeLoader.load(merged.text)
            assertEquals(2L, loaded.subscriptionId)
            assertEquals(listOf("新源"), loaded.byApp.getValue("test.app").map { it.groupName })
        }
    }

    @Test fun repeatedSubscriptionMergeDoesNotAccumulateRules() {
        withSubscriptionFile { file ->
            file.writeText(subscription(1, 1, "{key:8,name:'保留组',rules:'[text=\"kept\"]'}"))
            val fresh = subscription(1, 2, "{key:7,name:'新组',rules:'[text=\"new\"]'}")
            val first = SubscriptionClient.mergeIncremental(file, fresh)
            file.writeText(first.text)
            val second = SubscriptionClient.mergeIncremental(file, fresh)
            fun identities(text: String) = GkdNativeLoader.load(text).byApp.getValue("test.app")
                .map { Triple(it.id, it.groupName, it.matchSelector) }
            assertEquals(identities(first.text), identities(second.text))
            assertEquals(2, identities(second.text).size)
            val runtime = mutableListOf(rule("baseline", "新组", 0))
            val download = GkdNativeLoader.load(fresh).byApp.getValue("test.app")
            RuleRepository.mergeSubscriptionRules(runtime, download, emptySet())
            val once = runtime.map { it.id }
            RuleRepository.mergeSubscriptionRules(runtime, download, emptySet())
            assertEquals(once, runtime.map { it.id })
        }
    }

    @Test fun onlyNewerDownloadsOfTheSameSourceCanOverrideTheBundle() {
        val bundle = SubscriptionClient.Identity(667L, 651)
        fun overrides(id: Long, version: Int) =
            SubscriptionClient.canOverrideBundled(SubscriptionClient.Identity(id, version), bundle)
        assertFalse(overrides(667L, 646))
        assertFalse(overrides(667L, 651))
        assertTrue(overrides(667L, 652))
        assertTrue(overrides(668L, 1))
        assertTrue(SubscriptionClient.canOverrideBundled(bundle, null))
    }

    @Test fun subscriptionFileIdentityAndVersionMustMatchBeforeSettingsChange() {
        withSubscriptionFile { file ->
            file.writeText(subscription(2, 3, "{key:7,name:'组',rules:'[text=\"new\"]'}"))
            SubscriptionClient.validateSubscriptionFile(file, 2L, 3)
            assertThrows(IllegalStateException::class.java) { SubscriptionClient.validateSubscriptionFile(file, 1L, 3) }
            assertThrows(IllegalStateException::class.java) { SubscriptionClient.validateSubscriptionFile(file, 2L, 2) }
        }
    }

    @Test fun baselineCacheAndBrandFilteringNeverCaptureRuntimeUserDisables() {
        val source = java.io.File("src/main/java/com/sheepskip/app/engine/RuleRepository.kt").readText()
        val cold = source.substringAfter("val tBrand =").substringBefore("private fun loadDynamicLayers")
        assertTrue(cold.indexOf("RuleCache.write(") in 0 until cold.indexOf("loadDynamicLayers()"))
        val dynamic = source.substringAfter("private fun loadDynamicLayers()").substringBefore("/** 优先读本地")
        assertTrue(dynamic.indexOf("loadSubscriptionLayer()") < dynamic.indexOf("applyDisabledRuleIds()"))
        assertTrue(dynamic.indexOf("applyDisabledRuleIds()") < dynamic.indexOf("loadLocalLayer()"))
        val brandFilter = source.substringAfter("private fun applyDisabledRuleIds()").substringBefore("private fun readLocalRules()")
        assertFalse(brandFilter.contains("userDisabled"))
        assertFalse(brandFilter.contains("isDisabledFor("))
        val client = java.io.File("src/main/java/com/sheepskip/app/engine/SubscriptionClient.kt").readText()
        assertTrue(client.contains("val merged = if (old != null"))
        val update = client.substringAfter("val merged = if (old != null").substringBefore("settings.subUpdatedAt")
        assertTrue(update.indexOf("writeAtomically(") in 0 until update.indexOf("settings.subId"))
    }

    private fun subscription(id: Int, version: Int, groups: String) =
        """{id:$id,name:'测试',version:$version,apps:[{id:'test.app',groups:[$groups]}]}"""

    private fun withSubscriptionFile(block: (java.io.File) -> Unit) {
        val file = java.io.File.createTempFile("repository-layer-", ".json5")
        try { block(file) } finally { file.delete() }
    }

    private fun rule(id: String, group: String, key: Int, pkg: String = "test.app") = Rule(
        id = id, source = RuleSource.GKD, category = RuleCategory.POPUP, pkg = pkg,
        matchSelector = "[text=\"$id\"]", groupName = group, groupKey = key,
    )

    private fun cacheRoundTrip(rules: List<Rule>): MutableList<Rule> {
        val write = RuleCache::class.java.getDeclaredMethod(
            "writeRuleList", DataOutputStream::class.java, List::class.java,
        ).apply { isAccessible = true }
        val read = RuleCache::class.java.getDeclaredMethod(
            "readRuleList", DataInputStream::class.java,
        ).apply { isAccessible = true }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { write.invoke(RuleCache, it, rules) }
        return DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use { stream ->
            val restored = (read.invoke(RuleCache, stream) as List<*>).filterIsInstance<Rule>().toMutableList()
            assertEquals(rules.size, restored.size)
            assertEquals(-1, stream.read())
            restored
        }
    }
}
