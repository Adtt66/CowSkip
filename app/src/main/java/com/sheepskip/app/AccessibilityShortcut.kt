package com.sheepskip.app

import android.content.ComponentName
import android.content.Context
import android.provider.Settings

object AccessibilityShortcut {
    private const val KEY_TARGET = "accessibility_shortcut_target_service"
    private const val KEY_ENABLED = "accessibility_shortcut_enabled"
    private val mainService = com.google.android.accessibility.selecttospeak.SelectToSpeakService::class.java.name

    data class Status(val enabled: Boolean, val targetsMainService: Boolean)

    /** Returns the current shortcut state without changing any secure setting. */
    fun status(context: Context): Status = runCatching {
        val target = Settings.Secure.getString(context.contentResolver, KEY_TARGET)
        val enabled = Settings.Secure.getInt(context.contentResolver, KEY_ENABLED, 0) == 1
        val main = ComponentName(context.packageName, mainService).flattenToString()
        Status(enabled, splitTargets(target) == listOf(main))
    }.getOrDefault(Status(enabled = false, targetsMainService = false))

    /** 迁移 235 为本应用配置出的多目标；从未选择本应用的系统快捷键保持原状。 */
    fun migrateOwnedShortcut(context: Context): Boolean = runCatching {
        val target = ComponentName(context.packageName, mainService).flattenToString()
        val legacy = ComponentName(context, SkipService::class.java).flattenToString()
        val entries = splitTargets(Settings.Secure.getString(context.contentResolver, KEY_TARGET))
        if (target !in entries && legacy !in entries && "${context.packageName}/.SkipService" !in entries) return false
        if (entries == listOf(target)) return true
        // Automatic migration must preserve the user's other shortcut targets.
        ensureAutomatic(context)
    }.getOrDefault(false)

    /** Automatic setup preserves other selected assistive tools. */
    fun ensureAutomatic(context: Context): Boolean = runCatching {
        if (!SkipService.canWriteSecure(context)) return false
        val cr = context.contentResolver
        val target = ComponentName(context.packageName, mainService).flattenToString()
        val existing = splitTargets(Settings.Secure.getString(cr, KEY_TARGET))
        val next = KeepAlivePolicy.mergeShortcut(existing, target).joinToString(":")
        if (target !in existing && !Settings.Secure.putString(cr, KEY_TARGET, next)) return false
        if (Settings.Secure.getInt(cr, KEY_ENABLED, 0) != 1 && !Settings.Secure.putInt(cr, KEY_ENABLED, 1)) return false
        val ok = target in splitTargets(Settings.Secure.getString(cr, KEY_TARGET)) &&
            Settings.Secure.getInt(cr, KEY_ENABLED, 0) == 1
        KeepAliveDiagnostics.record(context, "volume_shortcut", result = if (ok) "verified" else "failed")
        ok
    }.getOrDefault(false)

    /** 用户恢复为单目标，不修改任何无障碍服务的启用状态。 */
    fun restore(context: Context): Boolean = runCatching {
        if (!SkipService.canWriteSecure(context)) return false
        val target = ComponentName(context.packageName, mainService).flattenToString()
        val legacy = ComponentName(context, SkipService::class.java).flattenToString()
        val current = Settings.Secure.getString(context.contentResolver, KEY_TARGET)
        val next = mergeTargets(current, target, legacy)
        val cr = context.contentResolver
        if (!Settings.Secure.putString(cr, KEY_TARGET, next)) return false
        if (!Settings.Secure.putInt(cr, KEY_ENABLED, 1)) return false
        val writtenTargets = Settings.Secure.getString(cr, KEY_TARGET)
        val writtenEnabled = Settings.Secure.getInt(cr, KEY_ENABLED, 0) == 1
        writtenEnabled && splitTargets(writtenTargets) == listOf(target)
    }.getOrDefault(false)

    @Suppress("UNUSED_PARAMETER")
    internal fun mergeTargets(existing: String?, target: String, legacy: String): String = target

    private fun splitTargets(value: String?): List<String> = value.orEmpty()
        .split(':')
        .map(String::trim)
        .filter { it.isNotEmpty() && it != "null" }
}
