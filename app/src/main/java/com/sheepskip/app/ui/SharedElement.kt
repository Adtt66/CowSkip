package com.sheepskip.app.ui

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * 2.0 共享元素转场：应用图标。
 *
 * 列表里的小图标和详情页里的大图标用**同一个 key**（包名），
 * 两端都挂上这个修饰符，Compose 就会在两个界面之间自动补间位置与大小 ——
 * 图标从列表行里「飞」到详情页头部。
 *
 * 用同一个 key 的必要性：key 不同的话 Compose 认为是两个无关元素，
 * 不会产生任何联动，只是各自独立动画。
 *
 * 需要两个作用域：
 *   - [scope]：SharedTransitionLayout 的作用域，提供 rememberSharedContentState
 *   - [animScope]：AnimatedContent 的作用域，标记这个元素在进出时可见
 *
 * 边界与降级：
 *   - SharedTransitionLayout 是实验性 API（@ExperimentalSharedTransitionApi），
 *     调用处必须显式 OptIn。
 *   - scope 为 null 时（详情页被单独预览、或还没进入 SharedTransitionLayout）
 *     直接返回原 Modifier —— 图标照常显示，只是没有飞行动画。
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun Modifier.sharedAppIcon(
    scope: SharedTransitionScope?,
    animScope: AnimatedVisibilityScope,
    pkg: String
): Modifier {
    if (scope == null) return this
    val sharedState = scope.rememberSharedContentState(key = "app-icon-$pkg")
    return with(scope) {
        this@sharedAppIcon.sharedElement(
            sharedContentState = sharedState,
            animatedVisibilityScope = animScope
        )
    }
}
