package com.sheepskip.app.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring

/**
 * 2.0 流体动效参数。
 *
 * 「流体」在这里指的是**连续、可打断、带余韵**的动画：
 * 不是线性 tween 走到终点就停，而是用弹簧曲线收尾，让元素在到达目标后
 * 有一个很轻的过冲与回弹 —— 视觉上像有惯性。
 *
 * 关键约束（来自 1.x 的实测教训）：
 *   - 动画必须**可打断**。用 spring 而不是 tween，是因为 tween 被中途打断时
 *     会跳变（从当前值硬切到新起点），弹簧则会带着当前速度自然续上。
 *   - 时长不要长。1.x 的详情页转场是 320ms tween，用户反馈「跟手但有点拖」；
 *     2.0 改成弹簧后没有固定时长，视觉上更快到达，且余韵不额外占用时间。
 */
object Motion {

    /**
     * 主曲线：快出慢入的定制三次贝塞尔。
     *
     * 比 Material 默认的 standard easing 收得更紧一点（末段更早减速），
     * 适合「元素要迅速到位但不要有生硬撞击感」的场景。
     */
    val fluid: Easing = CubicBezierEasing(0.2f, 0.9f, 0.15f, 1f)

    /**
     * 强调曲线：带一点点回弹的收尾。
     * 用于悬浮岛展开、卡片入场这类「主角动效」，要有存在感。
     */
    val emphasized: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)

    /**
     * 通用弹簧：中等刚度、几乎无阻尼余振。
     * 用于列表项位移、尺寸变化。
     */
    fun <T> spring(): SpringSpec<T> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMedium
    )

    /**
     * 弹性弹簧：低阻尼，收尾有一次很轻的过冲。
     * 只用在主角元素（悬浮岛展开、开关拨动），普通元素用它会显得轻浮。
     */
    fun <T> bouncy(): SpringSpec<T> = spring(
        dampingRatio = Spring.DampingRatioLowBouncy,
        stiffness = Spring.StiffnessMediumLow
    )

    /**
     * 快速弹簧：给「点一下就响应」的场景（按钮按下、芯片选中）。
     */
    fun <T> snappy(): SpringSpec<T> = spring(
        dampingRatio = Spring.DampingRatioMediumBouncy,
        stiffness = Spring.StiffnessMedium
    )
}
