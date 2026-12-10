package com.sheepskip.app.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/** 无障碍服务是否已启用 */
fun isSkipServiceEnabled(context: Context): Boolean {
    return com.sheepskip.app.SkipService.isEnabled(context)
}

/** 是否已加入电池优化白名单 */
fun isBatteryWhitelisted(context: Context): Boolean {
    return try {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.isIgnoringBatteryOptimizations(context.packageName)
    } catch (_: Exception) {
        false
    }
}

/** 打开无障碍设置 */
/**
 * 跳到本应用的「应用信息」页。
 *
 * 保活向导第 1 步和第 3 步都要用它：
 *   - 第 1 步在右上角 ⋮ 里有「解除所有授权限制」（ColorOS 对未知来源安装的应用会
 *     限掉无障碍 / 悬浮窗 / 读取应用列表，不解除后面全做不成）；
 *   - 第 3 步的自启动 / 关联启动也在这一页。
 */
fun openAppDetails(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(android.net.Uri.fromParts("package", context.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (_: Exception) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
        }
    }
}

/**
 * 打开「设置 → 应用」（系统设置里的应用列表页）。
 *
 * 保活向导第 3 步用它。ColorOS 16 的「自启动 / 关联启动」入口在这一页里，
 * **不在**单个应用的「应用信息」页 —— 应用信息页只有权限、存储、流量、电量这些，
 * 没有自启动开关。2026-11-06 用户纠正过一次，之前跳的是应用信息页。
 *
 * 有的 ROM 把 ACTION_APPLICATION_SETTINGS 做成了「应用管理」二级页，也有直接
 * 拉起 Settings 首页的；两个都试一遍，最后兜底到系统设置首页。
 */
fun openAppSettingsList(context: Context) {
    val tries = listOf(
        Intent(Settings.ACTION_APPLICATION_SETTINGS),
        Intent("com.android.settings.Settings\$ManageApplicationsActivity"),
        Intent(Settings.ACTION_SETTINGS)
    )
    for (i in tries) {
        try {
            context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (_: Exception) {
        }
    }
}

fun openAccessibilitySettings(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (_: Exception) {
        context.startActivity(
            Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

/**
 * 打开 ColorOS「支付保护」。
 *
 * 打不到目标页: 白名单 / 支付保护页都在 com.coloros.securepay 里, 那个应用要求
 * `oppo.permission.OPPO_COMPONENT_SAFE`, 第三方应用和 adb shell 都进不去
 * (`am start` 实测报 SecurityException)。所以只能把用户送到手机管家首页,
 * 由他自己点「支付保护」—— 好在只有一步。
 *
 * 返回 false 表示这台机器上没有手机管家(不是 ColorOS), 调用方可以隐藏这一项。
 */
fun openPaymentGuard(context: Context): Boolean {
    val pm = context.packageManager
    val intent = pm.getLaunchIntentForPackage("com.coloros.phonemanager")
        ?: pm.getLaunchIntentForPackage("com.oplus.safecenter")
        ?: return false
    return try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) {
        false
    }
}

/** 设备上有没有 ColorOS 的支付保护(有 securepay 才显示那一项) */
fun hasPaymentGuard(context: Context): Boolean = try {
    context.packageManager.getPackageInfo("com.coloros.securepay", 0) != null
} catch (_: Exception) {
    false
}

/** 请求电池优化白名单 */
fun requestBatteryWhitelist(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (_: Exception) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}

/**
 * 打开厂商的自启动管理页。
 *
 * ColorOS 的自启动页在 `com.oplus.battery` 里，但被 `oplus.permission.OPLUS_COMPONENT_SAFE`
 * 保护 —— shell 与第三方应用都直接拒绝（2026-12-01 PJD110 实测），所以 ColorOS 只能把用户
 * 送到系统设置首页，由他自己点「应用 → 自启动」。小米 / vivo 的自启动页历史上可外部拉起，
 * 保留为优先尝试项，失败再退回系统设置首页。
 */
fun openAutoStartSettings(context: Context): Boolean {
    val candidates = listOf(
        // 小米 / 澎湃OS：应用设置 → 授权管理 → 自启动
        Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.securitycenter.permcenter.autostart.AutoStartManagementActivity")),
        // vivo / iQOO：i管家 → 应用管理 → 权限管理 → 自启动
        Intent().setComponent(ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")),
        // ColorOS 12~14 旧安全中心（新机型已收敛进系统设置）
        Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
        Intent().setComponent(ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"))
    )
    for (intent in candidates) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return true
        } catch (_: Exception) {
        }
    }
    try {
        context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {
    }
    return false
}

/**
 * 订阅设置变更。
 *
 * 页面上的开关/选项直接读 `settings.xxx`, 那是普通函数调用 —— Compose 不知道它变了,
 * 所以点完之后界面不动, 要等下一次无关的重组 (比如轮询改了别的 state) 才刷新。
 * 在页面顶部调用一次本函数, 就订阅上了 [com.sheepskip.app.data.Settings.revision],
 * 之后任何设置写入都会让该页面立刻重组。
 */
@androidx.compose.runtime.Composable
fun SubscribeSettings(settings: com.sheepskip.app.data.Settings) {
    // 读一次即订阅; 值本身不用
    settings.revision.intValue
}
