package com.sheepskip.app.engine

/** 只缓存 Android 当前选中的输入法包；无障碍回调只读内存。 */
internal class InputMethodPackages(
    private val clock: () -> Long,
    private val readSelected: () -> String?,
) {
    @Volatile private var selected: String? = null
    private var readAt: Long? = null

    val selectedAppId: String get() = selected.orEmpty()

    fun containsCached(pkg: String?): Boolean = pkg != null && pkg == selected

    fun isKeyboardEvent(pkg: String?, hostPkg: String?, recordCount: Int, action: Int, fullScreen: Boolean): Boolean =
        containsCached(pkg) && hostPkg != pkg && recordCount == 0 && action == 0 && !fullScreen

    fun contains(pkg: String): Boolean {
        refreshIfNeeded()
        return containsCached(pkg)
    }

    fun refreshIfNeeded() {
        val now = clock()
        val previous = readAt
        if (previous == null || now - previous >= 60_000L) {
            readAt = now // 空结果或异常也限频，不在每条内容事件上重试。
            selected = try { readSelected()?.takeIf { it.isNotBlank() } } catch (_: Exception) { null }
        }
    }

    fun invalidate() { readAt = null }
}
