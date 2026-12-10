package com.sheepskip.app.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.ui.theme.ls
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.hazeBlur

data class NavTab(val label: String, val icon: ImageVector)

/**
 * 2.0 悬浮胶囊导航。
 *
 * 相对 1.x 的改动：
 *   - 底色从**实色**（navBg = 0xF2FFFFFF）改成**毛玻璃**：半透明 + 抓背景模糊。
 *     1.x 的胶囊是不透明的，滚动内容从它下方穿过去时被完全遮住，缺了「悬浮」的通透感。
 *   - 选中态的指示底座改成**弹性缩放 + 渐变高亮**（流体动效）。
 *
 * ⚠️ 导航是毛玻璃，而它下面是**滚动内容** —— 抓取的内容在滚动时会不断变化，
 * 这是 Haze 的正常用法（每次滚动重抓），但要注意别给导航加 `indication` 涟漪：
 * 涟漪画在玻璃上会糊成一片，看不出按的是哪个。
 */
@Composable
fun FloatingNavBar(
    tabs: List<NavTab>,
    current: Int,
    onSelect: (Int) -> Unit,
    hazeState: HazeState,
    modifier: Modifier = Modifier
) {
    val c = ls
    val shape = RoundedCornerShape(50)
    /*
     * 深色主题判定（2026-11-22）：用 glassFill 的亮度区分 ——
     * 深色是 #991A1D21（red≈0.10），浅色是 #B8FFFFFF（red=1）。
     * 描边在深色下必须降档，否则整屏最亮的一条线就是它。
     */
    val darkTheme = c.glassFill.red < 0.5f
    /*
     * 半径与顶部玻璃条统一为 16dp（2026-11-22「顶部和悬浮岛应该是同一种材质」）。
     * 之前这里是 16、顶部是 20，糊出来的颗粒感不一样，并排放就是两种玻璃。
     */
    val blurStyle = remember {
        HazeBlurStyle {
            blurRadius(16.dp)
            noiseFactor(0f)
        }
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .offset(y = (-2).dp)
            .padding(horizontal = 22.dp)
            .padding(bottom = 16.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // 标准父点击只兜住按钮间隙；不在 Final 阶段消费移动并取消子按钮手势。
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {}
                // 居中投影直接控制黑灰浓度，避免系统 elevation 再次衰减颜色。
                .dropShadow(
                    shape = shape,
                    shadow = Shadow(
                        radius = 10.dp,
                        spread = 1.dp,
                        color = Color(0x66303834)
                    )
                )
                .clip(shape)
                /*
                 * 毛玻璃：抓整屏背景做模糊。
                 *
                 * 顺序是 clip → hazeBlur → 半透明填充 → 描边。
                 * 填充放在模糊之后，让填充色也参与模糊，通透感才对。
                 */
                .then(
                    if (com.sheepskip.app.ui.LocalBlurEnabled.current) {
                        Modifier.hazeBlur(input = HazeInput.Sources(hazeState), style = blurStyle)
                    } else Modifier
                )
                /*
                 * 白底比卡片再透一档（2026-11-20 用户反馈）：
                 * 全局 glassFill 的 alpha 打 8 折只用于导航 —— 浮岛要的是
                 * 「能看到底下内容在动」，卡片则保持相对稳的读感。
                 */
                .background(
                    if (com.sheepskip.app.ui.LocalBlurEnabled.current) {
                        /*
                         * 与顶部条同一套「上亮下暗」的填充（2026-11-22 统一材质）：
                         * 顶部条是 0.90 → 0.28 → 0，浮岛因为面积小、贴近底部，
                         * 用 0.92 → 0.70，浓度接近但不至于糊成一片实色。
                         */
                        Brush.verticalGradient(
                            listOf(
                                c.glassFill.copy(alpha = c.glassFill.alpha * 0.92f),
                                c.glassFill.copy(alpha = c.glassFill.alpha * 0.70f)
                            )
                        )
                    } else {
                        androidx.compose.ui.graphics.SolidColor(com.sheepskip.app.ui.glassFallback())
                    },
                    shape
                )
                /*
                 * 整圈渐变白边（2026-11-22「再增加 + 线再粗点」）。
                 *
                 * 1dp → 1.5dp，三段亮度：上缘贴光、中段收窄轮廓、下缘底部反光。
                 * 配投影一起用：投影负责「离开背景」，亮边负责「玻璃自己有一条硬边」。
                 *
                 * ⚠️ 深色主题必须降档（2026-11-22 用户反馈顶部高光「夜间模式会显眼、
                 * 不和谐」——浮岛同理）。深色下白色描边是整屏最亮的一条线，比内容还抢眼，
                 * 所以按主题给两套强度；判断用 glassFill 的亮度（深色是 #1A1D21，浅色是白色）。
                 */
                .border(
                    BorderStroke(
                        1.5.dp,
                        Brush.verticalGradient(
                            colorStops = arrayOf(
                                0.00f to Color.White.copy(alpha = if (darkTheme) 0.52f else 0.98f),
                                0.45f to Color.White.copy(alpha = if (darkTheme) 0.07f else 0.20f),
                                1.00f to Color.White.copy(alpha = if (darkTheme) 0.34f else 0.80f)
                            )
                        )
                    ),
                    shape
                )
                .padding(horizontal = 8.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            tabs.forEachIndexed { i, tab ->
                val selected = i == current
                /*
                 * 选中底座的尺寸用弹簧：点一下立刻有反馈，
                 * 弹到位时带一点余韵（低阻尼），这就是「流体」的来源。
                 */
                /*
                 * 2026-11-20 按用户给的参考截图定板（C17 第三方相机浮岛）：
                 *   - 四项**全部常显文字**（设计文档 12.3「每项带文字」），
                 *     选中绿色、未选中灰色 —— 不再用 alpha 隐藏未选中文字；
                 *   - 选中底座是**正圆**（不是圆角方），包裹图标；
                 *   - 颜色切换用 animateColorAsState 柔和过渡，布局高度不变。
                 */
                val baseSize by animateDpAsState(
                    targetValue = if (selected) 40.dp else 34.dp,
                    animationSpec = spring(dampingRatio = 0.55f, stiffness = 420f),
                    label = "navBase"
                )
                val iconScale by animateFloatAsState(
                    targetValue = if (selected) 1f else 0.92f,
                    animationSpec = spring(dampingRatio = 0.5f, stiffness = 460f),
                    label = "navIcon"
                )
                val iconTint by animateColorAsState(
                    targetValue = if (selected) c.accentText else c.textSecondary,
                    animationSpec = tween(180),
                    label = "navIconTint"
                )
                val labelColor by animateColorAsState(
                    targetValue = if (selected) c.accent else c.textSecondary,
                    animationSpec = tween(180),
                    label = "navLabelColor"
                )
                Column(
                    modifier = Modifier
                        /*
                         * weight(1f)：四个按钮均分宽度，触摸区从一个「刚好包住图标」的
                         * 小方块变成一整列（2026-11-22 用户「增大按钮的触摸区域」）。
                         * 纵向留白收至 5dp，配合外层 3dp 让胶囊更紧凑；整列仍可点击。
                         */
                        .weight(1f)
                        .clip(RoundedCornerShape(20.dp))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onSelect(i) }
                        .padding(vertical = 5.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(baseSize)
                            .clip(RoundedCornerShape(50))
                            /*
                             * 未选中时是透明，所以这里两个分支都必须是 Brush ——
                             * 写成 `else Color.Transparent` 会让 if/else 的公共类型
                             * 变成 Any，编译期直接报「None of the following candidates
                             * is applicable」（background 有 Brush 和 Color 两个重载，
                             * Any 匹配不上任何一个）。
                             *
                             * 选中底座 = 正圆 + 品牌绿浅色高亮（参考截图的圆形底座形态，
                             * 颜色按定板保持绿色不做蓝）。
                             */
                            .background(
                                if (selected) {
                                    Brush.linearGradient(
                                        listOf(c.accentSoft, c.accent.copy(alpha = 0.20f))
                                    )
                                } else {
                                    Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent))
                                }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            tab.icon,
                            contentDescription = tab.label,
                            tint = iconTint,
                            modifier = Modifier
                                .size(20.dp)
                                .scale(iconScale)
                        )
                    }
                    Spacer(Modifier.height(0.dp))
                    Text(
                        tab.label,
                        fontSize = 11.sp,
                        lineHeight = 12.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = labelColor,
                        maxLines = 1
                    )
                }
            }
        }
    }
}
