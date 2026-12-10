package com.sheepskip.app.ui.pages
import com.sheepskip.app.data.RunLog
import com.sheepskip.app.ui.blend

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import androidx.compose.foundation.Image
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.graphics.Bitmap
import com.sheepskip.app.data.AppIconCache
import com.sheepskip.app.data.Settings
import com.sheepskip.app.engine.RuleRepository
import com.sheepskip.app.engine.SkipType
import com.sheepskip.app.ui.*
import com.sheepskip.app.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.sheepskip.app.ui.theme.LsSpace
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.derivedStateOf
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut

/**
 * 列表里一行的全部数据。
 *
 * 标成 [@Immutable] 很关键：字段全是稳定类型（String / ImageBitmap / 基本类型的 List），
 * Compose 才能在外层重组时**跳过没变化的行**。以前这里挂着一个 `Drawable`（不稳定类型），
 * 导致整屏可见行每次都跟着重组 —— 滚动时主线程 137 次 Slow UI thread 就是这么来的。
 * 那个字段本来也没人用（渲染只用预解码的 bitmap），直接删掉。
 */
@Immutable
data class AppEntry(
    val pkg: String,
    val name: String,
    val systemApp: Boolean = false,
    val firstInstallTime: Long = 0L,
    /** 预计算好的跳过类型图标 (类型图标 + 是否支持) */
    val typeIcons: List<Pair<String, Boolean>> = emptyList(),
    /**
     * 这个应用确实有内容的类型 key (规则库里 + 自学习 + 自定义固化)。
     * 列表上的开关要按它算「有没有哪一项是开着的」, 不能只看「应用级开关」——
     * 应用级开关默认是开的, 于是一条规则都没有的应用也显示成开着, 和详情页对不上。
     */
    val types: List<String> = emptyList()
)

internal enum class AppSortOrder(val label: String) {
    NAME("名称升序"), RECENT_INSTALL("最近安装"), ENABLED_FIRST("已开启优先")
}

internal fun appEntryComparator(order: AppSortOrder): Comparator<AppEntry> {
    val byName = appNameComparator()
    return if (order == AppSortOrder.RECENT_INSTALL)
        compareByDescending<AppEntry> { it.firstInstallTime }.then(byName) else byName
}

internal fun appNameComparator(): Comparator<AppEntry> {
    val collator = java.text.Collator.getInstance(java.util.Locale.SIMPLIFIED_CHINESE)
    return Comparator { left, right ->
        val compared = collator.compare(left.name, right.name)
        if (compared != 0) compared else left.pkg.compareTo(right.pkg)
    }
}

/**
 * 一行的**显示状态**，在列表数据层一次性算好。
 *
 * 以前 item 里每次组合都要调 `settings.isWhitelisted()` / `appSwitchOn()`，
 * 滚动时每帧好几个新行进场就重复读一遍 SharedPreferences；排序的 comparator
 * 又把 `appSwitchOn` 调了 O(n log n) 次。现在每个应用只算一次，行里全是现成的值。
 */
@Immutable
private data class AppRowUi(
    val app: AppEntry,
    val checked: Boolean,
    val whitelisted: Boolean,
    val interactive: Boolean,
    val hint: String?
)

/**
 * 应用列表的数据缓存。
 *
 * 点进某个应用的详情页时, 整个列表会从组合里被摘掉 —— 如果数据也跟着没了,
 * 返回时就得重新扫一遍 145 个应用 (装图标 + 算规则类型), 列表先空一下再填上,
 * 滚动位置也就被冲掉了。
 *
 * 把数据放在这一层: 列表离开屏幕时数据还在, 回来时直接显示, 位置不动。
 */
/**
 * 应用列表数据的内存缓存。
 *
 * 2026-11-08 由 class + `remember` 改成 **object 单例**。
 *
 * 原来它挂在 MainActivity 的 `remember` 上，Activity 一旦重建（主题切换、分屏、
 * 后台被回收后回来），整份数据连同 145 个图标的位图一起丢，下次进列表页
 * 得重新 `queryIntentActivities` + 逐个 `getApplicationIcon` + 缩放 —— 那是几十毫秒
 * 到上百毫秒的主线程之外的重活，用户感受就是"每次点进来都转一下"。
 *
 * 放到进程级之后，只要进程还在，列表数据就一直有效；真要刷新有下拉，
 * 规则集合变了也会自动重算（stamp 比对）。
 */
object AppsListHolder {
    var data by mutableStateOf<List<AppEntry>>(emptyList())
    /** 数据对应的「规则版本」: 规则变了才需要重算 */
    var stamp by mutableStateOf(-1)
    /**
     * 上一次的「包名 + 名称 + 图标」扫描结果（不含跳过类型）。
     *
     * 规则库比应用扫描慢得多（磁盘缓存命中也要 0.9s，冷解 1.4~2.3s）。
     * 把这两件事拆开之后：进程起来 0.2 秒就有完整列表可看（图标来自磁盘缓存），
     * 规则就绪后再补一次 types —— 补 types 只走一遍 HashMap 查询，
     * 不用重新 `queryIntentActivities`，更不用重新解 145 张图标。
     */
    var base by mutableStateOf<List<AppBase>>(emptyList())
    /**
     * 正在做全量扫描（预热或兜底）。
     *
     * 列表页据此避免重复扫：预热还没跑完时用户点进「应用」页，原来会再起一次
     * `queryIntentActivities` + 164 次 `getApplicationIcon` —— 两个线程同时解图标，
     * CPU/IO 直接打满，表现出来的就是「一进列表就卡死」。
     */
    var scanning by mutableStateOf(false)
}

/** 与规则无关的那部分应用信息 */
@Immutable
data class AppBase(
    val pkg: String,
    val name: String,
    val systemApp: Boolean = false,
    val firstInstallTime: Long = 0L
)

/** 列表里图标显示约 40dp，2x 屏取 72px 足够，再大只是白占内存和磁盘 */
private const val ICON_PX = 72

/*
 * 圆角形状提到顶层。
 *
 * `RoundedCornerShape(16.dp)` 写在 composition 里就是每行每次重组都新建一个对象 ——
 * 列表滚动时不断有行进出组合，这些看起来「只是个常量」的东西全变成了分配压力，
 * 在内存吃紧的机器上会直接反映成掉帧。形状与主题无关，可以安全地复用同一份。
 */
private val RowShape = RoundedCornerShape(16.dp)
private val IconBoxShape = RoundedCornerShape(11.dp)
private val IconShape = RoundedCornerShape(8.dp)
private val PillShape = RoundedCornerShape(9.dp)

/**
 * 扫已装应用（包名 / 应用名 / 图标），优先吃 [AppIconCache] 的磁盘缓存。
 *
 * 这个函数**不碰规则库**，所以进程一启动就能跑，不必等 `rulesLoaded`。
 */
suspend fun scanAppBases(
    context: android.content.Context,
    /**
     * 冷扫（缓存没命中）时先把「包名 + 应用名」这批结果交出去。
     *
     * 164 次 `getApplicationIcon` 实测 2.5 秒，而 `queryIntentActivities` +
     * `getApplicationLabel` 只要几十毫秒。中间这 2.5 秒如果什么都不显示，
     * 用户看到的就是「打开应用 → 空白 → 一顿」，这正是他一直在说的那个问题。
     * 有这条回调就能先撑起一个纯文字列表，图标随扫随补。
     *
     * **在 IO 线程调用**，回调里别碰 UI，只写状态。
     */
    onPartial: ((List<AppBase>) -> Unit)? = null
): List<AppBase> =
    withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        /*
         * 这里**不要**降到 THREAD_PRIORITY_BACKGROUND。
         *
         * 试过：冷扫 164 个应用 `getApplicationIcon` 在后台优先级下从 2516ms
         * 拖到 4023ms —— 它被规则库解析按在地上，用户装完新版头一次打开
         * 要盯着空列表四秒。首次冷扫只在装机/升级后发生一次，
         * 拿这 1.5 秒换「首屏不卡」不划算，因为谁在扫的时候用户正好在首页
         * 翻设置的概率很低，而列表真的要等四秒是必然发生的。
         */
        val pm = context.packageManager

        /*
         * 第一步：**无条件**把上次的缓存放上屏，不等 PackageManager。
         *
         * `queryIntentActivities()` 平时几十毫秒，但刚装完/更新完应用、或者系统正在
         * 重新扫描包的时候，实测能慢到 1.8 秒（极端情况 12 秒）。原来的顺序是
         * 「先问包列表 → 再决定读不读缓存」，列表得等那次查询回来才可能有内容，
         * 这段时间用户看到的就是空白 —— 这就是「一打开应用列表就卡住」的来源。
         * 现在缓存先上屏，核对指纹放在后面；一致就直接用，不一致再重扫。
         */
        val snap = AppIconCache.loadIndex(context)
        val cachedBases = snap?.entries
            ?.map { AppBase(it.pkg, it.name) }
            ?.sortedBy { it.name }
        if (cachedBases != null && onPartial != null) {
            onPartial(cachedBases)
            RunLog.i("APPS cache-quick n=${cachedBases.size} ${System.currentTimeMillis() - t0}ms"
            )
        }

        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launchInfos = try {
            pm.queryIntentActivities(intent, 0)
                .map { it.activityInfo.applicationInfo }
                .distinctBy { it.packageName }
        } catch (_: Exception) {
            emptyList()
        }
        /*
         * 补齐全部已安装应用，包含没有桌面入口的系统包。
         *
         * 只用 `queryIntentActivities` 时，列表 = 「有桌面图标的应用」。这个口径在
         * 干净的系统上没问题（本机 171 个），但有些 ROM 会把结果裁掉一大截 ——
         * ColorOS / HyperOS 的「读取应用列表」隐私开关、企业管控机、开了应用隐藏的机器，
         * 实测会只剩几十个，而且因为是同一口径，**下拉刷新也永远不回来**。
         * 用户看到的就是「装了 100 多个只列出 40 个」。
         *
         * 这里合入 `getInstalledApplications` 的完整结果，系统/用户筛选只控制显示。
         * 显示系统组件不表示启用它；仍沿原白名单、硬排除及用户开关控制执行。
         * 两个来源按包名去重，系统标记、安装时间和图标仍走同一次扫描缓存。
         */
        val infos = run {
            val installed = try {
                pm.getInstalledApplications(0)
            } catch (_: Exception) {
                emptyList()
            }
            if (installed.isEmpty()) return@run launchInfos
            val merged = ArrayList<ApplicationInfo>(launchInfos.size + 32)
            merged.addAll(launchInfos)
            val seen = HashSet<String>(launchInfos.size * 2)
            for (ai in launchInfos) seen.add(ai.packageName)
            var added = 0
            for (ai in installed) {
                if (ai.packageName == context.packageName) continue
                if (!seen.add(ai.packageName)) continue
                merged.add(ai)
                added++
            }
            if (added > 0) {
                RunLog.i("APPS merge launch=${launchInfos.size} installed=${installed.size} added=$added"
                )
            }
            merged.sortedBy { it.packageName }
        }
        if (infos.isEmpty()) return@withContext (cachedBases ?: emptyList())

        val systemPackages = infos.asSequence()
            .filter { (it.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0 }
            .map { it.packageName }.toHashSet()
        // 一次批量查询真实首次安装时间；类型重建、排序及输入搜索都复用此结果。
        val installTimes = runCatching { pm.getInstalledPackages(0) }
            .getOrDefault(emptyList()).associate { it.packageName to it.firstInstallTime }
        val fp = AppIconCache.fingerprint(infos, context.packageName)
        if (snap != null && snap.fp == fp && cachedBases != null) {
            RunLog.i("APPS cache n=${cachedBases.size} ${System.currentTimeMillis() - t0}ms"
            )
            return@withContext cachedBases.map { it.copy(systemApp = it.pkg in systemPackages,
                firstInstallTime = installTimes[it.pkg] ?: 0L) }
        }

        // 先把名字交出去，列表立刻有东西可看
        if (onPartial != null) {
            val quick = infos.map { ai ->
                AppBase(ai.packageName, labelOf(pm, ai), ai.packageName in systemPackages,
                    installTimes[ai.packageName] ?: 0L)
            }.sortedBy { it.name }
            onPartial(quick)
            RunLog.i("APPS names n=${quick.size} ${System.currentTimeMillis() - t0}ms"
            )
        }
        /*
         * 增量更新，不是整份重建。
         *
         * 指纹不一致只说明「有东西变了」，不代表全都要重来。逐个包比 APK 的
         * `lastModified`：没变的把旧缓存里的图标字节**原样搬过来** —— 不创建 Bitmap、
         * 不碰 PackageManager；只有真新增 / 真更新过的包才 `getApplicationIcon`。
         * 装一个新应用通常只需要重算 1 个，耗时几十毫秒。
         *
         * 覆盖安装牛跳跳自己不会触发这里：指纹里已经排除了自己。
         */
        val oldByPkg = snap?.byPkg
        val rows = ArrayList<AppIconCache.Row>(infos.size)
        val bases = ArrayList<AppBase>(infos.size)
        var reused = 0
        var rebuilt = 0
        for (ai in infos) {
            val mtime = try {
                java.io.File(ai.sourceDir ?: "").lastModified()
            } catch (_: Exception) {
                0L
            }
            val o = oldByPkg?.get(ai.packageName)
            if (o != null && o.mtime == mtime) {
                val raw = if (o.len > 8) AppIconCache.readRaw(context, o) else null
                if (raw != null || o.len <= 8) {
                    rows.add(AppIconCache.Row(ai.packageName, o.name, mtime, raw))
                    bases.add(AppBase(ai.packageName, o.name, ai.packageName in systemPackages, installTimes[ai.packageName] ?: 0L))
                    reused++
                    continue
                }
            }
            val name = labelOf(pm, ai)
            val bmp = try {
                pm.getApplicationIcon(ai).toIconBitmap(ICON_PX)
            } catch (_: Exception) {
                null
            }
            rows.add(AppIconCache.Row(ai.packageName, name, mtime, AppIconCache.encodeIcon(bmp)))
            bases.add(AppBase(ai.packageName, name, ai.packageName in systemPackages, installTimes[ai.packageName] ?: 0L))
            rebuilt++
        }
        AppIconCache.save(context, fp, rows)
        /*
         * save() 的 finally 会 closeQuietly() → mem.evictAll()，把内存缓存清空。
         * 若这是「装了新应用」触发的重扫（指纹变化），不补预热的话，用户下次进列表
         * 第一次 fling 又会边滑边读盘发涩。这里趁还在 IO 线程，立刻把新缓存填满。
         * 正常下拉刷新指纹不变、走不到 save，也就不会重复预热。
         */
        AppIconCache.prewarmAll(context)
        RunLog.i("APPS scan n=${bases.size} reused=$reused rebuilt=$rebuilt " +
                "${System.currentTimeMillis() - t0}ms"
        )
        bases.sortedBy { it.name }
    }

private fun labelOf(pm: PackageManager, ai: ApplicationInfo): String = try {
    pm.getApplicationLabel(ai).toString()
} catch (_: Exception) {
    ai.packageName
}

/**
 * 把扫描结果配成列表行（算跳过类型）。
 *
 * 与 [buildAppEntries] 的区别：这里是**同步**的，给 `scanAppBases` 的
 * onPartial 回调直接用（那个回调在 IO 线程，不能 suspend）。
 */
fun toAppEntries(
    base: List<AppBase>,
    settings: Settings,
    repo: RuleRepository
): List<AppEntry> {
    val learned = com.sheepskip.app.data.AppState.learnedRules.value
    val userRules = com.sheepskip.app.data.AppState.userRules.value
    return base.map { b ->
        val types = repo.typesFor(
            b.pkg,
            true, true, true, true,   // 大类开关已隐藏（2026-11-19），计数不再按分类开关过滤
            learned, userRules
        )
        AppEntry(
            pkg = b.pkg,
            name = b.name,
            systemApp = b.systemApp,
            firstInstallTime = b.firstInstallTime,
            typeIcons = typeIconsOf(types),
            types = types.entries.sortedByDescending { it.value }.map { it.key }
        )
    }
}

/** 规则集合的指纹，只算 id —— 规则对象里还有 actionCount 这类每次跳过都会变的运行时字段 */
fun appListStamp(): Int {
    val learned = com.sheepskip.app.data.AppState.learnedRules.value
    val user = com.sheepskip.app.data.AppState.userRules.value
    return learned.map { it.id }.hashCode() * 31 + user.map { it.id }.hashCode()
}

/**
 * 扫描已装应用、预解码图标、算好每个应用的跳过类型。
 *
 * 抽成顶层函数是为了能**在进页面之前跑**：参考瞬启的做法，
 * 它的 `AppInfoRepository` 用 `SharingStarted.Eagerly` 在进程启动时就把
 * 全部 AppInfo + Drawable 装进两个 StateFlow，列表页拿到的第一帧就是满的。
 * 牛跳跳原来在 `AppsPage` 的 `LaunchedEffect` 里才开扫 ——
 * 用户点进"应用"标签时先是空列表，几十到上百毫秒后 145 项一次性灌进来，
 * 那一下要同时做 key diff、可见项组合、145 张位图上传纹理，主线程直接顶满。
 *
 * 调用方：`AppsPage`（下拉刷新 / 首次进入兜底）与 `MainActivity`（启动预热）。
 * 返回 Pair(规则指纹, 数据)，由调用方决定要不要写回 [AppsListHolder]。
 */
suspend fun buildAppEntries(
    context: android.content.Context,
    settings: Settings,
    repo: RuleRepository,
    /*
     * 已经扫好的「包名/名称/图标」。传 null 会自己扫（下拉刷新、进页面兜底）。
     *
     * 单独传进来的意义：规则加载完之后只需要补 types，
     * 不必为了 types 再 `queryIntentActivities` 一遍、更不必重新解图标。
     */
    base: List<AppBase>? = null
): Pair<Int, List<AppEntry>> = withContext(Dispatchers.IO) {
    val t0 = System.currentTimeMillis()
    val learned = com.sheepskip.app.data.AppState.learnedRules.value
    val userRules = com.sheepskip.app.data.AppState.userRules.value
    val stamp = learned.map { it.id }.hashCode() * 31 + userRules.map { it.id }.hashCode()
    val src = base ?: scanAppBases(context)
    val list = toAppEntries(src, settings, repo)
    RunLog.i("APPS types n=${list.size} ${System.currentTimeMillis() - t0}ms"
    )
    stamp to list
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppsPage(
    settings: Settings,
    repo: RuleRepository,
    onOpenDetail: (AppEntry) -> Unit,
    /*
     * 列表状态由外面传进来。
     *
     * 原因: 点进某个应用的详情页时, 整个应用列表会从组合里被摘掉 (详情页顶替了它),
     * 于是列表自己的 remember 状态一起没了 —— 返回时列表回到最上面,
     * 用户在 145 个应用里翻到第 80 个, 点进去看一眼再退回来, 又得从头找一遍。
     *
     * 把 LazyListState (以及搜索词) 提到上一层去存, 详情页打开时列表虽然不在屏幕上,
     * 它的滚动位置照样留着, 回来时原地不动。
     */
    listState: LazyListState,
    query: String,
    onQueryChange: (String) -> Unit,
    holder: AppsListHolder,
    /**
     * 2.0 共享元素转场：列表里的小图标要与详情页的大图标联动飞行。
     * 两个作用域都由 MainActivity 提供。
     */
    sharedScope: androidx.compose.animation.SharedTransitionScope? = null,
    animScope: androidx.compose.animation.AnimatedVisibilityScope? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    /*
     * 设置版本号: 任何开关写入都会 +1, 读它即订阅。
     *
     * 这里刻意把值取出来用在 remember 的键上, 而不是只「读一下就不用」——
     * 只读不用时这一行不构成对本页的依赖, 出现过「开关点了、列表上的
     * 『已开启 N 个』不跟着变, 切一次页面才对」的问题。
     */
    val rev = settings.revision.intValue
    val apps = holder.data
    // 自学习规则 / 开屏固化规则也算「这个应用有什么」——详情页算了它们, 列表也必须算,
    // 否则同一个应用在两处会显示成不同的状态。
    val learned by com.sheepskip.app.data.AppState.learnedRules.collectAsState()
    val userRules by com.sheepskip.app.data.AppState.userRules.collectAsState()
    /*
     * 规则版本号: 自学习/自定义规则变了才需要重算列表。
     * 只用 id 的哈希 —— 规则对象里还有 actionCount 这类运行时字段, 跳过一次就变,
     * 拿整个对象算哈希会让列表每跳一次广告就重算一遍。
     */
    val stamp = remember(learned, userRules) {
        learned.map { it.id }.hashCode() * 31 + userRules.map { it.id }.hashCode()
    }

    /*
     * 列表数据一次性准备到位: 应用名、图标位图、跳过类型。
     *
     * 原来这三样都在 item 里现算 —— 图标每次滚进屏幕都要 Bitmap.createBitmap + draw,
     * 类型图标每次重组都要调 repo.typesFor() 建一张 HashMap。
     * 一屏十来个 item、滚动时每秒几十帧, 主线程就被这些「每帧重算的常量」塞满了,
     * 表现出来就是列表滑动发涩。现在全部搬到 IO 线程算一次。
     *
     * 键上带 learned / userRules: 规则集合变了 (跳过开屏后固化了一条) 才重建,
     * 用户改开关不会触发 —— 那个只影响每行的显示, 在行内算。
     */
    /*
     * 下拉刷新：手动重扫一次已安装应用。
     *
     * 列表数据本来只在「规则集合变化」时重建，装了新应用它不会自己冒出来 ——
     * 要么杀进程重开，要么就得有这么一个手动入口。
     * refreshKey 参与 LaunchedEffect 的键，且刷新时跳过「数据还在就不重算」的短路。
     */
    var refreshing by remember { mutableStateOf(false) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var showAppsPermissionDialog by remember { mutableStateOf(false) }
    val appsPermission = remember { com.hjq.permissions.permission.PermissionLists.getGetInstalledAppsPermission() }
    val scope = rememberCoroutineScope()
    var returningFromAppsPermission by remember { mutableStateOf(false) }
    var permissionDenied by remember { mutableStateOf(false) }
    var permissionPromptDismissed by rememberSaveable { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current
    // 只在进入/回到前台时检查，无周期权限轮询，也不按应用数量猜授权。
    LaunchedEffect(lifecycleOwner, context) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val granted = withContext(Dispatchers.IO) {
                com.hjq.permissions.XXPermissions.isGrantedPermission(context, appsPermission)
            }
            if (granted) {
                showAppsPermissionDialog = false
                permissionPromptDismissed = false
                permissionDenied = false
                if (returningFromAppsPermission) { refreshKey++; returningFromAppsPermission = false }
            } else if (!permissionPromptDismissed) showAppsPermissionDialog = true
            kotlinx.coroutines.awaitCancellation()
        }
    }

    fun requestAppsPermission() {
        showAppsPermissionDialog = false
        permissionPromptDismissed = true
        returningFromAppsPermission = true
        try {
            if (permissionDenied) {
                com.hjq.permissions.XXPermissions.startPermissionActivity(context, appsPermission)
            } else {
                com.hjq.permissions.XXPermissions.with(context).permission(appsPermission)
                    .request { _, denied ->
                        scope.launch {
                            val granted = withContext(Dispatchers.IO) {
                                com.hjq.permissions.XXPermissions.isGrantedPermission(context, appsPermission)
                            }
                            permissionDenied = denied.isNotEmpty() || !granted
                            showAppsPermissionDialog = !granted
                            if (granted) {
                                permissionPromptDismissed = false
                                if (returningFromAppsPermission) { refreshKey++; returningFromAppsPermission = false }
                            }
                        }
                    }
            }
        } catch (_: Exception) {
            permissionDenied = true
            com.sheepskip.app.ui.openAppDetails(context)
        }
    }

    /*
     * 装 / 卸应用后自动刷新列表，不必杀进程或手动下拉。
     *
     * 图标缓存层早就是增量的（指纹变化只重算真正变过的包，装一个新应用约几十毫秒，
     * 见 scanAppBases 的「增量更新，不是整份重建」）；缺的一直是「数据层什么时候重算」——
     * 以前只在规则集合变化或下拉刷新时重算，所以装完新应用列表里不会自己冒出来。
     * 这里补上包变化广播，只让列表重算一次，图标仍走原来的增量路径。
     */
    DisposableEffect(context) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context, i: Intent) {
                if (i.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
                val changed = i.data?.schemeSpecificPart
                if (changed == context.packageName) return
                refreshKey++
            }
        }
        val filter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        androidx.core.content.ContextCompat.registerReceiver(
            context, receiver, filter,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    LaunchedEffect(refreshKey, learned, userRules) {
        // 数据还在、规则也没变 -> 不用重算 (从详情页返回就是这种情况)
        if (refreshKey == 0 && holder.data.isNotEmpty() && holder.stamp == stamp) {
            refreshing = false
            return@LaunchedEffect
        }
        /*
         * 预热正在扫: 等它，别自己再开一遍。
         *
         * 两边同时 `queryIntentActivities` + 164 次 `getApplicationIcon`，
         * 等于把图标解码做两遍、还两个线程抢 IO —— 用户点进列表就是卡死，
         * 然后几秒后突然好。等它跑完再决定要不要兜底，代价只是这一屏多转半秒。
         */
        if (refreshKey == 0 && holder.scanning) {
            var waited = 0
            while (holder.scanning && waited < 8_000) {
                kotlinx.coroutines.delay(120)
                waited += 120
            }
            if (holder.data.isNotEmpty()) {
                refreshing = false
                return@LaunchedEffect
            }
        }
        /*
         * 已有扫描结果就直接复用，不再 `queryIntentActivities` + 解图标。
         * 下拉刷新（refreshKey != 0）必须重扫 —— 用户拉那一下就是为了看新装的应用。
         */
        val base = if (refreshKey == 0 && holder.base.isNotEmpty()) {
            holder.base
        } else {
            scanAppBases(context).also { holder.base = it }
        }
        val (newStamp, list) = buildAppEntries(context, settings, repo, base)
        holder.data = list
        holder.stamp = newStamp
        refreshing = false
    }

    // 列表与详情读取同一个应用总开关。
    fun appSwitchOn(app: AppEntry): Boolean =
        app.pkg !in com.sheepskip.app.engine.RuleEngine.NEVER_SCAN &&
            !settings.isWhitelisted(app.pkg) && settings.isAppEnabled(app.pkg)
    /*
     * 列表顺序: 已开启的排前面, 未开启的排后面, 两组内部各自按名称。
     *
     * 为什么不在数据层 (holder.data) 里排: 那个排序只看「这个应用有没有规则」,
     * 而开关状态是用户随时在改的 —— 存在数据里就不会跟着变。
     * 这里按 rev 重算, 拨一下开关, 对应行立刻归到该去的那一组。
     */
    /*
     * 一屏数据 + 排序一次算完。
     *
     * 关键：`appSwitchOn()` 每个应用只调一次，排序直接按算好的 checked 排，
     * 不再在 comparator 里 O(n log n) 次反复读设置；行里也不再读 SharedPreferences。
     */
    /*
     * 开关状态的「指纹」。
     *
     * 排序规则是「已开启的排前面、组内按应用名」，所以 rows 必须知道每个应用开没开。
     * 但直接把 `rev`（设置版本号）当 key 是不行的 —— 服务启动那几秒里每次写设置
     * 都会把它推高，164 行就整个重建 + 重排一遍，用户刚打开列表在滑正好撞上。
     * 这里改成一个只反映「开关状态组合」的哈希：`rev` 变了只重算这 164 次判定（约 2ms），
     * 判定结果没变就不动 rows。真要有人拨开关，才重建这一屏。
     */
    val switchKey = remember(apps, rev) {
        var k = 0
        for (a in apps) {
            k = k * 31 + a.pkg.hashCode()
            k = k * 31 + if (appSwitchOn(a)) 1 else 0
            k = k * 31 + if (settings.isWhitelisted(a.pkg)) 1 else 0
        }
        k
    }
    /*
     * 全量行只跟「应用集合 + 开关组合」走，不跟搜索词走。
     * 原来每敲一个字都要把过滤结果重新 map（逐行读白名单 / 开关）+ 排序一遍，
     * 输入时整屏跟着重算，就是搜索发涩的来源。现在排序与状态判定只做一次，
     * 输入时只在已排好序的行上做一次纯过滤。
     */
    val allRows = remember(apps, switchKey) {
        apps.map { app ->
            val wl = settings.isWhitelisted(app.pkg)
            val usable = app.pkg !in com.sheepskip.app.engine.RuleEngine.NEVER_SCAN && !wl
            AppRowUi(
                app = app,
                checked = appSwitchOn(app),
                whitelisted = wl,
                interactive = usable,
                hint = null
            )
        }
    }
    val sortOrder = AppSortOrder.valueOf(settings.appsSortOrder)
    val showSystemApps = settings.appsShowSystem
    val showUserApps = settings.appsShowUser
    val filteredRows = remember(allRows, query, showSystemApps, showUserApps) {
        allRows.filter { row ->
            (if (row.app.systemApp) showSystemApps else showUserApps) &&
                (query.isBlank() || row.app.name.contains(query, true) || row.app.pkg.contains(query, true))
        }
    }
    val rows = remember(filteredRows, sortOrder) {
        val byApp = appEntryComparator(sortOrder)
        val comparator = Comparator<AppRowUi> { left, right -> byApp.compare(left.app, right.app) }
        filteredRows.sortedWith(if (sortOrder == AppSortOrder.ENABLED_FIRST)
            compareBy<AppRowUi> { !it.checked }.then(comparator) else comparator)
    }
    /*
     * 「已开启」口径**定死**（2026-11-21 用户定板）：
     * 与列表行右侧显示的「已开启」完全一致 —— 行上显示已开启的，就算一个。
     *
     * 判据就是 `it.checked`（内部是 appSwitchOn：非白名单 + 总开关开 +
     * 有规则则看任一类型、无规则则看品牌兜底）。以后不再改口径，
     * 界面上的数字与每一行的状态永远对得上。
     */
    val enabledCount = remember(rows) { rows.count { it.checked } }
    /*
     * 白名单数量：按「列表里实际出现的应用」算，不是 settings.whitelistCount() ——
     * 默认名单里带着相册、相机这些设备上可能根本没装/没有启动入口的包，
     * 直接报总数会出现「列表里一个都找不到，却写着白名单 8 个」。
     */
    val whitelistCount = remember(rows) { rows.count { it.whitelisted } }

    Box(modifier = modifier.fillMaxSize()) {
        /*
         * 页面结构按 C17 设置页（用户录屏）定板：
         *   大标题 → 搜索框 → 计数行 → 列表，**整体一起向上滚**；
         *   滚到搜索框碰到顶部时它吸附（stickyHeader），标题滚走。
         * 之前把搜索框直接钉死在最上面、标题放在它下面 —— 顺序是反的。
         */
        val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        val stickyTop = statusTop + LsSpace.statusGlass
        /*
         * 列表里的搜索区是否已滚出视野（首项 0=让位 Spacer, 1=标题, 2=搜索区）。
         * 一旦滚过去，顶部固定副本淡入，效果等同于「搜索框吸附在顶部」。
         */
        /*
         * 触发阈值 = 整个搜索区（搜索框 46 + 间距 8 + 计数行 ~46 + 底距 8 ≈ 108dp）都滚出顶部。
         * 之前用 24px 判断：列表内的搜索区还有大半截露着，固定副本就淡入了 —— 看起来是两份。
         */
        val searchAreaPx = with(androidx.compose.ui.platform.LocalDensity.current) {
            108.dp.toPx().toInt()
        }
        val searchScrolledAway by remember(searchAreaPx) {
            derivedStateOf {
                listState.firstVisibleItemIndex > 2 ||
                    (listState.firstVisibleItemIndex == 2 && listState.firstVisibleItemScrollOffset >= searchAreaPx)
            }
        }


        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = {
                refreshing = true
                refreshKey++
            },
            modifier = Modifier.fillMaxSize()
        ) {
        if (apps.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = ls.accent)
            }
        } else {
            LazyColumn(
                state = listState,
                // 让位统一：与设置页/规则页同一套（状态栏 + 顶部玻璃区）
                contentPadding = PaddingValues(
                    // 左右 16dp 不能丢（2026-11-20 回归：只写了 top/bottom，列表贴到屏幕边缘）
                    start = 16.dp,
                    end = 16.dp,
                    top = statusTop + LsSpace.statusGlass,
                    bottom = 112.dp
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {

                // 页头随列表滚走
                item {
                    PageHeader("应用", "用于逐个控制启用哪些App。", insetTop = false,
                        trailing = {
                            AppsFilterMenu(sortOrder, { settings.appsSortOrder = it.name },
                                showSystemApps, { settings.appsShowSystem = it },
                                showUserApps, { settings.appsShowUser = it })
                        })
                }
                /*
                 * 搜索 + 计数（列表内的原始位置）。
                 *
                 * 顶部另有一份固定副本，只有当这一份滚出视野后才淡入 ——
                 * 等效于 stickyHeader，但不依赖实验性 API、也不会在吸附瞬间跳位。
                 */
                item {
                    AppSearchArea(
                        query = query,
                        onQueryChange = onQueryChange,
                        rowsCount = rows.size,
                        enabledCount = enabledCount,
                        whitelistCount = whitelistCount,
                        onAllOn = {
                            val targets = rows.filter { it.app.types.isNotEmpty() && it.interactive }
                            settings.setAllAppsAndTypes(
                                targets.map { it.app.pkg }, SkipType.entries.map { t -> t.key }, true
                            )
                        },
                        onAllOff = {
                            val targets = rows.filter { it.app.types.isNotEmpty() && it.interactive }
                            settings.setAllAppsAndTypes(
                                targets.map { it.app.pkg }, SkipType.entries.map { t -> t.key }, false
                            )
                        }
                    )
                }
                items(rows, key = { it.app.pkg }, contentType = { "app" }) { row ->
                    val app = row.app
                    AppRow(
                        app = app,
                        checked = row.checked,
                        interactive = row.interactive,
                        whitelisted = row.whitelisted,
                        hint = row.hint,
                        sharedScope = sharedScope,
                        animScope = animScope,
                        onCheckedChange = { settings.setAppEnabled(app.pkg, it) },
                        onClick = { onOpenDetail(app) }
                    )
                }
            }
        }
        }
        if (showAppsPermissionDialog) {
            LsAlertDialog(
                onDismissRequest = { showAppsPermissionDialog = false; permissionPromptDismissed = true },
                title = { Text("应用列表权限", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = ls.textPrimary) },
                text = { Text("请允许牛跳跳读取应用列表，用于显示、搜索及逐个控制已安装的 App。列表不会上传。",
                    fontSize = 13.sp, lineHeight = 19.sp, color = ls.textSecondary) },
                onConfirm = { requestAppsPermission() },
                confirmButton = { Text(if (permissionDenied) "去设置" else "允许", color = ls.accentText, fontSize = 15.sp) },
                dismissButton = { Text("稍后", color = ls.textSecondary, fontSize = 15.sp) }
            )
        }
        AnimatedVisibility(
            visible = searchScrolledAway,
            modifier = Modifier.align(Alignment.TopCenter),
            enter = fadeIn(tween(140)),
            exit = fadeOut(tween(120))
        ) {
            Column(
                Modifier.fillMaxWidth()
                    /*
                     * 固顶区背景（2026-11-22 第三次修「割裂感」）。
                     *
                     * 之前是**纯实色**填充，和上方 MainActivity 的顶部玻璃条（模糊 contentHaze）
                     * 拼在一起，就是两块质感完全不同的区域：上截是模糊的、下截是死的色块，
                     * 交界处一条横线 —— 用户说的两个区域割裂。
                     *
                     * 现在改成**纵向渐变**：顶部用与页面背景完全一致的颜色（和玻璃条下沿无缝），
                     * 到底部渐隐到透明 —— 列表从下面滚上来时是「渐隐进固顶区」，
                     * 不是被一块色块硬切。渐变比实色更接近毛玻璃的观感，且不引入新的
                     * RenderEffect（不会回到黑屏那条路）。
                     */
                    .background(
                        androidx.compose.ui.graphics.Brush.verticalGradient(
                            0f to com.sheepskip.app.ui.theme.ls.background.blend(
                                com.sheepskip.app.ui.theme.ls.accent.copy(alpha = 0.16f), 0.45f
                            ),
                            0.78f to com.sheepskip.app.ui.theme.ls.background.blend(
                                com.sheepskip.app.ui.theme.ls.accent.copy(alpha = 0.16f), 0.45f
                            ),
                            1f to Color.Transparent
                        )
                    )
                    .padding(top = stickyTop)
                    .padding(horizontal = 16.dp)
                    /* 底部留白：统计文字下面再垫一段渐变尾巴，
                       否则列表里正滚过这一行的卡片会跟统计文字叠在一起（截图实测）。 */
                    .padding(bottom = 14.dp)
            ) {
                AppSearchArea(
                    query = query,
                    onQueryChange = onQueryChange,
                    rowsCount = rows.size,
                    enabledCount = enabledCount,
                    whitelistCount = whitelistCount,
                    onAllOn = {
                        val targets = rows.filter { it.app.types.isNotEmpty() && it.interactive }
                        settings.setAllAppsAndTypes(
                            targets.map { it.app.pkg }, SkipType.entries.map { t -> t.key }, true
                        )
                    },
                    onAllOff = {
                        val targets = rows.filter { it.app.types.isNotEmpty() && it.interactive }
                        settings.setAllAppsAndTypes(
                            targets.map { it.app.pkg }, SkipType.entries.map { t -> t.key }, false
                        )
                    }
                )
            }
        }

    }
}

@Composable
private fun AppRow(
    app: AppEntry,
    checked: Boolean,
    interactive: Boolean,
    whitelisted: Boolean,
    hint: String?,
    /**
     * 2.0 共享元素转场作用域。列表图标与详情页大图标用同一个 key 联动。
     */
    sharedScope: androidx.compose.animation.SharedTransitionScope? = null,
    animScope: androidx.compose.animation.AnimatedVisibilityScope? = null,
    companionSelection: Boolean = false,
    onCheckedChange: ((Boolean) -> Unit)? = null,
    onClick: () -> Unit
) {
    val c = ls
    val ctx = LocalContext.current
    /*
     * 图标按需加载（学 KernelSU 的 AppIconImage）。
     *
     * 组合阶段只查内存 LRU，命中就直接画；没命中才在 IO 线程从磁盘读这一张。
     * 之前是启动时把 164 张全解码成 Bitmap 常驻（3.4MB + 164 次 createBitmap），
     * 在这台只剩 400MB 可用内存的机器上把内存压力顶满了 —— 列表慢速拖动每帧 13ms。
     * 现在只有可见的十来行持有位图，其余留在磁盘。
     */
    var icon by remember(app.pkg) { mutableStateOf(AppIconCache.getCached(app.pkg)) }
    if (icon == null) {
        LaunchedEffect(app.pkg) {
            val loaded = withContext(Dispatchers.IO) { AppIconCache.loadInto(ctx, app.pkg) }
            if (loaded != null) icon = loaded
        }
    }
    val primaryColor = c.textPrimary
    val tertiaryColor = c.textTertiary
    /*
     * 摘要只有一行，而且**三选一**，不是拼接。
     *
     * 参考 GKD 的 AppItemCard：它整行只有 title + summary 两段文字，
     * summary 是「规则数量」，没有规则时退化成包名。牛跳跳原来是
     * 「应用名 + 包名 + 类型图标」三段，每多一段就多一次文本测量和一次布局，
     * 列表慢速滚动时每帧都要重算一遍 —— 实测比系统设置的应用列表差一个数量级。
     * 现在改成：有类型标记就显示类型标记（信息量最大），没有就显示提示语，
     * 再没有才显示包名。一行一段，长度稳定。
     */
    val summaryText = remember(app.pkg, app.typeIcons, hint, whitelisted, companionSelection) {
        when {
            companionSelection -> app.pkg
            whitelisted -> "引擎不介入这个应用"
            app.typeIcons.isNotEmpty() -> app.typeIcons.joinToString("   ") { it.first }
            hint != null -> hint
            else -> app.pkg
        }
    }
    // 2026-12-10: show the shared switch for editable rows; whitelist/non-participating stay labels.
    val statusText = when {
        whitelisted -> "已白名单"
        !interactive -> "未参与"
        checked -> "已开启"
        else -> "未开启"
    }
    val statusColor = if (checked && interactive && !whitelisted) c.accent else tertiaryColor
    /*
     * 一行就是一个 Row，不再套 Surface。
     *
     * Surface 在 Material3 里是 Box + background + clip + contentColor + 语义，
     * 这一层对纯色卡片没有任何视觉收益，但每行多一层组合、多一个节点。
     * 圆角、底色直接用 background(color, shape) 表达。
     */
    Row(
        Modifier
            .fillMaxWidth()
            .height(RowHeight)
            .clip(RowShape)
            .background(c.card)
            /*
             * 整行合成一个无障碍节点（参考瞬启 AppItemCard 的 clearAndSetSemantics）。
             * 一行里七八个可见控件就对应七八个语义节点，滚动时每帧都有新行进场，
             * 语义树要跟着重建一遍；牛跳跳自己常驻无障碍服务，这项开销比普通应用更明显。
             */
            .clearAndSetSemantics {
                contentDescription = app.name
                stateDescription = when {
                    whitelisted -> "白名单，引擎不介入"
                    checked -> "已开启"
                    else -> "未开启"
                }
                onClick(label = if (companionSelection) "切换暂停伴生" else "打开详情", action = { onClick(); true })
            }
            .clickable { onClick() }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val bmp = icon
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = app.name,
                modifier = Modifier
                    .size(38.dp)
                    .clip(IconShape)
                    /*
                     * 2.0 共享元素：与详情页的大图标同 key，
                     * 点进详情时图标从列表这一行「飞」到页面头部。
                     */
                    .then(
                        if (sharedScope != null && animScope != null) {
                            Modifier.sharedAppIcon(sharedScope, animScope, app.pkg)
                        } else Modifier
                    ),
                contentScale = ContentScale.Fit
            )
        } else {
            Box(
                Modifier.size(38.dp).clip(IconShape).background(IconBg),
                contentAlignment = Alignment.Center
            ) {
                Text(app.name.take(1), fontSize = 16.sp, fontWeight = FontWeight.Bold, color = c.accent)
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                app.name,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = primaryColor,
                maxLines = 1
            )
            Spacer(Modifier.height(2.dp))
            Text(summaryText, fontSize = 11.sp, color = tertiaryColor, maxLines = 1)
        }
        Spacer(Modifier.width(8.dp))
        if (onCheckedChange != null && interactive && !whitelisted) {
            LSSwitch(checked = checked, onCheckedChange = onCheckedChange)
        } else {
            Text(statusText, fontSize = 11.sp, fontWeight = FontWeight.Medium, color = statusColor)
        }
    }
}

@Composable
internal fun CompanionScopePage(settings: Settings, isCurrent: Boolean, onBack: () -> Unit) {
    val c = ls
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var sortName by rememberSaveable { mutableStateOf(AppSortOrder.NAME.name) }
    var showSystem by rememberSaveable { mutableStateOf(true) }
    var showUser by rememberSaveable { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val paused = remember(settings, settings.revision.intValue) { settings.companionPausedApps() }
    val bases = AppsListHolder.base
    LaunchedEffect(Unit) {
        if (AppsListHolder.base.isEmpty()) AppsListHolder.base = scanAppBases(context)
    }
    val entries = remember(bases) { bases.map { AppEntry(it.pkg, it.name, it.systemApp, it.firstInstallTime) } }
    val order = AppSortOrder.valueOf(sortName)
    val rows = remember(entries, paused, query, order, showSystem, showUser) {
        val comparator = appEntryComparator(order)
        entries.filter { (if (it.systemApp) showSystem else showUser) &&
            (query.isBlank() || it.name.contains(query, true) || it.pkg.contains(query, true)) }
            .sortedWith(if (order == AppSortOrder.ENABLED_FIRST)
                compareBy<AppEntry> { it.pkg !in paused }.then(comparator) else comparator)
    }
    fun toggle(pkg: String) {
        if (saving) return
        saving = true
        val next = pkg !in paused
        scope.launch {
            val ok = withContext(Dispatchers.IO) { settings.setCompanionPaused(pkg, next) }
            error = if (ok) null else "未能保存，请重试。"
            saving = false
        }
    }
    androidx.activity.compose.BackHandler(enabled = isCurrent) { if (!saving) onBack() }
    Column(Modifier.fillMaxSize().background(c.background)) {
        SubpageHeader("暂停伴生", onBack, backEnabled = !saving)
        LazyColumn(modifier = Modifier.weight(1f).navigationBarsPadding().imePadding(),
            contentPadding = PaddingValues(start = LsSpace.page, end = LsSpace.page, bottom = LsSpace.card),
            verticalArrangement = Arrangement.spacedBy(LsSpace.groupAfter)) {
            item {
                SubpageIntro("仅在自动化模式生效。开启某个应用后，进入时暂停纯伴生，离开后恢复；不改变该应用的规则开关。可减少伴生引起的无障碍检测提示，但不保证所有应用都不提示。")
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    SectionHeader("应用范围", modifier = Modifier.weight(1f))
                    AppsFilterMenu(order, { sortName = it.name }, showSystem, { showSystem = it }, showUser, { showUser = it })
                }
                Spacer(Modifier.height(LsSpace.groupAfter))
                AppSearchArea(query, { query = it }, rows.size, rows.count { it.pkg in paused }, 0, {}, {},
                    countText = "${rows.size} 个应用 · 已开启暂停 ${paused.size} 个 · 点击切换")
                if (error != null) Text(error!!, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
            }
            if (bases.isEmpty()) item { Box(Modifier.fillMaxWidth().padding(LsSpace.groupBefore), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = c.accent)
            } } else if (rows.isEmpty()) item { LSCard { Text("没有符合条件的应用", color = c.textSecondary, fontSize = 13.sp) } }
            items(rows, key = { it.pkg }, contentType = { "companion-app" }) { app ->
                AppRow(app, app.pkg in paused, interactive = true, whitelisted = false, hint = null,
                    companionSelection = true, onCheckedChange = { toggle(app.pkg) },
                    onClick = { toggle(app.pkg) })
            }
        }
    }
}

private val IconBg = Color(0xFFF1F2F5)
private val RowHeight = 62.dp

/**
 * 该应用当前生效的跳过类型图标 (最多 3 个)。
 *
 * 没有专属规则时返回空 —— 以前这里塞两个灰图标当「占位」, 看上去像「这个应用不支持」,
 * 其实只是没有专属规则, 通用机制照样会跳。宁可不显示, 也别误导。
 */
private fun typeIconsOf(types: Map<String, Int>): List<Pair<String, Boolean>> {
    if (types.isEmpty()) return emptyList()
    return SkipType.entries
        .filter { (types[it.key] ?: 0) > 0 }
        .sortedByDescending { types[it.key] ?: 0 }
        .take(3)
        .map { it.icon to true }
}

/**
 * 把 Drawable 一次性画成 [ImageBitmap]。
 * 在 IO 线程调用, 结果随 AppEntry 一起缓存 —— 列表滚动时不再重复解码图标。
 */
private fun Drawable.toIconBitmap(px: Int): Bitmap? = try {
    val size = px.coerceAtLeast(1)
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(bmp)
    setBounds(0, 0, size, size)
    draw(canvas)
    bmp
} catch (_: Exception) {
    null
}

/**
 * 应用页的「搜索框 + 计数 + 批量开关」组合（2026-11-20）。
 *
 * 抽成函数是因为它要同时出现在两处：列表里的原始位置，和顶部固定副本
 * （滚出视野后淡入，等效 stickyHeader）。两处必须完全一致，所以不复制代码。
 */
@Composable
private fun AppsFilterMenu(
    sortOrder: AppSortOrder,
    onSortChange: (AppSortOrder) -> Unit,
    showSystemApps: Boolean,
    onSystemChange: (Boolean) -> Unit,
    showUserApps: Boolean,
    onUserChange: (Boolean) -> Unit
) {
    val c = ls
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }, modifier = Modifier.size(40.dp)
            .clip(RoundedCornerShape(50)).background(c.card).lsEdge(RoundedCornerShape(50))) {
            Icon(Icons.Filled.FilterList, contentDescription = "筛选与排序", tint = c.textPrimary,
                modifier = Modifier.size(22.dp))
        }
        LsDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            Text("排序", fontSize = 12.sp, color = c.textSecondary,
                modifier = Modifier.padding(horizontal = LsSpace.page, vertical = LsSpace.groupAfter))
            AppSortOrder.entries.forEach { order ->
                LsMenuChoice(text = order.label, selected = sortOrder == order,
                    onClick = { onSortChange(order); expanded = false })
            }
            LSHorizontalDivider()
            Text("分组", fontSize = 12.sp, color = c.textSecondary,
                modifier = Modifier.padding(horizontal = LsSpace.page, vertical = LsSpace.groupAfter))
            DropdownMenuItem(text = { Text("系统应用", color = c.textPrimary) },
                trailingIcon = { Checkbox(checked = showSystemApps, onCheckedChange = null,
                    colors = CheckboxDefaults.colors(checkedColor = c.accentText, checkmarkColor = c.card)) },
                onClick = { onSystemChange(!showSystemApps) })
            DropdownMenuItem(text = { Text("用户应用", color = c.textPrimary) },
                trailingIcon = { Checkbox(checked = showUserApps, onCheckedChange = null,
                    colors = CheckboxDefaults.colors(checkedColor = c.accentText, checkmarkColor = c.card)) },
                onClick = { onUserChange(!showUserApps) })
        }
    }
}

@Composable
private fun AppSearchArea(
    query: String,
    onQueryChange: (String) -> Unit,
    rowsCount: Int,
    enabledCount: Int,
    whitelistCount: Int,
    onAllOn: () -> Unit,
    onAllOff: () -> Unit,
    countText: String? = null
) {
    val c = com.sheepskip.app.ui.theme.ls
    /*
     * 记录输入框的 focusRequester：整个胶囊（含空白处）都可点，
     * 点任意位置都把焦点交给输入框。
     *
     * 2026-11-22 用户反馈「只能点有文字的地方，点框内空白会打开下面的应用详情」：
     * 原来只有 TextField 自身占据的区域能命中，胶囊左右内边距（16dp 图标区、
     * 右侧空白）都没有点击目标 —— 手势直接穿透到下层 LazyColumn 的行。
     * 现在给外层 Box 一个 clickable（先于内部组件命中，且不进 indication 涟漪），
     * 点哪儿都聚焦输入框。
     */
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    val kb = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    Column {
        // 搜索框（C17 胶囊：白底 + 全圆角 + 左侧放大镜，高 46dp）
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp)
                .height(46.dp)
                .clip(RoundedCornerShape(50))
                .background(c.card)
                .lsEdge(RoundedCornerShape(50))
                /* 整个胶囊都能点：空白处也算命中，不会穿透到下面的应用行 */
                .clickable(
                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                    indication = null
                ) {
                    focus.requestFocus()
                    kb?.show()
                },
            contentAlignment = Alignment.CenterStart
        ) {
            Row(
                Modifier.padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Filled.Search,
                    contentDescription = null,
                    tint = c.textSecondary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) {
                        Text("搜索应用名或包名", fontSize = 14.sp, color = c.textTertiary)
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = onQueryChange,
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focus),
                        textStyle = androidx.compose.ui.text.TextStyle(
                            fontSize = 14.sp,
                            color = c.textPrimary
                        ),
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(c.accent)
                    )
                }
                if (query.isNotEmpty()) {
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "清除",
                        tint = c.textTertiary,
                        modifier = Modifier
                            .size(18.dp)
                            .clickable { onQueryChange("") }
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        /*
         * 只留一行计数（2026-11-20 用户要求「保持简洁」）：
         * 去掉「全部开启 / 全部关闭」两个批量按钮和「白名单 N 个」——
         * 批量开全部本来就是危险操作（一次把两百个应用的开关拨开），
         * 白名单数量对日常使用也没有意义。
         */
        /*
         * 只显示总数（2026-11-21）。
         *
         * 「已开启 N 个」换过三次口径，每次都因为「什么算开启」而反复变化
         * （32 / 71 来回跳）：开屏与青少年默认是开的、白名单应用算不算、有规则没规则……
         * 这个数字对用户没有决策价值，反而每次改动都像 bug。总数是确定的。
         */
        Text(
            countText ?: "$rowsCount 个应用 · 已开启 $enabledCount 个",
            fontSize = 12.sp,
            color = c.textSecondary,
            modifier = Modifier.padding(start = 4.dp, bottom = 2.dp)
        )
    }
}
