package li.gkd.app.priv

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

// Public Android API in place of GKD's hidden-API facade; coordinates are unchanged.
class ExecutionNode(private val node: AccessibilityNodeInfo) {
    val boundsInScreen: Rect get() = Rect().also(node::getBoundsInScreen)
}
val AccessibilityNodeInfo.toHidden: ExecutionNode get() = ExecutionNode(this)
