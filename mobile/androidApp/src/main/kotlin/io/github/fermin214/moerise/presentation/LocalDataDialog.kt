package io.github.fermin214.moerise.presentation

import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import io.github.fermin214.moerise.data.CoreClient
import io.github.fermin214.moerise.domain.DataImportReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LocalDataDialog(target: String, lists: SettingsLists, strings: Strings, onChange: () -> Unit, onClose: () -> Unit) {
    val client = lists.client
    when (target) {
        "transfer" -> TransferDialog(client, strings, onChange, onClose)
        "trash" -> TrashDialog(lists, strings, onChange, onClose)
        "ai-tokens" -> AITokensDialog(lists, strings, onClose)
        "ai-revisions" -> AIRevisionsDialog(lists, strings, onChange, onClose)
        "password" -> PasswordDialog(client, strings, onClose)
    }
}

@Composable
internal fun LocalDataSheet(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = close) {
        Surface(color = MoeriseColors.SheetSurface, shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(24.dp)
                .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(paperFormSpacing)) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                content()
            }
        }
    }
}

@Composable
internal fun LocalDataListSheet(title: String, close: () -> Unit, footer: @Composable () -> Unit,
    content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = close) {
        Surface(color = MoeriseColors.SheetSurface, shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().height(400.dp).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(paperFormSpacing)) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                    .testTag("settings_data_list"), verticalArrangement = Arrangement.spacedBy(paperFormSpacing), content = content)
                footer()
            }
        }
    }
}

@Composable
internal fun LocalDataListAction(label: String, onClick: () -> Unit, visible: Boolean, enabled: Boolean,
    danger: Boolean = false) {
    TextButton(onClick, enabled = visible && enabled,
        modifier = if (visible) Modifier else Modifier.alpha(0f).clearAndSetSemantics {},
        colors = if (danger) ButtonDefaults.textButtonColors(contentColor = MoeriseColors.Danger) else ButtonDefaults.textButtonColors()) {
        Text(label)
    }
}

@Composable
internal fun LocalDataLoading(strings: Strings) {
    Box(Modifier.fillMaxWidth().heightIn(min = 104.dp).testTag("settings_data_loading"), contentAlignment = Alignment.CenterStart) {
        Text(strings.text("正在加载…", "Loading…"), style = MaterialTheme.typography.bodySmall, color = MoeriseColors.Muted)
    }
}

@Composable
private fun PasswordDialog(client: CoreClient, strings: Strings, close: () -> Unit) {
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val title = strings.text("修改密码", "Change password")
    LocalDataSheet(title, { if (!busy) close() }) {
        PaperPasswordField(current, { current = it }, strings.text("当前密码", "Current password"), "account_current_password", !busy, strings)
        PaperPasswordField(next, { next = it }, strings.text("新密码", "New password"), "account_new_password", !busy, strings)
        error?.let { Text(connectionError(it, strings), color = MoeriseColors.Danger) }
        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
            TextButton(close, enabled = !busy) { Text(strings.text("关闭", "Close")) }
            WebAction(title, onClick = {
                busy = true
                error = null
                scope.launch {
                    try {
                        client.changePassword(current, next)
                        current = ""
                        next = ""
                        close()
                    } catch (failure: Exception) {
                        if (failure is CancellationException) throw failure
                        error = errorCode(failure)
                    } finally { busy = false }
                }
            }, enabled = !busy && current.isNotEmpty() && next.isNotEmpty())
        }
    }
}

@Composable
private fun TransferDialog(client: CoreClient, strings: Strings, onChange: () -> Unit, close: () -> Unit) {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf<DataImportReport?>(null) }
    var busy by remember { mutableStateOf(false) }
    var keepBoth by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    fun runOperation(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        status = null
        error = null
        scope.launch {
            try { action() }
            catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                error = errorCode(failure)
            } finally { busy = false }
        }
    }
    fun dismiss() {
        if (busy) return
        val preview = report
        if (preview == null) close() else runOperation {
            client.finishDataImport(preview.previewId, keepBoth = false, cancel = true)
            close()
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runOperation {
            val filename = withContext(Dispatchers.IO) {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }
            val html = filename?.endsWith(".html", ignoreCase = true) == true || resolver.getType(uri) == "text/html"
            report = client.previewDataImport({ requireNotNull(resolver.openInputStream(uri)) }, html)
        }
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) runOperation {
            try {
                client.exportData { requireNotNull(resolver.openOutputStream(uri, "wt")) }
                status = strings.text("已导出 ZIP。", "ZIP exported.")
            } catch (failure: Exception) {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                }
                throw failure
            }
        }
    }
    LocalDataSheet(strings.text("导入与导出", "Import and export"), ::dismiss) {
        if (busy) Text(strings.text("处理中…", "Working…"), color = MoeriseColors.Muted)
        status?.let { Text(it, color = MoeriseColors.Muted) }
        error?.let { Text(dataError(it, strings), color = MoeriseColors.Danger) }
        val preview = report
        if (preview == null) {
            TextButton({ exporter.launch("moerise-notes.zip") }, enabled = !busy) {
                Text(strings.text("导出 ZIP", "Export ZIP"))
            }
            TextButton({ picker.launch(arrayOf("application/zip", "application/octet-stream", "text/html")) }, enabled = !busy) {
                Text(strings.text("选择文件并预览", "Choose file and preview"))
            }
        } else {
            Text(strings.text("${preview.notes} 条笔记，${preview.attachments} 个附件", "${preview.notes} notes, ${preview.attachments} attachments"))
            for (warning in preview.warnings) Text(dataWarning(warning, strings), color = MoeriseColors.Muted)
            for (conflict in preview.conflicts) {
                val reason = when (conflict.reason) {
                    "changed" -> strings.text("内容不同，默认跳过", "Different content, skipped by default")
                    "id_collision" -> strings.text("ID 冲突，分配新 ID", "ID conflict, assigned a new ID")
                    else -> strings.text("内容相同，跳过", "Identical content, skipped")
                }
                Text("${conflict.name.substringAfterLast('/')} · $reason", color = MoeriseColors.Muted)
            }
            if (preview.conflicts.any { it.reason == "changed" }) {
                Row {
                    Checkbox(keepBoth, { keepBoth = it }, enabled = !busy)
                    Text(strings.text("将不同内容另存为新笔记", "Save changed notes as copies"), Modifier.padding(top = 12.dp))
                }
            }
            WebAction(strings.text("确认导入", "Import notes"), onClick = {
                runOperation {
                    report = null
                    val result = requireNotNull(client.finishDataImport(preview.previewId, keepBoth))
                    keepBoth = false
                    status = strings.text("已导入 ${result.created} 条，跳过 ${result.skipped} 条。",
                        "Imported ${result.created}, skipped ${result.skipped}.")
                    onChange()
                }
            }, enabled = !busy)
        }
        TextButton(::dismiss, enabled = !busy) { Text(strings.text("关闭", "Close")) }
    }
}

@Composable
private fun TrashDialog(lists: SettingsLists, strings: Strings, onChange: () -> Unit, close: () -> Unit) {
    val client = lists.client
    val scope = rememberCoroutineScope()
    val notes by lists.trash.state.collectAsState()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<String?>(null) }
    fun change(name: String, operation: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                lists.trash.change { cached ->
                    operation()
                    onChange()
                    if (name.isEmpty()) emptyList() else cached?.filterNot { it.name == name }
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                error = errorCode(failure)
            } finally { busy = false }
        }
    }
    LaunchedEffect(lists) {
        try { lists.trash.refresh() } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            error = errorCode(failure)
        }
    }
    LocalDataListSheet(strings.text("回收站", "Trash"), { if (!busy) close() }, footer = {
        Row {
            TextButton(close, enabled = !busy) { Text(strings.text("关闭", "Close")) }
            LocalDataListAction(strings.text("清空回收站", "Empty trash"), { confirm = "" },
                visible = !notes.isNullOrEmpty(), enabled = !busy, danger = true)
        }
    }) {
        error?.let { Text(dataError(it, strings), color = MoeriseColors.Danger) }
        val items = notes
        if (items == null && error == null) LocalDataLoading(strings)
        if (items?.isEmpty() == true) Text(strings.text("回收站为空。", "Trash is empty."), color = MoeriseColors.Muted)
        items?.forEach { note ->
            Column {
                Text(note.content.lineSequence().firstOrNull()?.take(100)?.ifBlank { null }
                    ?: strings.text("附件笔记", "Note with attachments"))
                Row {
                    TextButton({ change(note.name) { client.restoreTrash(note.name) } }, enabled = !busy) {
                        Text(strings.text("恢复", "Restore"))
                    }
                    TextButton({ confirm = note.name }, enabled = !busy) {
                        Text(strings.text("永久删除", "Delete permanently"), color = MoeriseColors.Danger)
                    }
                }
            }
        }
    }
    confirm?.let { name ->
        val title = if (name.isEmpty()) strings.text("清空回收站？", "Empty trash?")
            else strings.text("永久删除这条笔记？", "Permanently delete this note?")
        LocalDataSheet(title, { confirm = null }) {
            Row {
                TextButton({ confirm = null }) { Text(strings.text("取消", "Cancel")) }
                TextButton({
                    confirm = null
                    change(name) { client.purgeTrash(name.ifEmpty { null }) }
                }) { Text(strings.text("永久删除", "Delete permanently"), color = MoeriseColors.Danger) }
            }
        }
    }
}

private fun dataWarning(code: String, strings: Strings): String = when (code) {
    "memos_metadata" -> strings.text("Memos 的空间、评论层级和反应仅保留在导出元数据中。",
        "Memos spaces, comment threads, and reactions are kept in export metadata.")
    "external_attachments" -> strings.text("外部附件只保留链接。", "External attachments are kept as links.")
    "markdown_metadata" -> strings.text("缺少创建日期时使用导入时间。", "Notes without a creation date use the import time.")
    else -> strings.text("flomo 的富文本样式转换为 Markdown。", "flomo rich text is converted to Markdown.")
}

private fun dataError(code: String, strings: Strings): String = when (code) {
    "IMPORT_INVALID" -> strings.text("导入文件格式不正确或内容不完整。", "The import file is invalid or incomplete.")
    "IMPORT_TOO_LARGE" -> strings.text("导入文件超过容量上限。", "The import file exceeds the size limit.")
    "ATTACHMENT_QUOTA" -> strings.text("附件存储空间已满。", "Attachment storage is full.")
    else -> connectionError(code, strings)
}
