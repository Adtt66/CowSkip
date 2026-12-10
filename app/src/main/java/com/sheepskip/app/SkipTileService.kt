package com.sheepskip.app

import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * 通知栏快捷磁贴。
 *
 * GKD 也有这个（`GkdTileService`）。它的价值在于：**系统把无障碍关掉之后，
 * 用户拉下通知栏点一下就能恢复**，不用进应用、不用找设置。
 *
 * 2026-11-06 的现实是：软重启后应用进程根本没有被拉起（自启动已允许、但系统
 * 依然不发广播），所以「自动恢复」这条路上限就到这儿了。磁贴是成本最低、
 * 最可靠的那一脚。
 */
class SkipTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        if (if (com.sheepskip.app.priv.AutomationRuntime.isSelected(this))
                com.sheepskip.app.priv.AutomationRuntime.active else A11yRestore.isMainAuthorized(this)) {
            // 关掉自己：从无障碍列表里摘出去
            A11yRestore.disableByUserAsync(this) { ok ->
                run {
                    android.widget.Toast.makeText(
                        this,
                        if (ok) "牛跳跳已关闭" else "关闭需要系统设置权限",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                    refreshTile()
                }
            }
        } else {
            A11yRestore.enableByUserAsync(this) { ok ->
                android.widget.Toast.makeText(
                    this,
                    if (ok) "无障碍已开启，等待系统连接" else "开启失败：请在系统设置中开启",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                refreshTile()
            }
        }
    }

    private fun refreshTile() {
        try {
            val t = qsTile ?: return
            val on = if (com.sheepskip.app.priv.AutomationRuntime.isSelected(this))
                com.sheepskip.app.priv.AutomationRuntime.active else A11yRestore.isMainAuthorized(this)
            t.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            t.label = "牛跳跳"
            t.icon = Icon.createWithResource(this, R.drawable.ic_sheep)
            t.updateTile()
        } catch (_: Exception) {
        }
    }
}
