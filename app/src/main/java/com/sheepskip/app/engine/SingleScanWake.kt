package com.sheepskip.app.engine

/** 单槽最早唤醒。取消后即便旧回调已入队也无效；不包含轮询或查询逻辑。 */
internal class SingleScanWake(
    private val clock: () -> Long,
    private val enqueue: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
) {
    private var pending: Runnable? = null
    private var deadline = Long.MAX_VALUE
    val scheduled: Boolean get() = pending != null

    fun request(at: Long, action: () -> Unit) {
        if (pending != null && at >= deadline) return
        clear()
        lateinit var task: Runnable
        task = Runnable {
            if (pending !== task) return@Runnable
            pending = null
            deadline = Long.MAX_VALUE
            action()
        }
        pending = task
        deadline = at
        enqueue(task, (at - clock()).coerceAtLeast(0L))
    }

    /** 事件只入队一次；到期时若真实输入更新，仅延至新静默截止时间。 */
    fun requestWhenReady(readyAt: () -> Long, stillCurrent: () -> Boolean, action: () -> Unit) {
        if (scheduled) return
        fun check() {
            if (!stillCurrent()) return
            val at = readyAt()
            if (at > clock()) request(at, ::check) else action()
        }
        request(readyAt(), ::check)
    }

    fun clear() {
        pending?.let(cancel)
        pending = null
        deadline = Long.MAX_VALUE
    }
}
