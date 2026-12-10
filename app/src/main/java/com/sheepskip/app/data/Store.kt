package com.sheepskip.app.data

import android.content.Context
import android.system.Os
import com.sheepskip.app.engine.ActionKind
import com.sheepskip.app.engine.GkdRuleFormat
import com.sheepskip.app.engine.GkdRuleDocument
import com.sheepskip.app.engine.LearnStrategy
import com.sheepskip.app.engine.Rule
import com.sheepskip.app.engine.RuleCategory
import com.sheepskip.app.engine.RuleSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 跳过记录 */
data class SkipRecord(
    val pkg: String,
    val appName: String,
    val time: Long,
    val category: String,   // splash / popup
    val matchDesc: String,  // 文案精确 / 控件ID / 区域位置 ...
    val ruleId: String,
    /**
     * 这一跳是谁干的：rule（规则库 / 自学习 / 用户规则）、
     * index（系统文字索引直点，不经规则）、text（文字兜底伪规则）、coord（按位置）。
     *
     * 长按记录时按来源分流：规则 → 关掉这条规则；文字 → 排除这个应用的文字兜底；
     * 位置 → 清掉记住的落点。三种动作互不影响，所以必须记下来源。
     * 旧记录没有这个字段，读成 "rule"。
     */
    val source: String = "rule",
    /*
     * 这一跳发生时，目标应用自己的版本号（2026-11-23 用户要求）。
     *
     * 同一个 App 不同版本的界面差异极大（中国移动就是这样：旧版规则对不上，
     * 用户反馈「没跳过」时无法判断是不是版本问题）。记录里带上版本，
     * 排查时一眼能看出「这条规则只对 9.x 有效」。
     * 旧记录没有这个字段，读成空串。
     */
    val appVersion: String = "",
    /** 动作发生时的真实规则组，避免订阅更新后旧记录被改名。 */
    val groupName: String = "",
    /** 命中时保存类目；订阅改名或删除后仍能统计。 */
    val skipType: String = "",
    /** 原生前台会话；仅用于开屏记录合并，不参与规则执行。 */
    val splashSession: String = "",
    /** 同一广告先后命中的类目（例如专属和全局开屏）。 */
    val hitTypes: Set<String> = emptySet()
) {
    fun channelLabel(displayedGroup: String = groupLabel()): String =
        if (matchDesc.isBlank() || matchDesc == displayedGroup ||
            (groupName.isNotBlank() && matchDesc == groupName)) "历史通道未记录" else matchDesc

    fun groupLabel(currentGroupName: String? = null): String =
        groupName.ifBlank { currentGroupName.orEmpty() }.ifBlank {
            when {
                category == "splash" && source == "rule" && ruleId.startsWith("gkd:global:") -> "开屏广告-全局"
                category == "splash" && source == "rule" && ruleId == "brand_wxmp_skip" -> "开屏广告-微信小程序"
                category == "splash" -> "开屏广告"
                category == "popup" -> "弹窗跳过"
                else -> "应用内跳过"
            }
        }
}

/** 自学习候选 (用户手动点过、待确认的按钮) */
data class LearnCandidate(
    val pkg: String,
    val appName: String,
    val activity: String?,
    val text: String?,
    val viewId: String?,
    val vid: String?,
    val desc: String?,
    val className: String?,
    val bounds: IntArray,       // l,t,r,b 屏幕坐标
    val parentViewId: String?,
    val index: Int,
    val time: Long,
    var strategy: LearnStrategy = LearnStrategy.AUTO,
    /** 学到的这条属于哪一类: splash / teen (自动学习只在这两种场景里布防) */
    val skipType: String = "splash",
    /**
     * 确认这条规则时要执行的动作。
     *
     * 默认「点击」，但录制学习里有一种很常见的情况：那个弹窗根本没有可点的关闭按钮，
     * 用户是按系统返回键关掉的。**Android 的无障碍事件里没有「返回键被按下」这一条** ——
     * 返回是系统动作，不产生 TYPE_VIEW_CLICKED，也没有节点。所以它没法像点击那样自动采集，
     * 只能由用户在确认时指认：这条规则以后执行「返回」。
     */
    var actionKind: ActionKind = ActionKind.CLICK,
    /**
     * 录制学习里的第几步（0 = 老的自动布防候选 / 手动候选，不参与顺序链）。
     *
     * 有的广告要「连续点两下」才关得掉：先点跳过、再点确认。以前两条候选各自
     * 生成一条独立规则，谁先匹配上谁先跑，第二步的按钮又往往要等第一步点完才画出来 ——
     * 于是用户看到的就是「它不执行第一步，我手动点了第一步，它才自动执行第二步」。
     * 同一次录制 [batch] 内从 1 递增，靠它把顺序记住。
     */
    val step: Int = 0,
    /** 录制轮次 id（= 录制开始时间戳），把不同轮次的步骤隔开 */
    val batch: Long = 0L
) {
    override fun equals(other: Any?): Boolean = other is LearnCandidate && other.time == time
    override fun hashCode(): Int = time.hashCode()
}

/** 本地 JSON 文件存储: 记录 / 学习候选 / 自学习规则 / 手动规则 */
class Store(private val context: Context) {
    private val dir = File(context.filesDir, "sheepskip").apply { mkdirs() }
    private val recordsFile = File(dir, "records.json")
    private val learnFile = File(dir, "learn_pending.json")
    private val learnedFile = File(dir, "learned_rules.json")
    private val userRuleFile = File(dir, "user_rules.json")

    private fun hitLedger(): RuleHitLedger = synchronized(hitLedgers) {
        hitLedgers.getOrPut(dir.absolutePath) {
            val file = android.util.AtomicFile(File(dir, "rule_hits.json"))
            RuleHitLedger(read = {
                try { file.openRead().bufferedReader().use { it.readText() } }
                catch (_: java.io.FileNotFoundException) { null }
            }, write = { text ->
                val stream = file.startWrite()
                try { stream.write(text.toByteArray(Charsets.UTF_8)); file.finishWrite(stream) }
                catch (error: Exception) { file.failWrite(stream); throw error }
            }, history = ::loadRecordHistory)
        }
    }

    internal fun loadRuleHits(): List<RuleHitSummary> = hitLedger().load()
    internal fun recordRuleHit(record: SkipRecord): List<RuleHitSummary> = hitLedger().record(record)

    // ---------- 广告记录（历史原文件保留，非广告只作为命中汇总种子） ----------
    fun loadRecords(): MutableList<SkipRecord> = loadRecordHistory().filter { it.isAdSkip() }.toMutableList()

    private fun loadRecordHistory(): MutableList<SkipRecord> {
        if (!recordsFile.exists()) return mutableListOf()
        return try {
            val arr = JSONArray(recordsFile.readText())
            val list = mutableListOf<SkipRecord>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    SkipRecord(
                        o.getString("pkg"), o.optString("appName"), o.getLong("time"),
                        o.optString("cat"), o.optString("match"), o.optString("ruleId"),
                        o.optString("src").ifEmpty { "rule" },
                        o.optString("ver"),
                        o.optString("groupName"),
                        o.optString("skipType"),
                        o.optString("splashSession"),
                        o.optJSONArray("hitTypes")?.let { types ->
                            (0 until types.length()).map { types.getString(it) }.toSet()
                        }.orEmpty()
                    )
                )
            }
            list
        } catch (_: Exception) { mutableListOf() }
    }

    fun saveRecords(list: List<SkipRecord>) {
        val arr = JSONArray()
        // 保留历史非广告原始条目；展示过滤不等于删除用户旧数据。
        val preserved = loadRecordHistory().filterNot { it.isAdSkip() }
        for (r in list.filter { it.isAdSkip() } + preserved) {
            arr.put(
                JSONObject().apply {
                    put("pkg", r.pkg); put("appName", r.appName); put("time", r.time)
                    put("cat", r.category); put("match", r.matchDesc); put("ruleId", r.ruleId)
                    put("src", r.source)
                    if (r.appVersion.isNotEmpty()) put("ver", r.appVersion)
                    if (r.groupName.isNotEmpty()) put("groupName", r.groupName)
                    if (r.skipType.isNotEmpty()) put("skipType", r.skipType)
                    if (r.splashSession.isNotEmpty()) put("splashSession", r.splashSession)
                    if (r.hitTypes.isNotEmpty()) put("hitTypes", JSONArray(r.hitTypes.toList()))
                }
            )
        }
        recordsFile.writeText(arr.toString())
    }

    // ---------- 学习候选 ----------
    fun loadPending(): MutableList<LearnCandidate> {
        if (!learnFile.exists()) return mutableListOf()
        return try {
            val arr = JSONArray(learnFile.readText())
            val list = mutableListOf<LearnCandidate>()
            var legacy = false
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                /*
                 * 老格式的候选一律丢掉。
                 *
                 * 以前的自动学习不区分场景: 只要在启动窗口内、没自动跳过过, 用户点任何按钮都会被记成
                 * 候选 (底部 tab、列表第一项、弹窗里的「同意」), 「待确认」里因此堆了一堆与跳广告
                 * 无关的东西。那些条目没有 skipType 字段 —— 这份文件是唯一能区分新老的地方,
                 * 就地把它们清掉, 免得用户还要一条条点「忽略」。
                 */
                if (!o.has("skipType")) { legacy = true; continue }
                /*
                 * 自动学习的产物一律丢掉（2026-11-11 取消自动学习）。
                 *
                 * 录制模式写下的候选一定有 step>=1 和 batch=录制开始时间戳；
                 * 早期自动布防写下的没有这两个字段，而且混着「允许」「底部 tab」这类
                 * 与跳广告无关的正常点击。留着它们，用户还得一条条点「忽略」。
                 */
                if (o.optInt("step", 0) <= 0 || o.optLong("batch", 0L) <= 0L) {
                    legacy = true
                    continue
                }
                list.add(
                    LearnCandidate(
                        o.getString("pkg"), o.optString("appName"), o.optString("activity"),
                        o.optString("text").ifEmpty { null }, o.optString("viewId").ifEmpty { null },
                        o.optString("vid").ifEmpty { null }, o.optString("desc").ifEmpty { null },
                        o.optString("className").ifEmpty { null },
                        o.getJSONArray("bounds").let { b -> IntArray(4) { b.getInt(it) } },
                        o.optString("parentViewId").ifEmpty { null }, o.optInt("index"),
                        o.getLong("time"),
                        runCatching { LearnStrategy.valueOf(o.optString("strategy", "AUTO")) }.getOrDefault(LearnStrategy.AUTO),
                        com.sheepskip.app.engine.SkipType.normalize(
                            o.optString("skipType").ifEmpty { "splash" }
                        ),
                        runCatching { ActionKind.valueOf(o.optString("actionKind", "CLICK")) }
                            .getOrDefault(ActionKind.CLICK),
                        o.optInt("step", 0),
                        o.optLong("batch", 0L)
                    )
                )
            }
            // 清掉过一次就把文件写回, 否则每次读都要重新过滤一遍
            if (legacy) runCatching { savePending(list) }
            list
        } catch (_: Exception) { mutableListOf() }
    }

    fun savePending(list: List<LearnCandidate>) {
        val arr = JSONArray()
        for (c in list) {
            arr.put(
                JSONObject().apply {
                    put("pkg", c.pkg); put("appName", c.appName); put("activity", c.activity ?: "")
                    put("text", c.text ?: ""); put("viewId", c.viewId ?: ""); put("vid", c.vid ?: "")
                    put("desc", c.desc ?: ""); put("className", c.className ?: "")
                    put("bounds", JSONArray().let { b -> c.bounds.forEach { b.put(it) }; b })
                    put("parentViewId", c.parentViewId ?: ""); put("index", c.index)
                    put("time", c.time); put("strategy", c.strategy.name)
                    put("skipType", c.skipType)
                    put("actionKind", c.actionKind.name)
                    if (c.step > 0) put("step", c.step)
                    if (c.batch > 0L) put("batch", c.batch)
                }
            )
        }
        learnFile.writeText(arr.toString())
    }

    // ---------- 规则：本机增量库（GKD 自定义规则格式） ----------

    /*
     * 唯一本机规则库是原生 GKD 订阅：apps 数组、groups、matches/action 等长字段。
     * 历史 apps 对象/i/c/m 短格式不是 GKD 官方格式，只允许在首次读取时迁移。
     * 迁移先完整验证并备份旧文件，失败不覆盖；新写入不再产生短格式。
     * USER/LEARNED 与历史 UI ID 只放在 _sheepskip 元数据，不参与执行语义。
     */
    private val localRuleFile = File(dir, "gkd_local.json")

    companion object {
        // UI、服务和迁移各自创建 Store，但写的是同一份文件。
        private val localRulesLock = Any()
        private val hitLedgers = HashMap<String, RuleHitLedger>()
        private var lastLocalRules: List<Rule> = emptyList()
        val localRulesError = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

        internal fun isManualRule(rule: Rule): Boolean =
            isManualRule(rule.pkg, rule.id, rule.source, rule.note)

        private fun isManualRule(pkg: String, id: String, source: RuleSource, note: String): Boolean {
            if (source != RuleSource.USER || pkg.isEmpty() || note.startsWith("开屏自动固化")) return false
            val prefix = "user:$pkg:"
            return id.startsWith(prefix) && (id.substring(prefix.length).toLongOrNull() ?: 0L) > 0L
        }
    }

    fun loadLearnedRules(): MutableList<Rule> =
        loadLocalRules().filter { it.source == RuleSource.LEARNED }.toMutableList()

    fun saveLearnedRules(list: List<Rule>) = saveLocalRules(RuleSource.LEARNED, list)

    fun loadUserRules(): MutableList<Rule> =
        loadLocalRules().filter { it.source == RuleSource.USER }.toMutableList()

    fun saveUserRules(list: List<Rule>) = saveLocalRules(RuleSource.USER, list)

    /** 按包名和 ID 追加或替换一条 USER 规则，不依赖调用方持有的列表快照。 */
    fun upsertUserRule(rule: Rule) = synchronized(localRulesLock) {
        require(rule.source == RuleSource.USER && rule.pkg.isNotEmpty() && rule.id.isNotEmpty())
        val root = readNativeRuleDocument()
        val next = GkdRuleDocument.replace(root, listOf(rule)) {
            it.pkg == rule.pkg && it.id == rule.id && it.source == RuleSource.USER
        }
        writeLocalRuleDocument(JSONObject(next.toString()))
    }

    /** 删除当前包的一条手动规则；读写错误由调用方展示。 */
    fun deleteManualRule(pkg: String, id: String): Boolean = deleteUserRule(pkg, id) { obj ->
        isManualRule(pkg, id, RuleSource.USER, obj.optString("note"))
    }

    /** 引擎只回收所命中的自动固化规则，不写回旧的 USER 列表。 */
    fun deleteSolidifiedRule(pkg: String, id: String): Boolean = deleteUserRule(pkg, id) { obj ->
        id == "user:splash:$pkg" || obj.optString("note").startsWith("开屏自动固化")
    }

    private fun deleteUserRule(pkg: String, id: String, matches: (JSONObject) -> Boolean): Boolean =
        synchronized(localRulesLock) {
            val root = readNativeRuleDocument()
            val target = GkdRuleDocument.load(root).models.firstOrNull {
                it.pkg == pkg && it.id == id && it.source == RuleSource.USER &&
                    matches(JSONObject().put("note", it.note))
            } ?: return@synchronized false
            val next = GkdRuleDocument.replace(root, emptyList()) { it.pkg == target.pkg && it.id == target.id }
            writeLocalRuleDocument(JSONObject(next.toString()))
            true
        }

    private fun localRuleId(obj: JSONObject): String = obj.optString("i").ifEmpty { obj.optString("id") }

    /** 来源缺省时沿用本机规则加载器的 ID 前缀判据。 */
    private fun localRuleSource(obj: JSONObject): RuleSource =
        RuleSource.entries.firstOrNull { it.name == obj.optString("src") }
            ?: if (localRuleId(obj).startsWith("learned:")) RuleSource.LEARNED else RuleSource.USER

    /** 读本机规则库；首次读时把旧格式迁移进来。 */
    private fun loadLocalRules(): MutableList<Rule> = synchronized(localRulesLock) {
        try {
            readLocalRules().also { lastLocalRules = it.toList(); localRulesError.value = null }
        } catch (e: Exception) {
            localRulesError.value = e.message ?: "本地规则读取或迁移失败，原文件未覆盖"
            RunLog.w("LOCAL_RULES read/migration failed; original file retained", e)
            lastLocalRules.toMutableList()
        }
    }

    /** Pure native format after this one-time migration boundary; original file is copied first. */
    private fun readNativeRuleDocument(): kotlinx.serialization.json.JsonObject {
        if (!localRuleFile.exists()) {
            val legacy = loadRulesFrom(learnedFile) + loadRulesFrom(userRuleFile)
            if (legacy.isEmpty()) return GkdRuleDocument.empty()
            val next = GkdRuleDocument.fromModels(legacy)
            for (file in listOf(learnedFile, userRuleFile).filter { it.exists() }) {
                val backup = File(dir, "${file.name}.pre-native")
                if (!backup.exists()) file.copyTo(backup, overwrite = false)
            }
            writeLocalRuleDocument(JSONObject(next.toString()))
            return next
        }
        val text = localRuleFile.readText()
        val root = GkdRuleDocument.parse(text)
        if (GkdRuleDocument.isNative(root)) {
            GkdRuleDocument.load(root)
            return root
        }
        val old = JSONObject(text)
        require((old.optJSONArray("global")?.length() ?: 0) == 0) { "旧本地全局规则无法自动等价迁移，请先导出为完整 GKD 订阅" }
        val apps = old.getJSONObject("apps")
        val models = buildList {
            apps.keys().forEach { pkg ->
                val arr = apps.getJSONArray(pkg)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val supported = setOf("i", "id", "c", "m", "src", "ty", "g", "a", "activityIds", "x", "ak", "k", "p", "asel", "gb", "pt", "edge", "dx", "dy", "times", "force", "note", "n2", "appName", "t", "n", "cd", "gn", "dgm", "d", "pos", "nkey", "cdkey", "ft", "fq", "resetMatch")
                    require(obj.keys().asSequence().all { it in supported }) { "旧规则含未知字段：$pkg/${localRuleId(obj)}" }
                    add(GkdRuleFormat.fromCustom(obj, localRuleSource(obj)).copy(pkg = pkg))
                }
            }
        }
        // All-or-nothing: no silent dropping of unsupported legacy definitions.
        val next = GkdRuleDocument.fromModels(models)
        val backup = File(dir, "gkd_local.pre-native.json")
        if (!backup.exists()) localRuleFile.copyTo(backup, overwrite = false)
        writeLocalRuleDocument(JSONObject(next.toString()))
        return next
    }

    fun nativeRulesText(): String = synchronized(localRulesLock) { readNativeRuleDocument().toString() }

    /** One validated rule-document transaction; settings are applied only after this returns. */
    fun importNativeRules(text: String) {
        synchronized(localRulesLock) {
            val incoming = GkdRuleDocument.parse(text)
            val next = GkdRuleDocument.merge(readNativeRuleDocument(), incoming)
            writeLocalRuleDocument(JSONObject(next.toString()))
            lastLocalRules = GkdRuleDocument.load(next).models
            localRulesError.value = null
        }
        (context.applicationContext as? com.sheepskip.app.SkipApp)?.repo?.reloadLocal()
    }

    /** Review and atomic document replacement share the same lock as every other local writer. */
    fun confirmAiRules(review: com.sheepskip.app.ai.AiRuleReview) {
        synchronized(localRulesLock) {
            val current = readNativeRuleDocument().toString()
            val next = review.prepareDocument(current)
            writeLocalRuleDocument(JSONObject(next.toString()))
        }
        (context.applicationContext as? com.sheepskip.app.SkipApp)?.repo?.reloadLocal()
    }

    /** Draft identity and evidence are checked under the same lock as every local-rule writer. */
    fun enableMarkedDraft(appId: String, draftId: String) {
        synchronized(localRulesLock) {
            val recording = com.sheepskip.app.ai.AiAssistantStore(File(context.noBackupFilesDir, "ai-assistant")).recordings().load(appId)
            val current = readNativeRuleDocument().toString()
            val next = com.sheepskip.app.ai.prepareMarkedDraftDocument(recording, draftId, current)
            if (next.toString() != current) writeLocalRuleDocument(JSONObject(next.toString()))
        }
        (context.applicationContext as? com.sheepskip.app.SkipApp)?.repo?.reloadLocal()
    }

    private fun readLocalRules(): MutableList<Rule> =
        GkdRuleDocument.load(readNativeRuleDocument()).models.toMutableList()

    /**
     * 写本机规则库。
     *
     * 同一份原生文档里同时存「录制学到的」与「手工建的」，靠元数据 source 区分；
     * 保存其中一类时，另一类原样保留。
     */
    private fun saveLocalRules(replacing: RuleSource, list: List<Rule>) {
        synchronized(localRulesLock) {
            val root = readNativeRuleDocument()
            val next = GkdRuleDocument.replace(root, list.map { it.copy(source = replacing) }) {
                it.source == replacing
            }
            writeLocalRuleDocument(JSONObject(next.toString()))
        }
        // 不持有存储锁时才更新仓库，避免与仓库加载路径形成锁反序。
        (context.applicationContext as? com.sheepskip.app.SkipApp)?.repo?.reloadLocal()
    }

    private fun writeLocalRuleDocument(root: JSONObject) {
        val validated = GkdRuleDocument.load(GkdRuleDocument.parse(root.toString()))
        val tmp = File(dir, "gkd_local.json.tmp")
        try {
            tmp.outputStream().use { output ->
                output.write(root.toString(2).toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            // 读者只会见到完整的旧文件或新文件，替换失败时旧文件不动。
            Os.rename(tmp.path, localRuleFile.path)
            lastLocalRules = validated.models
            localRulesError.value = null
        } finally {
            tmp.delete()
        }
    }

    private fun loadRulesFrom(file: File): MutableList<Rule> {
        if (!file.exists()) return mutableListOf()
        return try {
            val arr = JSONArray(file.readText())
            val list = mutableListOf<Rule>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val rule = Rule(
                    id = o.getString("id"),
                    source = runCatching { RuleSource.valueOf(o.optString("src", "LEARNED")) }.getOrDefault(RuleSource.LEARNED),
                    category = runCatching { RuleCategory.valueOf(o.optString("cat", "POPUP")) }.getOrDefault(RuleCategory.POPUP),
                    matchSelector = o.getString("m"),
                    groupName = o.optString("g", ""),
                    coordPoint = o.optJSONArray("pt")?.let { a ->
                        if (a.length() < 2) null else {
                            val fx = a.optDouble(0, Double.NaN).toFloat()
                            val fy = a.optDouble(1, Double.NaN).toFloat()
                            if (fx in 0f..1f && fy in 0f..1f) fx to fy else null
                        }
                    },
                    edge = o.optString("edge").ifEmpty { null },
                    dxDp = if (o.has("dx")) o.optDouble("dx").toFloat() else null,
                    dyDp = if (o.has("dy")) o.optDouble("dy").toFloat() else null,
                    skipType = o.optString("ty"),
                    activityIds = o.optJSONArray("a")?.let { a -> List(a.length()) { a.getString(it) } },
                    excludeSelector = o.optString("x").ifEmpty { null },
                    actionKind = runCatching { com.sheepskip.app.engine.ActionKind.valueOf(o.optString("ak", "CLICK")) }.getOrDefault(com.sheepskip.app.engine.ActionKind.CLICK),
                    key = if (o.has("k")) o.getInt("k") else null,
                    preKeys = o.optJSONArray("p")?.let { a ->
                        List(a.length()) { a.getInt(it) }
                    } ?: emptyList(),
                    actionSelector = o.optString("asel").ifEmpty { null },
                    gestureBounds = if (o.has("gb")) o.getJSONArray("gb").let { b -> IntArray(4) { b.getInt(it) } } else null,
                    matchTimeMs = o.optLong("t", 0L),
                    actionMax = o.optInt("n", 0),
                    actionCdS = o.optInt("cd", 0),
                    nativeActionMaximum = if (o.has("n")) o.getInt("n") else null,
                    nativeActionCdMs = if (o.has("cd")) o.getLong("cd") * 1000L else null,
                    actionDelayMs = o.optLong("d", 0L),
                    position = o.optJSONObject("pos")?.let { GkdRuleFormat.parsePosition(it) },
                    fastQuery = o.optBoolean("fq", false),
                    resetMatch = o.optString("resetMatch", "activity"),
                    clickTimes = o.optInt("times", 1),
                    forceClick = o.optBoolean("force", false),
                    note = o.optString("note"),
                    appName = o.optString("appName"),
                    pkg = o.optString("pkg")
                )
                // 必须编译选择器: 引擎匹配时读的是 compiled, 不编译的话这条规则永远不会命中
                rule.compile()
                require(rule.valid) { "旧规则无效：${file.name}/${rule.id}" }
                list.add(rule)
            }
            list
        } catch (e: Exception) {
            throw IllegalArgumentException("旧规则读取失败 ${file.name}：${e.message}", e)
        }
    }
}

/**
 * 当前安装的 App 版本号（带缓存）。
 *
 * 跳过记录要写版本（2026-11-23）：同一个 App 不同版本的界面差别很大，
 * 用户反馈「某个应用不跳过」时，第一件要确认的就是他装的版本是否和规则匹配。
 * 记录频率不高，但仍在一条热路径旁边（每次动作后），所以给 60 秒缓存。
 */
object AppVersions {
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

    fun of(ctx: android.content.Context?, pkg: String): String {
        if (ctx == null || pkg.isEmpty()) return ""
        val now = System.currentTimeMillis()
        cache[pkg]?.let { (v, t) -> if (now - t < 60_000L) return v }
        val v = try {
            val pm = ctx.packageManager
            val info = if (android.os.Build.VERSION.SDK_INT >= 33) {
                pm.getPackageInfo(pkg, android.content.pm.PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, 0)
            }
            info.versionName ?: ""
        } catch (_: Exception) {
            ""
        }
        cache[pkg] = v to now
        return v
    }
}
