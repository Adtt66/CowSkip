package com.sheepskip.app.ai

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.serialization.json.*

internal class AndroidAiCaptureNode(private val node: AccessibilityNodeInfo) : AiCaptureNode {
    override val childCount get() = node.childCount
    override val sensitive get() = node.isPassword || node.isEditable
    override fun attributes(index: Int, depth: Int): JsonObject {
        val bounds = Rect().also(node::getBoundsInScreen)
        fun text(value: CharSequence?): String? = value?.toString()?.also {
            require(it.length <= 4096) { "节点文字过长，未保存" }
        }
        val id = node.viewIdResourceName
        return buildJsonObject {
            put("id", id?.let(::JsonPrimitive) ?: JsonNull)
            put("vid", id?.substringAfterLast('/')?.let(::JsonPrimitive) ?: JsonNull)
            put("name", node.className?.toString()?.let(::JsonPrimitive) ?: JsonNull)
            put("text", text(node.text)?.let(::JsonPrimitive) ?: JsonNull)
            put("desc", text(node.contentDescription)?.let(::JsonPrimitive) ?: JsonNull)
            put("clickable", node.isClickable); put("longClickable", node.isLongClickable)
            put("focusable", node.isFocusable); put("checkable", node.isCheckable); put("checked", node.isChecked)
            put("editable", node.isEditable); put("enabled", node.isEnabled); put("visibleToUser", node.isVisibleToUser)
            put("left", bounds.left); put("top", bounds.top); put("right", bounds.right); put("bottom", bounds.bottom)
            put("width", bounds.width()); put("height", bounds.height())
        }
    }
    override fun child(index: Int): AiCaptureNode? = node.getChild(index)?.let(::AndroidAiCaptureNode)
    @Suppress("DEPRECATION")
    override fun release() { node.recycle() }
}
