package com.sheepskip.app.data

import com.sheepskip.app.engine.Rule
import com.sheepskip.app.engine.SkipType

/** 记录快照优先，旧记录才用当前规则或已存组名补齐类目。 */
internal fun SkipRecord.typeKeys(currentRule: Rule? = null): Set<String> {
    if (hitTypes.isNotEmpty()) return hitTypes
    val type = when {
        skipType.isNotBlank() -> skipType
        category == "splash" && ruleId.startsWith("gkd:global:") -> Settings.GLOBAL_SPLASH_TYPE
        currentRule?.isUnifiedGlobalSplash == true -> Settings.GLOBAL_SPLASH_TYPE
        currentRule != null -> currentRule.skipType.ifEmpty { SkipType.OTHER.key }
        groupName == "开屏广告-全局" -> Settings.GLOBAL_SPLASH_TYPE
        SkipType.byGkdName(groupName) != null -> SkipType.byGkdName(groupName)!!.key
        category == "splash" -> SkipType.SPLASH.key
        category == "popup" -> SkipType.FULL_AD.key
        else -> SkipType.OTHER.key
    }
    return setOf(if (type == Settings.GLOBAL_SPLASH_TYPE) type else SkipType.normalize(type))
}

internal data class SkipHitStats(val count: Int, val lastTime: Long)

/** 命中汇总与广告明细独立，保存每组计数，不保存界面内容或逐次动作明细。 */
@kotlinx.serialization.Serializable
internal data class RuleHitSummary(
    val pkg: String,
    val groupName: String,
    val ruleId: String,
    val skipType: String,
    val count: Int,
    val lastTime: Long
)

@kotlinx.serialization.Serializable
private data class RuleHitDocument(val version: Int = 1, val groups: List<RuleHitSummary>)

internal class RuleHitLedger(private val read: () -> String?, private val write: (String) -> Unit,
    private val history: () -> List<SkipRecord> = { emptyList() }) {
    private var entries: List<RuleHitSummary>? = null
    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    @Synchronized
    fun load(): List<RuleHitSummary> {
        entries?.let { return it }
        val saved = read()
        val loaded = if (saved != null) {
            val document = json.decodeFromString<RuleHitDocument>(saved)
            require(document.version == 1)
            document.groups
        } else {
            var seeded = emptyList<RuleHitSummary>()
            history().forEach { seeded = add(seeded, it) }
            write(json.encodeToString(RuleHitDocument(groups = seeded)))
            seeded
        }
        require(loaded.all { it.count > 0 && it.lastTime >= 0 })
        entries = loaded.toList()
        return checkNotNull(entries)
    }

    @Synchronized
    fun record(record: SkipRecord): List<RuleHitSummary> {
        val updated = add(load(), record)
        write(json.encodeToString(RuleHitDocument(groups = updated)))
        entries = updated
        return updated
    }

    private fun add(source: List<RuleHitSummary>, record: SkipRecord): List<RuleHitSummary> {
        val type = record.skipType.ifBlank { record.typeKeys().sorted().firstOrNull().orEmpty() }
        val index = source.indexOfFirst { it.pkg == record.pkg &&
            (if (record.groupName.isNotBlank()) it.groupName == record.groupName else
                it.groupName.isBlank() && it.ruleId == record.ruleId) && it.skipType == type }
        val old = source.getOrNull(index)
        val item = RuleHitSummary(record.pkg, record.groupName, record.ruleId, type,
            ((old?.count ?: 0).toLong() + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            maxOf(old?.lastTime ?: 0L, record.time))
        return source.toMutableList().apply { if (index < 0) add(item) else set(index, item) }
    }
}

internal fun SkipRecord.isAdSkip(currentRule: Rule? = null): Boolean =
    typeKeys(currentRule).any { it in setOf("splash", "global_splash", "full_ad", "local_ad", "segment_ad") }

internal fun hitStatsByType(pkg: String, groups: List<RuleHitSummary>): Map<String, SkipHitStats> =
    groups.filter { it.pkg == pkg }.groupBy { it.skipType }.mapValues { (_, items) ->
        SkipHitStats(items.sumOf { it.count.toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), items.maxOf { it.lastTime })
    }

internal fun hitStatsByGroup(pkg: String, groups: List<RuleHitSummary>, rules: List<Rule>): Map<String, SkipHitStats> {
    val byId = rules.associateBy { it.id }
    return groups.filter { it.pkg == pkg }.groupBy { it.groupName.ifBlank { byId[it.ruleId]?.groupName.orEmpty() } }
        .filterKeys { it.isNotBlank() }.mapValues { (_, items) ->
            SkipHitStats(items.sumOf { it.count.toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), items.maxOf { it.lastTime })
        }
}

internal fun skipStatsByType(pkg: String, records: List<SkipRecord>, rules: List<Rule>): Map<String, SkipHitStats> {
    val byId = rules.associateBy { it.id }
    val stats = HashMap<String, SkipHitStats>()
    records.forEach { record ->
        if (record.pkg != pkg) return@forEach
        record.typeKeys(byId[record.ruleId]).forEach { type ->
            val previous = stats[type]
            stats[type] = SkipHitStats((previous?.count ?: 0) + 1, maxOf(previous?.lastTime ?: 0L, record.time))
        }
    }
    return stats
}

/** 消费成功回执：同次前台开屏只计一次，规则配额和后续动作不受影响。 */
internal class SplashRecordMerger {
    data class Result(val record: SkipRecord, val isNew: Boolean)
    private val recent = LinkedHashMap<Pair<String, String>, SkipRecord>()

    fun merge(record: SkipRecord): Result {
        if (record.category != "splash" || record.splashSession.isEmpty()) return Result(record, true)
        val key = record.pkg to record.splashSession
        val previous = recent[key]
        val merged = record.copy(hitTypes = previous?.typeKeys().orEmpty() + record.typeKeys())
        recent[key] = merged
        if (recent.size > 64) recent.remove(recent.keys.first())
        return Result(merged, previous == null)
    }
}
