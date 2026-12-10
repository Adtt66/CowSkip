package com.sheepskip.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.sheepskip.app.data.Settings
import com.sheepskip.app.ui.pages.PrivilegePage
import com.sheepskip.app.ui.theme.SheepSkipTheme

/**
 * 特权服务页（独立 Activity）。
 *
 * 单独开一个 Activity 而不是「关于我」的子页面：底部导航栏属于主界面的 Scaffold，
 * 子页面盖不住它 —— 工具页会被那排导航压在下面（参考瞬启的「特权服务」页是全屏的）。
 */
class PrivilegeActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val settings = Settings(applicationContext)
        applyWindowBackground(settings)
        setContent {
            SheepSkipTheme(themeMode = settings.themeMode) {
                PrivilegePage(onBack = { finish() })
            }
        }
    }
}
