package com.sheepskip.app.ui.pages

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.data.Settings
import com.sheepskip.app.engine.GlobalSplashPolicy
import com.sheepskip.app.ui.LSCard
import com.sheepskip.app.ui.LSHorizontalDivider
import com.sheepskip.app.ui.SectionHeader
import com.sheepskip.app.ui.SubpageHeader
import com.sheepskip.app.ui.SubpageIntro
import com.sheepskip.app.ui.theme.LsSpace
import com.sheepskip.app.ui.theme.ls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SplashLabelsPage(settings: Settings, isCurrent: Boolean, onBack: () -> Unit) {
    val c = ls
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val saved = remember(settings, settings.revision.intValue) { settings.customSplashLabels().sorted() }
    var input by rememberSaveable { mutableStateOf("") }
    var inputError by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var saveFailed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val limit = GlobalSplashPolicy.MAX_CUSTOM_LABELS

    BackHandler(enabled = isCurrent) { if (!saving) onBack() }

    fun saveChange(updated: List<String>, adding: Boolean) {
        if (saving) return
        saving = true
        feedback = null
        inputError = null
        scope.launch {
            val success = withContext(Dispatchers.IO) { settings.setCustomSplashLabels(updated) }
            saving = false
            saveFailed = !success
            if (success && adding) {
                input = ""
                focus.clearFocus()
            }
            feedback = when {
                !success -> "未能保存到本机，请重试。"
                adding -> "已添加并保存到本机。"
                else -> "已删除。"
            }
        }
    }

    fun add() {
        if (saving) return
        val normalized = GlobalSplashPolicy.normalizeCustomLabel(input)
        inputError = when {
            input.isBlank() -> "请输入按钮关键词。"
            input.trim().length > GlobalSplashPolicy.MAX_CUSTOM_LABEL_LENGTH ->
                "文案不能超过 ${GlobalSplashPolicy.MAX_CUSTOM_LABEL_LENGTH} 个字符。"
            normalized == null -> "请使用单行文案，不含换行或控制字符。"
            normalized in saved -> "这个关键词已添加。"
            saved.size >= limit -> "最多添加 $limit 条自定义关键词。"
            else -> null
        }
        if (normalized != null && inputError == null) saveChange(saved + normalized, adding = true)
    }

    Column(Modifier.fillMaxSize().background(c.background)) {
        SubpageHeader("开屏跳过文案", onBack = onBack, backEnabled = !saving)
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f).navigationBarsPadding().imePadding(),
            contentPadding = PaddingValues(start = LsSpace.page, end = LsSpace.page, bottom = LsSpace.card)
        ) {
            item {
                SubpageIntro("自动识别常见开屏广告，也可添加广告按钮的实际文案。")
                if (!settings.fallbackEnabled) {
                    LSCard {
                        Text("全局开屏广告当前已关闭，开启后这些文案才会生效。",
                            fontSize = 13.sp, lineHeight = 20.sp, color = c.textSecondary)
                    }
                    Spacer(Modifier.height(LsSpace.groupBefore))
                } else {
                    Spacer(Modifier.height(6.dp))
                }
                SectionHeader("内置文案", hint = "只读")
                Spacer(Modifier.height(LsSpace.groupAfter))
                LSCard {
                    Text("跳过、skip、广告", fontSize = 14.sp, lineHeight = 22.sp, color = c.textPrimary)
                    Spacer(Modifier.height(LsSpace.groupAfter))
                    Text("结合页面特征识别，并非出现关键词就点击。",
                        fontSize = 12.sp, lineHeight = 18.sp, color = c.textSecondary)
                }
            }
            item {
                Spacer(Modifier.height(LsSpace.groupBefore))
                SectionHeader("自定义关键词", trailing = {
                    Text("${saved.size} / $limit 条", fontSize = 12.sp, color = c.textSecondary)
                })
                Spacer(Modifier.height(LsSpace.groupAfter))
                LSCard {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(LsSpace.groupAfter)) {
                        OutlinedTextField(
                            value = input,
                            onValueChange = { input = it; inputError = null; feedback = null },
                            label = { Text("按钮关键词") },
                            singleLine = true,
                            enabled = !saving,
                            isError = inputError != null,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { add() }),
                            shape = RoundedCornerShape(14.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = c.accent,
                                unfocusedBorderColor = c.accent.copy(alpha = 0.35f),
                                cursorColor = c.accent
                            ),
                            modifier = Modifier.weight(1f)
                        )
                        FilledTonalButton(
                            onClick = { add() }, enabled = !saving && input.isNotBlank(),
                            shape = CircleShape,
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = c.actionPillBg, contentColor = c.accentText
                            ),
                            contentPadding = PaddingValues(horizontal = LsSpace.page)
                        ) {
                            Text("添加", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }
                    }
                    Spacer(Modifier.height(LsSpace.groupAfter))
                    Text(
                        inputError ?: feedback ?: "例如「关闭」「立即进入」等关键词，支持文案模糊适配，按钮文字包含关键词即可匹配。添加后自动保存到本机。",
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        fontSize = 12.sp, lineHeight = 18.sp,
                        color = if (inputError != null || (feedback != null && saveFailed)) MaterialTheme.colorScheme.error
                            else c.textSecondary
                    )
                    Spacer(Modifier.height(LsSpace.groupAfter))
                    if (saved.isEmpty()) {
                        LSHorizontalDivider()
                        Text("暂无自定义关键词", modifier = Modifier.padding(top = LsSpace.groupAfter),
                            fontSize = 13.sp, lineHeight = 20.sp, color = c.textSecondary)
                    }
                    saved.forEach { label ->
                        LSHorizontalDivider()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(label, Modifier.weight(1f), fontSize = 14.sp, lineHeight = 22.sp, color = c.textPrimary)
                            IconButton(enabled = !saving, onClick = { saveChange(saved - label, adding = false) }) {
                                Icon(Icons.Outlined.Delete, contentDescription = "删除「$label」",
                                    tint = c.textSecondary, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}
