package com.sheepskip.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.ui.theme.ls
import dev.chrisbanes.haze.HazeState

/**
 * 2.0 悬浮岛。
 *
 * 交互模型照搬灵动岛（Dynamic Island）：平时是屏幕顶部一个小胶囊，
 * 有事时**就地展开**成一块信息面板，而不是弹出一个对话框或新页面。
 *
 * 关键设计决定：
 *   - **不用 AnimatedVisibility 的淡入淡出**做展开。淡入淡出是「出现/消失」，
 *     而悬浮岛要的是「同一块东西变大了」—— 收拢和展开必须是**同一个视觉元素**，
 *     否则用户会以为是两件东西。
 *   - 尺寸变化用**弹簧**而不是 tween：展开时若用 tween，
 *     用户连续点两下会看到宽度硬跳；弹簧会带着当前速度续上。
 *   - 内容用 crossfade 换：胶囊里的图标/文字与面板里的内容之间做淡入淡出，
 *     避免展开瞬间所有文字同时重排。
 */
@Composable
fun LSFloatingIsland(
    hazeState: HazeState,
    /** 折叠态的主标题（胶囊里那一行） */
    collapsedTitle: String,
    /** 折叠态的副标题 */
    collapsedSubtitle: String,
    collapsedIcon: ImageVector,
    /** 展开态标题 */
    expandedTitle: String,
    /** 展开态副标题 */
    expandedSubtitle: String,
    modifier: Modifier = Modifier,
    /** 折叠态圆角。展开时保持同一个圆角值，视觉上像同一块玻璃在长大 */
    radius: Dp = 28.dp,
    onExpandedChange: ((Boolean) -> Unit)? = null,
    expandedContent: @Composable AnimatedVisibilityScope.() -> Unit
) {
    val c = ls
    var expanded by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(radius)

    /*
     * 宽度用弹簧，比例由 expanded 决定。
     *
     * 用 animateDpAsState + spring 而不是 tween：
     * 用户连续点「展开 → 收起 → 展开」时，tween 会从当前值硬切到新起点（跳变），
     * 弹簧会保留当前速度自然续上 —— 这就是「流体」的来源。
     */
    val targetWidth = if (expanded) 320.dp else 168.dp
    val width by animateDpAsState(
        targetValue = targetWidth,
        animationSpec = spring(
            dampingRatio = 0.82f,
            stiffness = 380f
        ),
        label = "islandWidth"
    )

    /*
     * 内容区的透明度：展开时淡出胶囊内容，淡入面板内容。
     *
     * 用 tween 而不是 spring：这里要的是明确的「换」，
     * 弹簧的过冲会让两层内容在半透明状态互相重叠，文字会糊在一起。
     */
    val collapsedAlpha by animateFloatAsState(
        targetValue = if (expanded) 0f else 1f,
        animationSpec = tween(180),
        label = "islandCollapsedAlpha"
    )
    val expandedAlpha by animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = tween(220, delayMillis = if (expanded) 60 else 0),
        label = "islandExpandedAlpha"
    )

    Box(modifier = modifier, contentAlignment = Alignment.TopCenter) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .width(width)
                .clip(shape)
                .background(c.glassFill, shape)
                .border(1.dp, c.glassBorder, shape)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    val next = !expanded
                    expanded = next
                    onExpandedChange?.invoke(next)
                }
                .padding(horizontal = 14.dp, vertical = 11.dp)
        ) {
            /* ---- 折叠态内容 ---- */
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.graphicsLayerAlpha(collapsedAlpha)
            ) {
                Box(
                    Modifier
                        .size(30.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(c.accentSoft),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        collapsedIcon,
                        contentDescription = null,
                        tint = c.accentText,
                        modifier = Modifier.size(17.dp)
                    )
                }
                Spacer(Modifier.width(9.dp))
                Column {
                    Text(
                        collapsedTitle,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = c.glassOn
                    )
                    Text(
                        collapsedSubtitle,
                        fontSize = 10.sp,
                        color = c.glassOnMuted
                    )
                }
            }

            /* ---- 展开态内容 ---- */
            /*
             * 高度用 expandVertically 展开，但**内容**用 alpha 手动控制。
             *
             * Compose 1.12 里 expandVertically / shrinkVertically 是**顶层函数**
             * （不是 scope 成员扩展），所以可以直接写进 enter/exit 参数。
             *
             * 内容淡入淡出由外层 alpha 单独控制，这里不再自带 fade：
             * 两层都淡会淡两次，文字在半透明状态互相重叠，糊成一团。
             */
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(
                    animationSpec = spring(dampingRatio = 0.85f, stiffness = 400f),
                    expandFrom = Alignment.Top
                ) + fadeIn(tween(200)),
                exit = shrinkVertically(
                    animationSpec = spring(dampingRatio = 0.85f, stiffness = 400f),
                    shrinkTowards = Alignment.Top
                ) + fadeOut(tween(140))
            ) {
                /*
                 * 这里的 `this` 是 AnimatedVisibilityScope（外层 lambda 的接收者），
                 * 而 Column 的 content lambda 里 `this` 变成了 ColumnScope。
                 * 两层接收者会遮蔽，所以先把 scope 存进局部变量，
                 * 再显式传进去 —— 否则 expandedContent 拿到的会是 ColumnScope，
                 * 类型不匹配直接编译失败。
                 */
                val animScope = this
                Column(
                    modifier = Modifier
                        .graphicsLayerAlpha(expandedAlpha)
                        .padding(top = 10.dp),
                    content = { expandedContent(animScope) }
                )
            }
        }
    }
}

/**
 * 设置图层透明度。
 * 单独抽出来是为了在 Modifier 链里读起来清楚。
 */
private fun Modifier.graphicsLayerAlpha(alpha: Float): Modifier =
    this.graphicsLayer { this.alpha = alpha }
