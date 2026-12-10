package com.sheepskip.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * ColorOS 17 视觉令牌。深浅两套, 跟随系统。
 */
data class LsColors(
    val background: Color,
    val card: Color,
    val cardBorder: Color,
    val heroStart: Color,
    val heroMid: Color,
    val heroEnd: Color,
    val heroIconBg: Color,
    val textPrimary: Color,
    /*
     * 数据展示专用色（2026-11-22 用户反馈「首页卡片标题和数字太深」）。
     *
     * 与 textPrimary 的区别只在「用在哪」：
     *   - textPrimary（#15171A）仍是正文/标题色，用于列表项名称、弹窗标题等
     *     需要一眼抓住的内容；
     *   - textMetric 比它浅一档，专给统计瓦片的标题与大号数字、排行榜次数这类
     *     「面积大 + 粗体」的展示元素。28sp Bold 的近黑压在浅绿白卡上太压眼，
     *     降一档后整块统计区的视觉重量和旁边的说明文字更协调。
     * 不直接改 textPrimary：那会把全应用所有正文一起带浅，影响面远超本次诉求。
     */
    val textMetric: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val accent: Color,
    val accentSoft: Color,
    val accentText: Color,
    val switchOnTrack: Color,
    val switchOnThumb: Color,
    val switchOffTrack: Color,
    val switchOffThumb: Color,
    val divider: Color,
    val badgeBg: Color,
    val badgeText: Color,
    val neutralPillBg: Color,
    val neutralPillText: Color,
    val actionPillBg: Color,
    val actionPillBorder: Color,
    val choicePillBg: Color,
    val choicePillBorder: Color,
    val choicePillText: Color,
    val navBg: Color,
    val navBorder: Color,

    /* ---- 2.0 新增：玻璃拟态 ---- */
    /** 毛玻璃面板的填充色。半透明，让背景模糊透出来 */
    val glassFill: Color,
    /** 毛玻璃面板上边缘的高光（模拟光源从上来） */
    val glassHighlight: Color,
    /** 毛玻璃面板的描边 */
    val glassBorder: Color,
    /** 玻璃之上的强调文字色 */
    val glassOn: Color,
    /** 玻璃之上的一般文字色 */
    val glassOnMuted: Color,

    /*
     * C17 光影描边（2026-11-20 用户反馈「描边太硬」）：
     * COS17 卡片描边不是 1dp 实线，而是上缘一道高光、下缘一道暗影、
     * 左右羽化到不可见 —— 用垂直渐变 Brush 的 border 模拟。
     */
    val edgeTop: Color,
    val edgeBottom: Color
)

private val Light = LsColors(
    background = Color(0xFFF2F3F5),
    /*
     * 卡面加一点灰（2026-11-21 用户反馈「太白，和底色拉不开对比」）：
     * 首页背景是浅绿渐变，纯白卡浮在上面边界全靠描边；
     * 改成 #F8F9FA 之后卡片自身就比背景「沉」一点，两排卡片（支持应用 / 今日跳过）
     * 与 top3 小卡才有实体感。深色主题不受影响。
     */
    card = Color(0xFFF8F9FA),
    cardBorder = Color(0xFFECEEF1),
    heroStart = Color(0xFF1FD3A4),
    heroMid = Color(0xFF0FBE7C),
    heroEnd = Color(0xFF07A86C),
    heroIconBg = Color(0x33FFFFFF),
    textPrimary = Color(0xFF15171A),
    // 统计标题/大数字：比 textPrimary 浅一档（#15171A → #38404A），见字段注释
    textMetric = Color(0xFF38404A),
    textSecondary = Color(0xFF6E757E),
    textTertiary = Color(0xFF8F959E),
    accent = Color(0xFF0FBE7C),
    accentSoft = Color(0xFFE4F8F0),
    accentText = Color(0xFF06A266),
    switchOnTrack = Color(0xFF0FBE7C),
    switchOnThumb = Color(0xFFFFFFFF),
    switchOffTrack = Color(0xFFE3E5E8),
    switchOffThumb = Color(0xFFFFFFFF),
    divider = Color(0xFFD9DCE2),
    /*
     * 标签底色加深（2026-11-21 用户反馈「仅供学习测试/默认启用/自定义/自动
     * 这些小按钮看不清背景色，绿色太淡」）：#E4F8F0 几乎与白卡同色，
     * 提到 #D3F0E5，仍是淡绿但边界清楚。
     */
    badgeBg = Color(0xFFD3F0E5),
    badgeText = Color(0xFF06A266),
    neutralPillBg = Color(0xFFF0F1F3),
    neutralPillText = Color(0xFF8A9098),
    actionPillBg = Color(0x240FBE7C),
    actionPillBorder = Color.Transparent,
    choicePillBg = Color(0xFFEDEFF2),
    choicePillBorder = Color(0xFFECEEF1),
    choicePillText = Color(0xFF6E757E),
    navBg = Color(0xF2FFFFFF),
    navBorder = Color(0xFFE8EAED),
    /*
     * 玻璃通透度（2026-11-20 按用户反馈调低不透明度）。
     *
     * 上一版 glassFill 是 0xCC（80% 白），模糊层几乎被盖住，看起来还是实色卡片 ——
     * 用户实测反馈「没有毛玻璃的半透明效果」。C17 软件商店浮岛实测约 65~75% 白，
     * 这里取 72%；深色主题取 60%，让背景光斑透出来。
     */
    glassFill = Color(0xB8FFFFFF),
    glassHighlight = Color(0xFFFFFFFF),
    glassBorder = Color(0x14000000),
    glassOn = Color(0xFF15171A),
    glassOnMuted = Color(0xFF6B727C),
    /*
     * 描边加强（2026-11-21 用户反馈「和卡片底色糊在一起，没边界」）：
     * 上缘从 85% 提到 100% 白、下缘从 36% 提到 55% 白，
     * 并在渐变里保留中段透明 —— 依然是一道「光边」，但有实体感了。
     */
    edgeTop = Color(0xFFFFFFFF),
    edgeBottom = Color(0x8CFFFFFF)
)

private val Dark = LsColors(
    background = Color(0xFF0F1113),
    card = Color(0xFF191B1F),
    cardBorder = Color(0xFF2A2E34),
    heroStart = Color(0xFF1EC79A),
    heroMid = Color(0xFF12B483),
    heroEnd = Color(0xFF089468),
    heroIconBg = Color(0x33FFFFFF),
    textPrimary = Color(0xFFF2F4F7),
    // 深色下同理降一档：纯亮白的大号粗体在深底上会有光晕感
    textMetric = Color(0xFFDCE1E8),
    textSecondary = Color(0xFFB4BAC3),
    textTertiary = Color(0xFF8A9199),
    accent = Color(0xFF22D3A0),
    accentSoft = Color(0xFF122E26),
    accentText = Color(0xFF3EDCAE),
    switchOnTrack = Color(0xFFFFFFFF),
    switchOnThumb = Color(0xFF12B483),
    switchOffTrack = Color(0xFF2A2E34),
    switchOffThumb = Color(0xFF6C737C),
    divider = Color(0xFF373D45),
    badgeBg = Color(0xFF122E26),
    badgeText = Color(0xFF3EDCAE),
    neutralPillBg = Color(0xFF30353C),
    neutralPillText = Color(0xFFCDD3DC),
    actionPillBg = Color(0xFF24443B),
    actionPillBorder = Color(0xFF3B6658),
    choicePillBg = Color(0xFF2B3037),
    choicePillBorder = Color(0xFF49515B),
    choicePillText = Color(0xFFD5DBE3),
    navBg = Color(0xF2191B1F),
    navBorder = Color(0xFF2A2E34),
    // 深色 60%：比浅色更透一档，深色下模糊层暗得很慢，多留一些给光斑
    glassFill = Color(0x991A1D21),
    glassHighlight = Color(0x33FFFFFF),
    glassBorder = Color(0x24FFFFFF),
    glassOn = Color(0xFFF2F4F7),
    glassOnMuted = Color(0xFF99A1AB),
    edgeTop = Color(0x70FFFFFF),
    edgeBottom = Color(0x3DFFFFFF)
)

val LocalLsColors = staticCompositionLocalOf { Light }

/** 便捷取色 */
val ls: LsColors
    @Composable get() = LocalLsColors.current

private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF0FBE7C),
    onPrimary = Color.White,
    background = Light.background,
    onBackground = Light.textPrimary,
    surface = Light.card,
    onSurface = Light.textPrimary,
    surfaceVariant = Color(0xFFF1F2F5),
    onSurfaceVariant = Light.textSecondary,
    outline = Light.cardBorder,
    outlineVariant = Light.divider
)

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFF22D3A0),
    onPrimary = Color(0xFF06231B),
    background = Dark.background,
    onBackground = Dark.textPrimary,
    surface = Dark.card,
    onSurface = Dark.textPrimary,
    surfaceVariant = Color(0xFF23262B),
    onSurfaceVariant = Dark.textSecondary,
    outline = Dark.cardBorder,
    outlineVariant = Dark.divider
)

private val LSTypography = Typography(
    headlineLarge = TextStyle(fontSize = 27.sp, fontWeight = FontWeight.Bold),
    titleLarge = TextStyle(fontSize = 19.sp, fontWeight = FontWeight.Bold),
    titleMedium = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 14.sp),
    bodyMedium = TextStyle(fontSize = 13.sp),
    bodySmall = TextStyle(fontSize = 11.sp),
    labelLarge = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium)
)

@Composable
fun SheepSkipTheme(themeMode: String = "system", content: @Composable () -> Unit) {
    val dark = when (themeMode) {
        "light" -> false
        "dark" -> true
        else -> isSystemInDarkTheme()   // 跟随系统夜间模式
    }
    CompositionLocalProvider(LocalLsColors provides if (dark) Dark else Light) {
        MaterialTheme(
            colorScheme = if (dark) DarkColorScheme else LightColorScheme,
            typography = LSTypography,
            content = content
        )
    }
}
