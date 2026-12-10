package com.sheepskip.app.data

import android.content.Context
import android.provider.Settings

/**
 * 调试模块总闸（发版保护）。
 *
 * 血泪教训：2026-11-17 一台用户机上三个调试标志（debug_dump / debug_dump_tree /
 * debug_log_full）从排查起一直开着没删 —— 中间行约 20 行/秒全写 logcat（跨进程
 * socket），TREE 更是一个节点一行。Scene 里看到牛跳跳长期 14% CPU、手机发烫，
 * 根因就是这几个"忘了关"的标志文件。
 *
 * 靠"发版前记得删文件"是不可靠的：文件在用户机上，发版的人碰不到。所以改成
 * **两层闸**：
 *
 *  1. **编译期常量** [SHIPPING] —— 发版版必须是 true。Gradle 里有断言，
 *     `assembleRelease` 时它不是 true 就直接构建失败（见 app/build.gradle.kts）。
 *  2. **运行时开关** —— 正式包也能用命令临时打开排查，不必重新编译：
 *
 *       adb shell settings put secure sheepskip_debug 1    # 开
 *       adb shell settings put secure sheepskip_debug 0    # 关
 *
 *     排查完记得关掉它。开关状态在服务重连时读一次（读 Settings 是跨进程调用，
 *     不能每条事件都读）；首页会在调试打开时显示提示，避免忘了。
 *
 * 注意：这只关"调试输出"，不影响运行日志的内存缓冲与「导出运行日志」功能 ——
 * 缓冲里的判断行照样在，用户报问题时导出仍可复盘。关掉的只是把每一行实时写进
 * logcat 这个持续开销。
 */
object DebugGate {
    /**
     * true = 正式发版：调试输出默认全部关闭。
     *
     * **发版构建时必须为 true**，Gradle 断言会拦住 false。
     */
    const val SHIPPING = true

    /** 运行时开关的键（Settings.Secure）。1 = 开调试输出。 */
    const val KEY = "sheepskip_debug"

    /** 应用内那份开关的 SharedPreferences 名（广播通道用）。 */
    private const val SP_NAME = "sheepskip_debug"

    /** 广播动作：adb shell am broadcast -a com.sheepskip.app.SET_DEBUG --ez on true -p com.sheepskip.app */
    const val ACTION_SET_DEBUG = "com.sheepskip.app.SET_DEBUG"

    /** 运行时开关的当前值。volatile，保证各线程看到一致。 */
    @Volatile
    private var runtimeOn = false

    /**
     * 调试模块是否允许工作。
     *
     * 各开关点把这个值 AND 到自己的条件里：
     *   debugDump      = DebugGate.allowed() && !File("debug_log_off").exists()
     *   debugDumpTree  = DebugGate.allowed() && File("debug_dump_tree").exists()
     *   verbose        = DebugGate.allowed() && File("debug_log_full").exists()
     *   huntTree       = DebugGate.allowed() && File("hunt_tree").exists()
     */
    fun allowed(): Boolean = !SHIPPING || runtimeOn

    /** 运行时开关是否处于打开状态（首页用它提示「调试开着」）。 */
    fun runtimeEnabled(): Boolean = runtimeOn

    /**
     * 从系统设置里刷新一次运行时开关。
     *
     * 服务连接 / 进程启动时调一次就够了 —— 读 Settings.Secure 是跨进程调用，
     * 每条无障碍事件都读一遍会把省电预算吃掉。
     *
     * 两条通道，任一为真即开：
     *  1. `Settings.Secure` 的 `sheepskip_debug`（`adb shell settings put secure …`）
     *  2. 应用自己的 SharedPreferences（`adb shell am broadcast -a com.sheepskip.app.SET_DEBUG --ez on true -p com.sheepskip.app`）
     *
     * 第 1 条在部分 Android 版本上，应用侧读自定义 Secure key 会被限制
     * （读得到 `enabled_accessibility_services`，读不到自己刚写的 key），
     * 所以必须有第 2 条兜底 —— 它走的是应用自己的文件，一定读得到。
     */
    fun refresh(context: Context) {
        runtimeOn = readSecure(context) || readLocal(context)
    }

    private fun readSecure(context: Context): Boolean = try {
        Settings.Secure.getInt(context.contentResolver, KEY, 0) == 1
    } catch (_: Exception) {
        false
    }

    private fun readLocal(context: Context): Boolean = try {
        context.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE).getBoolean("on", false)
    } catch (_: Exception) {
        false
    }

    /** 直接写运行时开关（供应用内按钮 / 广播接收器用）。 */
    fun setRuntime(context: Context, on: Boolean) {
        try {
            context.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean("on", on).apply()
        } catch (_: Exception) {
        }
        try {
            Settings.Secure.putInt(context.contentResolver, KEY, if (on) 1 else 0)
        } catch (_: Exception) {
        }
        runtimeOn = on
        // 2026-11-29：运行期开关还要刷新存活引擎的缓存，关闭后不再构造调试树/归档。
        RunLog.setVerbose(allowed())
        com.sheepskip.app.SkipService.instance?.refreshDebugFlags()
    }
}
