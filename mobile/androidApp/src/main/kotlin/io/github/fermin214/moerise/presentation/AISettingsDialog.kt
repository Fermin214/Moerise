package io.github.fermin214.moerise.presentation

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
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
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), content = content)

@Composable
private fun AIConfirm(title: String, action: String, strings: Strings, close: () -> Unit, message: String? = null, apply: () -> Unit) {
    PaperPrompt(title, close, body = message?.let { text -> { AISecondary(text) } }) {
        PaperPromptAction(strings.text("取消", "Cancel"), close)
        PaperPromptAction(action, { close(); apply() }, danger = true)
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
            PaperSecondaryButton(strings.text("关闭", "Close"), close, enabled = !busy)
            WebAction(strings.text("创建令牌", "Create token"), onClick = { error = null; editing = true }, enabled = !busy)
        }
    }) {
        if (tokens == null && error == null) LocalDataLoading(strings)
        if (tokens?.isEmpty() == true) AISecondary(strings.text("暂无访问令牌。", "No access tokens."))
        tokens.orEmpty().forEachIndexed { index, token ->
            val isOAuth = token.kind == "oauth"
            val actionLabel = if (isOAuth) strings.text("撤销", "Revoke") else strings.text("删除", "Delete")
            val scopeSummary = token.scopes.mapNotNull(labels::get).joinToString(" · ")
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (index > 0) HorizontalDivider(color = MoeriseColors.Line)
                Row(Modifier.fillMaxWidth().testTag("ai_token_row"), verticalAlignment = Alignment.CenterVertically) {
                    Text(token.name, Modifier.weight(1f))
                    TextButton({ deleting = token }, enabled = !busy, modifier = Modifier.testTag("ai_token_delete"),
                        contentPadding = PaddingValues(start = 12.dp),
                        colors = ButtonDefaults.textButtonColors(contentColor = MoeriseColors.Danger)) {
                        Text(actionLabel)
                    }
                }
                if (isOAuth) {
                    val host = if (token.clientHost.isNotEmpty()) "OAuth · ${token.clientHost}" else "OAuth"
                    AISecondary(listOf(host, scopeSummary).filter { it.isNotEmpty() }.joinToString(" · "))
                    if (token.createdAt.isNotEmpty()) {
                        val time = displayServiceTime(token.createdAt, ZoneId.systemDefault().id)
                        AISecondary(strings.text("授权于：$time", "Authorized: $time"))
                    }
                } else {
                    AISecondary(scopeSummary)
                }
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
        val isOAuth = token.kind == "oauth"
        AIConfirm(
            if (isOAuth) strings.text("撤销这条授权？", "Revoke this authorization?")
            else strings.text("删除这个令牌？", "Delete this token?"),
            if (isOAuth) strings.text("撤销", "Revoke") else strings.text("删除", "Delete"),
            strings,
            { deleting = null },
            if (isOAuth) strings.text("撤销后，该连接将立即失去访问权限。", "This connection will lose access immediately.")
            else strings.text("删除后，使用此令牌的客户端将立即失去访问权限。", "Clients using this token will lose access immediately."),
        ) {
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
            PaperSecondaryButton(strings.text("取消", "Cancel"), close, enabled = !busy)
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
            PaperSecondaryButton(strings.text("关闭", "Close"), close)
            WebAction(strings.text("复制令牌", "Copy token"), onClick = {
                copied = runCatching {
                    val clip = ClipData.newPlainText("Moerise", token)
                    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                    requireNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
                }.isSuccess
            })
        }
    }
}

@Composable
internal fun AIRevisionsDialog(lists: SettingsLists, strings: Strings, onChange: () -> Unit, close: () -> Unit) {
    val client = lists.client
    val scope = rememberCoroutineScope()
    val firstPage by lists.revisions.state.collectAsState()
    val firstAnchor = firstPage?.let { it.revisions.firstOrNull()?.id to it.nextBefore }
    var extra by remember(firstAnchor) { mutableStateOf<AIRevisions?>(null) }
    var expandedBatches by remember { mutableStateOf(emptySet<Pair<String, String>>()) }
    val revisions = remember(firstPage, extra) {
        (firstPage?.revisions.orEmpty() + extra?.revisions.orEmpty()).distinctBy { it.id }
    }
    val summaries = remember(firstPage, extra) {
        buildMap {
            firstPage?.batches.orEmpty().forEach { put(it.actorId to it.batchId, it) }
            extra?.batches.orEmpty().forEach { putIfAbsent(it.actorId to it.batchId, it) }
        }
    }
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
                val code = errorCode(failure)
                error = code
                if (code == "BATCH_CHANGED") {
                    extra = null
                    runCatching { lists.revisions.refresh() }
                }
            } finally { busy = false }
        }
    }
    suspend fun loadMore() {
        val anchorBefore = lists.revisions.state.value?.let { it.revisions.firstOrNull()?.id to it.nextBefore }
        val page = client.aiRevisions(next)
        val anchorAfter = lists.revisions.state.value?.let { it.revisions.firstOrNull()?.id to it.nextBefore }
        val drifted = anchorBefore != anchorAfter || page.batches.any { incoming ->
            val existing = summaries[incoming.actorId to incoming.batchId]
            existing != null && existing.latestId != incoming.latestId
        }
        if (drifted) {
            extra = null
            error = "BATCH_CHANGED"
            runCatching { lists.revisions.refresh() }
            return
        }
        extra = page.copy(
            revisions = (extra?.revisions.orEmpty() + page.revisions).distinctBy { it.id },
            batches = (extra?.batches.orEmpty() + page.batches).distinctBy { it.actorId to it.batchId },
        )
    }
    fun rollback(input: AIRollback) = run {
        lists.revisions.change { cached ->
            val report = client.rollbackAI(input)
            result = report
            resultTitles = revisions.associate { it.id to it.title.ifBlank { it.name } }
            retry = if (report.skippedModified.isEmpty()) null else input.copy(
                expectedLatestId = null,
                forceConflicts = true,
                confirmedConflicts = report.skippedModified.map { AIConflictVersion(it.id, it.sourceHash) },
            )
            extra = null
            if (report.rolledBack.isEmpty()) cached
            else {
                onChange()
                val boundaries = report.rolledBack.groupBy { it.name }.mapValues { (_, changes) -> changes.minOf { it.id } }
                val rolledBackAt = java.time.Instant.now().toString()
                val rolledByBatch = mutableMapOf<Pair<String, String>, Int>()
                val updatedRevisions = cached?.revisions?.map { item ->
                    if (item.rolledBackAt == null && boundaries[item.name]?.let { item.id >= it } == true) {
                        if (item.batchId.isNotEmpty()) {
                            val key = item.actorId to item.batchId
                            rolledByBatch[key] = (rolledByBatch[key] ?: 0) + 1
                        }
                        item.copy(rolledBackAt = rolledBackAt)
                    } else item
                }.orEmpty()
                val updatedBatches = cached?.batches?.map { summary ->
                    val key = summary.actorId to summary.batchId
                    when {
                        input.batchId.isNotEmpty() && key == (input.actorId to input.batchId) && report.skippedModified.isEmpty() ->
                            summary.copy(active = 0)
                        key in rolledByBatch ->
                            summary.copy(active = (summary.active - (rolledByBatch[key] ?: 0)).coerceAtLeast(0))
                        else -> summary
                    }
                }.orEmpty()
                cached?.copy(revisions = updatedRevisions, batches = updatedBatches)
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
            PaperSecondaryButton(strings.text("关闭", "Close"), close, enabled = !busy)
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
                if (retry != null) PaperDangerButton(
                    strings.text("覆盖冲突", "Overwrite conflicts"),
                    onClick = { confirm = true },
                    modifier = Modifier.align(Alignment.End).testTag("ai_overwrite_conflicts"),
                    enabled = !busy,
                )
            }
        }
        val latest = revisions.filter { it.rolledBackAt == null }.distinctBy { it.name }.associate { it.name to it.id }
        val groups = revisions.groupBy { Triple(it.actorId, it.batchId, if (it.batchId.isEmpty()) it.id else 0L) }
        groups.values.forEachIndexed { index, group ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (index > 0) HorizontalDivider(color = MoeriseColors.Line)
                val first = group.first()
                if (first.batchId.isNotEmpty()) {
                    val key = first.actorId to first.batchId
                    val summary = summaries[key]
                    val total = summary?.total ?: group.size
                    val active = summary?.active ?: group.count { it.rolledBackAt == null }
                    val noteCount = summary?.noteCount ?: group.map { it.name }.distinct().size
                    val batchReason = summary?.reason.orEmpty()
                    val isExpanded = key in expandedBatches
                    val batchTime = displayServiceTime(first.createdAt, ZoneId.systemDefault().id)
                    val countText = when {
                        summary == null -> strings.text("已加载 ${group.size} 条",
                            "Loaded ${group.size} ${if (group.size == 1) "change" else "changes"}")
                        total > noteCount -> strings.text("涉及 $noteCount 篇（$total 条修改）",
                            "$noteCount ${if (noteCount == 1) "note" else "notes"} ($total ${if (total == 1) "change" else "changes"})")
                        else -> strings.text("涉及 $noteCount 篇", "$noteCount ${if (noteCount == 1) "note" else "notes"}")
                    }
                    val metaText = listOfNotNull(
                        countText,
                        batchTime,
                        if (active == 0) strings.text("已回滚", "Rolled back") else null,
                    ).joinToString(" · ")
                    Row(Modifier.fillMaxWidth().testTag("ai_batch_header"),
                        verticalAlignment = Alignment.Top) {
                        Row(
                            Modifier.weight(1f).heightIn(min = 44.dp)
                                .semantics {
                                    stateDescription = if (isExpanded) strings.text("已展开", "Expanded")
                                    else strings.text("已收起", "Collapsed")
                                }
                                .clickable(role = Role.Button) {
                                    expandedBatches = if (isExpanded) expandedBatches - key else expandedBatches + key
                                }
                                .padding(vertical = 4.dp)
                                .testTag("ai_batch_toggle"),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            WebIcon(WebIcon.ChevronRight, tint = MoeriseColors.Muted,
                                modifier = Modifier.padding(top = 2.dp).size(16.dp).rotate(if (isExpanded) -90f else 90f))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(first.actorName)
                                AISecondary(metaText)
                                if (batchReason.isNotEmpty()) AISecondary(batchReason)
                                if (summary != null && group.size < total) AISecondary(strings.text("已加载 ${group.size}/$total 条", "Loaded ${group.size}/$total"))
                            }
                        }
                        if (active > 0) {
                            val rollbackDesc = strings.text("整批回滚 ${first.actorName}（涉及 $noteCount 篇）",
                                "Roll back batch from ${first.actorName} ($noteCount ${if (noteCount == 1) "note" else "notes"})")
                            TextButton(
                                {
                                    rollback(AIRollback(
                                        actorId = first.actorId,
                                        batchId = first.batchId,
                                        expectedLatestId = summary?.latestId?.takeIf { it > 0 },
                                        knownRevisionIds = group.take(1000).map { it.id },
                                    ))
                                },
                                enabled = !busy,
                                modifier = Modifier.semantics { contentDescription = rollbackDesc },
                            ) { Text(strings.text("整批回滚", "Roll back batch")) }
                        }
                    }
                    if (isExpanded) Column(Modifier.fillMaxWidth().padding(start = 24.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
                                    AISecondary("$operation · $time")
                                    if (item.reason.isNotEmpty() && item.reason != batchReason) AISecondary(item.reason)
                                    if (item.rolledBackAt != null) AISecondary(strings.text("已回滚", "Rolled back"))
                                }
                                if (latest[item.name] == item.id) TextButton({ rollback(AIRollback(revisionId = item.id)) }, enabled = !busy) {
                                    Text(strings.text("回滚", "Roll back"))
                                }
                            }
                        }
                    }
                } else group.forEach { item ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(item.title.ifBlank { item.name })
                            val operation = when (item.operation) {
                                "create" -> strings.text("创建", "Create")
                                "organize" -> strings.text("整理", "Organize")
                                else -> strings.text("编辑", "Edit")
                            }
                            val time = displayServiceTime(item.createdAt, ZoneId.systemDefault().id)
                            AISecondary("${item.actorName} · $operation · $time")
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
