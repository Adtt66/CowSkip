package com.sheepskip.app.priv

import android.os.Build

/**
 * 品牌化的一次性配置命令。
 *
 * 2026-12-01 用户定板：一键配置按品牌保留真正用得上的命令 —— 
 *  - **ColorOS（OPPO / 一加 / 真我）**：显示「禁用系统优化」选项 → 解除权限限制 → WSS 授权；
 *  - **其它品牌**：WSS 授权 + 解除权限限制。
 *
 * 原先的「查安全中心包名」「关掉无障碍提醒页」「dumpsys 电池白名单」等一律取消，
 * 不再出现在应用内的命令卡片上。命令本体是裸 shell（应用内执行用），
 * 展示时由界面补上 `adb shell` 前缀（[SetupCommand.displayCommand]）。
 */
object BrandSetup {

    data class SetupCommand(
        val title: String,
        val command: String,
        val note: String? = null
    ) {
        /** 电脑上手动执行时显示的完整命令。 */
        val displayCommand: String get() = "adb shell $command"
    }

    /** 是不是 ColorOS 系（OPPO / 一加 / 真我）。 */
    fun isColorOs(): Boolean {
        val s = "${Build.MANUFACTURER} ${Build.BRAND} ${Build.DISPLAY}".lowercase()
        return s.contains("oppo") || s.contains("realme") || s.contains("oneplus")
    }

    /** 品牌名（界面上一句话说明用的是哪套命令）。 */
    fun brandLabel(): String = when {
        isColorOs() -> "ColorOS 系（OPPO / 一加 / 真我）"
        else -> "${Build.MANUFACTURER.ifBlank { Build.BRAND }}"
    }

    /** 按品牌给出的配置命令序列。 */
    fun commands(): List<SetupCommand> = if (isColorOs()) colorOsCommands() else genericCommands()

    private fun colorOsCommands(): List<SetupCommand> = listOf(
        SetupCommand(
            title = "显示禁用系统优化",
            command = "settings put secure system_opt_enable 1",
            note = "让开发者选项里的「禁用系统优化」显示出来；ColorOS 中文界面默认隐藏这一项。\n" +
                "显示之后，要到开发者选项中，下滑到最后一页，找到禁用系统优化，开启。等执行完下述命令，再关闭本选项。"
        ),
        SetupCommand(
            title = "解除权限限制",
            command = "appops set com.sheepskip.app ACCESS_RESTRICTED_SETTINGS allow",
            note = "解除系统对牛跳跳的权限限制（ACCESS_RESTRICTED_SETTINGS），所有品牌都适用。"
        ),
        SetupCommand(
            title = "WSS 授权",
            command = "pm grant com.sheepskip.app android.permission.WRITE_SECURE_SETTINGS",
            note = "前面两条执行完再执行这一条。授予写入系统设置权限（WRITE_SECURE_SETTINGS），用来恢复无障碍启用状态。"
        )
    )

    private fun genericCommands(): List<SetupCommand> = listOf(
        SetupCommand(
            title = "WSS 授权",
            command = "pm grant com.sheepskip.app android.permission.WRITE_SECURE_SETTINGS",
            note = "授予写入系统设置权限（WRITE_SECURE_SETTINGS），用来恢复无障碍启用状态。"
        ),
        SetupCommand(
            title = "解除权限限制",
            command = "appops set com.sheepskip.app ACCESS_RESTRICTED_SETTINGS allow",
            note = "解除系统对牛跳跳的权限限制（ACCESS_RESTRICTED_SETTINGS），所有手机都适用；ColorOS 上叫「解除权限限制」。"
        )
    )

}
