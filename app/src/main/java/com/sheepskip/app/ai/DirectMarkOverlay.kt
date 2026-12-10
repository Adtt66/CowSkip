package com.sheepskip.app.ai

import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.compose.ui.graphics.toArgb
import com.sheepskip.app.SkipService
import com.sheepskip.app.ui.theme.LsColors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

/** One detached, memory-only frame. Node coordinates and bitmap use display pixels. */
internal data class DirectMarkFrame(val tree: AiSnapshot, val identity: AiRecordingContext, val bitmap: android.graphics.Bitmap)

/** Service-owned, short-lived overlay. It never dispatches a target action or polls for nodes. */
internal class DirectMarkOverlay(private val service: SkipService) {
    val state = MutableStateFlow(DirectMarkState())
    private val handler = Handler(Looper.getMainLooper())
    private val wm = service.getSystemService(WindowManager::class.java)
    private var bar: View? = null
    private var marker: View? = null
    @Volatile private var epoch = 0L
    private var snapshot: AiSnapshot? = null
    private var context: AiRecordingContext? = null
    private var frameBitmap: android.graphics.Bitmap? = null
    private var capturing = false
    private var selected: AiSnapshotNode? = null
    private var colors: LsColors? = null
    private var barAtTop = false
    private var ballX = 0
    private var ballY = 240
    private val timeout = Runnable { stop("标记已超时，请重新开始") }

    fun start(appId: String, goal: String, scene: AiRecordingScene, palette: LsColors) {
        require(appId != service.packageName && scene != AiRecordingScene.Unspecified)
        if (appId.isNotBlank()) AiRecording(appId).validate()
        require(goal.length <= 2000)
        stop()
        colors = palette
        state.value = DirectMarkState(appId, goal, scene, true, "打开目标应用，到需要录制的页面点悬浮球")
        try { showBar(); handler.postDelayed(timeout, 120000) }
        catch (e: Exception) { stop("无法显示标记浮条，请检查无障碍连接") }
    }

    fun stop(message: String = "录制已停止") {
        epoch++
        handler.removeCallbacks(timeout)
        snapshot = null; context = null; selected = null
        remove(marker); marker = null; remove(bar); bar = null
        frameBitmap?.recycle(); frameBitmap = null; capturing = false
        state.value = state.value.copy(active = false, message = message, step = null, candidate = null)
    }

    private fun capture() {
        if (!state.value.active || capturing) return
        capturing = true
        val token = ++epoch
        remove(marker); marker = null; remove(bar); bar = null
        frameBitmap?.recycle(); frameBitmap = null
        snapshot = null; context = null; selected = null
        state.value = state.value.copy(message = "正在冻结当前页面", step = null, candidate = null)
        // A single deferred request lets removal of our window reach WindowManager; no scan loop.
        handler.postDelayed({
            if (token != epoch || !state.value.active) return@postDelayed
            service.captureMarkedFrame(state.value.appId) { result ->
                if (token != epoch || !state.value.active) {
                    result.getOrNull()?.bitmap?.recycle()
                    return@captureMarkedFrame
                }
                capturing = false
                result.fold(onSuccess = { frame ->
                    snapshot = frame.tree; context = frame.identity; frameBitmap = frame.bitmap
                    state.value = state.value.copy(message = if (frame.tree.complete) "画面已冻结，轻点目标按钮" else "画面已冻结，但节点不完整，暂不能启用")
                    showMarker(frame.tree)
                    if (frame.tree.complete && frame.tree.nodes.none { it.attr["clickable"]?.toString() == "true" })
                        state.value = state.value.copy(message = "画面已冻结，但目标未提供可点击控件，标记不可启用")
                    showBar()
                }, onFailure = {
                    state.value = state.value.copy(message = it.message ?: "无法冻结当前页面，请重试")
                    android.widget.Toast.makeText(service, state.value.message, android.widget.Toast.LENGTH_LONG).show()
                    showBar()
                })
            }
        }, 120)
    }

    private fun choose(node: AiSnapshotNode) {
        if (capturing || !frameSizeUnchanged()) return
        selected = node
        state.value = state.value.copy(message = "已选：${directMarkLabel(node)}，确认后自动保存草稿")
        marker?.invalidate()
        showBar()
    }

    private fun finish() {
        if (!frameSizeUnchanged()) return
        val tree = snapshot ?: return
        val node = selected ?: return
        val identity = context ?: return
        if (capturing || !service.markedEvidenceAllowed(tree.appId, identity)) {
            stop("服务或保护状态已变化，请重新录制")
            return
        }
        capturing = true
        val current = state.value
        val token = ++epoch
        val step = AiRecordingStep(java.util.UUID.randomUUID().toString(), tree, setOf(node.id), current.goal, identity)
        val candidate = runCatching { directMarkCandidate(tree, node.id, current.scene) }
        state.value = current.copy(message = "正在保存录制草稿")
        // Confirm detached evidence only: never re-read or click the now-changed target page.
        remove(bar); bar = null
        CoroutineScope(Dispatchers.IO).launch {
            val saved = runCatching {
                AiAssistantStore(File(service.noBackupFilesDir, "ai-assistant")).recordings()
                    .saveMarkedStep(step, current.scene, current.goal, candidate.getOrDefault(""))
            }
            handler.post {
                if (token != epoch || !state.value.active) return@post
                capturing = false
                saved.fold(onSuccess = {
                    stop("录制草稿已保存")
                    state.value = current.copy(appId = tree.appId, active = false, step = step,
                        candidate = candidate.getOrNull(), draftId = step.id,
                        message = candidate.exceptionOrNull()?.message ?: "草稿已保存，可在编辑页启用")
                    DirectMarkNavigation.destination.value = tree.appId to step.id
                    runCatching { service.startActivity(Intent(service, com.sheepskip.app.MainActivity::class.java)
                        .putExtra("direct_mark_app", tree.appId).putExtra("direct_mark_draft", step.id)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
                }, onFailure = {
                    state.value = current.copy(message = "草稿保存失败，请重新确认：${it.message.orEmpty().take(80)}")
                    showBar()
                })
            }
        }
    }

    private fun reselect() {
        selected = null
        state.value = state.value.copy(message = "画面已冻结，轻点目标按钮")
        marker?.invalidate()
        showBar()
    }

    private fun showBar() {
        remove(bar)
        val palette = checkNotNull(colors)
        val layout = android.widget.LinearLayout(service).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(palette.heroEnd.toArgb()); cornerRadius = dp(28).toFloat()
                setStroke(dp(1), palette.heroMid.toArgb())
            }
            elevation = dp(8).toFloat()
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        fun button(label: String, action: () -> Unit) {
            layout.addView(android.widget.TextView(service).apply {
                text = label; contentDescription = label; textSize = 13f
                gravity = Gravity.CENTER; minHeight = dp(48)
                setPadding(dp(12), 0, dp(12), 0); setTextColor(android.graphics.Color.WHITE)
                isClickable = true; setOnClickListener { action() }
            })
        }
        if (snapshot == null) {
            layout.setPadding(0, 0, 0, 0)
            button("标记", ::capture)
            layout.contentDescription = "录制悬浮球，点击标记，长按停止"
            layout.setOnLongClickListener { stop(); true }
            val ball = layout.getChildAt(0)
            ball.contentDescription = "标记按钮"
            var downX = 0f; var downY = 0f
            var startX = 0; var startY = 0
            var moved = false; var longPressed = false
            val params = WindowManager.LayoutParams(dp(56), dp(56), WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                x = ballX.coerceIn(0, maxOf(0, service.resources.displayMetrics.widthPixels - dp(56)))
                y = ballY.coerceIn(0, maxOf(0, service.resources.displayMetrics.heightPixels - dp(112)))
            }
            val hold = Runnable { longPressed = true; stop() }
            ball.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX; downY = event.rawY; startX = params.x; startY = params.y
                        moved = false; longPressed = false
                        handler.postDelayed(hold, android.view.ViewConfiguration.getLongPressTimeout().toLong())
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (kotlin.math.abs(event.rawX - downX) + kotlin.math.abs(event.rawY - downY) > dp(8)) {
                            moved = true; handler.removeCallbacks(hold)
                        }
                        if (moved && bar === layout) {
                            params.x = (startX + event.rawX - downX).toInt().coerceIn(0, maxOf(0, service.resources.displayMetrics.widthPixels - dp(56)))
                            params.y = (startY + event.rawY - downY).toInt().coerceIn(0, maxOf(0, service.resources.displayMetrics.heightPixels - dp(112)))
                            ballX = params.x; ballY = params.y; wm.updateViewLayout(layout, params)
                        }
                    }
                    MotionEvent.ACTION_UP -> { handler.removeCallbacks(hold); if (!moved && !longPressed) ball.performClick() }
                    MotionEvent.ACTION_CANCEL -> handler.removeCallbacks(hold)
                }
                true
            }
            bar = layout; wm.addView(layout, params)
        } else {
            button("重新选择", ::reselect)
            if (selected != null) button("确认", ::finish)
            button("移位") { barAtTop = !barAtTop; showBar() }
            button("停止") { stop() }
            val params = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT).apply { gravity = (if (barAtTop) Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL; y = dp(56) }
            bar = layout; wm.addView(layout, params)
        }
    }

    private fun showMarker(tree: AiSnapshot) {
        val palette = checkNotNull(colors)
        val bitmap = checkNotNull(frameBitmap)
        val view = object : View(service) {
            private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.accent.toArgb(); style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat() }
            override fun onDraw(canvas: Canvas) {
                val origin = IntArray(2).also(::getLocationOnScreen)
                canvas.drawColor(palette.background.toArgb())
                if (!bitmap.isRecycled) canvas.drawBitmap(bitmap, -origin[0].toFloat(), -origin[1].toFloat(), bitmapPaint)
                tree.nodes.filter { it.attr["clickable"]?.toString() == "true" }.forEach { node ->
                    val a = node.attr
                    paint.strokeWidth = dp(if (selected?.id == node.id) 4 else 1).toFloat()
                    canvas.drawRect((a.int("left") - origin[0]).toFloat(), (a.int("top") - origin[1]).toFloat(),
                        (a.int("right") - origin[0]).toFloat(), (a.int("bottom") - origin[1]).toFloat(), paint)
                }
            }
            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (event.action == MotionEvent.ACTION_UP) {
                    markedTargetAt(tree, event.rawX.toInt(), event.rawY.toInt())?.let(::choose)
                }
                return true // Never pass selection touches into the target app.
            }
        }
        view.contentDescription = "轻点要自动关闭的按钮，画面已冻结，标记不会点击目标"
        marker = view
        wm.addView(view, WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply {
                if (android.os.Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            })
    }

    private fun frameSizeUnchanged(): Boolean {
        val bitmap = frameBitmap ?: return false
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        if (bitmap.width == metrics.widthPixels && bitmap.height == metrics.heightPixels) return true
        stop("屏幕方向或尺寸已变化，请重新录制")
        android.widget.Toast.makeText(service, "屏幕方向或尺寸已变化，请重新录制", android.widget.Toast.LENGTH_LONG).show()
        return false
    }

    private fun dp(value: Int) = (value * service.resources.displayMetrics.density).toInt()
    private fun remove(view: View?) { if (view != null) runCatching { wm.removeViewImmediate(view) } }
}
