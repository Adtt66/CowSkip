package com.sheepskip.app.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.ui.LsAlertDialog
import com.sheepskip.app.ui.GreenPill
import com.sheepskip.app.ui.theme.ls

/**
 * 顶部分段标签。
 *
 * 排版参照 GKD priv 模块的「特权服务」页：标签横排，选中项用主色加粗，下方一条下划线。
 */
@Composable
fun SegmentedTabs(tabs: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    val c = ls
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        tabs.forEachIndexed { i, t ->
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable { onSelect(i) },
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    t,
                    modifier = Modifier.padding(vertical = 10.dp),
                    fontSize = 15.sp,
                    fontWeight = if (i == selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (i == selected) c.accent else c.textSecondary
                )
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                        .background(if (i == selected) c.accent else Color.Transparent)
                )
            }
        }
    }
}

/** 主色通栏胶囊按钮（参照瞬启的「启动」按钮）。 */
@Composable
fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val c = ls
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .height(46.dp)
            .clickable(enabled = enabled) { onClick() },
        shape = RoundedCornerShape(50),
        color = if (enabled) c.accent else c.accent.copy(alpha = 0.4f)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(text, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Color.White)
        }
    }
}

/** 描边胶囊按钮（次级操作）。 */
@Composable
fun OutlinedPill(
    text: String,
    onClick: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val c = ls
    Surface(
        modifier = modifier
            .height(42.dp)
            .clickable { onClick() },
        shape = RoundedCornerShape(50),
        color = Color.Transparent,
        border = androidx.compose.foundation.BorderStroke(1.dp, c.cardBorder)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(text, fontSize = 14.sp, color = c.textPrimary)
        }
    }
}

/** 一行「标题 —— 右侧值」。右侧可带点击动作（比如「使用教程 ↗」）。 */
@Composable
fun KeyValueRow(key: String, value: String, onClick: (() -> Unit)? = null) {
    val c = ls
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(key, fontSize = 14.sp, color = c.textPrimary, modifier = Modifier.weight(1f))
        Text(value, fontSize = 13.sp, color = c.textSecondary)
    }
}

/**
 * 单行命令框：显示一条命令，点一下复制。
 *
 * **命令必须是一整行** —— 复制出来不能带换行，粘到终端里才能直接跑。
 * 显示上不换行（超长时横向滑动看全文），避免看着像好几行、误以为能分段粘。
 */
@Composable
fun CommandLine(cmd: String, onCopy: () -> Unit, modifier: Modifier = Modifier) {
    val c = ls
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clickable { onCopy() },
        shape = RoundedCornerShape(10.dp),
        color = c.background
    ) {
        Row(
            Modifier
                .horizontalScroll(rememberScrollState())
                .padding(9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                cmd,
                fontSize = 10.sp,
                lineHeight = 15.sp,
                fontFamily = FontFamily.Monospace,
                color = c.textPrimary,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

/**
 * 添加自定义命令。
 *
 * 设计文档要求「每条需显式确认」：保存前弹一次风险确认，
 * 写清楚这条命令会以特权身份执行。
 */
@Composable
fun AddCommandDialog(
    onDismiss: () -> Unit,
    onConfirm: (title: String, command: String, timeoutSec: Long) -> Unit
) {
    val c = ls
    var title by remember { mutableStateOf("") }
    var command by remember { mutableStateOf("") }
    var timeout by remember { mutableStateOf("20") }
    var confirm by remember { mutableStateOf(false) }

    if (!confirm) {
        LsAlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("添加自定义命令", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    OutlinedTextField(
                        shape = RoundedCornerShape(14.dp),
                        /*
                         * 描边用品牌绿（2026-11-21 用户要求「描边是发光的，而不是灰色」）：
                         * 未聚焦时淡绿，聚焦时实绿；底色仍是卡片白。
                         */
                        colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = ls.accent,
                            unfocusedBorderColor = ls.accent.copy(alpha = 0.35f),
                            focusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                            unfocusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                            cursorColor = ls.accent
                        ),
                        value = title,
                        onValueChange = { title = it },
                        label = { Text("名称") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        shape = RoundedCornerShape(14.dp),
                        /*
                         * 描边用品牌绿（2026-11-21 用户要求「描边是发光的，而不是灰色」）：
                         * 未聚焦时淡绿，聚焦时实绿；底色仍是卡片白。
                         */
                        colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = ls.accent,
                            unfocusedBorderColor = ls.accent.copy(alpha = 0.35f),
                            focusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                            unfocusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                            cursorColor = ls.accent
                        ),
                        value = command,
                        onValueChange = { command = it },
                        label = { Text("命令") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        shape = RoundedCornerShape(14.dp),
                        /*
                         * 描边用品牌绿（2026-11-21 用户要求「描边是发光的，而不是灰色」）：
                         * 未聚焦时淡绿，聚焦时实绿；底色仍是卡片白。
                         */
                        colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = ls.accent,
                            unfocusedBorderColor = ls.accent.copy(alpha = 0.35f),
                            focusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                            unfocusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                            cursorColor = ls.accent
                        ),
                        value = timeout,
                        onValueChange = { timeout = it.filter { ch -> ch.isDigit() } },
                        label = { Text("超时（秒）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = {
                    if (command.isNotBlank()) confirm = true
                }) { Text("下一步") }
            },
            dismissButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = onDismiss) { Text("取消") }
            }
        )
    } else {
        LsAlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("确认添加", color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "这条命令会以特权身份执行：\n\n${command.trim()}\n\n" +
                        "请确认它是你自己写的，且不会删除数据或改动其它应用。",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = c.textSecondary
                )
            },
            confirmButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = {
                    onConfirm(title.trim(), command.trim(), timeout.toLongOrNull() ?: 20L)
                }) { Text("确认添加") }
            },
            dismissButton = {
                TextButton(modifier = Modifier.fillMaxWidth().height(48.dp), onClick = { confirm = false }) { Text("返回") }
            }
        )
    }
}
