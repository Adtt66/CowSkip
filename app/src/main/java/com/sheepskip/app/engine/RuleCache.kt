package com.sheepskip.app.engine
import com.sheepskip.app.data.RunLog

import android.content.Context
import li.gkd.app.subscription.RawSubscription
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * 规则库的磁盘缓存。
 *
 * 为什么需要：`assets/` 里四份规则共 1.5MB / 1.4 万条，用 `JSONObject` 逐条解析
 * 实测要 2~5 秒（拆分日志：`rules_gkd.json` 光 `JSONObject(text)` 就 950ms，
 * 而构造 Rule + 编译选择器只有 102ms）。每次冷启动都重算一遍，后台线程虽然不阻塞
 * 主线程了，但仍会占着 CPU，用户刚点开应用就滑动时能测到 30%+ 的掉帧。
 *
 * 做法：把**解析后的规则字段**（不含选择器对象）写成紧凑二进制。读回来时重建 Rule
 * 并重新 compile()——编译只占 100~200ms，比 JSON 解析便宜一个数量级，也不用让
 * Selector / AttrCond 这些核心匹配器实现 Serializable（风险大得多）。
 *
 * 失效条件见 [signature]：规则库随 APK 发版，APK 一更新就重建；
 * 用户明确要求「只有规则库更新（数量变化）才考虑重载」。
 */
object RuleCache {

    private const val MAGIC = 0x534B5255   // "SKRU"
    // v2: 新增 RulePosition(pos) 四个方向表达式的持久化
    // v19：保留原生全局组范围、显式纳入和同订阅专属组静态让位。
    // v20：短格式显式cd=0/n=0需重新解析，不能沿用旧缓存丢失的缺省信息。
    // v21: brand assets are native documents, loaded outside the baseline UI cache.
    private const val VERSION = 21
    private const val FILE = "rules_cache.bin"

    private val ASSETS = listOf(
        "rules_meta.json", "gkd.json5", "rules_gkd.json", "rules_gkd_inapp.json",
        "rules_brand.json", "rules_features.json5"
    )

    private fun file(context: Context) =
        File(File(context.filesDir, "sheepskip").apply { mkdirs() }, FILE)

    /**
     * 规则库签名。
     *
     * APK 的 lastUpdateTime 覆盖「装了新版本」（规则库随应用发版，没有联网更新）；
     * 五份 assets 的长度覆盖「规则条数 / 内容变化」。两者任一不同就重建缓存。
     * 只做 assets.open().available()，不读内容，耗时可忽略。
     */
    fun signature(context: Context): String {
        val updated = try {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        } catch (_: Exception) {
            0L
        }
        // 逐份算 CRC：规则条数变了、或某条改了字但长度没变，都能认出来。
        // 只读流不解析，1.5MB 大约十几毫秒，比 JSONObject 解析便宜两个数量级。
        val fingerprints = ASSETS.joinToString(",") { assetFingerprint(context, it) }
        /*
         * 本机增量规则库也要进签名（2026-11-17）。
         *
         * 它不在 assets 里，是 `files/sheepskip/gkd_local.json` —— 用户在本机
         * 录制/固化/手工改的规则都落在这儿。不算进签名的话，用户改完规则
         * 缓存照样命中，改动永远不生效。
         */
        val local = localFingerprint(context)
        return "$updated|$fingerprints|$local"
    }

    /** 本机增量规则库的内容指纹（长度 + CRC），读不到就当 missing。 */
    private fun localFingerprint(context: Context): String = try {
        val f = java.io.File(context.filesDir, "sheepskip/gkd_local.json")
        if (!f.exists()) {
            "missing"
        } else {
            val crc = java.util.zip.CRC32()
            f.inputStream().use { input ->
                val buf = ByteArray(16 * 1024)
                var len = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    crc.update(buf, 0, n)
                    len += n
                }
                "$len:${crc.value}"
            }
        }
    } catch (_: Exception) {
        "missing"
    }

    private fun assetFingerprint(context: Context, name: String): String = try {
        context.assets.open(name).use { input ->
            val crc = java.util.zip.CRC32()
            val buf = ByteArray(16 * 1024)
            var len = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                crc.update(buf, 0, n)
                len += n
            }
            "$len:${crc.value}"
        }
    } catch (_: Exception) {
        "missing"
    }

    /**
     * 命中返回缓存里的 gkdVersion，未命中 / 签名不符 / 文件损坏返回 null。
     * 失败时保证 repo 里是干净的（不会留半份数据）。
     */
    /** 先校验全部头字段，旧版或不属于当前包的缓存不能发布到仓库。 */
    internal fun readHeader(d: DataInputStream, expectedSig: String, expectedRuleVersion: Int): Int? {
        if (d.readInt() != MAGIC || d.readInt() != VERSION) return null
        if (d.readUTF() != expectedSig) return null
        val cachedVersion = d.readInt()
        return cachedVersion.takeIf { it == expectedRuleVersion }
    }

    fun read(context: Context, expectedSig: String, repo: RuleRepository, expectedRuleVersion: Int): Int? {
        val f = file(context)
        if (!f.exists()) return null
        val t0 = System.currentTimeMillis()
        return try {
            DataInputStream(BufferedInputStream(f.inputStream())).use { d ->
                val version = readHeader(d, expectedSig, expectedRuleVersion) ?: run {
                    RunLog.i("CACHE invalidated: header_or_rule_version_mismatch expected=$expectedRuleVersion")
                    return null
                }
                val byApp = d.readRuleMap()
                val global = d.readRuleList()
                val lttByApp = d.readRuleMap()
                val lttGlobal = d.readRuleList()
                val t1 = System.currentTimeMillis()

                /*
                 * 2026-11-12：命中缓存后**不再全量编译选择器**。
                 * 缓存故意不序列化 Selector，原来每次启动都要把 4349 条重新编译一遍；
                 * 现在由 RuleEngine.collectCandidates 在应用首次进前台时按需编译它自己那部分。
                 */
                RunLog.i("CACHE read deserialize=${t1 - t0}ms lazy-compile")

                repo.gkdByApp.clear(); repo.gkdByApp.putAll(byApp)
                repo.gkdGlobal.clear(); repo.gkdGlobal.addAll(global)
                repo.lttByApp.clear(); repo.lttByApp.putAll(lttByApp)
                repo.lttGlobal.clear(); repo.lttGlobal.addAll(lttGlobal)
                version
            }
        } catch (e: Exception) {
            RunLog.w("CACHE read failed, fallback to parse: ${e.message}")
            repo.gkdByApp.clear(); repo.gkdGlobal.clear()
            repo.lttByApp.clear(); repo.lttGlobal.clear()
            // 缓存坏了就删掉，下次别再反复读到同一份坏数据
            runCatching { f.delete() }
            null
        }
    }

    /** 写缓存。先写 .tmp 再原子替换，写坏了不影响下次回退到正常解析。 */
    fun write(context: Context, sig: String, repo: RuleRepository) {
        val f = file(context)
        val tmp = File(f.parentFile, "$FILE.tmp")
        try {
            DataOutputStream(BufferedOutputStream(tmp.outputStream())).use { d ->
                d.writeInt(MAGIC)
                d.writeInt(VERSION)
                d.writeUTF(sig)
                d.writeInt(repo.gkdVersion)
                d.writeRuleMap(repo.gkdByApp)
                d.writeRuleList(repo.gkdGlobal)
                d.writeRuleMap(repo.lttByApp)
                d.writeRuleList(repo.lttGlobal)
            }
            if (f.exists() && !f.delete()) return
            if (!tmp.renameTo(f)) runCatching { tmp.delete() }
        } catch (e: Exception) {
            RunLog.w("CACHE write failed: ${e.message}")
            runCatching { tmp.delete() }
        }
    }

    // ---------- 紧凑二进制编解码 ----------

    private fun DataOutputStream.writeStr(s: String?) {
        writeBoolean(s != null)
        if (s != null) writeUTF(s)
    }

    private fun DataInputStream.readStr(): String? = if (readBoolean()) readUTF() else null

    private fun DataOutputStream.writeStrList(v: List<String>?) {
        if (v == null) {
            writeInt(-1); return
        }
        writeInt(v.size)
        v.forEach { writeUTF(it) }
    }

    private fun DataInputStream.readStrList(): List<String>? {
        val n = readInt()
        if (n < 0) return null
        return List(n) { readUTF() }
    }

    private fun DataOutputStream.writeIntList(v: List<Int>) {
        writeInt(v.size)
        v.forEach { writeInt(it) }
    }

    private fun DataInputStream.readIntList(): List<Int> = List(readInt()) { readInt() }

    private fun DataOutputStream.writeNullableInt(value: Int?) {
        writeBoolean(value != null)
        value?.let { writeInt(it) }
    }

    private fun DataInputStream.readNullableInt(): Int? = if (readBoolean()) readInt() else null

    private fun DataOutputStream.writeNullableIntList(value: List<Int>?) {
        writeBoolean(value != null)
        value?.let { writeIntList(it) }
    }

    private fun DataInputStream.readNullableIntList(): List<Int>? = if (readBoolean()) readIntList() else null

    private fun DataOutputStream.writeRule(r: Rule) {
        writeUTF(r.id)
        writeUTF(r.source.name)
        writeUTF(r.category.name)
        writeUTF(r.pkg)
        writeUTF(r.matchSelector)
        writeUTF(r.groupName)
        writeInt(r.groupKey)      // VERSION 6：分组 key（详情页命中统计要用）
        writeInt(r.verCodeMin)    // VERSION 7：版本门控（Int.MIN_VALUE = 不限）
        writeInt(r.verCodeMax)
        writeUTF(r.verNameRegex)
        writeUTF(r.swipeStartX)   // VERSION 7：通用滑动 swipeArg
        writeUTF(r.swipeStartY)
        writeUTF(r.swipeEndX)
        writeUTF(r.swipeEndY)
        writeLong(r.swipeDurationMs)
        writeLong(r.matchDelayMs)   // VERSION 7：GKD matchDelay
        writeUTF(r.skipType)
        writeStr(r.excludeSelector)
        writeStrList(r.activityIds)
        writeIntList(r.preKeys)
        writeBoolean(r.key != null)
        r.key?.let { writeInt(it) }
        writeLong(r.matchTimeMs)
        writeInt(r.actionMax)
        writeLong(r.actionDelayMs)
        writeInt(r.actionCdS)
        writeUTF(r.actionKind.name)
        writeStr(r.actionSelector)
        val gb = r.gestureBounds
        writeInt(gb?.size ?: -1)
        gb?.forEach { writeInt(it) }
        writeBoolean(r.coordPoint != null)
        r.coordPoint?.let { writeFloat(it.first); writeFloat(it.second) }
        writeInt(r.clickTimes)
        writeBoolean(r.forceClick)
        writeUTF(r.appName)
        writeUTF(r.note)
        writeInt(r.disabledApps.size)
        r.disabledApps.forEach { writeUTF(it) }
        writeInt(r.groupMax)
        writeUTF(r.disableIfAppGroupMatch)
        // GKD position: 四个方向各一个可空表达式
        val pos = r.position
        writeBoolean(pos != null)
        if (pos != null) {
            writeStr(pos.left); writeStr(pos.top); writeStr(pos.right); writeStr(pos.bottom)
        }
        // 这两个是 @Transient 的加载期标记，必须一起存，否则全局规则会认不出来
        writeBoolean(r.isGlobalSplash)
        writeBoolean(r.isGlobal)
        writeStrList(r.contextSelectors)
        // GKD 限频 / 休眠元数据（VERSION 4）
        writeUTF(r.resetMatch)
        writeInt(r.actionMaximumKey ?: -1)
        writeInt(r.actionCdKey ?: -1)
        writeLong(r.priorityTimeMs)
        writeLong(r.forcedTimeMs)
        writeBoolean(r.fastQuery)
        // F-120（VERSION 5）：excludeActivityIds / excludeAllMatches
        writeStrList(r.excludeActivityIds)
        writeStrList(r.excludeAllMatches)
        // VERSION 9: anyMatches that coexist with matches.
        writeStrList(r.anyContextSelectors)
        writeBoolean(r.nativeActionCdMs != null)
        r.nativeActionCdMs?.let { writeLong(it) }
        writeStr(r.legacyDisableId)
        writeStr(r.nativeAlternativesId)
        // VERSION 13：保留原生默认开关、完整 matcher 和后续运行时所需的身份参数。
        writeUTF(r.groupDesc)
        writeBoolean(r.defaultEnabled != null)
        r.defaultEnabled?.let { writeBoolean(it) }
        writeBoolean(r.nativeVersionCode != null)
        r.nativeVersionCode?.let {
            writeNullableInt(it.minimum); writeNullableInt(it.maximum)
            writeNullableIntList(it.include); writeNullableIntList(it.exclude)
        }
        writeBoolean(r.nativeVersionName != null)
        r.nativeVersionName?.let {
            writeStr(it.pattern); writeStrList(it.include); writeStrList(it.exclude)
        }
        writeBoolean(r.nativeSubscriptionId != null)
        r.nativeSubscriptionId?.let { writeLong(it) }
        writeStr(r.nativeScopeId)
        writeNullableInt(r.nativeGroupIndex); writeNullableInt(r.nativeRuleIndex)
        writeNullableIntList(r.scopeKeys)
        writeNullableInt(r.order); writeNullableInt(r.priorityActionMaximum)
        writeBoolean(r.matchRoot != null)
        r.matchRoot?.let { writeBoolean(it) }
        // VERSION 14：全局规则按应用合并后的限制，不能扩大默认适用范围。
        writeInt(r.nativeGlobalApps.size)
        r.nativeGlobalApps.forEach { (pkg, app) ->
            writeUTF(pkg)
            writeBoolean(app.enable != null)
            app.enable?.let { writeBoolean(it) }
            writeStrList(app.activityIds); writeStrList(app.excludeActivityIds)
            writeBoolean(app.versionCode != null)
            app.versionCode?.let {
                writeNullableInt(it.minimum); writeNullableInt(it.maximum)
                writeNullableIntList(it.include); writeNullableIntList(it.exclude)
            }
            writeBoolean(app.versionName != null)
            app.versionName?.let {
                writeStr(it.pattern); writeStrList(it.include); writeStrList(it.exclude)
            }
        }
        // VERSION 15：原生显式零与缺省分别编码。
        writeBoolean(r.nativeMatchTimeMs != null)
        r.nativeMatchTimeMs?.let { writeLong(it) }
        writeNullableInt(r.nativeActionMaximum)
        writeBoolean(r.matchAnyApp)
        writeBoolean(r.matchSystemApp)
        writeBoolean(r.matchLauncher)
        writeStrList(r.nativeGlobalIncludedApps.toList())
        writeStrList(r.nativeGlobalExcludedApps.toList())
    }

    private fun DataInputStream.readRule(): Rule {
        // 先全部读成局部变量再构造，避免构造参数求值顺序与写入顺序对不上
        val id = readUTF()
        val source = runCatching { RuleSource.valueOf(readUTF()) }.getOrDefault(RuleSource.GKD)
        val category = runCatching { RuleCategory.valueOf(readUTF()) }.getOrDefault(RuleCategory.POPUP)
        val pkg = readUTF()
        val matchSelector = readUTF()
        val groupName = readUTF()
        val groupKey = readInt()
        val verCodeMin = readInt()
        val verCodeMax = readInt()
        val verNameRegex = readUTF()
        val swipeStartX = readUTF()
        val swipeStartY = readUTF()
        val swipeEndX = readUTF()
        val swipeEndY = readUTF()
        val swipeDurationMs = readLong()
        val matchDelayMs = readLong()
        val skipType = readUTF()
        val excludeSelector = readStr()
        val activityIds = readStrList()
        val preKeys = readIntList()
        val key = if (readBoolean()) readInt() else null
        val matchTimeMs = readLong()
        val actionMax = readInt()
        val actionDelayMs = readLong()
        val actionCdS = readInt()
        val actionKind = runCatching { ActionKind.valueOf(readUTF()) }.getOrDefault(ActionKind.CLICK)
        val actionSelector = readStr()
        val gbSize = readInt()
        val gestureBounds = if (gbSize < 0) null else IntArray(gbSize) { readInt() }
        val coordPoint = if (readBoolean()) readFloat() to readFloat() else null
        val clickTimes = readInt()
        val forceClick = readBoolean()
        val appName = readUTF()
        val note = readUTF()
        val disabledApps = HashSet(List(readInt()) { readUTF() })
        val groupMax = readInt()
        val disableIfAppGroupMatch = readUTF()
        val position = if (readBoolean()) RulePosition(
            left = readStr(), top = readStr(), right = readStr(), bottom = readStr()
        ) else null
        val isGlobalSplash = readBoolean()
        val isGlobal = readBoolean()
        val contextSelectors = readStrList().orEmpty()
        val resetMatch = readUTF()
        val maxKey = readInt().takeIf { it >= 0 }
        val cdKey = readInt().takeIf { it >= 0 }
        val priorityTimeMs = readLong()
        val forcedTimeMs = readLong()
        val fastQuery = readBoolean()
        // F-120（VERSION 5）
        val excludeActivityIds = readStrList().orEmpty()
        val excludeAllMatches = readStrList().orEmpty()
        val anyContextSelectors = readStrList().orEmpty()
        val nativeActionCdMs = if (readBoolean()) readLong() else null
        val legacyDisableId = readStr()
        val nativeAlternativesId = readStr()
        val groupDesc = readUTF()
        val defaultEnabled = if (readBoolean()) readBoolean() else null
        val nativeVersionCode = if (readBoolean()) RawSubscription.IntegerMatcher(
            minimum = readNullableInt(), maximum = readNullableInt(),
            include = readNullableIntList(), exclude = readNullableIntList(),
        ) else null
        val nativeVersionName = if (readBoolean()) RawSubscription.StringMatcher(
            pattern = readStr(), include = readStrList(), exclude = readStrList(),
        ) else null
        val nativeSubscriptionId = if (readBoolean()) readLong() else null
        val nativeScopeId = readStr()
        val nativeGroupIndex = readNullableInt()
        val nativeRuleIndex = readNullableInt()
        val scopeKeys = readNullableIntList()
        val order = readNullableInt()
        val priorityActionMaximum = readNullableInt()
        val matchRoot = if (readBoolean()) readBoolean() else null
        val nativeGlobalApps = HashMap<String, RawSubscription.RawGlobalApp>()
        repeat(readInt()) {
            val appId = readUTF()
            val enabled = if (readBoolean()) readBoolean() else null
            val includedActivities = readStrList()
            val excludedActivities = readStrList()
            val appVersionCode = if (readBoolean()) RawSubscription.IntegerMatcher(
                minimum = readNullableInt(), maximum = readNullableInt(),
                include = readNullableIntList(), exclude = readNullableIntList(),
            ) else null
            val appVersionName = if (readBoolean()) RawSubscription.StringMatcher(
                pattern = readStr(), include = readStrList(), exclude = readStrList(),
            ) else null
            nativeGlobalApps[appId] = RawSubscription.RawGlobalApp(
                id = appId, enable = enabled, activityIds = includedActivities,
                excludeActivityIds = excludedActivities,
                versionCode = appVersionCode, versionName = appVersionName,
            )
        }

        val nativeMatchTimeMs = if (readBoolean()) readLong() else null
        val nativeActionMaximum = readNullableInt()
        val matchAnyApp = readBoolean()
        val matchSystemApp = readBoolean()
        val matchLauncher = readBoolean()
        val globalIncluded = readStrList().orEmpty().toSet()
        val globalExcluded = readStrList().orEmpty().toSet()
        return Rule(
            id = id, source = source, category = category, pkg = pkg,
            nativeMatchTimeMs = nativeMatchTimeMs, nativeActionMaximum = nativeActionMaximum,
            matchSelector = matchSelector, groupName = groupName, groupDesc = groupDesc, groupKey = groupKey,
            verCodeMin = verCodeMin, verCodeMax = verCodeMax, verNameRegex = verNameRegex,
            swipeStartX = swipeStartX, swipeStartY = swipeStartY,
            swipeEndX = swipeEndX, swipeEndY = swipeEndY, swipeDurationMs = swipeDurationMs,
            matchDelayMs = matchDelayMs,
            skipType = skipType,
            excludeSelector = excludeSelector, activityIds = activityIds, preKeys = preKeys,
            key = key, matchTimeMs = matchTimeMs, actionMax = actionMax,
            actionDelayMs = actionDelayMs, actionCdS = actionCdS, actionKind = actionKind,
            actionSelector = actionSelector, gestureBounds = gestureBounds,
            coordPoint = coordPoint, clickTimes = clickTimes, forceClick = forceClick,
            appName = appName, note = note, disabledApps = disabledApps,
            groupMax = groupMax, disableIfAppGroupMatch = disableIfAppGroupMatch,
            position = position, contextSelectors = contextSelectors,
            resetMatch = resetMatch, actionMaximumKey = maxKey, actionCdKey = cdKey,
            priorityTimeMs = priorityTimeMs, forcedTimeMs = forcedTimeMs,
            fastQuery = fastQuery,
            excludeActivityIds = excludeActivityIds,
            excludeAllMatches = excludeAllMatches,
            anyContextSelectors = anyContextSelectors,
            nativeActionCdMs = nativeActionCdMs,
            legacyDisableId = legacyDisableId,
            nativeAlternativesId = nativeAlternativesId,
            defaultEnabled = defaultEnabled,
            nativeVersionCode = nativeVersionCode, nativeVersionName = nativeVersionName,
            nativeGlobalApps = nativeGlobalApps,
            nativeSubscriptionId = nativeSubscriptionId, nativeScopeId = nativeScopeId,
            nativeGroupIndex = nativeGroupIndex, nativeRuleIndex = nativeRuleIndex,
            scopeKeys = scopeKeys, order = order,
            priorityActionMaximum = priorityActionMaximum, matchRoot = matchRoot,
            matchAnyApp = matchAnyApp, matchSystemApp = matchSystemApp, matchLauncher = matchLauncher,
            nativeGlobalIncludedApps = globalIncluded, nativeGlobalExcludedApps = globalExcluded,
        ).also {
            it.isGlobalSplash = isGlobalSplash
            it.isGlobal = isGlobal
        }
    }

    private fun DataOutputStream.writeRuleList(list: List<Rule>) {
        NativeRuleRuntime.bindRules(list)
        writeInt(list.size)
        list.forEach { writeRule(it) }
        // 只保存单元之间的关系，不保存次数/计时；目标被品牌覆盖后关系仍能往返。
        val counts = java.util.IdentityHashMap<Any, Int>()
        val cooldowns = java.util.IdentityHashMap<Any, Int>()
        list.forEach { rule ->
            writeInt(counts.getOrPut(rule.actionState.countIdentity) { counts.size })
            writeInt(cooldowns.getOrPut(rule.actionState.cooldownIdentity) { cooldowns.size })
        }
    }

    private fun DataInputStream.readRuleList(): MutableList<Rule> {
        val n = readInt()
        val rules = ArrayList<Rule>(n).apply { repeat(n) { add(readRule()) } }
        val states = HashMap<String, RuleActionState>()
        rules.forEach { it.shareActionState(states) }
        val counts = HashMap<Int, RuleActionState>()
        val cooldowns = HashMap<Int, RuleActionState>()
        rules.forEach { rule ->
            val count = counts.getOrPut(readInt()) { rule.actionState }
            val cooldown = cooldowns.getOrPut(readInt()) { rule.actionState }
            rule.actionState.bindReferences(count, cooldown)
        }
        return rules
    }

    private fun DataOutputStream.writeRuleMap(map: Map<String, List<Rule>>) {
        writeInt(map.size)
        map.forEach { (pkg, list) ->
            writeUTF(pkg)
            writeRuleList(list)
        }
    }

    private fun DataInputStream.readRuleMap(): HashMap<String, MutableList<Rule>> {
        val n = readInt()
        val out = HashMap<String, MutableList<Rule>>(n)
        repeat(n) { out[readUTF()] = readRuleList() }
        return out
    }
}
