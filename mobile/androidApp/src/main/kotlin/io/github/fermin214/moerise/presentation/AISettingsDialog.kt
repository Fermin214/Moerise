package io.github.fermin214.moerise.presentation

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.fermin214.moerise.domain.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.ZoneId

private fun aiScopes(strings: Strings) = linkedMapOf(
    "notes:read" to strings.text("阅读笔记", "Read notes"),
    "reviews:read" to strings.text("阅读回顾", "Read reviews"),
    "sync:read" to strings.text("查看同步状态", "View sync status"),
    "notes:create" to strings.text("创建笔记", "Create notes"),
    "notes:organize" to strings.text("整理笔记", "Organize notes"),
    "notes:edit" to strings.text("编辑正文", "Edit note content"),
)

@Composable
private fun AISecondary(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MoeriseColors.Muted)

@Composable
private fun AIActions(content: @Composable RowScope.() -> Unit) =
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, content = content)

@Composable
private fun AIConfirm(title: String, action: String, strings: Strings, close: () -> Unit, message: String? = null, apply: () -> Unit) {
    LocalDataSheet(title, close) {
        message?.let { AISecondary(it) }
        AIActions {
            TextButton(close) { Text(strings.text("取消", "Cancel")) }
            TextButton({ close(); apply() }, colors = ButtonDefaults.textButtonColors(contentColor = MoeriseColors.Danger)) {
                Text(action)
            }
        }
    }
}

@Composable
internal fun AITokensDialog(lists: SettingsLists, strings: Strings, close: () -> Unit) {
    val client = lists.client
    val scope = rememberCoroutineScope()
    val labels = aiScopes(strings)
    val tokens by lists.tokens.state.collectAsState()
    var editing by remember { mutableStateOf(false) }
    var secret by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<AIToken?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try { action() }
            catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                error = errorCode(failure)
            } finally { busy = false }
        }
    }
    LaunchedEffect(lists) {
        try { lists.tokens.refresh() }
        catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            error = errorCode(failure)
        }
    }
    LocalDataListSheet(strings.text("访问令牌", "Access tokens"), { if (!busy) close() }, footer = {
        AIActions {
            TextButton(close, enabled = !busy) { Text(strings.text("关闭", "Close")) }
            WebAction(strings.text("创建令牌", "Create token"), onClick = { error = null; editing = true }, enabled = !busy)
        }
    }) {
        if (tokens == null && error == null) LocalDataLoading(strings)
        if (tokens?.isEmpty() == true) AISecondary(strings.text("暂无访问令牌。", "No access tokens."))
        tokens.orEmpty().forEachIndexed { index, token ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (index > 0) HorizontalDivider(color = MoeriseColors.Line)
                Row(Modifier.fillMaxWidth().testTag("ai_token_row"), verticalAlignment = Alignment.CenterVertically) {
                    Text(token.name, Modifier.weight(1f))
                    TextButton({ deleting = token }, enabled = !busy, modifier = Modifier.testTag("ai_token_delete"),
                        contentPadding = PaddingValues(start = 12.dp),
                        colors = ButtonDefaults.textButtonColors(contentColor = MoeriseColors.Danger)) {
                        Text(strings.text("删除", "Delete"))
                    }
                }
                AISecondary(token.scopes.mapNotNull(labels::get).joinToString(" · "))
                token.lastUsedAt?.let {
                    val time = displayServiceTime(it, ZoneId.systemDefault().id)
                    AISecondary(strings.text("最近使用：$time", "Last used: $time"))
                } ?: AISecondary(strings.text("尚未使用", "Never used"))
            }
        }
        if (!editing) error?.let { Text(settingsMessage(it, strings), color = MoeriseColors.Danger) }
    }
    if (editing) CreateAITokenSheet(strings, labels, busy, error, { if (!busy) editing = false }) { name, scopes ->
        run {
            lists.tokens.change { cached ->
                secret = client.createAIToken(name, scopes)
                editing = false
                cached
            }
        }
    }
    secret?.let { token -> AITokenSecret(token, strings) { secret = null } }
    deleting?.let { token ->
        AIConfirm(strings.text("删除这个令牌？", "Delete this token?"), strings.text("删除", "Delete"), strings,
            { deleting = null }, strings.text("删除后，使用此令牌的客户端将立即失去访问权限。",
                "Clients using this token will lose access immediately.")) {
            run {
                lists.tokens.change { cached ->
                    client.revokeAIToken(token.id)
                    cached?.filterNot { it.id == token.id }
                }
            }
        }
    }
}

@Composable
private fun CreateAITokenSheet(strings: Strings, labels: Map<String, String>, busy: Boolean, error: String?,
    close: () -> Unit, create: (String, List<String>) -> Unit) {
    var name by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    val title = strings.text("创建令牌", "Create token")
    LocalDataSheet(title, close) {
        PaperTextField(name, { name = it.take(80) }, strings.text("名称", "Name"), "ai_token_name", !busy)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            AISecondary(strings.text("权限", "Permissions"))
            labels.forEach { (key, text) ->
                val checked = key in selected
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp)
                    .toggleable(checked, enabled = !busy, role = Role.Checkbox) {
                        selected = if (it) selected + key else selected - key
                    }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Checkbox(checked, onCheckedChange = null, enabled = !busy)
                    Text(text)
                }
            }
        }
        error?.let { Text(settingsMessage(it, strings), color = MoeriseColors.Danger) }
        AIActions {
            TextButton(close, enabled = !busy) { Text(strings.text("取消", "Cancel")) }
            WebAction(title, onClick = { create(name, selected.toList()) }, enabled = !busy && name.isNotBlank() && selected.isNotEmpty())
        }
    }
}

@Composable
private fun AITokenSecret(token: String, strings: Strings, close: () -> Unit) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf<Boolean?>(null) }
    LocalDataSheet(strings.text("已创建令牌", "Token created"), close) {
        PaperFormField(strings.text("令牌仅显示一次", "Token shown only once"), "ai_token_value") {
            SelectionContainer { Text(token) }
        }
        copied?.let {
            AISecondary(if (it) strings.text("已复制", "Copied") else
                strings.text("复制失败，请手动复制。", "Could not copy. Select and copy the token manually."))
        }
        AIActions {
            TextButton(close) { Text(strings.text("关闭", "Close")) }
            TextButton({
                copied = runCatching {
                    val clip = ClipData.newPlainText("Moerise", token)
                    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                    requireNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
                }.isSuccess
            }) { Text(strings.text("复制令牌", "Copy token")) }
        }
    }
}

@Composable
internal fun AIRevisionsDialog(lists: SettingsLists, strings: Strings, onChange: () -> Unit, close: () -> Unit) {
    val client = lists.client
    val scope = rememberCoroutineScope()
    val firstPage by lists.revisions.state.collectAsState()
    var extra by remember(firstPage) { mutableStateOf<AIRevisions?>(null) }
    val revisions = firstPage?.revisions.orEmpty() + extra?.revisions.orEmpty()
    val next = extra?.nextBefore ?: firstPage?.nextBefore ?: 0L
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<AIRollbackResult?>(null) }
    var resultTitles by remember { mutableStateOf<Map<Long, String>>(emptyMap()) }
    var retry by remember { mutableStateOf<AIRollback?>(null) }
    var confirm by remember { mutableStateOf(false) }
    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try { action() }
            catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                error = errorCode(failure)
            } finally { busy = false }
        }
    }
    suspend fun loadMore() {
        val page = client.aiRevisions(next)
        extra = page.copy(revisions = (extra?.revisions.orEmpty() + page.revisions).distinctBy { it.id })
    }
    fun rollback(input: AIRollback) = run {
        lists.revisions.change { cached ->
            val report = client.rollbackAI(input)
            result = report
            resultTitles = revisions.associate { it.id to it.title.ifBlank { it.name } }
            retry = if (report.skippedModified.isEmpty()) null else input.copy(forceConflicts = true,
                confirmedConflicts = report.skippedModified.map { AIConflictVersion(it.id, it.sourceHash) })
            extra = null
            if (report.rolledBack.isEmpty()) cached
            else {
                onChange()
                val boundaries = report.rolledBack.groupBy { it.name }.mapValues { (_, changes) -> changes.minOf { it.id } }
                val rolledBackAt = java.time.Instant.now().toString()
                cached?.copy(revisions = cached.revisions.map { item ->
                    if (item.rolledBackAt == null && boundaries[item.name]?.let { item.id >= it } == true)
                        item.copy(rolledBackAt = rolledBackAt) else item
                })
            }
        }
    }
    LaunchedEffect(lists) {
        try { lists.revisions.refresh() }
        catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            error = errorCode(failure)
        }
    }
    LocalDataListSheet(strings.text("AI 修改记录", "AI changes"), { if (!busy) close() }, footer = {
        AIActions {
            LocalDataListAction(strings.text("加载更多", "Load more"), { run { loadMore() } }, visible = next > 0, enabled = !busy)
            TextButton(close, enabled = !busy) { Text(strings.text("关闭", "Close")) }
        }
    }) {
        if (firstPage == null && error == null) LocalDataLoading(strings)
        if (firstPage != null && revisions.isEmpty() && result == null) AISecondary(strings.text("暂无 AI 修改。", "No AI changes."))
        result?.let { report ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().testTag("ai_rollback_result")) {
                val (done, deleted, modified) = report
                Text(strings.text("已回滚 ${done.size} 条，已删除 ${deleted.size} 条，有冲突 ${modified.size} 条。",
                    "Rolled back: ${done.size}. Deleted: ${deleted.size}. Conflicts: ${modified.size}."))
                listOf(strings.text("已删除", "Deleted") to deleted, strings.text("有冲突", "Conflicts") to modified).forEach { (title, entries) ->
                    if (entries.isNotEmpty()) AISecondary("$title: " + entries.joinToString(", ") {
                        resultTitles[it.id] ?: it.name.ifBlank { "#${it.id}" }
                    })
                }
                if (retry != null) Button({ confirm = true }, enabled = !busy,
                    modifier = Modifier.align(Alignment.End).testTag("ai_overwrite_conflicts"),
                    colors = ButtonDefaults.buttonColors(containerColor = MoeriseColors.Danger, contentColor = MoeriseColors.OnDanger)) {
                    Text(strings.text("覆盖冲突", "Overwrite conflicts"))
                }
            }
        }
        val latest = revisions.filter { it.rolledBackAt == null }.distinctBy { it.name }.associate { it.name to it.id }
        val groups = revisions.groupBy { Triple(it.actorId, it.batchId, if (it.batchId.isEmpty()) it.id else 0L) }
        groups.values.forEachIndexed { index, group ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (index > 0) HorizontalDivider(color = MoeriseColors.Line)
                val first = group.first()
                if (first.batchId.isNotEmpty()) Row(Modifier.fillMaxWidth().testTag("ai_batch_header"),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(first.actorName)
                        AISecondary(strings.text("批次：${first.batchId}", "Batch: ${first.batchId}"))
                    }
                    if (group.any { it.rolledBackAt == null }) {
                        TextButton({ rollback(AIRollback(actorId = first.actorId, batchId = first.batchId,
                            knownRevisionIds = group.map { it.id })) }, enabled = !busy) { Text(strings.text("整批回滚", "Roll back batch")) }
                    }
                }
                group.forEach { item ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(item.title.ifBlank { item.name })
                            val operation = when (item.operation) {
                                "create" -> strings.text("创建", "Create")
                                "organize" -> strings.text("整理", "Organize")
                                else -> strings.text("编辑", "Edit")
                            }
                            val time = displayServiceTime(item.createdAt, ZoneId.systemDefault().id)
                            AISecondary(if (item.batchId.isEmpty()) "${item.actorName} · $operation · $time" else "$operation · $time")
                            if (item.reason.isNotEmpty()) AISecondary(item.reason)
                            if (item.rolledBackAt != null) AISecondary(strings.text("已回滚", "Rolled back"))
                        }
                        if (latest[item.name] == item.id) TextButton({ rollback(AIRollback(revisionId = item.id)) }, enabled = !busy) {
                            Text(strings.text("回滚", "Roll back"))
                        }
                    }
                }
            }
        }
        error?.let { Text(settingsMessage(it, strings), color = MoeriseColors.Danger) }
    }
    if (confirm) retry?.let { input ->
        AIConfirm(strings.text("覆盖笔记之后的修改？", "Overwrite later note changes?"),
            strings.text("覆盖冲突", "Overwrite conflicts"), strings, { confirm = false }) {
            rollback(input)
        }
    }
}
