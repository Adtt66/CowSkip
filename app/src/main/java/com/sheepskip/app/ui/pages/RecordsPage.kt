package com.sheepskip.app.ui.pages

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.SkipService
import com.sheepskip.app.data.AppState
import com.sheepskip.app.data.Settings
import com.sheepskip.app.data.SkipRecord
import com.sheepskip.app.data.Store
import com.sheepskip.app.ui.LsAlertDialog
import com.sheepskip.app.ui.*
import com.sheepskip.app.ui.theme.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.sheepskip.app.ui.theme.LsSpace
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.clickable
import com.sheepskip.app.data.RunLog
import androidx.compose.ui.graphics.graphicsLayer

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun RecordsPage(settings: Settings, store: Store, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    SubscribeSettings(settings)
    val records by AppState.records.collectAsState()
    val learnedRules by AppState.learnedRules.collectAsState()
    val userRules by AppState.userRules.collectAsState()
    val repo = (context.applicationContext as? com.sheepskip.app.SkipApp)?.repo
    // 统计区间：0 日 / 1 周 / 2 月 / 3 年（2026-11-20）
    var period by remember { mutableStateOf(0) }
    val todayCount by AppState.todayCount.collectAsState()
    val totalCount by AppState.totalCount.collectAsState()
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }
    /*
     * 长按一条记录 → 按「这一跳是谁干的」给出不同动作。
     *
     * 三类来源的后路完全不同：规则命中要关规则、文字兜底要排除这一层、
     * 位置规则要清掉记住的落点。混成一个「关闭」按钮的话，用户想关掉
     * 某条误触的文字兜底，结果把整个应用的跳过关了。
     */
    var actionFor by remember { mutableStateOf<SkipRecord?>(null) }

    /*
     * 分批加载。
     *
     * 记录最多保留 300 条。一次全量交给 LazyColumn，虽然界面只渲染可见项，
     * 但每跳一次广告 `records` 就变一次，列表要重新比对 300 个 key。
     * 先给 50 条，滚到底再放一批 —— 实际很少有人翻到第 100 条以后。
     */
    var shown by remember { mutableIntStateOf(50) }
    val listState = rememberLazyListState()
    LaunchedEffect(records.size) {
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
            .collect { last ->
                if (records.size > shown && last >= shown - 4) {
                    shown = minOf(shown + 50, records.size)
                }
            }
    }

    Column(modifier = modifier.fillMaxSize()) {
        /*
         * 标题随列表滚走（2026-11-20 用户定板：记录页不需要固顶）。
         * 顶部玻璃区仍会随滚动淡入，用来模糊滚上去的内容。
         */
        val statusTop = androidx.compose.foundation.layout.WindowInsets.statusBars
            .asPaddingValues().calculateTopPadding()
        LazyColumn(
            state = listState,
            /*
             * 顶部让出「状态栏 + 玻璃区」：标题在列表首项（不固顶），
             * 但列表容器本身要留出这段高度，否则标题会被顶到状态栏里（2026-11-20 修）。
             */
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = statusTop + com.sheepskip.app.ui.theme.LsSpace.statusGlass,
                bottom = 112.dp
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                PageHeader("记录", "只记命中了哪条规则，不记内容", insetTop = false)
            }
            item {
                /*
                 * 统计卡（2026-11-20 用户按 2.0 设计文档要求）：
                 *   「日 / 周 / 月 / 年」四段切换 + 对应区间的跳过次数。
                 *   去掉「清空」按钮和「最多保留 300 条」——默认保存全部、不清零。
                 * 区间从明细记录（records，已不再截断）按时间戳过滤得到。
                 */
                val periodLabels = listOf("日", "周", "月", "年")
                /*
                 * 统计口径（2026-11-20 用户定板）：
                 *   日 = 按小时累计（24 桶）、周 = 按天累计（7 桶）、
                 *   月 = 按周累计（本月第 1~5 周）、年 = 按月累计（12 桶）。
                 * 空桶照画淡底柱，不做插值、不补假数据。
                 */
                val bucket = remember(records, period) { bucketize(records.map { it.time }, period) }
                val periodCount = bucket.values.sum()
                LSCard {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        periodLabels.forEachIndexed { i, label ->
                            val sel = period == i
                            Box(
                                Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (sel) ls.accent.copy(alpha = 0.10f) else Color.Transparent)
                                    .clickable { period = i }
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    label,
                                    fontSize = 13.sp,
                                    fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (sel) ls.accentText else ls.textSecondary
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text("$periodCount", fontSize = 34.sp, fontWeight = FontWeight.Bold, color = ls.accent)
                        Spacer(Modifier.width(4.dp))
                        Text(
                            "次",
                            fontSize = 13.sp,
                            color = ls.textSecondary,
                            modifier = Modifier.padding(bottom = 5.dp)
                        )
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        when (period) {
                            0 -> "今日已跳过 · 按小时累计"
                            1 -> "本周已跳过 · 按天累计"
                            2 -> "本月已跳过 · 按周累计"
                            else -> "今年已跳过 · 按月累计"
                        },
                        fontSize = 12.sp,
                        color = ls.textSecondary
                    )
                    Spacer(Modifier.height(12.dp))
                    LsBarChart(values = bucket.values, labels = bucket.labels)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "累计已跳过 $totalCount 次",
                        fontSize = 11.sp,
                        color = ls.textTertiary
                    )
                }
            }

            /*
             * 跳过记录的设置项已迁到「设置」页（2026-11-20 用户要求，
             * 对应设计文档「我的 → 跳过记录」）。本页只留统计与明细。
             */

            if (records.isEmpty()) {
                item {
                    Box(
                        Modifier.fillMaxWidth().padding(top = 60.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("还没有跳过记录", fontSize = 13.sp, color = ls.textTertiary)
                    }
                }
            } else {
                items(records.take(shown), key = { it.time }) { r ->
                    // 订阅设置版本号：长按关闭某条规则后，这一行要立刻变灰
                    settings.revision.intValue
                    val ruleOff = r.ruleId.isNotEmpty() && settings.isRuleDisabled(r.pkg, r.ruleId)
                    // 新记录读当时保存的组名；旧记录只按精确规则身份补展示，不改写历史文件。
                    val groupLabel = remember(r, repo?.loaded, repo?.gkdVersion, learnedRules, userRules) {
                        val currentGroup = if (r.groupName.isNotEmpty()) null else
                            (repo?.gkdByApp?.get(r.pkg).orEmpty().asSequence() +
                                repo?.gkdGlobal.orEmpty().asSequence() +
                                learnedRules.asSequence().filter { it.pkg == r.pkg } +
                                userRules.asSequence().filter { it.pkg == r.pkg })
                                .firstOrNull { it.id == r.ruleId }?.groupName
                        r.groupLabel(currentGroup)
                    }
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = ls.card,
                        shadowElevation = 1.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                onClick = {},
                                onLongClick = { actionFor = r }
                            )
                    ) {
                        Row(
                            Modifier
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                                .graphicsLayer { alpha = if (ruleOff) 0.55f else 1f },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            /*
                             * 真实图标，与应用列表/首页同一份缓存（2026-11-22 用户要求
                             * 「记录页复用应用列表的图标」）。原来这里画的是应用名首字母，
                             * 同一个应用在记录页和应用页长得不一样。
                             */
                            com.sheepskip.app.ui.AppIcon(
                                pkg = r.pkg,
                                size = 36.dp,
                                radius = 10.dp
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        r.appName,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = ls.textPrimary,
                                        maxLines = 1
                                    )
                                    /*
                                     * 应用版本（2026-11-23 用户要求）。
                                     * 同一个 App 不同版本界面差别极大，排查「为什么没跳过」时
                                     * 第一件事就是看用户装的是哪个版本。旧记录没有版本，不显示。
                                     */
                                    if (r.appVersion.isNotEmpty()) {
                                        Spacer(Modifier.width(4.dp))
                                        Text(
                                            "v${r.appVersion}",
                                            fontSize = 10.sp,
                                            color = ls.textTertiary,
                                            maxLines = 1
                                        )
                                    }
                                    Spacer(Modifier.width(6.dp))
                                    Surface(shape = RoundedCornerShape(5.dp), color = ls.accentSoft) {
                                        Text(
                                            "跳过",
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                            fontSize = 10.sp,
                                            color = ls.accentText
                                        )
                                    }
                                    Spacer(Modifier.width(4.dp))
                                    Surface(shape = RoundedCornerShape(5.dp), color = ls.neutralPillBg) {
                                        Text(
                                            when (r.source) {
                                                "index" -> "文字索引"
                                                "text" -> "文字"
                                                "coord" -> "位置"
                                                else -> "规则"
                                            },
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                            fontSize = 10.sp,
                                            color = ls.neutralPillText
                                        )
                                    }
                                }
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    groupLabel,
                                    fontSize = 12.sp,
                                    color = ls.textSecondary,
                                    maxLines = 2
                                )
                                Spacer(Modifier.height(2.dp))
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        r.channelLabel(groupLabel) + (if (ruleOff) "  ·  已关闭" else ""),
                                        modifier = Modifier.weight(1f),
                                        fontSize = 11.sp,
                                        color = ls.textTertiary,
                                        maxLines = 1,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        fmt.format(Date(r.time)),
                                        fontSize = 11.sp,
                                        color = ls.textTertiary,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /*
     * 长按动作：三类来源各给各的后路，互不影响。
     */
    actionFor?.let { r ->
        /*
         * 2026-11-20 用户定板：长按一条记录 = 「以后不再跳过这一条」。
         *   - rule 来源：只禁这一条规则（不是关掉整个应用），可再次长按恢复；
         *   - text / coord 来源保持原有的兜底处理。
         */
        val alreadyOff = r.ruleId.isNotEmpty() && settings.isRuleDisabled(r.pkg, r.ruleId)
        val (title, body, action) = when {
            r.source == "index" -> Triple(
                "关掉这个应用的文字索引兜底",
                "以后不再为「${r.appName}」用系统文字索引去找「跳过」。\n" +
                    "这条路径不看规则、只认文字，容易在搜索页或聊天记录里误点。关掉后订阅规则仍然生效。",
                "关闭兜底"
            )
            r.source == "text" -> Triple(
                "排除这个应用的文字兜底",
                "以后不再为「${r.appName}」按文字猜跳过按钮。规则库里的精确规则仍然生效。",
                "排除"
            )
            r.source == "coord" -> Triple(
                "清掉旧版坐标规则",
                "删除「${r.appName}」里旧版保存的坐标落点。新版已不再记忆位置，这条只用于清理历史数据。",
                "清除"
            )
            alreadyOff -> Triple(
                "恢复这条规则",
                "「${r.appName}」的这条规则已被你关闭，以后不会再自动跳过它。点「恢复」重新启用。",
                "恢复"
            )
            else -> Triple(
                "以后不再跳过这一条",
                "只关闭「${r.appName}」里命中的这一条规则（${r.ruleId}），" +
                    "该应用的其他规则照常生效。误触时用这个，不用整个应用关掉。",
                "关闭这条"
            )
        }
        LsAlertDialog(
            onDismissRequest = { actionFor = null },
            title = { Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = ls.textPrimary) },
            text = { Text(body, fontSize = 13.sp, color = ls.textSecondary) },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = {
                    when (r.source) {
                        "index", "text" -> settings.setTextFallbackExcluded(r.pkg, true)
                        "coord" -> {
                            // 只删这个应用的「纯坐标」规则，选择器规则不动
                            val kept = store.loadUserRules().filterNot {
                                it.pkg == r.pkg && it.matchSelector.isBlank() &&
                                    (it.coordPoint != null || it.edge != null || it.gestureBounds != null)
                            }
                            store.saveUserRules(kept)
                            AppState.userRules.value = kept
                            com.sheepskip.app.priv.AutomationRuntime.reloadCurrentRules()
                        }
                        else -> {
                            if (r.ruleId.isNotEmpty()) {
                                settings.setRuleDisabled(r.pkg, r.ruleId, !alreadyOff)
                                com.sheepskip.app.priv.AutomationRuntime.reloadCurrentRules()
                                RunLog.i("REC ruleDisabled=${!alreadyOff} ${r.pkg}|${r.ruleId}")
                                android.widget.Toast.makeText(
                                    context,
                                    if (alreadyOff) "已恢复这条规则" else "已关闭这条规则",
                                    android.widget.Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                settings.setAppEnabled(r.pkg, false)
                            }
                        }
                    }
                    actionFor = null
                }) { Text(action, color = ls.accentText) }
            },
            dismissButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = { actionFor = null }) {
                    Text("取消", color = ls.textSecondary)
                }
            }
        )
    }
}

/* ---- 统计区间起点（本地时区，周一为周首）---- */
private fun startOfToday(): Long = java.util.Calendar.getInstance().apply {
    set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
    set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
}.timeInMillis

private fun startOfWeek(): Long = java.util.Calendar.getInstance().apply {
    set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
    set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
    val dow = get(java.util.Calendar.DAY_OF_WEEK)
    // Calendar 里周日=1：换算成「距本周一几天」
    val back = (if (dow == java.util.Calendar.SUNDAY) 6 else dow - 2)
    add(java.util.Calendar.DAY_OF_MONTH, -back)
}.timeInMillis

private fun startOfMonth(): Long = java.util.Calendar.getInstance().apply {
    set(java.util.Calendar.DAY_OF_MONTH, 1)
    set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
    set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
}.timeInMillis

private fun startOfYear(): Long = java.util.Calendar.getInstance().apply {
    set(java.util.Calendar.DAY_OF_YEAR, 1)
    set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
    set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
}.timeInMillis

/** 统计分桶结果：每根柱子的值和它的轴标签 */
private data class Buckets(val values: List<Int>, val labels: List<String>)

/**
 * 按统计区间把记录时间戳分桶（2026-11-20）。
 *
 * - period 0（日）：24 桶，每桶 1 小时，标签 0/6/12/18/24 点
 * - period 1（周）：7 桶，周一起，标签 一~日
 * - period 2（月）：按「本月第几周」分桶（1~5），标签 第1周…第5周
 * - period 3（年）：12 桶，标签 1~12 月
 */
private fun bucketize(times: List<Long>, period: Int): Buckets {
    val cal = java.util.Calendar.getInstance()
    return when (period) {
        0 -> {
            val start = startOfToday()
            val values = IntArray(24)
            times.forEach { ts ->
                if (ts >= start && ts < start + 86_400_000L) {
                    cal.timeInMillis = ts
                    values[cal.get(java.util.Calendar.HOUR_OF_DAY)]++
                }
            }
            Buckets(values.toList(), listOf("0", "6", "12", "18", "24"))
        }
        1 -> {
            val start = startOfWeek()
            val values = IntArray(7)
            times.forEach { ts ->
                if (ts >= start && ts < start + 7 * 86_400_000L) {
                    val idx = ((ts - start) / 86_400_000L).toInt().coerceIn(0, 6)
                    values[idx]++
                }
            }
            Buckets(values.toList(), listOf("一", "二", "三", "四", "五", "六", "日"))
        }
        2 -> {
            val start = startOfMonth()
            // 本月第几周：1 + (日-1)/7，最多 5 桶
            val daysInMonth = cal.apply {
                timeInMillis = start
                set(java.util.Calendar.DAY_OF_MONTH, 1)
            }.getActualMaximum(java.util.Calendar.DAY_OF_MONTH)
            val weeks = ((daysInMonth + 6) / 7).coerceAtMost(5)
            val values = IntArray(weeks)
            times.forEach { ts ->
                if (ts >= start) {
                    cal.timeInMillis = ts
                    if (cal.get(java.util.Calendar.MONTH) ==
                        java.util.Calendar.getInstance().apply { timeInMillis = start }
                            .get(java.util.Calendar.MONTH)
                    ) {
                        val day = cal.get(java.util.Calendar.DAY_OF_MONTH)
                        values[((day - 1) / 7).coerceIn(0, weeks - 1)]++
                    }
                }
            }
            Buckets(values.toList(), (1..weeks).map { "第${it}周" })
        }
        else -> {
            val start = startOfYear()
            val values = IntArray(12)
            times.forEach { ts ->
                if (ts >= start) {
                    cal.timeInMillis = ts
                    values[cal.get(java.util.Calendar.MONTH)]++
                }
            }
            Buckets(values.toList(), (1..12).map { "${it}月" })
        }
    }
}
