package com.sheepskip.app.ui.pages

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sheepskip.app.SkipService
import com.sheepskip.app.ai.*
import com.sheepskip.app.data.Store
import com.sheepskip.app.ui.*
import com.sheepskip.app.ui.theme.LsSpace
import com.sheepskip.app.ui.theme.ls
import java.io.File
import kotlinx.coroutines.*

/** Ordinary-user entry. The technical workbench remains a separate optional section. */
@Composable
internal fun DirectMarkCard(store: Store, onImported: () -> Unit) {
    val context = LocalContext.current
    val palette = ls
    val serviceRunning by com.sheepskip.app.data.AppState.serviceRunning.collectAsState()
    val service = if (serviceRunning) SkipService.instance else null
    val state by (service?.directMarkState ?: remember { kotlinx.coroutines.flow.MutableStateFlow(DirectMarkState()) }).collectAsState()
    val files = remember { AiAssistantStore(File(context.noBackupFilesDir, "ai-assistant")) }
    var apps by remember { mutableStateOf(emptyList<Pair<String, String>>()) }
    var drafts by remember { mutableStateOf(emptyList<AiRecording>()) }
    var appId by remember { mutableStateOf("") }
    var appName by remember { mutableStateOf("") }
    var goal by remember { mutableStateOf("") }
    var scene by remember { mutableStateOf(AiRecordingScene.Splash) }
    var picker by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) {
            context.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .map { it.activityInfo.packageName to it.loadLabel(context.packageManager).toString() }
                .distinctBy { it.first }.filter { it.first != context.packageName }.sortedBy { it.second }
        }
        runCatching { withContext(Dispatchers.IO) { files.markedDrafts() } }
            .onSuccess { drafts = it }.onFailure { message = "录制草稿读取失败，请重试" }
    }
    SectionHeader("直接标记按钮")
    Spacer(Modifier.height(LsSpace.groupAfter))
    LSCard {
        SettingRow("目标应用（可选）", appName.ifBlank { "点球时自动识别当前应用" }, onClick = { if (!state.active) picker = true })
        OutlinedTextField(goal, { goal = it.take(2000) }, label = { Text("想处理什么（可选）") },
            enabled = !state.active, modifier = Modifier.fillMaxWidth(), maxLines = 3,
            shape = RoundedCornerShape(14.dp), colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = palette.accent, unfocusedBorderColor = palette.accent.copy(alpha = 0.35f)))
        Spacer(Modifier.height(LsSpace.groupAfter))
        MarkSceneChoices(scene, !state.active) { scene = it }
        Text("创建后会显示小悬浮球。进入目标页面，点球冻结画面后标记按钮，确认即保存草稿并进入编辑页。临时图片仅在内存显示，不保存、不上传；球可拖动，长按停止，两分钟内有效。",
            fontSize = 12.sp, color = palette.textSecondary)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(LsSpace.groupAfter)) {
            Button(enabled = service != null && !state.active, shape = CircleShape,
                colors = ButtonDefaults.buttonColors(containerColor = palette.actionPillBg, contentColor = palette.accentText),
                onClick = {
                    message = ""
                    runCatching { service?.startDirectMark(appId, goal, scene, palette) }
                        .onFailure { message = it.message ?: "无法创建，请检查无障碍服务" }
                }) { Text("创建规则") }
            OutlinedButton(enabled = state.active, shape = CircleShape, onClick = { service?.stopDirectMark() }) { Text("停止录制") }
        }
        Text(message.ifBlank { state.message }, fontSize = 13.sp, color = palette.textPrimary)
    }
    if (drafts.any { it.variants.isNotEmpty() }) {
        Spacer(Modifier.height(LsSpace.groupBefore))
        SectionHeader("已保存的录制")
        Spacer(Modifier.height(LsSpace.groupAfter))
        LSCard {
            drafts.forEach { recording -> recording.variants.filter {
                it.samples.size == 1 && it.samples.single().steps.size == 1 && it.id != "legacy-variant"
            }.forEach { variant ->
                SettingRow(variant.name, apps.firstOrNull { it.first == recording.appId }?.second ?: recording.appId,
                    onClick = { DirectMarkNavigation.destination.value = recording.appId to variant.id })
            } }
        }
    }
    if (picker) LsAlertDialog(onDismissRequest = { picker = false },
        title = { Text("选择目标应用", fontSize = 18.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, color = palette.textPrimary) },
        confirmButton = { Text("自动识别") }, onConfirm = { appId = ""; appName = ""; picker = false }, text = {
            Column {
                OutlinedTextField(search, { search = it }, label = { Text("搜索应用") }, modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp), colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = palette.accent, unfocusedBorderColor = palette.accent.copy(alpha = 0.35f)))
                LazyColumn(Modifier.heightIn(max = 280.dp)) {
                    items(apps.filter { it.first.contains(search, true) || it.second.contains(search, true) }, key = { it.first }) { (pkg, label) ->
                        SettingRow(label, pkg, onClick = { appId = pkg; appName = label; picker = false })
                    }
                }
            }
        })
}

@Composable
private fun MarkSceneChoices(scene: AiRecordingScene, enabled: Boolean, onScene: (AiRecordingScene) -> Unit) {
    val palette = ls
    FlowRow(horizontalArrangement = Arrangement.spacedBy(LsSpace.groupAfter)) {
        listOf(AiRecordingScene.Splash to "开屏广告", AiRecordingScene.Feed to "信息流", AiRecordingScene.Popup to "弹窗").forEach { (kind, title) ->
            OutlinedButton(onClick = { onScene(kind) }, enabled = enabled, shape = CircleShape,
                colors = ButtonDefaults.outlinedButtonColors(containerColor = if (scene == kind) palette.actionPillBg else palette.choicePillBg,
                    contentColor = if (scene == kind) palette.accentText else palette.choicePillText)) { Text(title) }
        }
    }
}

/** Stored evidence is the source of truth, including after Activity or process recreation. */
@Composable
internal fun DirectMarkEditorPage(store: Store, appId: String, draftId: String, isCurrent: Boolean,
    onImported: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val palette = ls
    val scope = rememberCoroutineScope()
    val io = remember { Dispatchers.IO.limitedParallelism(1) }
    val files = remember { AiAssistantStore(File(context.noBackupFilesDir, "ai-assistant")).recordings() }
    var variant by remember(appId, draftId) { mutableStateOf<AiRecordingVariant?>(null) }
    var name by remember(appId, draftId) { mutableStateOf("") }
    var goal by remember(appId, draftId) { mutableStateOf("") }
    var scene by remember(appId, draftId) { mutableStateOf(AiRecordingScene.Splash) }
    var enabled by remember(appId, draftId) { mutableStateOf(false) }
    var pending by remember(appId, draftId) { mutableIntStateOf(0) }
    var enabling by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("正在读取录制草稿…") }
    LaunchedEffect(appId, draftId) {
        try {
            val loaded = withContext(io) { files.load(appId).variants.single { it.id == draftId } }
            variant = loaded; name = loaded.name; goal = loaded.goal; scene = loaded.scene
            enabled = withContext(io) { markedDraftEnabled(store.nativeRulesText(), appId, draftId) }
            message = if (enabled) "已加入本地规则" else "草稿已自动保存，尚未启用"
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { message = "草稿读取失败：${e.message.orEmpty().take(80)}" }
    }
    fun persist(newName: String = name, newGoal: String = goal, newScene: AiRecordingScene = scene) {
        name = newName; goal = newGoal; scene = newScene; saved = false; pending++
        // Serialize edits and finish each atomic write even when the user leaves this page.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val loaded = withContext(NonCancellable + io) { files.updateMarkedDraft(appId, draftId, newName, newGoal, newScene) }
                variant = loaded.variants.single { it.id == draftId }
                saved = pending == 1
                message = if (pending == 1) "修改已自动保存" else "正在自动保存…"
            } catch (e: Exception) { message = "自动保存失败，请重试：${e.message.orEmpty().take(80)}"; saved = false }
            finally { pending-- }
        }
    }
    BackHandler(enabled = isCurrent && !enabling) { onBack() }
    Column(Modifier.fillMaxSize().background(palette.background)) {
        SubpageHeader("录制规则", onBack = onBack, backEnabled = !enabling)
        LazyColumn(Modifier.fillMaxWidth().weight(1f).navigationBarsPadding().imePadding(),
            contentPadding = PaddingValues(start = LsSpace.page, end = LsSpace.page, bottom = LsSpace.card)) {
            item {
                SubpageIntro("录制内容已保存到本机，修改实时保存。确认内容后可单独启用。")
                LSCard {
                    SettingRow("应用", appId)
                    variant?.samples?.singleOrNull()?.steps?.singleOrNull()?.let { step ->
                        val target = step.snapshot.nodes.single { it.id in step.selectedIds }
                        SettingRow("步骤一", "点击“${directMarkLabel(target)}”")
                        SettingRow("应用页面", step.snapshot.activityId ?: "未提供页面标识")
                    }
                    Text(message, fontSize = 13.sp, color = palette.textSecondary)
                }
                Spacer(Modifier.height(LsSpace.groupBefore))
                SectionHeader("规则内容")
                Spacer(Modifier.height(LsSpace.groupAfter))
                LSCard {
                    OutlinedTextField(name, { persist(newName = it.take(100)) }, label = { Text("规则名称") },
                        enabled = variant != null && !enabled && !enabling, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp), colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = palette.accent, unfocusedBorderColor = palette.accent.copy(alpha = 0.35f)))
                    Spacer(Modifier.height(LsSpace.groupAfter))
                    OutlinedTextField(goal, { persist(newGoal = it.take(2000)) }, label = { Text("处理说明（可选）") },
                        enabled = variant != null && !enabled && !enabling, maxLines = 3, modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp), colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = palette.accent, unfocusedBorderColor = palette.accent.copy(alpha = 0.35f)))
                    MarkSceneChoices(scene, variant != null && !enabled && !enabling) { persist(newScene = it) }
                    if (!saved && pending == 0) OutlinedButton(onClick = { persist() }, shape = CircleShape) { Text("重试保存") }
                }
                Spacer(Modifier.height(LsSpace.groupBefore))
                LSCard {
                    Text(if (enabled) "规则已加入本地规则。应用或广告类别的原有暂停仍会生效。" else
                        "启用后仅按已标记按钮的特征执行单次点击。应用或广告类别的原有暂停保持不变。",
                        fontSize = 12.sp, color = palette.textSecondary)
                    Button(enabled = variant?.samples?.singleOrNull()?.candidate?.isNotBlank() == true && !enabled &&
                        saved && pending == 0 && !enabling, shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(containerColor = palette.actionPillBg, contentColor = palette.accentText),
                        onClick = {
                            enabling = true
                            scope.launch {
                                try {
                                    withContext(NonCancellable + io) { store.enableMarkedDraft(appId, draftId) }
                                    enabled = true; message = "已加入本地规则"; onImported()
                                } catch (e: Exception) { message = "启用失败：${e.message.orEmpty().take(80)}" }
                                finally { enabling = false }
                            }
                        }) { Text(if (enabled) "已加入本地规则" else "启用这条规则") }
                    if (variant?.samples?.singleOrNull()?.candidate?.isBlank() == true)
                        Text("按钮缺少唯一、稳定的特征，标记已保留，暂不能启用。", fontSize = 12.sp, color = palette.textSecondary)
                }
            }
        }
    }
}
