package com.sheepskip.app.engine

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import li.gkd.app.subscription.RawSubscriptionParser
import li.gkd.app.subscription.SubscriptionParseException
import org.junit.Assert.*
import org.junit.Test

class GkdNativeLoaderTest {
    @Test fun cacheHeaderRejectsOlderRulesAndChangedPackageFingerprints() {
        fun header(version: Int, signature: String = "apk80|crc-new", schema: Int = 21): DataInputStream {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { d ->
                d.writeInt(0x534B5255); d.writeInt(schema); d.writeUTF(signature); d.writeInt(version)
            }
            return DataInputStream(ByteArrayInputStream(bytes.toByteArray()))
        }
        assertEquals(654, header(654).use { RuleCache.readHeader(it, "apk80|crc-new", 654) })
        assertNull(header(653).use { RuleCache.readHeader(it, "apk80|crc-new", 654) })
        assertNull(header(655).use { RuleCache.readHeader(it, "apk80|crc-new", 654) })
        assertNull(header(654, "apk79|crc-old").use { RuleCache.readHeader(it, "apk80|crc-new", 654) })
        assertNull(header(654, schema = 20).use { RuleCache.readHeader(it, "apk80|crc-new", 654) })
    }

    @Test fun previousSubscriptionKeepsExistingIds() {
        val raw = File("src/test/resources/gkd-v642.json5").readText()
        val loaded = GkdNativeLoader.load(raw)
        assertEquals(667L, loaded.subscriptionId)
        assertEquals(642, loaded.version)
        assertTrue(loaded.appCount > 1_000)
        val all = loaded.byApp.values.flatten() + loaded.global
        val retainedNone = mapOf(
            "gkd:com.dragon.read:18:0:0" to 0,
            "gkd:com.qidian.QDReader:16:0:0" to 10,
            "gkd:com.qidian.QDReader:16:1:0" to 11,
            "gkd:com.qidian.QDReader:16:3:0" to 21,
            "gkd:com.taobao.idlefish:5:5:0" to 50,
        )
        val retainedDefaultOff = "gkd:com.android.settings:1:0:0"
        assertEquals(retainedNone, all.filter { it.actionKind == ActionKind.NONE }.associate { it.id to it.key })
        val defaultOff = all.filter { it.defaultEnabled == false }.single()
        assertEquals(retainedDefaultOff, defaultOff.id)
        assertEquals(ActionKind.CLICK, defaultOff.actionKind)
        val addedIds = retainedNone.keys + retainedDefaultOff
        assertEquals(4_071 + addedIds.size, loaded.ruleCount)

        // 锁定旧加载器对同一 v642 订阅生成的完整 ID 集，避免数量不变但 ID 被替换。
        val previousIds = all.map { it.id }.filterNot { it in addedIds }.sorted()
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(previousIds.joinToString("\n").toByteArray(Charsets.UTF_8))
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        assertEquals("1d2ab62e74e9b264f3517430673def5adacddd2a80518ed327ebb02387b1cd81", digest)
        val bili = loaded.byApp.getValue("tv.danmaku.bili").single { it.id == "gkd:tv.danmaku.bili:32:0:0" }
        assertTrue(bili.matchSelector.contains("video_container"))
        assertTrue(loaded.byApp.getValue("com.tencent.mm").any { it.id == "gkd:com.tencent.mm:0:1:0" && it.actionDelayMs == 300L })
        val damai = loaded.byApp.getValue("cn.damai").single { it.id == "gkd:cn.damai:0:0:0" }
        assertEquals("[vid=\"homepage_advert_pb\"]", damai.matchSelector)
        val pdd = loaded.byApp.getValue("com.xunmeng.pinduoduo").single { it.id == "gkd:com.xunmeng.pinduoduo:2:0:0" }
        assertEquals(ActionKind.BACK, pdd.actionKind)
        assertTrue(pdd.matchSelector.contains("开心收下"))
        assertTrue(pdd.excludeAllMatches.single().contains("我的订单"))
        val duplicates = all.groupBy { it.id }.filterValues { it.size > 1 }
        assertTrue(duplicates.entries.joinToString("\n") { (id, rules) ->
            "$id: " + rules.joinToString(" | ") { "${it.groupKey}/${it.groupName} ${it.matchSelector}" }
        }, duplicates.isEmpty())
    }

    @Test fun currentBundledSubscriptionLoadsAllAdaptedDefinitionsWithUniqueIds() {
        val raw = File("src/main/assets/gkd.json5").readText()
        val loaded = GkdNativeLoader.load(raw)
        assertEquals(667L, loaded.subscriptionId)
        assertEquals(657, loaded.version)
        assertEquals(1019, loaded.appCount)
        assertTrue(loaded.ruleCount >= 4133)
        val all = loaded.byApp.values.flatten() + loaded.global
        assertEquals(all.size, all.map { it.id }.toSet().size)

        val newIds = setOf(
            "gkd:com.dragon.read:22:0:0", "gkd:com.dragon.read:22:1:0",
            "gkd:com.feeyo.vz.pro.cdm:1:0:0", "gkd:com.feeyo.vz.pro.cdm:1:1:0",
            "gkd:com.jingdong.app.mall:18:0:0", "gkd:com.kuaishou.nebula:11:0:0",
            "gkd:com.kuangxiangciweimao.novel:3:0:0", "gkd:com.kuangxiangciweimao.novel:3:1:0",
            "gkd:com.kuangxiangciweimao.novel:4:0:0", "gkd:com.sina.weibo:31:0:0",
            "gkd:com.tencent.mobileqq:25:0:0", "gkd:com.xcgl.chengla:1:0:0",
            "gkd:com.xlkj.international.sunri:1:0:0", "gkd:tv.danmaku.bili:35:0:0",
            "gkd:cn.luowice.anxiaojia:1:8:0",
        )
        val ids = all.mapTo(mutableSetOf()) { it.id }
        assertTrue(ids.containsAll(newIds))
        val baseIds = (ids - newIds).sorted().joinToString("\n")
        val digest = MessageDigest.getInstance("SHA-256").digest(baseIds.toByteArray(Charsets.UTF_8))
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        // 654 基线及657稳定键新增之外的完整身份快照；旧规则逐项核对保留。
        assertEquals("240df4f23529f8363e38ac11cde0ad1e363deb5c5b90ab5937529d0359030777", digest)

        val meta = kotlinx.serialization.json.Json.parseToJsonElement(File("src/main/assets/rules_meta.json").readText())
            as kotlinx.serialization.json.JsonObject
        assertEquals(loaded.subscriptionId.toString(), meta.getValue("gkdId").toString())
        assertEquals(loaded.version.toString(), meta.getValue("gkdVersion").toString())
        val sub = RawSubscriptionParser.parse(raw, preservePositions = true)
        val sourceCount = sub.globalGroups.sumOf { it.rules.size } + sub.apps.sumOf { app -> app.groups.sumOf { it.rules.size } }
        assertEquals(sourceCount.toString(), meta.getValue("ruleCount").toString())
        assertTrue(loaded.byApp.getValue("com.tencent.mm").isNotEmpty())
        assertTrue(loaded.byApp.getValue("com.sina.weibo").isNotEmpty())
        assertTrue(loaded.global.isNotEmpty())
    }

    @Test fun collidingFallbackGroupsKeepAnAliasOnlyForOldDisables() {
        val raw = """{id:1,name:'test',version:1,
            globalGroups:[{key:-1,name:'old',rules:[{matches:'[text="global old"]'}]},
                {key:0,name:'new',rules:[{matches:'[text="global new"]'}]}],
            apps:[{id:'test.app',groups:[{key:-1,name:'old',rules:{anyMatches:['[text="a"]','[text="b"]']}},
            {key:0,name:'new',rules:'[text="c"]'},{key:-2,name:'uncontested',rules:'[text="d"]'}]}]}"""
        val loaded = GkdNativeLoader.load(raw)
        val rules = loaded.byApp.getValue("test.app")
        assertEquals(listOf("gkd:test.app:-1:0:0", "gkd:test.app:-1:0:1", "gkd:test.app:0:0:0", "gkd:test.app:2:0:0"), rules.map { it.id })
        assertEquals(listOf("gkd:test.app:0:0:0", "gkd:test.app:0:0:1", null, null), rules.map { it.legacyDisableId })
        assertEquals(listOf("gkd:global:-1:0:0", "gkd:global:0:0:0"), loaded.global.map { it.id })
        assertEquals(listOf("gkd:global:0:0:0", null), loaded.global.map { it.legacyDisableId })
    }

    @Test fun explicitNodeActionsKeepTheirIdentityAndIgnoreCoordinates() {
        val raw = """{id:1,name:'test',version:1,apps:[{id:'test.app',groups:[{key:9,name:'test',rules:[
            {key:1,matches:'[text="a"]',action:'clickNode',position:{left:'width/2',top:'height/2'}},
            {key:2,matches:'[text="b"]',action:'longClickNode',position:{left:'width/2',top:'height/2'}},
            {key:3,matches:'[text="c"]',action:'unknownNodeAction'},
            {key:4,matches:'[text="d"]',action:'click',position:{left:'width/2',top:'height/2'}}
        ]}]}]}"""
        val rules = GkdNativeLoader.load(raw).byApp.getValue("test.app")
        assertEquals(listOf(1, 2, 4), rules.map { it.key })
        assertEquals(listOf("CLICK_NODE", "LONG_CLICK_NODE", "CLICK"), rules.map { it.actionKind.name })
        assertNull(rules[0].position)
        assertNull(rules[1].position)
        assertNotNull(rules[2].position)
        val write = RuleCache::class.java.getDeclaredMethod("writeRule", DataOutputStream::class.java, Rule::class.java)
            .apply { isAccessible = true }
        val read = RuleCache::class.java.getDeclaredMethod("readRule", DataInputStream::class.java)
            .apply { isAccessible = true }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { stream -> rules.forEach { write.invoke(RuleCache, stream, it) } }
        DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use { stream ->
            for (rule in rules) {
                val restored = read.invoke(RuleCache, stream) as Rule
                assertEquals(rule.actionKind, restored.actionKind)
                assertEquals(rule.position, restored.position)
            }
            assertEquals(-1, stream.read())
        }
    }

    @Test fun ruleCacheCodecKeepsDisableAliasesAndNativeCooldowns() {
        val raw = """{id:1,name:'test',version:1,apps:[{id:'test.app',groups:[
            {key:-1,name:'old',matchTime:500,actionMaximum:2,rules:[{matches:'[text="a"]',actionCd:0,matchTime:0,actionMaximum:0},{matches:'[text="b"]',actionCd:500}]},
            {key:0,name:'new',rules:'[text="c"]'}]}]}"""
        val rules = GkdNativeLoader.load(raw).byApp.getValue("test.app")
        val cacheClass = RuleCache::class.java
        val write = cacheClass.getDeclaredMethod("writeRule", DataOutputStream::class.java, Rule::class.java)
            .apply { isAccessible = true }
        val read = cacheClass.getDeclaredMethod("readRule", DataInputStream::class.java)
            .apply { isAccessible = true }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { stream -> rules.forEach { write.invoke(RuleCache, stream, it) } }
        val restored = DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use { stream ->
            List(rules.size) { read.invoke(RuleCache, stream) as Rule }.also { assertEquals(-1, stream.read()) }
        }
        assertEquals(rules.map { it.id }, restored.map { it.id })
        assertEquals(listOf("gkd:test.app:0:0:0", "gkd:test.app:0:1:0", null), restored.map { it.legacyDisableId })
        assertEquals(listOf(0L, 500L, 1_000L), restored.map { it.nativeActionCdMs })
        assertEquals(listOf(0L, 500L, null), restored.map { it.nativeMatchTimeMs })
        assertEquals(listOf(0, 2, null), restored.map { it.nativeActionMaximum })
        assertEquals(listOf(0L, 500L, 1_000L), restored.map { it.actionCooldownMs(1_000L) })
    }

    @Test fun nativeAlternativesShareQuotaCooldownAndWakeStateWithinOneRawRule() {
        val rules = loadAlternatives().byApp.getValue("test.app")
        val (a, b, nextA, nextB) = rules
        assertEquals(listOf("gkd:test.app:2:0:0", "gkd:test.app:2:0:1", "gkd:test.app:2:1:0", "gkd:test.app:2:1:1"), rules.take(4).map { it.id })
        assertTrue(a.sharesActionStateWith(b))
        assertTrue(nextA.sharesActionStateWith(nextB))
        assertFalse(a.sharesActionStateWith(nextA))
        assertEquals(a.matchStateId, b.matchStateId)
        assertNotEquals(b.matchStateId, nextA.matchStateId)
        assertNull(rules[4].nativeAlternativesId)
        assertEquals(1, rules[4].anyContextSelectors.size)
        assertEquals(listOf(1), nextA.preKeys)
        a.wakeAt = 1_000L
        a.lastMatched = true
        a.actionCount = 1
        a.lastActionAt = 2_000L
        assertTrue(b.lastMatched)
        assertEquals(1_000L, b.wakeAt)
        assertEquals(1, b.actionCount)
        assertFalse(b.nativeAlternativeActionAllowed(2_499L, 1, 0L))
        assertTrue(b.nativeAlternativeActionAllowed(2_500L, 1, 0L))
        b.actionCount++
        assertFalse(a.nativeAlternativeActionAllowed(5_000L, 1, 0L))
        b.dormant = true
        assertTrue(a.dormant)
        assertTrue(nextA.nativeAlternativeActionAllowed(2_100L, 1, 0L))
        assertEquals(0, nextA.actionCount)
        nextA.actionCount++
        assertFalse(nextB.nativeAlternativeActionAllowed(3_000L, 1, 0L))
    }

    @Test fun cacheRestoresSharedIdentityButNotOldQuotaOrOtherLayerState() {
        val first = loadAlternatives().byApp.getValue("test.app")
        val second = loadAlternatives().byApp.getValue("test.app")
        val other = loadAlternatives(2).byApp.getValue("test.app")
        assertEquals(first[0].id, second[0].id)
        assertEquals(first[0].id, other[0].id)
        assertNotEquals(first[0].matchStateId, second[0].matchStateId)
        assertNotEquals(first[0].matchStateId, other[0].matchStateId)
        first[0].actionCount = 2
        first[0].lastActionAt = 3_000L
        first[0].wakeAt = 2_000L
        first[0].dormant = true
        val write = RuleCache::class.java.getDeclaredMethod("writeRuleList", DataOutputStream::class.java, List::class.java)
            .apply { isAccessible = true }
        val read = RuleCache::class.java.getDeclaredMethod("readRuleList", DataInputStream::class.java)
            .apply { isAccessible = true }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { write.invoke(RuleCache, it, first + second + other) }
        val restored = DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use { stream ->
            (read.invoke(RuleCache, stream) as List<*>).filterIsInstance<Rule>().also { assertEquals(-1, stream.read()) }
        }
        assertEquals((first + second + other).map { it.nativeAlternativesId }, restored.map { it.nativeAlternativesId })
        val (a, b) = restored
        assertTrue(b.sharesActionStateWith(a))
        assertFalse(a.sharesActionStateWith(first[0]))
        assertFalse(a.sharesActionStateWith(restored[first.size]))
        assertFalse(a.sharesActionStateWith(restored[first.size + second.size]))
        assertFalse(b.dormant)
        assertEquals(0L, b.lastActionAt)
        assertEquals(0L, b.wakeAt)
        assertEquals(0, b.actionCount)
        a.actionCount++
        assertEquals(1, b.actionCount)
        assertEquals(0, restored[first.size].actionCount)
    }

    @Test fun alternativeDelayRechecksOnlyCurrentEligibleBranchesAndTheSamePage() {
        val rules = loadAlternatives().byApp.getValue("test.app")
        val a = rules[0]
        val b = rules[1]
        val otherLoad = loadAlternatives().byApp.getValue("test.app")[0]
        a.wakeAt = 1_000L
        val context = ActionDelayContext("test.app", 4, a.wakeAt, 900L)
        // At expiry a is no longer eligible; another load has the same public ID as a.
        val eligible = listOf(b, rules[2], otherLoad).filter { it.sharesActionStateWith(a) }
        assertEquals(listOf(b.id), eligible.map { it.id })
        assertEquals(300L, b.actionDelayMs)
        assertTrue(context.matches("test.app", 4, b.wakeAt, 900L))
        assertFalse(context.matches("other.app", 4, b.wakeAt, 900L))
        assertFalse(context.matches("test.app", 5, b.wakeAt, 900L))
        assertFalse(context.matches("test.app", 4, b.wakeAt, 901L))
        b.wakeAt++
        assertFalse(context.matches("test.app", 4, a.wakeAt, 900L))
    }

    @Test fun staleVerificationCannotRefundAnotherAlternativeInANewQuotaEpoch() {
        val (a, b) = loadAlternatives().byApp.getValue("test.app")
        a.actionCount++
        val originalEpoch = a.actionState.quotaEpoch
        b.resetActionQuota()
        b.actionCount++
        a.refundMissedAction(originalEpoch)
        assertEquals(1, b.actionCount)
        a.refundMissedAction(b.actionState.quotaEpoch)
        a.refundMissedAction(b.actionState.quotaEpoch)
        assertEquals(0, b.actionCount)
    }

    private fun loadAlternatives(id: Int = 1) = GkdNativeLoader.load("""
        {id:$id,name:'test',version:1,apps:[{id:'test.app',groups:{key:2,name:'popup',rules:[
            {key:1,anyMatches:['[text="a"]','[text="b"]'],actionMaximum:2,actionCd:500,actionDelay:300},
            {key:2,preKeys:1,anyMatches:['[text="next a"]','[text="next b"]']},
            {matches:'[text="target"]',anyMatches:'[text="context"]'}
        ]}}]}
    """.trimIndent())

    @Test fun nativeShorthandsAndNullableFields() {
        val raw = """{id:1,name:'test',version:1,apps:[{id:'test.app',groups:{key:3,name:'popup',cd:500,delay:300,
            rules:[['[text="context"]','[text="target"]'],{key:4,preKeys:0,matches:'[text="next"]',delay:0,cd:0},
            {key:4,matches:'[text="duplicate"]'},{matches:'[text="last"]'}]}}]}"""
        val rules = GkdNativeLoader.load(raw).byApp.getValue("test.app")
        assertEquals(3, rules.size)
        assertEquals(listOf("[text=\"context\"]"), rules.first().contextSelectors)
        assertEquals("[text=\"target\"]", rules.first().matchSelector)
        assertEquals(500L, rules.first().actionCooldownMs(1_000L))
        assertEquals(300L, rules.first().actionDelayMs)
        assertEquals(listOf(0), rules[1].preKeys)
        assertEquals(0L, rules[1].actionDelayMs)
        assertEquals(0L, rules[1].actionCooldownMs(1_000L))
        assertEquals("gkd:test.app:3:3:0", rules.last().id)
        assertEquals(2_000L, rules.first().copy(nativeActionCdMs = null, actionCdS = 2).actionCooldownMs(0))
        assertEquals(1_000L, rules.first().copy(nativeActionCdMs = null).actionCooldownMs(1_000L))
    }

    @Test fun missingActionParametersKeepUnlimitedMaximumAndDefaultCooldown() {
        val rules = GkdNativeLoader.load("""{id:1,name:'test',version:1,apps:[{id:'test.app',groups:{key:1,name:'test',rules:[
            {matches:'[text="unlimited"]'},
            {actionMaximum:0,matches:'[text="disabled"]'},
            {actionMaximum:1,matches:'[text="once"]'}
        ]}}]}""").byApp.getValue("test.app")
        assertEquals(listOf(null, 0, 1), rules.map { it.nativeActionMaximum })
        assertEquals(listOf(0, 0, 1), rules.map { it.actionMax })
        assertEquals(listOf(1_000L, 1_000L, 1_000L), rules.map { it.nativeActionCdMs })
        assertTrue(rules.all { it.groupMax == 0 })
    }

    @Test fun actionParametersInheritSameGroupRawRulesEvenWithoutAdaptedTargets() {
        val rules = GkdNativeLoader.load("""{id:1,name:'test',version:1,apps:[{id:'test.app',groups:{
            key:1,name:'test',actionMaximum:7,actionCd:700,actionMaximumKey:1,actionCdKey:1,rules:[
                {key:1,actionMaximum:3,actionCd:300},
                {key:2,actionMaximum:5,actionCd:500},
                {matches:'[text="group keys"]'},
                {actionMaximumKey:2,actionCdKey:2,matches:'[text="rule keys"]'}
            ]}}]}""").byApp.getValue("test.app")
        assertEquals(2, rules.size)
        assertEquals(listOf(1, 2), rules.map { it.actionMaximumKey })
        assertEquals(listOf(1, 2), rules.map { it.actionCdKey })
        assertEquals(listOf(3, 5), rules.map { it.nativeActionMaximum })
        assertEquals(listOf(3, 5), rules.map { it.actionMax })
        assertEquals(listOf(300L, 500L), rules.map { it.nativeActionCdMs })
        assertTrue(rules.all { it.groupMax == 0 })
    }

    @Test fun explicitActionParametersOverrideReferencedRawValuesIncludingZero() {
        val rules = GkdNativeLoader.load("""{id:1,name:'test',version:1,apps:[{id:'test.app',groups:{
            key:1,name:'test',actionMaximum:7,actionCd:700,actionMaximumKey:1,actionCdKey:1,rules:[
                {key:1,actionMaximum:3,actionCd:300},
                {actionMaximum:0,actionCd:0,matches:'[text="zero"]'},
                {actionMaximum:1,actionCd:50,matches:'[text="override"]'}
            ]}}]}""").byApp.getValue("test.app")
        assertEquals(listOf(0, 1), rules.map { it.nativeActionMaximum })
        assertEquals(listOf(0, 1), rules.map { it.actionMax })
        assertEquals(listOf(0L, 50L), rules.map { it.nativeActionCdMs })
    }

    @Test fun missingReferencedRawValuesFallBackToGroupParameters() {
        val loaded = GkdNativeLoader.load("""{id:1,name:'test',version:1,apps:[{id:'test.app',groups:{
            key:1,name:'test',actionMaximum:7,actionCd:700,actionMaximumKey:1,actionCdKey:1,rules:[
                {key:1},
                {matches:'[text="raw missing"]'},
                {actionMaximumKey:99,actionCdKey:99,matches:'[text="key missing"]'}
            ]}}],globalGroups:[{key:1,name:'global',actionMaximum:0,actionCd:0,
                rules:[{matches:'[text="group zero"]'}]}]}""")
        val rules = loaded.byApp.getValue("test.app")
        assertEquals(listOf(7, 7), rules.map { it.nativeActionMaximum })
        assertEquals(listOf(7, 7), rules.map { it.actionMax })
        assertEquals(listOf(700L, 700L), rules.map { it.nativeActionCdMs })
        assertTrue(rules.all { it.groupMax == 0 })
        val global = loaded.global.single()
        assertEquals(0, global.nativeActionMaximum)
        assertEquals(0, global.actionMax)
        assertEquals(0L, global.nativeActionCdMs)
        assertEquals(0, global.groupMax)
    }

    @Test fun referencedActionParametersUseRawValuesWithoutRecursiveResolution() {
        val rules = GkdNativeLoader.load("""{id:1,name:'test',version:1,apps:[{id:'test.app',groups:{
            key:1,name:'test',actionMaximum:7,actionCd:700,rules:[
                {key:1,actionMaximumKey:2,actionCdKey:2,matches:'[text="resolved reference"]'},
                {key:2,actionMaximum:4,actionCd:400,matches:'[text="raw source"]'},
                {actionMaximumKey:1,actionCdKey:1,matches:'[text="target"]'}
            ]}}]}""").byApp.getValue("test.app")
        assertEquals(listOf(4, 4, 7), rules.map { it.nativeActionMaximum })
        assertEquals(listOf(4, 4, 7), rules.map { it.actionMax })
        assertEquals(listOf(400L, 400L, 700L), rules.map { it.nativeActionCdMs })
    }

    @Test fun scopeKeysNeverInheritActionParameterValuesFromAnotherGroup() {
        val rules = GkdNativeLoader.load("""{id:1,name:'test',version:1,apps:[{id:'test.app',groups:[
            {key:1,name:'source',rules:{key:9,actionMaximum:2,actionCd:200,matches:'[text="source"]'}},
            {key:2,name:'default',scopeKeys:[1],actionMaximumKey:9,actionCdKey:9,
                rules:{matches:'[text="default"]'}},
            {key:3,name:'fallback',scopeKeys:[1],actionMaximumKey:9,actionCdKey:9,actionMaximum:6,actionCd:600,
                rules:{matches:'[text="fallback"]'}}
        ]}]}""").byApp.getValue("test.app")
        assertEquals(listOf(2, null, 6), rules.map { it.nativeActionMaximum })
        assertEquals(listOf(2, 0, 6), rules.map { it.actionMax })
        assertEquals(listOf(200L, 1_000L, 600L), rules.map { it.nativeActionCdMs })
        assertTrue(rules[0].actionState.sharesCountWith(NativeRuleRuntime.references(rules[1], rules).count))
        assertTrue(rules[0].actionState.sharesCooldownWith(NativeRuleRuntime.references(rules[2], rules).cooldown))
    }

    @Test fun globalRulesInheritExplicitZeroFromSameGroupRawReference() {
        val rules = GkdNativeLoader.load("""{id:1,name:'test',version:1,globalGroups:[{
            key:1,name:'global',actionMaximum:7,actionCd:700,actionMaximumKey:1,actionCdKey:1,rules:[
                {key:1,actionMaximum:0,actionCd:0},
                {matches:'[text="target"]'}
            ]}]}""").global
        val rule = rules.single()
        assertEquals(0, rule.nativeActionMaximum)
        assertEquals(0, rule.actionMax)
        assertEquals(0L, rule.nativeActionCdMs)
        assertEquals(0, rule.groupMax)
        assertFalse(NativeRuleRuntime.actionAllowed(rule, rules, 10_000L))
    }

    @Test fun cacheCodecKeepsResolvedReferencesAndNullableMaximum() {
        val rules = GkdNativeLoader.load("""{id:1,name:'test',version:1,apps:[{id:'test.app',groups:{key:1,name:'test',rules:[
            {key:1,actionMaximum:1,actionCd:250},
            {actionMaximumKey:1,actionCdKey:1,matches:'[text="inherited"]'},
            {actionMaximumKey:1,actionCdKey:1,actionMaximum:0,actionCd:0,matches:'[text="zero"]'},
            {matches:'[text="unlimited"]'}
        ]}}]}""").byApp.getValue("test.app")
        val write = RuleCache::class.java.getDeclaredMethod("writeRuleList", DataOutputStream::class.java, List::class.java)
            .apply { isAccessible = true }
        val read = RuleCache::class.java.getDeclaredMethod("readRuleList", DataInputStream::class.java)
            .apply { isAccessible = true }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { write.invoke(RuleCache, it, rules) }
        val restored = DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use { stream ->
            (read.invoke(RuleCache, stream) as List<*>).filterIsInstance<Rule>().also { assertEquals(-1, stream.read()) }
        }
        assertEquals(listOf(1, 0, null), restored.map { it.nativeActionMaximum })
        assertEquals(listOf(1, 0, 0), restored.map { it.actionMax })
        assertEquals(listOf(250L, 0L, 1_000L), restored.map { it.nativeActionCdMs })
        assertEquals(listOf(1, 1, null), restored.map { it.actionMaximumKey })
        assertEquals(listOf(1, 1, null), restored.map { it.actionCdKey })
        restored[2].actionCount = 10
        assertTrue(NativeRuleRuntime.actionAllowed(restored[2], restored, 10_000L))
        assertFalse(NativeRuleRuntime.actionAllowed(restored[1], restored, 10_000L))
    }

    @Test fun cacheRebuildsOrderedChainsCyclesScopeAndAlternativesWithoutMergingLoads() {
        val raw = """{id:1,name:'test',version:1,apps:[{id:'test.app',groups:[
            {key:1,name:'forward',rules:[
                {key:1,actionMaximumKey:2,actionCdKey:2,anyMatches:['[text="a"]','[text="b"]']},
                {key:2,actionMaximumKey:3,actionCdKey:3,matches:'[text="middle"]'},
                {key:3,matches:'[text="last"]'}]},
            {key:2,name:'scoped backward',scopeKeys:[1],rules:[
                {key:4,actionMaximumKey:3,actionCdKey:3,matches:'[text="scoped"]'},
                {key:5,actionMaximumKey:4,actionCdKey:4,matches:'[text="backward"]'}]},
            {key:3,name:'cycle',rules:[
                {key:6,actionMaximumKey:7,actionCdKey:7,matches:'[text="cycle first"]'},
                {key:7,actionMaximumKey:8,actionCdKey:8,matches:'[text="cycle middle"]'},
                {key:8,actionMaximumKey:6,actionCdKey:6,matches:'[text="cycle last"]'}]}
        ]}]}"""
        val first = GkdNativeLoader.load(raw).byApp.getValue("test.app")
        val second = GkdNativeLoader.load(raw).byApp.getValue("test.app")
        first.forEach { it.actionCount = 99; it.lastActionAt = 99_000L }
        val write = RuleCache::class.java.getDeclaredMethod("writeRuleList", DataOutputStream::class.java, List::class.java)
            .apply { isAccessible = true }
        val read = RuleCache::class.java.getDeclaredMethod("readRuleList", DataInputStream::class.java)
            .apply { isAccessible = true }
        val bytes = ByteArrayOutputStream()
        // 缓存列表顺序可以不同；绑定必须恢复原始组/规则顺序。
        DataOutputStream(bytes).use { write.invoke(RuleCache, it, (first + second).reversed()) }
        val restored = DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use { stream ->
            (read.invoke(RuleCache, stream) as List<*>).filterIsInstance<Rule>().also { assertEquals(-1, stream.read()) }
        }
        assertTrue(restored.all { it.actionCount == 0 && it.lastActionAt == 0L })
        val own = restored.filter { it.nativeScopeId == first.first().nativeScopeId }
        fun byKey(key: Int): Rule = own.first { it.key == key }
        val alternatives = own.filter { it.key == 1 }
        assertEquals(2, alternatives.size)
        assertTrue(alternatives[0].sharesActionStateWith(alternatives[1]))
        byKey(1).actionCount = 1
        byKey(1).lastActionAt = 100L
        byKey(3).actionCount = 3
        byKey(3).lastActionAt = 300L
        assertEquals(1, alternatives[1].actionCount)
        assertEquals(100L, alternatives[1].lastActionAt)
        assertEquals(3, byKey(2).actionCount)
        assertEquals(300L, byKey(2).lastActionAt)
        byKey(5).actionCount++
        byKey(4).lastActionAt = 400L
        assertEquals(4, byKey(3).actionCount)
        assertEquals(4, byKey(4).actionCount)
        assertEquals(400L, byKey(5).lastActionAt)
        byKey(6).actionCount = 6
        byKey(6).lastActionAt = 600L
        byKey(7).actionCount = 7
        byKey(7).lastActionAt = 700L
        assertEquals(6, byKey(8).actionCount)
        assertEquals(600L, byKey(8).lastActionAt)
        repeat(2) { restored.forEach { NativeRuleRuntime.references(it, restored.reversed()) } }
        assertEquals(1, byKey(1).actionCount)
        assertEquals(6, byKey(6).actionCount)
        assertEquals(7, byKey(7).actionCount)
        assertTrue(restored.filter { it.nativeScopeId == second.first().nativeScopeId }.all {
            it.actionCount == 0 && it.lastActionAt == 0L
        })
    }

    @Test fun cacheKeepsOrphanedSharedCellsAfterReferencedTargetsAreReplacedOrRemoved() {
        val native = GkdNativeLoader.load("""{id:1,name:'test',version:1,apps:[{id:'test.app',groups:[
            {key:1,name:'sources',rules:[
                {key:1,matches:'[text="count source"]'},
                {key:2,matches:'[text="cooldown source"]'}]},
            {key:2,name:'retained',scopeKeys:[1],rules:[
                {key:3,actionMaximumKey:1,actionCdKey:2,matches:'[text="a"]'},
                {key:4,actionMaximumKey:1,actionCdKey:2,anyMatches:['[text="b"]','[text="c"]']},
                {key:5,matches:'[text="isolated"]'}]}
        ]}]}""").byApp.getValue("test.app")
        val retained = native.drop(2)
        val brandReplacement = native.first().copy(nativeScopeId = null, nativeSubscriptionId = null,
            nativeGroupIndex = null, nativeRuleIndex = null)
        val merged = retained + brandReplacement
        native[0].actionCount = 99
        native[1].lastActionAt = 99_000L
        val write = RuleCache::class.java.getDeclaredMethod("writeRuleList", DataOutputStream::class.java, List::class.java)
            .apply { isAccessible = true }
        val read = RuleCache::class.java.getDeclaredMethod("readRuleList", DataInputStream::class.java)
            .apply { isAccessible = true }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { write.invoke(RuleCache, it, merged) }
        val restored = DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use { stream ->
            (read.invoke(RuleCache, stream) as List<*>).filterIsInstance<Rule>().also { assertEquals(-1, stream.read()) }
        }
        assertTrue(restored.all { it.actionCount == 0 && it.lastActionAt == 0L })
        val (a, b, c, isolated, replacement) = restored
        a.actionCount++
        b.lastActionAt = 600L
        assertEquals(listOf(1, 1, 1), listOf(a, b, c).map { it.actionCount })
        assertEquals(listOf(600L, 600L, 600L), listOf(a, b, c).map { it.lastActionAt })
        assertEquals(0, isolated.actionCount)
        assertEquals(0L, isolated.lastActionAt)
        assertEquals(0, replacement.actionCount)
        assertEquals(0L, replacement.lastActionAt)
        assertTrue(b.sharesActionStateWith(c))
        assertFalse(a.sharesActionStateWith(b))
        b.resetActionQuota()
        assertEquals(1L, c.actionState.quotaEpoch)
        assertEquals(0L, a.actionState.quotaEpoch)
        assertEquals(listOf(0, 0, 0), listOf(a, b, c).map { it.actionCount })
        NativeRuleRuntime.references(a, restored.reversed()).count.actionCount++
        assertEquals(1, c.actionCount)
    }

    @Test fun globalAppScopeDefaultsRespectExclusionsAndExplicitSystemLauncherExceptions() {
        val rule = GkdNativeLoader.load("""{id:1,name:'测试',version:1,globalGroups:[{
            key:0,name:'开屏广告-全局',apps:[{id:'excluded.app',enable:false},
                {id:'system.allowed',enable:true},{id:'launcher.allowed',enable:true}],
            rules:[{matches:'[text="跳过"]',apps:[{id:'excluded.app',enable:true}]}]
        }]}""").global.single()
        assertTrue(rule.isUnifiedGlobalSplash)
        assertTrue(rule.matchesGlobalApp("ordinary.app", false, false))
        assertFalse(rule.matchesGlobalApp("system.app", true, false))
        assertFalse(rule.matchesGlobalApp("launcher.app", false, true))
        assertFalse(rule.matchesGlobalApp("excluded.app", false, false))
        assertTrue(rule.matchesGlobalApp("system.allowed", true, false))
        assertTrue(rule.matchesGlobalApp("launcher.allowed", true, true))
        assertFalse(rule.matchesGlobalApp("", false, false))
        assertFalse(rule.copy(nativeScopeId = null).isUnifiedGlobalSplash)
    }

    @Test fun builtinSystemCommercialAppsHaveExplicitGlobalSplashScopeButComponentsDoNot() {
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        val global = loaded.global.filter { it.isUnifiedGlobalSplash }
        val allowed = listOf(
            "com.heytap.browser", "com.heytap.themestore", "com.bbk.appstore",
            "com.tencent.southpole.appstore", "com.vivo.game", "com.meizu.media.video",
            "com.hihonor.vmall", "com.miui.systemAdSolution", "com.huawei.hwireader",
        )
        for (pkg in allowed) {
            assertTrue(pkg, global.isNotEmpty() && global.all { it.matchesGlobalApp(pkg, true, false) })
            assertTrue(pkg, global.all { pkg in it.nativeGlobalIncludedApps })
        }
        for (pkg in listOf("com.android.settings", "com.android.systemui", "com.oplus.launcher",
                "com.oplus.camera", "com.coloros.gallery3d", "com.tencent.mm")) {
            assertTrue(pkg, global.none { it.matchesGlobalApp(pkg, true, pkg.endsWith("launcher")) })
        }
        for (pkg in listOf("com.douban.frodo", "com.tencent.mobileqq", "com.coolapk.market", "com.bbk.theme")) {
            assertTrue(pkg, global.none { it.matchesGlobalApp(pkg, false, false) })
            assertTrue(pkg, global.all { it.matchesGlobalApp(pkg, false, false, manuallyEnabled = true) })
        }
        for (pkg in listOf("com.excean.gspace", "com.mm.android.lc", "com.Qunar", "com.sys.washmashine", "com.UCMobile"))
            assertTrue(pkg, global.all { it.matchesGlobalApp(pkg, false, false) })
        assertTrue(loaded.byApp.getValue("com.heytap.market").any { it.skipType == "splash" })
    }

    @Test fun globalScopeFlagsArePreservedAndExplicitAppEntriesRemainAvailable() {
        val rules = GkdNativeLoader.load("""{id:1,name:'测试',version:1,globalGroups:[
            {key:0,name:'开屏广告-白名单',matchAnyApp:false,apps:[{id:'allowed.app',enable:true}],
                rules:[{matches:'[text="跳过"]',apps:[{id:'rule.only',enable:true}]}]},
            {key:1,name:'开屏广告-系统',matchSystemApp:true,rules:[{matches:'[text="跳过"]'}]},
            {key:2,name:'开屏广告-桌面',matchLauncher:true,rules:[{matches:'[text="跳过"]'}]}
        ]}""").global
        assertFalse(rules[0].matchesGlobalApp("ordinary.app", false, false))
        assertFalse(rules[0].matchesGlobalApp("rule.only", false, false))
        assertTrue(rules[0].matchesGlobalApp("allowed.app", true, true))
        assertTrue(rules[1].matchesGlobalApp("system.app", true, false))
        assertFalse(rules[1].matchesGlobalApp("system.launcher", true, true))
        assertTrue(rules[2].matchesGlobalApp("launcher.app", false, true))
        assertFalse(rules[2].matchesGlobalApp("system.launcher", true, true))
    }

    @Test fun obsoleteRuleScopeFlagsNeverOverrideTheNativeGroupScope() {
        val rules = GkdNativeLoader.load("""{id:1,name:'测试',version:1,globalGroups:[{
            key:0,name:'开屏广告-全局',matchAnyApp:false,matchSystemApp:true,matchLauncher:true,
            apps:[{id:'excluded',enable:false},{id:'listed'}],rules:[
                {matches:'[text="继承"]'},
                {matches:'[text="覆盖"]',matchAnyApp:true,matchSystemApp:false,matchLauncher:false}
            ]}]}""").global
        assertEquals(listOf(false, false), rules.map { it.matchAnyApp })
        assertEquals(listOf(true, true), rules.map { it.matchSystemApp })
        assertEquals(listOf(true, true), rules.map { it.matchLauncher })
        assertTrue(rules.none { it.matchesGlobalApp("ordinary", false, false) })
        assertTrue(rules.all { it.matchesGlobalApp("listed", true, true) })
        assertTrue(rules.none { it.matchesGlobalApp("excluded", false, false) })
    }

    @Test fun nativeGlobalStaticAppGroupExclusionsRespectPrefixIgnoreAndSubscriptionScope() {
        val rules = GkdNativeLoader.load("""{id:1,name:'测试',version:1,globalGroups:[
            {key:0,name:'开屏广告-全局',disableIfAppGroupMatch:'开屏广告',rules:[{matches:'[text="跳过"]'}]},
            {key:1,name:'开屏广告-完整',disableIfAppGroupMatch:'',rules:[{matches:'[text="跳过"]'}]},
            {key:2,name:'开屏广告-无抑制',rules:[{matches:'[text="跳过"]'}]}
        ],apps:[
            {id:'dedicated',groups:[{key:0,name:'开屏广告-位置',enable:false,rules:[{matches:'[text="专属"]'}]}]},
            {id:'ignored',groups:[{key:0,name:'开屏广告-位置',ignoreGlobalGroupMatch:true,rules:[{matches:'[text="专属"]'}]}]},
            {id:'full',groups:[{key:0,name:'开屏广告-完整匹配',rules:[{matches:'[text="专属"]'}]}]}
        ]}""").global
        assertEquals(setOf("dedicated", "full"), rules[0].nativeGlobalExcludedApps)
        assertEquals(setOf("full"), rules[1].nativeGlobalExcludedApps)
        assertTrue(rules[2].nativeGlobalExcludedApps.isEmpty())
        assertFalse("订阅同名组默认排除，用户显式开启才能覆盖", rules[0].matchesGlobalApp("dedicated", false, false))
        assertTrue(rules[0].matchesGlobalApp("dedicated", false, false, manuallyEnabled = true))
        assertTrue(rules[0].matchesGlobalApp("ignored", false, false))
        assertTrue(rules[2].matchesGlobalApp("dedicated", false, false))
        val other = GkdNativeLoader.load("""{id:2,name:'另一订阅',version:1,globalGroups:[
            {key:0,name:'开屏广告-全局',disableIfAppGroupMatch:'开屏广告',rules:[{matches:'[text="跳过"]'}]}
        ]}""").global.single()
        assertTrue(other.matchesGlobalApp("dedicated", false, false))
    }

    @Test fun nativeGlobalScopeFlagsAndAppExceptionsSurviveRuleCacheRoundTrip() {
        val rules = GkdNativeLoader.load("""{id:1,name:'测试',version:1,globalGroups:[
            {key:0,name:'开屏广告-全局',matchAnyApp:false,matchSystemApp:true,matchLauncher:true,
                disableIfAppGroupMatch:'开屏广告',
                apps:[{id:'denied',enable:false},{id:'allowed'}],rules:[{matches:'[text="跳过"]'}]},
            {key:1,name:'开屏广告-默认',rules:[{matches:'[text="Skip"]'}]}
        ],apps:[{id:'dedicated',groups:[{key:0,name:'开屏广告-专属',rules:[{matches:'[text="专属"]'}]}]}]}""").global
        val write = RuleCache::class.java.getDeclaredMethod("writeRuleList", DataOutputStream::class.java, List::class.java)
            .apply { isAccessible = true }
        val read = RuleCache::class.java.getDeclaredMethod("readRuleList", DataInputStream::class.java)
            .apply { isAccessible = true }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { write.invoke(RuleCache, it, rules) }
        val restored = DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use { stream ->
            (read.invoke(RuleCache, stream) as List<*>).filterIsInstance<Rule>().also { assertEquals(-1, stream.read()) }
        }
        assertEquals(rules.map { listOf(it.matchAnyApp, it.matchSystemApp, it.matchLauncher) },
            restored.map { listOf(it.matchAnyApp, it.matchSystemApp, it.matchLauncher) })
        assertTrue(restored.all { it.isUnifiedGlobalSplash })
        assertEquals(rules.map { it.nativeGlobalIncludedApps }, restored.map { it.nativeGlobalIncludedApps })
        assertEquals(rules.map { it.nativeGlobalExcludedApps }, restored.map { it.nativeGlobalExcludedApps })
        for (pkg in listOf("ordinary", "denied", "allowed", "dedicated")) {
            for (system in listOf(false, true)) for (launcher in listOf(false, true)) {
                assertEquals(rules.map { it.matchesGlobalApp(pkg, system, launcher) },
                    restored.map { it.matchesGlobalApp(pkg, system, launcher) })
            }
        }
    }

    @Test fun globalSplashFallbackPreservesExplicitMembershipAndOriginalExclusionMetadata() {
        val raw = """{id:1,name:'测试',version:1,globalGroups:[
            {key:0,name:'开屏广告-全局',disableIfAppGroupMatch:'开屏广告',matchAnyApp:false,
                apps:[{id:'group.member'},{id:'with.splash',enable:true}],
                rules:[{matches:'[text="跳过"]',apps:[{id:'rule.only',activityIds:['.Main']}]}]}
        ],apps:[
            {id:'with.splash',groups:[{key:0,name:'开屏广告-专属',rules:[{matches:'[text="跳过"]'}]}]},
            {id:'ignored',groups:[{key:0,name:'开屏广告-特例',ignoreGlobalGroupMatch:true,rules:[{matches:'[text="跳过"]'}]}]}
        ]}"""
        val rule = GkdNativeLoader.load(raw).global.single()
        assertTrue(rule.matchesGlobalApp("group.member", true, true))
        assertFalse(rule.matchesGlobalApp("rule.only", false, false))
        assertFalse(rule.matchesGlobalApp("with.splash", false, false))
        assertTrue(rule.matchesGlobalApp("with.splash", false, false, manuallyEnabled = true))
        assertEquals(setOf("with.splash"), rule.nativeGlobalExcludedApps)
        assertFalse("ignoreGlobalGroupMatch不能进入静态排除", "ignored" in rule.nativeGlobalExcludedApps)
        assertTrue(GkdNativeLoader.load(raw.replace("matchAnyApp:false", "matchAnyApp:true"))
            .global.single().matchesGlobalApp("ignored", false, false))
    }

    @Test fun invalidNativeFieldHasSourcePath() {
        val raw = """{id:1,name:'test',version:1,apps:[{id:'test.app',groups:{key:0,name:'popup',rules:{preKeys:'bad'}}}]}"""
        val error = assertThrows(SubscriptionParseException::class.java) { RawSubscriptionParser.parse(raw) }
        assertTrue(error.path.endsWith(".rules.preKeys"))
    }
}
