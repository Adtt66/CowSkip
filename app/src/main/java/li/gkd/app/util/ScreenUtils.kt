package li.gkd.app.util

import android.graphics.Point
import com.sheepskip.app.SkipService
import li.gkd.app.model.ScreenSize

object ScreenUtils {
    fun getSize(): ScreenSize {
        val service: android.content.Context = SkipService.instance
            ?: checkNotNull(com.sheepskip.app.priv.AutomationRuntime.contextForScreen())
        val point = Point()
        @Suppress("DEPRECATION")
        (service.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager)
            .defaultDisplay.getRealSize(point)
        if (point.x <= 0 || point.y <= 0) {
            val metrics = service.resources.displayMetrics
            point.set(metrics.widthPixels, metrics.heightPixels)
        }
        return ScreenSize(point.x, point.y)
    }
    fun contains(x: Float, y: Float): Boolean {
        val size = getSize()
        return x.isFinite() && y.isFinite() && x >= 0 && y >= 0 && x < size.width && y < size.height
    }
}
