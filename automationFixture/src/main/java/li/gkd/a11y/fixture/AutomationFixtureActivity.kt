package li.gkd.a11y.fixture

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import org.json.JSONObject

/** Counters are fixture ground truth, independent of the automation app's own success result. */
class AutomationFixtureActivity : Activity() {
    private var clicks = 0
    private var downs = 0
    private var ups = 0
    private var moves = 0
    private var reads = 0
    private var backs = 0
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); show(intent) }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); show(intent) }
    private fun show(intent: Intent) {
        if (intent.getBooleanExtra("report", false)) { save(); return }
        clicks = 0; downs = 0; ups = 0; moves = 0; reads = 0; backs = 0
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(TextView(this).apply { text = "自动化隔离验证"; textSize = 20f })
        val button = object : Button(this) {
            override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
                reads++; super.onInitializeAccessibilityNodeInfo(info)
            }
        }.apply {
            text = "automation-target"
            contentDescription = "automation-target"
            setOnClickListener { clicks++; text = "automation-done"; save() }
            setOnLongClickListener { clicks++; text = "automation-long-done"; save(); true }
        }
        root.addView(button, LinearLayout.LayoutParams(-1, 400))
        setContentView(root)
        save()
    }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) { MotionEvent.ACTION_DOWN -> downs++; MotionEvent.ACTION_UP -> ups++; MotionEvent.ACTION_MOVE -> moves++ }
        val result = super.dispatchTouchEvent(event)
        save()
        return result
    }
    @Suppress("DEPRECATION") override fun onBackPressed() { backs++; save(); super.onBackPressed() }
    private fun save() { File(filesDir, "state.json").writeText(JSONObject().put("clicks", clicks).put("downs", downs)
        .put("ups", ups).put("moves", moves).put("nodeReads", reads).put("backs", backs).toString()) }
}
