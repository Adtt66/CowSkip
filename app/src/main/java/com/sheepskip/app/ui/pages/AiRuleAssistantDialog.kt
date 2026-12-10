package com.sheepskip.app.ui.pages

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.BackHandler
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.sheepskip.app.ui.LsAlertDialog
import com.sheepskip.app.ui.SectionHeader
import com.sheepskip.app.ui.SubpageHeader
import com.sheepskip.app.ui.SubpageIntro
import com.sheepskip.app.ui.theme.LsSpace
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.sheepskip.app.ai.*
import com.sheepskip.app.ui.LSCard
import com.sheepskip.app.ui.theme.ls
import java.io.File
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** Standard secondary page; secrets and network resources belong to this page session. */
@Composable
fun AiRuleAssistantPage(store: com.sheepskip.app.data.Store, isCurrent: Boolean, onImported: () -> Unit, onBack: () -> Unit) {
    val destination by DirectMarkNavigation.destination.collectAsState()
    androidx.compose.animation.AnimatedContent(targetState = destination,
        transitionSpec = {
            if (targetState != null) {
                (androidx.compose.animation.slideInHorizontally { it } + androidx.compose.animation.fadeIn()) togetherWith
                    (androidx.compose.animation.slideOutHorizontally { -it / 10 } + androidx.compose.animation.fadeOut())
            } else {
                (androidx.compose.animation.slideInHorizontally { -it / 10 } + androidx.compose.animation.fadeIn()) togetherWith
                    (androidx.compose.animation.slideOutHorizontally { it } + androidx.compose.animation.fadeOut())
            }
        }) { target ->
        if (target != null) DirectMarkEditorPage(store, target.first, target.second, isCurrent, onImported,
            onBack = { DirectMarkNavigation.destination.value = null })
        else AiRuleAssistantContent(store, isCurrent, onImported, onBack)
    }
}

@Composable
private fun AiRuleAssistantContent(store: com.sheepskip.app.data.Store, isCurrent: Boolean, onImported: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val storage = remember { AiAssistantStore(File(context.noBackupFilesDir, "ai-assistant")) }
    var provider by remember { mutableStateOf(AiProviderSettings()) }
    var key by remember { mutableStateOf("") }
    var goal by remember { mutableStateOf("") }
    var snapshot by remember { mutableStateOf<AiSnapshot?>(null) }
    var selected by remember { mutableStateOf(emptySet<Int>()) }
    var candidate by remember { mutableStateOf("") }
    var evidence by remember { mutableStateOf(emptyList<AiRuleEvidence>()) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var work by remember { mutableStateOf<Job?>(null) }
    var session by remember { mutableStateOf<AiSession?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var showInput by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf<AiRuleReview?>(null) }
    var confirming by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    val service = com.sheepskip.app.SkipService.instance
    val captureStatus by (service?.aiCaptureStatus ?: remember { kotlinx.coroutines.flow.MutableStateFlow("请先开启无障碍服务") }).collectAsState()

    fun cancel() {
        revision++
        review = null; confirming = false
        work?.cancel(); work = null
        session?.close(); session = null
        busy = false
    }
    fun changed() { cancel(); evidence = emptyList(); message = "" }
    fun close() { cancel(); service?.cancelAiSnapshot(); key = ""; onBack() }
    BackHandler(enabled = isCurrent && !confirming) { close() }
    fun failure(e: Exception) { message = "操作未完成（${e.javaClass.simpleName}），请检查配置或输入" }

    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) { cancel(); key = "" }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); work?.cancel(); session?.close(); service?.cancelAiSnapshot() }
    }
    LaunchedEffect(Unit) {
        try { provider = withContext(Dispatchers.IO) { storage.loadProvider() } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { failure(e) }
        finally { loading = false }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            changed(); key = ""
            val current = revision
            busy = true
            work = scope.launch {
                try {
                    val imported = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use { stream ->
                            val out = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            while (true) {
                                ensureActive()
                                val n = stream.read(buffer)
                                if (n < 0) break
                                require(out.size() + n <= 2 * 1024 * 1024)
                                out.write(buffer, 0, n)
                            }
                            AiSnapshot.parse(out.toString("UTF-8"))
                        } ?: error("无法读取文件")
                    }
                    if (revision == current) {
                        snapshot = imported; selected = emptySet(); candidate = ""; showInput = false
                        message = "已导入 ${imported.nodes.size} 个节点，请选择目标"
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (revision == current) failure(e) }
                finally { if (revision == current) busy = false }
            }
        }
    }
    fun runOperation(block: suspend () -> Unit) {
        cancel()
        val current = revision
        busy = true
        work = scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (revision == current) failure(e) }
            finally {
                if (revision == current) { busy = false; session?.close(); session = null }
            }
        }
    }

    Column(Modifier.fillMaxSize().background(ls.background)) {
        SubpageHeader("AI 规则助手", onBack = ::close)
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f).navigationBarsPadding().imePadding(),
            contentPadding = PaddingValues(start = LsSpace.page, end = LsSpace.page, bottom = LsSpace.card)
        ) {
                    item {
                        SubpageIntro("创建规则后到目标页面点悬浮球，标记确认即自动保存。")
                        DirectMarkCard(store, onImported)
                        Spacer(Modifier.height(LsSpace.groupBefore))
                        LSCard {
                            com.sheepskip.app.ui.SettingRow("高级规则工作台", "服务商、节点导入和候选编辑", onClick = { advanced = !advanced })
                        }
                    }
                    if (advanced) {
                    item {
                        SectionHeader("服务商配置")
                        Spacer(Modifier.height(LsSpace.groupAfter))
                        LSCard {
                            OutlinedTextField(provider.endpoint, { cancel(); provider = provider.copy(endpoint = it) },
                                label = { Text("完整 API 端点（HTTPS）") }, singleLine = true, enabled = !loading,
                                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = ls.accent, unfocusedBorderColor = ls.accent.copy(alpha = 0.35f), cursorColor = ls.accent))
                            Spacer(Modifier.height(LsSpace.groupAfter))
                            OutlinedTextField(provider.model, { cancel(); provider = provider.copy(model = it) },
                                label = { Text("模型名称") }, singleLine = true, enabled = !loading,
                                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = ls.accent, unfocusedBorderColor = ls.accent.copy(alpha = 0.35f), cursorColor = ls.accent))
                            Spacer(Modifier.height(LsSpace.groupAfter))
                            AiTextProtocol.entries.forEach { protocol ->
                                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(provider.protocol == protocol, enabled = !loading,
                                    role = Role.RadioButton, onClick = { cancel(); provider = provider.copy(protocol = protocol) }),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    RadioButton(provider.protocol == protocol, enabled = !loading, onClick = null)
                                    Text(protocol.name, Modifier.padding(start = LsSpace.groupAfter), color = ls.textPrimary)
                                }
                            }
                            OutlinedTextField(key, { cancel(); key = it }, label = { Text("会话 API Key") },
                                visualTransformation = PasswordVisualTransformation(), singleLine = true,
                                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = ls.accent, unfocusedBorderColor = ls.accent.copy(alpha = 0.35f), cursorColor = ls.accent))
                            Spacer(Modifier.height(LsSpace.groupAfter))
                            Text("密钥只用于当前会话，返回或离开应用时清空。仅保存端点、模型和协议。",
                                fontSize = 12.sp, lineHeight = 18.sp, color = ls.textSecondary)
                            AiActionButton(enabled = !busy && !loading, onClick = {
                                val captured = provider
                                runOperation { withContext(Dispatchers.IO) { storage.saveProvider(captured) }; message = "配置已保存（不含密钥）" }
                            }) { Text("保存配置") }
                        }
                    }
                    item {
                        Spacer(Modifier.height(LsSpace.groupBefore))
                        SectionHeader("节点快照")
                        Spacer(Modifier.height(LsSpace.groupAfter))
                        LSCard {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(LsSpace.groupAfter)) {
                            AiActionButton(enabled = !busy && service != null, onClick = {
                                changed(); key = ""
                                try { service?.scheduleAiSnapshot() } catch (e: Exception) { failure(e) }
                            }) { Text("5秒后采集") }
                            AiActionButton(onClick = { service?.cancelAiSnapshot() }) { Text("取消采集") }
                            AiActionButton(enabled = !busy, onClick = {
                                runOperation {
                                    val captured = withContext(Dispatchers.IO) { storage.loadSnapshot() }
                                    if (captured == null) message = "尚无采集快照"
                                    else { snapshot = captured; selected = emptySet(); candidate = ""; evidence = emptyList(); key = ""; showInput = false; message = "已读取采集快照" }
                                }
                            }) { Text("读取采集") }
                        }
                        Text(captureStatus, fontSize = 13.sp, color = ls.textPrimary)
                        Spacer(Modifier.height(LsSpace.groupAfter))
                        Text("点击后切换到目标应用，5秒后只采集一次；采集仅保存在本机。支付、金融、白名单、密码与可编辑页面不保存。",
                            fontSize = 12.sp, lineHeight = 18.sp, color = ls.textSecondary)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(LsSpace.groupAfter)) {
                            AiActionButton(enabled = !busy, onClick = { importer.launch(arrayOf("application/json", "text/*")) }) { Text("导入快照 JSON") }
                            AiActionButton(enabled = !busy, onClick = {
                                runOperation {
                                    val draft = withContext(Dispatchers.IO) { storage.loadDraft() }
                                    if (draft == null) message = "还没有草稿"
                                    else { key = ""; snapshot = draft.snapshot; selected = draft.selectedIds; candidate = draft.candidate; evidence = emptyList(); message = "草稿已载入，请重新检查" }
                                }
                            }) { Text("读取草稿") }
                        }
                        snapshot?.let { Text("${it.appId} · ${it.nodes.size} 节点 · 已选 ${selected.size}") }
                        Text("仅点击生成时发送目标描述和预览中的节点数据，不发送截图。",
                            fontSize = 12.sp, lineHeight = 18.sp, color = ls.textSecondary)
                        }
                        if (snapshot != null) {
                            Spacer(Modifier.height(LsSpace.groupBefore))
                            SectionHeader("目标节点", hint = "已选 ${selected.size}")
                            Spacer(Modifier.height(LsSpace.groupAfter))
                        }
                    }
                    items(snapshot?.nodes.orEmpty(), key = { it.id }) { node ->
                        LSCard {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(node.id in selected, enabled = !busy, onCheckedChange = {
                                changed(); selected = if (it) selected + node.id else selected - node.id
                            })
                            Text("#${node.id} ${node.attr["name"]?.jsonPrimitive?.contentOrNull.orEmpty()}\n" +
                                (node.attr["text"]?.jsonPrimitive?.contentOrNull ?: node.attr["desc"]?.jsonPrimitive?.contentOrNull ?: node.attr["id"]?.jsonPrimitive?.contentOrNull).orEmpty().take(120),
                                Modifier.weight(1f), fontSize = 13.sp, lineHeight = 20.sp, color = ls.textPrimary)
                        }
                        }
                        Spacer(Modifier.height(LsSpace.groupAfter))
                    }
                    item {
                        Spacer(Modifier.height(LsSpace.groupBefore))
                        SectionHeader("生成目标")
                        Spacer(Modifier.height(LsSpace.groupAfter))
                        LSCard {
                        OutlinedTextField(goal, { changed(); goal = it }, label = { Text("希望跳过什么") },
                            modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = ls.accent, unfocusedBorderColor = ls.accent.copy(alpha = 0.35f), cursorColor = ls.accent), maxLines = 4)
                        AiActionButton(enabled = snapshot != null && selected.isNotEmpty(), onClick = { showInput = !showInput }) { Text("预览实际发送的节点数据") }
                        if (showInput) snapshot?.let { Text(aiInputText(it, selected)) }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(LsSpace.groupAfter)) {
                            Button(shape = CircleShape, colors = ButtonDefaults.buttonColors(
                                containerColor = ls.actionPillBg, contentColor = ls.accentText),
                                enabled = !busy && !loading && snapshot != null && selected.isNotEmpty() && goal.isNotBlank(), onClick = {
                                val frozen = snapshot ?: return@Button
                                val ids = selected.toSet()
                                val request = try { buildAiRuleRequest(provider, key, goal, frozen, ids) }
                                    catch (e: Exception) { failure(e); return@Button }
                                evidence = emptyList(); candidate = ""
                                runOperation {
                                    val currentSession = AiSession(CoroutineScope(currentCoroutineContext()))
                                    session = currentSession
                                    val reply = currentSession.queue.submit(request).await()
                                    check(!reply.truncated && !reply.interrupted && reply.content.isNotBlank())
                                    val baseline = withContext(Dispatchers.IO) { store.nativeRulesText() }
                                    val checked = withContext(Dispatchers.Default) { AiRuleReview.prepare(frozen, ids, reply.content, baseline) }
                                    candidate = reply.content; evidence = checked.evidence; review = checked; message = "候选已生成，原树证据如下"
                                }
                            }) { Text(if (busy) "处理中…" else "发送节点并生成") }
                            AiActionButton(enabled = busy, onClick = { cancel(); message = "已取消" }) { Text("取消") }
                        }
                        }
                    }
                    item {
                        Spacer(Modifier.height(LsSpace.groupBefore))
                        SectionHeader("候选审阅")
                        Spacer(Modifier.height(LsSpace.groupAfter))
                        LSCard {
                        OutlinedTextField(candidate, { changed(); candidate = it; evidence = emptyList() },
                            label = { Text("候选 JSON（可修改）") }, modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp), colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = ls.accent, unfocusedBorderColor = ls.accent.copy(alpha = 0.35f), cursorColor = ls.accent), minLines = 5, maxLines = 14)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(LsSpace.groupAfter)) {
                            AiActionButton(enabled = !busy && candidate.isNotBlank() && snapshot != null, onClick = {
                                val frozen = snapshot ?: return@AiActionButton
                                val ids = selected.toSet(); val text = candidate
                                runOperation {
                                    val baseline = withContext(Dispatchers.IO) { store.nativeRulesText() }
                                    val checked = withContext(Dispatchers.Default) { AiRuleReview.prepare(frozen, ids, text, baseline) }
                                    evidence = checked.evidence; review = checked
                                    message = "检查完成，仅验证选择器，不模拟动作与时序"
                                }
                            }) { Text("原树检查") }
                            AiActionButton(enabled = !busy && candidate.isNotBlank() && snapshot != null, onClick = {
                                val frozen = snapshot ?: return@AiActionButton
                                val ids = selected.toSet(); val text = candidate
                                runOperation { withContext(Dispatchers.IO) { storage.saveDraft(frozen, ids, text) }; message = "已保存独立草稿，尚未启用" }
                            }) { Text("保存草稿") }
                        }
                        evidence.forEach { row -> Text("组 ${row.group} / 规则 ${row.rule}：目标 ${row.target ?: "未命中"} · 选区 ${row.selected} · 缺树 ${row.incomplete}") }
                        if (message.isNotEmpty()) Text(message)
                        Spacer(Modifier.height(LsSpace.groupAfter))
                        Button(shape = CircleShape, colors = ButtonDefaults.buttonColors(
                            containerColor = ls.actionPillBg, contentColor = ls.accentText),
                            enabled = !busy && review?.canImport == true, onClick = { confirming = true }) { Text("审阅并确认启用") }
                        Spacer(Modifier.height(LsSpace.groupAfter))
                        Text("仅新增组设为启用；已有应用、类别与分组暂停保持原值，可能仍阻止运行。每条规则须在完整原树命中所选目标。",
                            fontSize = 12.sp, lineHeight = 18.sp, color = ls.textSecondary)
                        }
                    }
                    }
        }
    }
    if (confirming) {
        LsAlertDialog(onDismissRequest = { confirming = false },
            title = { Text("确认加入本地规则？", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = ls.textPrimary) },
            text = { Text("应用：${review?.appId}\n${review?.evidence?.size ?: 0} 条规则已通过原树选区检查。新增组将启用，已有暂停和开关不变。离线检查不代表真实广告效果。",
                fontSize = 13.sp, lineHeight = 20.sp, color = ls.textSecondary) },
            dismissButton = { Text("返回检查", color = ls.choicePillText) },
            confirmButton = { Text("确认启用新增组", color = ls.accentText, fontWeight = FontWeight.SemiBold) },
            onConfirm = confirm@{
                if (busy) return@confirm
                val accepted = review ?: return@confirm
                confirming = false; review = null
                runOperation {
                    withContext(NonCancellable) {
                        withContext(Dispatchers.IO) { store.confirmAiRules(accepted) }
                        onImported()
                        evidence = emptyList(); message = "已加入本地规则；原有暂停与类别开关保持不变"
                    }
                }
            })
    }
}

@Composable
private fun AiActionButton(enabled: Boolean = true, onClick: () -> Unit, content: @Composable RowScope.() -> Unit) {
    FilledTonalButton(onClick = onClick, enabled = enabled, shape = CircleShape,
        colors = ButtonDefaults.filledTonalButtonColors(containerColor = ls.actionPillBg, contentColor = ls.accentText),
        contentPadding = PaddingValues(horizontal = LsSpace.page), content = content)
}
