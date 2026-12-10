package com.sheepskip.app.ui.pages

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.ui.SectionHeader
import com.sheepskip.app.ui.SubpageHeader
import com.sheepskip.app.ui.SubpageIntro
import com.sheepskip.app.ui.TinyBadge
import com.sheepskip.app.ui.theme.LsSpace
import com.sheepskip.app.ui.theme.ls

/**
 * 常见问题。
 *
 * 内容参照 GKD 的 FAQ（gkd.li/guide/faq）与官方授权指引重新整理，按「装好第一步 → 各品牌开无障碍
 * → 保活 → 跳不了怎么查 → 耗电 → 小程序广告 → 重启或更新后 → 隐私」排列，尽量先给症状、再给路径。
 *
 * 为什么放应用内而不是网页：这些步骤正是用户卡住的那一刻要看的，此刻往往还没连上网络；
 * 而且不同 ROM 的入口差异很大，写死一份随包更新比让用户去搜更可靠。
 */
@Composable
fun FaqPage(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val c = ls
    /*
     * 系统返回键 / 返回手势：先关掉本页，回到「关于我」。
     *
     * 不加这一层的话，返回手势会直接交给 Activity —— 整个应用退到桌面，
     * 用户还得重新点回来（2026-11-12 反馈）。
     */
    BackHandler { onBack() }
    /*
     * 展开的条目 id 集合：允许同时展开多条（对照着操作更顺手）。
     * 「装好后的第一步」两条默认展开，方便先确认是否遇到系统限制。
     */
    var open by remember { mutableStateOf(setOf("first-restrict", "first-installer")) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(c.background)
    ) {
        SubpageHeader("常见问题", onBack = onBack)

        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = LsSpace.page)
        ) {
            SubpageIntro(
                "开不起来、跳不了、锁不住 —— 先在这里按顺序对一遍。不同系统版本入口会有差异，" +
                    "最快的办法是在系统设置顶部直接搜「无障碍」。"
            )

            Section("一、装好后的第一步")
            FaqItem(
                "first-restrict", "无障碍提示「受限制的设置」怎么办？",
                "如果系统明确提示「受限制的设置」或「授权受限」，先确认你信任应用及其下载来源。" +
                    "再到系统的「应用信息」查看是否提供「允许受限制的设置」或类似选项；如有，可按系统提示确认。\n\n" +
                    "这一步不会开启无障碍服务，仍需返回无障碍设置手动开启。入口和名称因系统版本而异；" +
                    "没有相关提示且开关可用时，可以直接开启。如果系统不提供相应入口，请以系统提示为准。",
                open, { open = it }
            )
            FaqItem(
                "first-installer", "从可信渠道安装或更新",
                "请从可信发布渠道获取 APK，按系统安装提示操作。安装或覆盖更新成功不代表无障碍已开启；" +
                    "是否开启请在系统的无障碍设置中确认。",
                open, { open = it }
            )

            Section("二、各品牌开启无障碍")
            FaqItem(
                "brand-coloros", "OPPO / 一加 / 真我（ColorOS / realme UI）",
                "设置 → 无障碍 → 已下载的服务 → 牛跳跳 → 开启。\n" +
                    "部分版本在「设置 → 系统设置 → 无障碍」。\n\n" +
                    "ColorOS 会在重启、清理后台时把第三方无障碍条目摘掉。手机或电脑上有 ADB 的话，" +
                    "按下面顺序走一遍，之后系统关掉无障碍，应用能自己写回去。\n\n" +
                    "**关键是开发者选项里的「禁用系统优化」**（部分版本叫「禁止权限监控」）。" +
                    "不打开它，授权命令必定报错（Neither user 2000 nor current process has " +
                    "GRANT_RUNTIME_PERMISSIONS），不是命令写错，也不需要 root。\n\n" +
                    "部分版本这个开关默认隐藏：先执行第一条把入口显示出来，再到开发者选项里手动打开。\n\n" +
                    "**授权成功后，可以再次关闭「禁用系统优化」。**" +
                    "它只是让上面三条命令顺利通过的临时开关，" +
                    "关掉之后已经授予的权限不会失效。\n\n" +
                    "后面两条是授权：解除本应用的受限设置、写入系统设置。\n\n" +
                    "电池优化白名单、自启动、允许后台运行这三项在系统设置里手动打开即可，不需要命令。\n\n" +
                    "授权之后，无障碍被系统关掉时能自己写回去，" +
                    "「检测到牛跳跳获取无障碍权限」的提醒页也不会再出现。",
                open, { open = it },
                code = listOf(
                    "adb shell settings put secure system_opt_enable 1",
                    "adb shell appops set com.sheepskip.app ACCESS_RESTRICTED_SETTINGS allow",
                    "adb shell pm grant com.sheepskip.app android.permission.WRITE_SECURE_SETTINGS"
                )
            )
            FaqItem(
                "brand-mi", "小米 / 红米（HyperOS / MIUI）",
                "设置 → 更多设置 → 无障碍 → 已下载的应用 → 牛跳跳。\n\n" +
                    "若提示「受限制的设置 / 出于安全考虑不可用」：应用信息 → 右上角 ⋮ 或「高级设置」→「允许受限制的设置」；" +
                    "开启后仍提示不可用就重启一次。",
                open, { open = it }
            )
            FaqItem(
                "brand-huawei", "华为（HarmonyOS 4 及以下）",
                "设置 → 辅助功能 → 无障碍 → 已安装的服务 → 牛跳跳。\n" +
                    "另外要在「设置 → 系统和更新 → 纯净模式」里退出纯净模式，否则从文件管理器装不上。\n\n" +
                    "**只适用于 HarmonyOS 4.x 及以下**（系统里还留着安卓兼容层）。HarmonyOS 5 / 6 / 7" +
                    "（纯血鸿蒙、NEXT）已经移除了安卓运行环境，只认 .hap，APK 连解析都做不到 ——" +
                    "那不是权限问题，改设置也绕不过去，本应用在那些机器上装不了。",
                open, { open = it }
            )
            FaqItem(
                "brand-honor", "荣耀（MagicOS）",
                "设置 → 辅助功能 → 无障碍 → 已安装的服务 → 牛跳跳。\n\n" +
                    "另外要在应用信息里打开「允许后台活动」，否则服务在后台会被系统暂停。",
                open, { open = it }
            )
            FaqItem(
                "brand-vivo", "vivo / iQOO（OriginOS）",
                "设置 → 快捷与辅助 → 无障碍 → 已下载的服务 → 牛跳跳。\n\n" +
                    "1、初次安装后，默认没办法解除「权限限制」，无障碍服务会显示灰色、不可使用。" +
                    "先到「特权服务 → ADB」配对并启动，或者在有 root 的情况下给牛跳跳 root 权限；" +
                    "然后在「解除权限限制」点击执行，才能启用无障碍服务。不需要再另外下载 App Ops 这类工具。\n\n" +
                    "2、执行第二条命令，允许牛跳跳取得无障碍保活所需的写系统设置权限。",
                open, { open = it },
                code = listOf(
                    "adb shell appops set com.sheepskip.app ACCESS_RESTRICTED_SETTINGS allow",
                    "adb shell pm grant com.sheepskip.app android.permission.WRITE_SECURE_SETTINGS"
                )
            )
            FaqItem(
                "brand-samsung", "三星（One UI）",
                "设置 → 辅助功能 → 已安装的服务 → 牛跳跳。",
                open, { open = it }
            )
            FaqItem(
                "brand-meizu", "魅族（Flyme）",
                "设置 → 辅助功能 → 无障碍 → 已下载的服务 → 牛跳跳。\n\n" +
                    "**Flyme 支付保护会拦住无障碍**：开关点不动、点完自己弹回，或 adb 授权失败，" +
                    "都是它干的。先到「手机管家 → 支付保护」关掉支付保护（或把牛跳跳加入信任列表），" +
                    "再回来开无障碍；不关的话执行命令必定报错。\n\n" +
                    "**Flyme 自带进程冻结，这是第二个坑**：无障碍开着、进程也没被杀，" +
                    "照样会因为进程被冻结而不工作。按下面顺序处理：\n\n" +
                    "1、在保活设置里开启「隐藏后台」，不要在最近任务里锁定卡片。\n\n" +
                    "2、手机管家 → 隐私权限 → 后台管理 → 牛跳跳 → 「允许后台运行」。" +
                    "如果这里显示「禁止后台运行」，说明之前被限制过，必须改回来才生效；" +
                    "同一路径下的「自启动管理」也要允许自启动。\n\n" +
                    "3、设置 → 电池 → 耗电管理 → 牛跳跳 → 从「智能」改成「手动」，把所有开关勾满。\n\n" +
                    "4、要更进一步：到「特权服务」里开启无线调试，授权「写系统设置」" +
                    "（WRITE_SECURE_SETTINGS），之后重启可以自己把无障碍服务写回来。\n\n" +
                    "另外**不要开省电模式**，它会让系统强制冻结非前台应用的网络和唤醒能力。\n\n" +
                    "以上都试过还是不行的，只能用 root + 常驻守护。",
                open, { open = it }
            )
            FaqItem(
                "brand-aosp", "原生 Android / 其它",
                "设置 → 无障碍 → 已下载的应用（或「已下载的服务」）→ 牛跳跳 → 手动开启。\n\n" +
                    "在 Android 13 及以上版本，部分应用的无障碍设置可能受限。如果系统明确提示「受限制的设置」，" +
                    "参照第一节查看「应用信息」，仅在系统提供选项且确认信任应用时按提示操作。",
                open, { open = it }
            )
            FaqItem(
                "brand-warn", "快捷启用（可选）与系统提示",
                "启用无障碍时，如果系统提供「快捷启用」，可以按需开启；不用快捷键也能跳广告。" +
                    "是否出现安全提示及是否需要等待，以系统界面为准。",
                open, { open = it }
            )
            FaqItem(
                "brand-switch-back", "开关能点，但点完自己弹回关闭",
                "先看系统是否显示受限提示；如果有，参照第一节检查。没有明确提示时，不能仅凭开关回弹判断安装或授权问题。" +
                    "请以系统无障碍设置显示的状态为准。",
                open, { open = it }
            )

            Section("三、后台保活（按顺序做）")
            FaqItem(
                "keep-lock", "1. 最近任务里给牛跳跳上锁",
                "打开最近任务 → 找到牛跳跳卡片 → 下拉或长按卡片 → 锁定。\n\n" +
                    "注意：如果首页的「后台隐藏」开着，卡片不会出现在最近任务里，也就锁不了 —— 两者选一个。",
                open, { open = it }
            )
            FaqItem(
                "keep-fg", "2. 首页开「前台服务」",
                "常驻一条静默通知，把进程钉在最高一档优先级。通知不响不亮。",
                open, { open = it }
            )
            FaqItem(
                "keep-battery", "3. 电池与自启动",
                "设置 → 电池 → 应用耗电管理 → 牛跳跳 →「允许完全后台行为 / 不限制」；\n" +
                    "设置 → 应用 → 自启动 → 允许牛跳跳；\n" +
                    "设置 → 应用 → 关联启动 → 允许牛跳跳。",
                open, { open = it }
            )

            Section("四、跳不了怎么查")
            FaqItem(
                "skip-1", "先看两处开关",
                "1）应用列表里这一行是不是「未开启」——总开关关着，一条规则都不会跑；\n" +
                    "2）详情页里对应类别是否开着：开屏广告和青少年弹窗默认开启，有对应规则时生效；其他类别可按需开启。",
                open, { open = it }
            )
            FaqItem(
                "skip-2", "规则库没覆盖的应用",
                "「全局开屏广告」已整合原全屏品牌广告，普通应用按 GKD 订阅范围默认启用，不需要先有专属开屏规则。" +
                    "默认开启表示允许匹配，不代表已经检测出该应用有广告；只有规则匹配成功才尝试动作。\n\n" +
                    "系统应用、桌面、订阅排除及同订阅专属组让位遵循规则配置；手动暂停、白名单及类别关闭仍然有效。" +
                    "无文字按钮须有规则要求的结构证据，不猜屏幕角落。", 
                open, { open = it }
            )
            FaqItem(
                "skip-3", "点了没反应 / 慢半拍",
                "有的广告 2~3 秒才把「跳过」画出来，晚一两个扫描周期是正常的。\n" +
                    "如果每次都要等广告播完才进首页，说明这一屏的跳过按钮我们读不到（画在画布上），" +
                    "这不是漏配规则。",
                open, { open = it }
            )
            FaqItem(
                "skip-4", "记录页能看到跳过了，但广告还在",
                "那是「点了但没点中」：广告 SDK 只认真实触摸，规则命中后界面没变，引擎会继续等下一次，" +
                    "不会重复点同一处。",
                open, { open = it }
            )

            Section("五、耗电")
            FaqItem(
                "power", "为什么会耗电，怎么省",
                "默认只在「冷启动后的开屏窗口」和「新窗口出现」时扫描，静止时不扫。\n\n" +
                    "真正影响耗电的是：开启的规则数量、前台应用的无障碍节点数量和刷新频率" +
                    "（信息流类应用最明显）。想省电就关掉不常用应用的开关，而不是关总开关 —— " +
                    "总开关只停规则，服务还在跑。",
                open, { open = it }
            )

            Section("六、小程序广告")
            FaqItem(
                "mp", "微信 / QQ / 支付宝里的小程序广告",
                "规则库里确实有这类分组（「开屏广告-微信小程序」「开屏广告-QQ小程序开屏广告」" +
                    "「全屏广告-小程序弹窗广告」），引擎侧也已经放开：进入小程序容器（AppBrandUI / " +
                    "MiniChatActivity 这类）时，组名带「小程序」的规则不再要求开屏页证据。\n\n" +
                    "只需启用「牛跳跳」主服务。规则只能匹配应用通过系统无障碍接口提供的控件；" +
                    "如果当前页面没有提供可用的控件，不会按猜测的坐标点击。\n\n" +
                    "QQ / 支付宝的小程序容器是另一套实现，规则库有对应分组，但尚未实测。",
                open, { open = it }
            )

            Section("七、重启或更新后")
            FaqItem(
                "after-restart-update", "重启或更新后不再跳广告怎么办？",
                "重启、应用更新或系统升级后，无障碍开关可能仍是开启的，但不代表服务已经连接。" +
                    "是否保留开关状态、何时重新连接，由系统决定；应用不会在后台自动打开无障碍。\n\n" +
                    "请先到系统无障碍设置确认开关，再到牛跳跳的「设置 → 保活运行」查看连接状态。" +
                    "如果开关已关闭且你仍希望使用跳过功能，请在系统设置中手动开启。",
                open, { open = it }
            )

            Section("八、隐私与读屏")
            FaqItem(
                "privacy", "它会不会看到我在屏幕上做什么？",
                "先说实话：无障碍权限本身允许读取当前窗口的控件树（按钮文字、控件类型、位置），" +
                    "牛跳跳也必须读它才能找到「跳过」按钮。所以不能说「完全看不到屏幕」——" +
                    "但这和「一直盯着屏幕、记录你在做什么」是两回事。\n\n" +
                    "• **默认过滤，只响应与广告相关的事件**：仅窗口切换、开屏广告出现，或少数阅读页应用翻页时检查；" +
                    "默认只对已启用且有规则的应用响应，桌面、白名单应用、系统界面一概不检查，息屏时事件订阅清零。\n\n" +
                    "• **不读取输入内容**：没有订阅文本变化事件，密码类输入框系统也不会提供给无障碍服务。" +
                    "点击、触摸事件只用来记一个时间戳（避免在你操作时误触），不采集你点了什么。\n\n" +
                    "• **不保存界面文字**：检查结果只在内存里用于匹配「跳过 / 关闭」，用完即弃。" +
                    "记录页只保存「哪个应用、命中哪条规则、什么时间、以什么方式」，不存界面内容。\n\n" +
                    "• **无联网和上传**：规则库随安装包内置，全程离线，" +
                        "也没有任何上传通道。\n\n" +
                    "另外两处都由你主动触发：开启「运行日志」后只在本机记下脱敏的判断过程，" +
                    "点「分享」才生成临时文件；点「开始录制」时会把你点到的那个控件信息（文字、id 等）写到本机，" +
                    "用来生成规则。两者仅写入本机，无联网和上传，停止录制后不再记录。",
                open, { open = it }
            )

            // 底部留出浮动导航栏的高度，否则最后几条会被挡住
            Spacer(Modifier.height(120.dp))
        }
    }
}

@Composable
private fun Section(title: String) {
    Spacer(Modifier.height(6.dp))
    SectionHeader(title)
    Spacer(Modifier.height(4.dp))
}

/**
 * 一条可折叠的问答。
 *
 * 默认全部收起：这一页有十几条，全展开要滑很久；用户按标题找到自己那一条再点开。
 */
@Composable
private fun FaqItem(
    id: String,
    title: String,
    body: String,
    open: Set<String>,
    onToggle: (Set<String>) -> Unit,
    /** 正文之后要附的命令行（每条一个带复制按钮的代码块）。不传就没有。 */
    code: List<String> = emptyList()
) {
    val c = ls
    val expanded = id in open
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        shape = RoundedCornerShape(16.dp),
        color = c.card
    ) {
        Column(Modifier.padding(vertical = 12.dp)) {
            /*
             * 整块头部可点（2026-11-22 用户反馈「只有文字的地方才可以点击」）。
             * 原来外层 Column 带 horizontal=14dp，clickable 挂在里面的 Row 上 ——
             * 左右各 14dp 的边缘、箭头右侧那一片都不在点击区域内。
             * 现在把水平 padding 挪进来，Row 铺满卡片全宽，左右边缘也能展开。
             */
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp)
                    .clickable {
                        onToggle(if (expanded) open - id else open + id)
                    },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    title,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = c.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    Icons.Filled.ExpandMore,
                    contentDescription = null,
                    tint = c.textTertiary,
                    modifier = Modifier.size(18.dp)
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(Modifier.padding(horizontal = 14.dp)) {
                    Spacer(Modifier.height(8.dp))
                    // 正文里的 **强调** 直接去掉星号显示纯文本，避免再引一套富文本解析
                    Text(
                        body.replace("**", ""),
                        fontSize = 12.5.sp,
                        lineHeight = 19.sp,
                        color = c.textSecondary
                    )
                    code.forEach { CodeBlock(it) }
                }
            }
        }
    }
}

/**
 * 一条命令 + 「复制」。
 *
 * 这些命令都得在电脑上敲，手机上手抄一遍既容易错也烦人，所以单独做成可复制的块。
 * 命令原文不做任何省略或改写 —— 各机型的组件名不一样，写错一个字就执行失败。
 */
@Composable
private fun CodeBlock(command: String) {
    val c = ls
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .background(c.cardBorder, RoundedCornerShape(8.dp))
            .padding(start = 10.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.Top
    ) {
        /*
         * 单行 + 横向滚动：长命令（比如 disable-user 那条）折行时会把
         * AccessibilityGuideCloseActivity 从中间劈成两半，读的人根本认不出这是同一个词。
         * 宁可让它超出去能划动，也不要在词中间断行；反正旁边就是「复制」。
         */
        Text(
            command,
            fontSize = 10.5.sp,
            lineHeight = 16.sp,
            fontFamily = FontFamily.Monospace,
            color = c.textPrimary,
            softWrap = false,
            maxLines = 1,
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState())
        )
        Text(
            "复制",
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = c.accentText,
            modifier = Modifier
                /* 先 clickable 再 padding：整个胶囊（含留白）都是点击区。
                   原来反过来写，clickable 只盖住文字本身，点留白没反应。 */
                .clickable {
                    clipboard.setText(AnnotatedString(command))
                    android.widget.Toast.makeText(context, "命令已复制", android.widget.Toast.LENGTH_SHORT).show()
                }
                .padding(start = 8.dp, top = 6.dp, bottom = 6.dp, end = 2.dp)
        )
    }
}

/** 顶部提示条（暂时没用上，保留给后续「本页对应版本」的标注） */
@Composable
private fun HintBadge(text: String) {
    TinyBadge(text)
}
