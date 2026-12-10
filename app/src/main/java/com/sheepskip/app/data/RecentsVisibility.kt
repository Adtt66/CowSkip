package com.sheepskip.app.data
import com.sheepskip.app.data.RunLog

import android.app.ActivityManager
import android.content.Context

/**
 * 「后台隐藏」的落地。
 *
 * 用 `ActivityManager.AppTask.setExcludeFromRecents`（API 21+）—— 李跳跳系应用
 * （SKIP 等）都是这么做的，GKD 的「后台隐藏」也是同一套。
 *
 * 与清单里写 `android:excludeFromRecents` 的区别很关键：
 *   - 清单属性只在**创建任务时**读取。改完要重开应用才生效，而且我实测把它写在
 *     `<activity>` / `<activity-alias>` 上，ColorOS 都没有采纳，任务照样进最近任务；
 *   - AppTask 的 setExcludeFromRecents 直接改**已存在任务**的标记，当场生效。
 *
 * 与「前台锁定」的关系：锁定的前提是卡片出现在最近任务里，隐藏之后卡片不在了，
 * 锁定自然失效 —— 但同样也滑不掉。两者是同一件事的两种做法，选一个即可。
 */
object RecentsVisibility {

    /**
     * 上一次真正落到 AppTask 上的值与任务 id。
     *
     * null = 还没设置过（首启）。
     *
     * 【2026-11-22 修复「后台隐藏失效」】只缓存布尔值不够 —— excludeFromRecents
     * 是**任务级**标记，新任务默认不带。用户从最近任务划掉应用再重新打开
     * （或 ColorOS 回收后重开）时任务是新建的，而进程往往还活着，
     * `applied == hide` 的短路让新任务永远不被标记 ——「开关明明开着，
     * 卡片却还在最近任务里」。缓存必须带上 taskId：任务换了就重新设置。
     *
     * 「回到前台」每次都要同步一次，但绝大多数时候这个值根本没变 ——
     * 而 `getAppTasks()` 是一次跨进程调用到 system_server 的 ActivityTaskManager，
     * 它要在那边的锁里遍历全部任务。这个开销已由调用方（MainActivity.onResume）
     * 挪到 IO 线程消化，这里不再为省一次调用牺牲正确性。
     */
    @Volatile
    private var applied: Boolean? = null
    @Volatile
    private var appliedTaskId: Int = -1

    @Synchronized
    fun sync(context: Context) {
        val hide = context.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE)
            .getBoolean("hide_from_recents", false)
        apply(context, hide)
    }

    @Synchronized
    fun update(context: Context, settings: Settings, hide: Boolean): Boolean {
        if (!apply(context, hide)) return false
        settings.hideFromRecents = hide
        return true
    }

    private fun apply(context: Context, hide: Boolean): Boolean {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val tasks = am.appTasks
            /*
             * taskId 在 AppTask 上要走 taskInfo（API 29+）；24~28 拿不到，
             * 退化为旧的「值变化才设」行为 —— 老设备顶多回到任务重建漏洞，
             * ColorOS 现网设备都是 29+，主路径已修。
             */
            val tid = if (android.os.Build.VERSION.SDK_INT >= 29) {
                tasks.firstOrNull()?.taskInfo?.taskId ?: -1
            } else -1
            if (tasks.isEmpty()) return false
            if (android.os.Build.VERSION.SDK_INT >= 29 && tasks.size == 1 && applied == hide && appliedTaskId == tid) return true
            /*
             * appTasks 只包含本应用自己的任务，不需要额外权限。
             * 逐个设置：正常情况下只有一个，多任务/分屏时可能有多个。
             */
            tasks.forEach { it.setExcludeFromRecents(hide) }
            applied = hide
            appliedTaskId = tid
            RunLog.i("RECENTS apply hide=$hide task=$tid tasks=${tasks.size}")
            true
        } catch (e: Exception) {
            applied = null
            RunLog.w("RECENTS apply failed hide=$hide", e)
            false
        }
    }
}
