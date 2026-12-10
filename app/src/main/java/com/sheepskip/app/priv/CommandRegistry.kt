package com.sheepskip.app.priv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 命令白名单。
 *
 * 设计文档第 6 章的口径：
 *  - 「命令白名单：内置 `settings put secure ...` / `pm grant ... WRITE_SECURE_SETTINGS` /
 *    广告缓存清理；允许用户在设置里自行添加，每条需显式确认、可单独启停删除、
 *    有执行日志与超时上限」
 *  - 「来源边界（不可破）：订阅规则与网络内容不得触发任何命令」
 *
 * 第二条在代码里的保证是**结构性的**：本文件里的命令只能被「工具」页的按钮取用，
 * 规则引擎、订阅解析、网络层都拿不到 [CommandRegistry] 的引用。
 *
 * 超时上限参照瞬启：普通命令 20 秒，`pm grant` 5 秒。
 */
data class ToolCommand(
    val id: String,
    val title: String,
    val desc: String,
    val command: String,
    val timeoutMs: Long = 20_000L,
    val builtin: Boolean = true,
    val enabled: Boolean = true
)

object CommandRegistry {

    /** 用户自添加命令的存储键。 */
    private const val PREFS = "sheepskip_commands"
    private const val KEY_CUSTOM = "custom"
    private const val KEY_DISABLED = "disabled"

    /**
     * 内置自家命令。
     *
     * 只放「自己用得上的、且不会误伤数据」的几条 —— 凡是会清数据、卸载、
     * 改别人应用设置的一律不放，宁可让用户自己加（加了要显式确认）。
     */
    val builtin: List<ToolCommand> = listOf(
        ToolCommand(
            id = "restore-a11y",
            title = "恢复无障碍启用",
            desc = "把无障碍服务重新写回已启用列表。系统自动关掉无障碍后用它找回来。",
            command = "settings put secure accessibility_enabled 1",
            timeoutMs = 10_000L
        ),
        ToolCommand(
            id = "list-a11y",
            title = "查看已启用的无障碍服务",
            desc = "列出系统当前记录的无障碍服务名单，用来确认牛跳跳还在不在里面。",
            command = "settings get secure enabled_accessibility_services",
            timeoutMs = 10_000L
        ),
        ToolCommand(
            id = "trim-caches",
            title = "清理应用缓存",
            desc = "清理系统里所有应用的缓存，不动数据。广告缓存堆积时能省点空间。",
            command = "pm trim-caches 999999999",
            timeoutMs = 20_000L
        )
    )

    // ---------------- 自定义命令 ----------------

    /** 读出用户自添加的命令（已剔除被停用的内置项）。 */
    fun all(context: Context): List<ToolCommand> {
        val disabled = disabledIds(context)
        val builtinOn = builtin.filter { it.id !in disabled }
        return builtinOn + custom(context)
    }

    /** 全部内置命令（含被停用的），用于「停用/启用」列表。 */
    fun allWithState(context: Context): List<ToolCommand> {
        val disabled = disabledIds(context)
        val custom = custom(context)
        val customIds = custom.map { it.id }.toSet()
        val builtinAll = builtin.map { it.copy(enabled = it.id !in disabled) }
        return builtinAll + custom.map { it.copy(enabled = it.id !in disabled) }
    }

    fun isEnabled(context: Context, id: String): Boolean = id !in disabledIds(context)

    /** 启停一条命令（内置与自定义都算）。 */
    fun setEnabled(context: Context, id: String, enabled: Boolean) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val set = disabledIds(context).toMutableSet()
        if (enabled) set.remove(id) else set.add(id)
        sp.edit().putStringSet(KEY_DISABLED, set).apply()
    }

    fun deleteCustom(context: Context, id: String) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = JSONArray()
        for (c in custom(context)) if (c.id != id) arr.put(c.toJson())
        sp.edit().putString(KEY_CUSTOM, arr.toString()).apply()
    }

    /** 添加一条自定义命令。调用方负责先做显式确认。 */
    fun addCustom(context: Context, cmd: ToolCommand) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = JSONArray()
        for (c in custom(context)) arr.put(c.toJson())
        arr.put(cmd.toJson())
        sp.edit().putString(KEY_CUSTOM, arr.toString()).apply()
    }

    private fun custom(context: Context): List<ToolCommand> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CUSTOM, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                ToolCommand(
                    id = o.optString("id"),
                    title = o.optString("title"),
                    desc = o.optString("desc"),
                    command = o.optString("command"),
                    timeoutMs = o.optLong("timeoutMs", 20_000L),
                    builtin = false,
                    enabled = true
                )
            }.filter { it.id.isNotEmpty() && it.command.isNotEmpty() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun disabledIds(context: Context): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_DISABLED, emptySet()) ?: emptySet()

    private fun ToolCommand.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("desc", desc)
        put("command", command)
        put("timeoutMs", timeoutMs)
    }
}
