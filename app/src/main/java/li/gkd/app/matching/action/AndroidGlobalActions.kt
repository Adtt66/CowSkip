package li.gkd.app.matching.action

import android.accessibilityservice.AccessibilityService
import com.sheepskip.app.SkipService

suspend fun performActionBack(): Boolean {
    com.sheepskip.app.engine.checkGkdActionGuard()
    kotlinx.coroutines.currentCoroutineContext()[com.sheepskip.app.engine.AutomationActions]?.let { return it.back() }
    com.sheepskip.app.priv.PrivilegedTouch.back()?.let { return it }
    return SkipService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) == true
}
