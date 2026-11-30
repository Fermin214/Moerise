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
import io.github.fermin214.moerise.data.CoreClient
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
private fun AIConfirm(title: String, action: String, strings: Strings, close: () -> Unit, apply: () -> Unit) {
    LocalDataSheet(title, close) {
        AIActions {
            TextButton(close) { Text(strings.text("取消", "Cancel")) }
            TextButton({ close(); apply() }, colors = ButtonDefaults.textButtonColors(contentColor = MoeriseColors.Danger)) {
                Text(action)
            }
        }
    }
}

@Composable
internal fun AITokensDialog(client: CoreClient, strings: Strings, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val labels = aiScopes(strings)
    var tokens by remember(client) { mutableStateOf<List<AIToken>?>(null) }
    var editing by remember { mutableStateOf(false) }
    var secret by remember { mutableStateOf<String?>(null) }
    var revoke by remember { mutableStateOf<AIToken?>(null) }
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
    LaunchedEffect(client) { run { tokens = client.aiTokens() } }
    LocalDataSheet(strings.text("访问令牌", "Access tokens"), { if (!busy) close() }) {
        if (tokens?.isEmpty() == true) AISecondary(strings.text("暂无访问令牌。", "No access tokens."))
        tokens.orEmpty().forEachIndexed { index, token ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (index > 0) HorizontalDivider(color = MoeriseColors.Line)
                Text(token.name)
                AISecondary(token.scopes.mapNotNull(labels::get).joinToString(" · "))
                token.lastUsedAt?.let {
                    val time = displayServiceTime(it, ZoneId.systemDefault().id)
                    AISecondary(strings.text("最近使用：$time", "Last used: $time"))
                } ?: AISecondary(strings.text("尚未使用", "Never used"))
                if (token.revokedAt != null) AISecondary(strings.text("已吊销", "Revoked"))
                else AIActions {
                    TextButton({ revoke = token }, enabled = !busy,
                        colors = ButtonDefaults.textButtonColors(contentColor = MoeriseColors.Danger)) {
                        Text(strings.text("吊销", "Revoke"))
                    }
                }
            }
        }
        if (!editing) error?.let { Text(settingsMessage(it, strings), color = MoeriseColors.Danger) }
        AIActions {
            TextButton(close, enabled = !busy) { Text(strings.text("关闭", "Close")) }
            WebAction(strings.text("创建令牌", "Create token"), onClick = { error = null; editing = true }, enabled = !busy)
        }
    }
    if (editing) CreateAITokenSheet(strings, labels, busy, error, { if (!busy) editing = false }) { name, scopes ->
        run {
            secret = client.createAIToken(name, scopes)
            editing = false
            tokens = client.aiTokens()
        }
    }
    secret?.let { token -> AITokenSecret(token, strings) { secret = null } }
    revoke?.let { token ->
        AIConfirm(strings.text("吊销这个令牌？", "Revoke this token?"), strings.text("吊销", "Revoke"), strings,
            { revoke = null }) { run { client.revokeAIToken(token.id); tokens = client.aiTokens() } }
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
internal fun AIRevisionsDialog(client: CoreClient, strings: Strings, onChange: () -> Unit, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var revisions by remember(client) { mutableStateOf<List<AIRevision>?>(null) }
    var next by remember { mutableLongStateOf(0) }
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
    suspend fun load(before: Long = 0) {
        val page = client.aiRevisions(before)
        revisions = if (before > 0) revisions.orEmpty() + page.revisions else page.revisions
        next = page.nextBefore
    }
    fun rollback(input: AIRollback) = run {
        val report = client.rollbackAI(input)
        result = report
        resultTitles = revisions.orEmpty().associate { it.id to it.title.ifBlank { it.name } }
        retry = if (report.skippedModified.isEmpty()) null else input.copy(forceConflicts = true,
            confirmedConflicts = report.skippedModified.map { AIConflictVersion(it.id, it.sourceHash) })
        if (report.rolledBack.isNotEmpty()) onChange()
        load()
    }
    LaunchedEffect(client) { run { load() } }
    LocalDataSheet(strings.text("AI 修改记录", "AI changes"), { if (!busy) close() }) {
        if (revisions?.isEmpty() == true && result == null) AISecondary(strings.text("暂无 AI 修改。", "No AI changes."))
        result?.let { report ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.testTag("ai_rollback_result")) {
                val (done, deleted, modified) = report
                Text(strings.text("已回滚 ${done.size} 条，已删除 ${deleted.size} 条，有冲突 ${modified.size} 条。",
                    "Rolled back: ${done.size}. Deleted: ${deleted.size}. Conflicts: ${modified.size}."))
                listOf(strings.text("已删除", "Deleted") to deleted, strings.text("有冲突", "Conflicts") to modified).forEach { (title, entries) ->
                    if (entries.isNotEmpty()) AISecondary("$title: " + entries.joinToString(", ") {
                        resultTitles[it.id] ?: it.name.ifBlank { "#${it.id}" }
                    })
                }
                if (retry != null) TextButton({ confirm = true }, enabled = !busy,
                    colors = ButtonDefaults.textButtonColors(contentColor = MoeriseColors.Danger)) {
                    Text(strings.text("覆盖冲突", "Overwrite conflicts"))
                }
            }
        }
        val shownBatches = mutableSetOf<Pair<String, String>>()
        revisions.orEmpty().forEachIndexed { index, item ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (index > 0) HorizontalDivider(color = MoeriseColors.Line)
                Text(item.title.ifBlank { item.name })
                val operation = when (item.operation) {
                    "create" -> strings.text("创建", "Create")
                    "organize" -> strings.text("整理", "Organize")
                    else -> strings.text("编辑", "Edit")
                }
                AISecondary("${item.actorName} · $operation · ${displayServiceTime(item.createdAt, ZoneId.systemDefault().id)}")
                if (item.batchId.isNotEmpty()) AISecondary(strings.text("批次：${item.batchId}", "Batch: ${item.batchId}"))
                if (item.reason.isNotEmpty()) AISecondary(item.reason)
                if (item.rolledBackAt != null) AISecondary(strings.text("已回滚", "Rolled back"))
                else AIActions {
                    TextButton({ rollback(AIRollback(revisionId = item.id)) }, enabled = !busy) { Text(strings.text("回滚", "Roll back")) }
                    if (item.batchId.isNotEmpty() && shownBatches.add(item.actorId to item.batchId)) {
                        TextButton({
                            val ids = revisions.orEmpty().filter { it.actorId == item.actorId && it.batchId == item.batchId }.map { it.id }
                            rollback(AIRollback(actorId = item.actorId, batchId = item.batchId, knownRevisionIds = ids))
                        }, enabled = !busy) { Text(strings.text("整批回滚", "Roll back batch")) }
                    }
                }
            }
        }
        error?.let { Text(settingsMessage(it, strings), color = MoeriseColors.Danger) }
        AIActions {
            if (next > 0) TextButton({ run { load(next) } }, enabled = !busy) { Text(strings.text("加载更多", "Load more")) }
            TextButton(close, enabled = !busy) { Text(strings.text("关闭", "Close")) }
        }
    }
    if (confirm) retry?.let { input ->
        AIConfirm(strings.text("覆盖笔记之后的修改？", "Overwrite later note changes?"),
            strings.text("覆盖冲突", "Overwrite conflicts"), strings, { confirm = false }) {
            rollback(input)
        }
    }
}
