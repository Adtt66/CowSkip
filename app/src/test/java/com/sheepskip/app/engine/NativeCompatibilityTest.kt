package com.sheepskip.app.engine

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import org.junit.Assert.*
import org.junit.Test

class NativeCompatibilityTest {
    @Test fun disabledGroupsAndExplicitNoneAreRetainedWithoutShiftingPublicIds() {
        val candidate = GkdNativeLoader.load(subscription)
        val rules = candidate.byApp.getValue("test.app")
        assertEquals(listOf("gkd:test.app:7:0:0", "gkd:test.app:7:1:0", "gkd:test.app:7:3:0",
            "gkd:test.app:8:0:0"), rules.map { it.id })
        assertEquals(listOf(false, false, false, null), rules.map { it.defaultEnabled })
        assertEquals("功能类-前置", rules[0].groupName)
        assertEquals("默认关闭，需用户启用", rules[0].groupDesc)
        assertEquals(listOf(ActionKind.NONE, ActionKind.LONG_CLICK_CENTER, ActionKind.CLICK, ActionKind.CLICK),
            rules.map { it.actionKind })
        assertEquals(10, rules[0].key)
        assertEquals(listOf(10), rules[1].preKeys)
        assertEquals(RulePosition(left = "width/2", top = "height/2"), rules[1].position)
        assertEquals(listOf(0, 1, 3, 0), rules.map { it.nativeRuleIndex })
        assertEquals(listOf(0, 0, 0, 1), rules.map { it.nativeGroupIndex })
        assertEquals(listOf(8), rules[0].scopeKeys)
        assertEquals(listOf(-2, 0, -2, null), rules.map { it.order })
        assertEquals(listOf(2, 0, 2, null), rules.map { it.priorityActionMaximum })
        assertEquals(listOf(true, false, true, null), rules.map { it.matchRoot })
        val global = candidate.global.single()
        assertEquals(false, global.defaultEnabled)
        assertTrue(global.isGlobal)
        assertEquals(12L, rules[0].nativeSubscriptionId)
        assertEquals(rules[0].nativeScopeId, global.nativeScopeId)
        assertNotEquals(rules[0].nativeScopeId,
            GkdNativeLoader.load(subscription).byApp.getValue("test.app")[0].nativeScopeId)
    }

    @Test fun sparseListsAndRuleLevelMatchersAreAppliedExactly() {
        val rules = GkdNativeLoader.load(subscription).byApp.getValue("test.app")
        val (inherited, overridden, empty, unrestricted) = rules
        assertEquals(listOf(101, 104, 107), inherited.versionCodes)
        assertEquals(listOf(104), inherited.excludeVersionCodes)
        assertEquals(listOf("one", "two", "three"), inherited.versionNames)
        assertEquals(listOf("three"), inherited.excludeVersionNames)
        assertTrue(inherited.allowsVersion(101, "one"))
        assertTrue(inherited.allowsVersion(107, "two"))
        assertFalse(inherited.allowsVersion(102, "one"))
        assertFalse(inherited.allowsVersion(104, "one"))
        assertFalse(inherited.allowsVersion(107, "three"))
        assertFalse(inherited.allowsVersion(107, "one-beta"))
        assertFalse(inherited.allowsVersion(null, "one"))
        assertFalse(inherited.allowsVersion(101, null))
        assertEquals(listOf(104, 105, 106, 107, 108), overridden.versionCodes)
        assertEquals(listOf(107), overridden.excludeVersionCodes)
        assertTrue(overridden.allowsVersion(105, "two"))
        assertTrue(overridden.allowsVersion(106, "one"))
        assertFalse(overridden.allowsVersion(104, "one"))
        assertFalse(overridden.allowsVersion(107, "one"))
        assertFalse(overridden.allowsVersion(108, "one"))
        assertFalse(overridden.allowsVersion(105, "three"))
        assertEquals(emptyList<Int>(), empty.versionCodes)
        assertEquals(null, empty.excludeVersionCodes)
        assertFalse(empty.allowsVersion(101, "one"))
        assertNull(unrestricted.versionCodes)
        assertTrue(unrestricted.allowsVersion(null, null))
        assertTrue(unrestricted.copy(verNameRegex = "release").allowsVersion(101, "release-beta"))
    }

    @Test fun modernNameMatcherReplacesTheEntireInheritedNameMatcher() {
        val raw = """{id:1,name:'names',version:1,apps:[{id:'test.app',groups:{key:1,name:'group',
            versionCodes:[4,6],versionNames:['legacy'],excludeVersionNames:['v2'],rules:[
            {matches:'[text="A"]',versionName:{pattern:'v[0-9]',include:['v2','v3','v12'],exclude:['v3']}},
            {matches:'[text="B"]',versionName:{pattern:'['}},
            {matches:'[text="C"]',versionNames:[]}
            ]}}]}"""
        val (name, invalidName, emptyName) = GkdNativeLoader.load(raw).byApp.getValue("test.app")
        assertEquals(listOf(4, 6), name.versionCodes)
        assertTrue(name.allowsVersion(4, "v2"))
        assertFalse(name.allowsVersion(5, "v2"))
        assertFalse(name.allowsVersion(4, "v3"))
        assertFalse(name.allowsVersion(4, "v12"))
        assertFalse(invalidName.allowsVersion(4, "legacy"))
        assertFalse(emptyName.allowsVersion(4, "legacy"))
    }

    @Test fun globalAppMatchersRespectExactListsAndFieldInheritance() {
        val (inherited, overrideCode, overrideName, _) = GkdNativeLoader.load(globalSubscription).global
        assertTrue(inherited.hasVersionRestrictions("test.app"))
        assertFalse(inherited.hasVersionRestrictions("unlisted.app"))
        assertTrue(inherited.allowsVersion("test.app", 101, "one"))
        assertFalse(inherited.allowsVersion("test.app", 102, "one"))
        assertFalse(inherited.allowsVersion("test.app", 104, "one"))
        assertFalse(inherited.allowsVersion("test.app", 107, "three"))
        assertFalse(inherited.allowsVersion("test.app", 101, null))
        assertFalse(inherited.allowsVersion("test.app", null, "one"))
        assertEquals(listOf(105, 107), overrideCode.nativeGlobalApps.getValue("test.app").versionCode?.include)
        assertEquals(listOf("one", "two", "three"), overrideCode.nativeGlobalApps.getValue("test.app").versionName?.include)
        assertTrue(overrideCode.allowsVersion("test.app", 105, "two"))
        assertFalse(overrideCode.allowsVersion("test.app", 101, "one"))
        assertFalse(overrideCode.allowsVersion("test.app", 105, "three"))
        assertTrue(overrideName.allowsVersion("test.app", 101, "v2"))
        assertFalse(overrideName.allowsVersion("test.app", 104, "v2"))
        assertFalse(overrideName.allowsVersion("test.app", 101, "v3"))
        assertFalse(overrideName.allowsVersion("test.app", 101, "v12"))
        assertFalse(overrideName.allowsVersion("test.app", 101, "one"))
        for (rule in listOf(inherited, overrideCode, overrideName)) {
            assertEquals(false, rule.nativeGlobalApps.getValue("disabled.app").enable)
            assertTrue("disabled.app" in rule.disabledApps)
            assertFalse(rule.allowsVersion("disabled.app", 105, "v2"))
            assertFalse(rule.allowsVersion("disabled.app", null, null))
        }
    }

    @Test fun globalAppEmptyAndInvalidMatchersStayRestrictive() {
        val (_, _, _, replaced) = GkdNativeLoader.load(globalSubscription).global
        assertEquals(emptyList<Int>(), replaced.nativeGlobalApps.getValue("test.app").versionCode?.include)
        assertFalse(replaced.allowsVersion("test.app", 101, "one"))
        assertTrue(replaced.hasVersionRestrictions("only.rule"))
        assertTrue(replaced.allowsVersion("only.rule", 8, "v2"))
        assertFalse(replaced.allowsVersion("only.rule", 9, "v2"))
        assertTrue(replaced.allowsVersion("cleared.app", 888, "anything"))
        assertFalse(replaced.allowsVersion("empty.name", 888, "anything"))
        assertFalse(replaced.allowsVersion("invalid.name", 888, "anything"))
        assertEquals(null, replaced.nativeGlobalApps.getValue("only.rule").enable)
    }

    @Test fun cacheRestoresVersionMatchersActionsAndGroupMetadata() {
        val loaded = GkdNativeLoader.load(subscription)
        val original = loaded.byApp.getValue("test.app") + loaded.global +
            GkdNativeLoader.load(globalSubscription).global
        val write = RuleCache::class.java.getDeclaredMethod("writeRuleList", DataOutputStream::class.java, List::class.java)
            .apply { isAccessible = true }
        val read = RuleCache::class.java.getDeclaredMethod("readRuleList", DataInputStream::class.java)
            .apply { isAccessible = true }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { write.invoke(RuleCache, it, original) }
        val restored = DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use { stream ->
            (read.invoke(RuleCache, stream) as List<*>).filterIsInstance<Rule>().also { assertEquals(-1, stream.read()) }
        }
        assertEquals(original.size, restored.size)
        original.zip(restored).forEach { (before, after) ->
            assertEquals(before.id, after.id)
            assertEquals(before.defaultEnabled, after.defaultEnabled)
            assertEquals(before.groupName, after.groupName)
            assertEquals(before.groupDesc, after.groupDesc)
            assertEquals(before.groupKey, after.groupKey)
            assertEquals(before.nativeVersionCode, after.nativeVersionCode)
            assertEquals(before.nativeVersionName, after.nativeVersionName)
            assertEquals(before.nativeGlobalApps, after.nativeGlobalApps)
            assertEquals(before.actionKind, after.actionKind)
            assertEquals(before.preKeys, after.preKeys)
            assertEquals(before.position, after.position)
            assertEquals(before.nativeSubscriptionId, after.nativeSubscriptionId)
            assertEquals(before.nativeScopeId, after.nativeScopeId)
            assertEquals(before.nativeGroupIndex, after.nativeGroupIndex)
            assertEquals(before.nativeRuleIndex, after.nativeRuleIndex)
            assertEquals(before.scopeKeys, after.scopeKeys)
            assertEquals(before.order, after.order)
            assertEquals(before.priorityActionMaximum, after.priorityActionMaximum)
            assertEquals(before.matchRoot, after.matchRoot)
        }
        assertTrue(restored[0].allowsVersion(101, "one"))
        assertFalse(restored[0].allowsVersion(102, "one"))
        assertTrue(restored[1].allowsVersion(105, "two"))
        assertFalse(restored[2].allowsVersion(101, "one"))
        val globalRules = restored.filter { it.nativeSubscriptionId == 13L }
        assertTrue(globalRules[0].allowsVersion("test.app", 101, "one"))
        assertFalse(globalRules[0].allowsVersion("test.app", 102, "one"))
        assertTrue(globalRules[1].allowsVersion("test.app", 105, "two"))
        assertFalse(globalRules[2].allowsVersion("test.app", 101, "v12"))
        assertFalse(globalRules[3].allowsVersion("test.app", 101, "one"))
        assertFalse(globalRules[3].allowsVersion("disabled.app", null, null))
        assertTrue(globalRules[3].allowsVersion("only.rule", 8, "v2"))
        assertFalse(globalRules[3].allowsVersion("empty.name", 8, "v2"))
        assertTrue(globalRules[3].allowsVersion("cleared.app", 888, "anything"))
    }

    private val globalSubscription = """{id:13,name:'global compat',version:1,globalGroups:[
        {key:3,name:'全局弹窗',apps:[
            {id:'test.app',versionCodes:[101,104,107],excludeVersionCodes:[104],
                versionNames:['one','two','three'],excludeVersionNames:['three']},
            {id:'disabled.app',enable:false},
            {id:'cleared.app',versionCodes:[1],versionNames:['old']}
        ],rules:[
            {matches:'[text="inherited"]'},
            {matches:'[text="code"]',apps:[{id:'test.app',versionCodes:[105,107]}]},
            {matches:'[text="name"]',apps:[
                {id:'test.app',versionName:{pattern:'v[0-9]',include:['v2','v3','v12'],exclude:['v3']}}]},
            {matches:'[text="replaced"]',apps:[
                {id:'test.app',versionCodes:[]},
                {id:'only.rule',versionCodes:[8],versionNames:['v2']},
                {id:'cleared.app',versionCode:{},versionName:{}},
                {id:'empty.name',versionNames:[]},
                {id:'invalid.name',versionName:{pattern:'['}}
            ]}
        ]}
    ]}"""

    private val subscription = """{id:12,name:'compat',version:1,
        globalGroups:[{key:1,name:'全局弹窗',enable:false,rules:[{matches:'[text="global"]'}]}],
        apps:[{id:'test.app',groups:[
            {key:7,name:'功能类-前置',desc:'默认关闭，需用户启用',enable:false,scopeKeys:[8],
                order:-2,priorityActionMaximum:2,matchRoot:true,
                versionCodes:[101,104,107],excludeVersionCodes:[104],
                versionNames:['one','two','three'],excludeVersionNames:['three'],rules:[
                {key:10,action:'none',matches:'[text="ready"]'},
                {key:11,preKeys:10,action:'longClickCenter',matches:'[text="target"]',
                    position:{left:'width/2',top:'height/2'},order:0,priorityActionMaximum:0,matchRoot:false,
                    versionCode:{minimum:105,maximum:107,include:[104,105,106,107,108],exclude:[107]}},
                {key:12,action:'unknown-action',matches:'[text="ignored"]'},
                {key:13,versionCodes:[],matches:'[text="later"]'}]},
            {key:8,name:'普通弹窗',rules:'[text="unrestricted"]'}]}]}"""
}
