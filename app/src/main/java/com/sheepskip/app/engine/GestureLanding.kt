package com.sheepskip.app.engine

/**
 * 手势落点的合法性判定（2026-11-29 A+C）。
 *
 * 只判「这个点在不在范围内」，**不做任何裁剪** —— 把点夹回屏幕边缘等于换一个
 * 位置去点，微博现场就是这么点到按钮上方 84px 的广告画面上的。
 *
 * width / height <= 0 表示该方向尺寸未知，不设上限（与旧代码 screenW <= 0 时
 * 用 Float.MAX_VALUE 的语义一致）。范围是左闭右开：[0, width-1]。
 */
internal object GestureLanding {
    fun inside(x: Float, y: Float, width: Int, height: Int): Boolean =
        x >= 0f && y >= 0f &&
            (width <= 0 || x <= width - 1f) &&
            (height <= 0 || y <= height - 1f)
}
