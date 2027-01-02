package io.github.fermin214.moerise.presentation

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.fermin214.moerise.data.CoreClient
import io.github.fermin214.moerise.data.DraftEntity
import io.github.fermin214.moerise.data.attachmentEdits
import io.github.fermin214.moerise.domain.Note
import io.github.fermin214.moerise.data.StagedAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun TimelineNoteCard(
    entry: TimelineEntry,
    timezone: String,
    strings: Strings,
    core: CoreClient?,
    onTag: (String) -> Unit,
    onOpenLocal: (DraftEntity) -> Unit,
    modifier: Modifier = Modifier,
    onEdit: ((Note) -> Unit)? = null,
    onToggleTask: ((Note, Int) -> Unit)? = null,
    onToggleLocalTask: ((String, Int) -> Unit)? = null,
    taskBusy: Boolean = false,
    onState: ((Note) -> Unit)? = null,
    onPin: ((Note) -> Unit)? = null,
    onDelete: ((Note) -> Unit)? = null,
    onWalk: ((Note) -> Unit)? = null,
    online: Boolean = true,
    busy: Boolean = false,
    error: String? = null,
    pendingAction: Boolean = false,
    expanded: Boolean? = null,
    onExpand: (Boolean) -> Unit = {},
    today: String = serviceToday(timezone),
    first: Boolean = true,
    onMenuOpen: () -> Unit = {},
    accountKey: String? = null,
) {
    val draft = (entry as? TimelineEntry.Local)?.draft
    val remote = (entry as? TimelineEntry.Remote)?.note
    val content = draft?.content ?: requireNotNull(remote).content
    val edits = remember(draft?.attachmentsJson) { draft?.attachmentEdits() }
    val note = remember(entry) { entry.actionNote }
    val presentation = rememberNotePresentation(content, remote?.tags)
    val english = strings.text("zh", "en") == "en"
    val date = if (draft?.targetName == null && draft != null) displayLocalTimelineTime(draft.createdAt, timezone, today, english)
        else displayTimelineTime(note.createTime, timezone, today, english)
    val hasFailure = draft?.conflictJson != null
    val id = draft?.id ?: requireNotNull(remote).name
    val leaveWriting = LocalLeaveWriting.current
    val context = LocalContext.current
    val notice = LocalMobileNotice.current
    val haptic = rememberMoeriseHaptic()
    var confirmDelete by remember(entry.key) { mutableStateOf(false) }
    var freeSelectSource by remember(entry.key) { mutableStateOf<Pair<String, List<String>?>?>(null) }
    val canDelete = !busy && !pendingAction
    val menuActions = buildList {
        if (draft != null) add(NoteMenuAction(
            if (hasFailure) strings.text("处理冲突", "Resolve conflict") else strings.text("编辑", "Edit"),
            { onOpenLocal(draft) }, tag = "edit_note_$id",
        )) else onEdit?.let { add(NoteMenuAction(strings.text("编辑", "Edit"), { it(note) }, !busy && !pendingAction, tag = "edit_note_$id")) }
        if (note.name.startsWith("memos/") && onPin != null) add(NoteMenuAction(
            pinnedActionLabel(note, strings), { onPin(note) }, !busy, tag = "pin_note_$id",
        ))
        onState?.let { add(NoteMenuAction(
            if (note.state == "ARCHIVED") strings.text("恢复", "Restore") else strings.text("归档", "Archive"),
            { it(note) }, !busy, tag = "archive_note_$id")) }
        if (note.state == "NORMAL") onWalk?.let {
            add(NoteMenuAction(strings.text("从这条漫步", "Walk from this note"), { it(note) },
                !busy && (!online || !note.name.startsWith("queued:")), tag = "walk_note_$id"))
        }
        if (content.isNotBlank()) add(NoteMenuAction(strings.text("自由选字", "Select text"), {
            freeSelectSource = content to remote?.tags
        }, tag = "select_note_$id"))
        add(NoteMenuAction(strings.text("复制", "Copy"), {
            if (copyNoteText(context, content)) { haptic(); notice("COPIED") } else notice("COPY_FAILED")
        }, tag = "copy_note_$id"))
        if (onDelete != null) add(NoteMenuAction(strings.text("删除", "Delete"), { confirmDelete = true },
            canDelete, danger = true, tag = "delete_note_$id"))
    }
    freeSelectSource?.let { (source, tags) ->
        FreeSelectDialog(source, tags, strings) { freeSelectSource = null }
    }
    NoteCardScaffold(
        date = date,
        content = content,
        presentation = presentation,
        strings = strings,
        modifier = modifier.testTag(if (draft != null) "queued_note_$id" else "note_card_$id"),
        core = core,
        accountKey = accountKey,
        note = note,
        onTag = onTag,
        onToggleTask = if (note.state != "NORMAL" || hasFailure || busy || pendingAction || taskBusy) null
            else if (draft != null) onToggleLocalTask?.let { toggle -> { offset -> toggle(draft.id, offset) } }
            else onToggleTask?.let { toggle -> { offset -> toggle(note, offset) } },
        expanded = expanded,
        onExpand = onExpand,
        first = first,
        colophonActions = { offset ->
            if (hasFailure) {
                Box(
                    Modifier.padding(top = offset).size(44.dp).clickable(role = Role.Button) { leaveWriting(); onOpenLocal(draft) }
                        .testTag("queued_error_${draft.id}")
                        .semantics { contentDescription = strings.text("同步失败或冲突", "Sync failed or conflicted") },
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Box(
                        Modifier.padding(top = 8.dp).size(20.dp).background(MoeriseColors.Danger, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("!", color = MoeriseColors.OnDanger, fontSize = 13.sp, fontWeight = FontWeight.Bold, lineHeight = 12.sp)
                    }
                }
            }
            WebNoteMenu(strings, menuActions, tag = "note_more_$id", modifier = Modifier.padding(top = offset), onOpen = onMenuOpen)
        },
        stagedAttachments = edits?.staged.orEmpty(),
        extraContent = {
            error?.let {
                val message = if (it == "SOURCE_CHANGED") strings.text("服务器笔记已变化，请刷新后再删除。",
                    "The server note changed. Refresh before deleting.") else editorError(it, strings)
                Text(message, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
            }
            if (confirmDelete) {
                Column(Modifier.motionEnter("delete confirm", distance = 4f, initialScale = .98f)
                    .background(MoeriseColors.DangerSurface, RoundedCornerShape(10.dp)).padding(12.dp)) {
                    Text(strings.text("删除这条笔记？删除后无法恢复。", "Delete this note? This cannot be undone."),
                        style = MaterialTheme.typography.bodySmall, color = MoeriseColors.Ink)
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                        PaperSecondaryButton(strings.text("取消", "Cancel"), onClick = { confirmDelete = false },
                            modifier = Modifier.testTag("delete_cancel_$id"), enabled = !busy)
                        PaperDangerButton(strings.text("删除", "Delete"), onClick = { confirmDelete = false; onDelete?.invoke(note) },
                            modifier = Modifier.testTag("delete_confirm_$id"), enabled = canDelete)
                    }
                }
            }
        },
    )
}

@Composable
private fun NoteCardScaffold(
    date: String,
    content: String,
    presentation: NotePresentation,
    strings: Strings,
    modifier: Modifier,
    core: CoreClient?,
    accountKey: String?,
    note: Note?,
    onTag: ((String) -> Unit)?,
    onToggleTask: ((Int) -> Unit)?,
    expanded: Boolean?,
    onExpand: (Boolean) -> Unit,
    first: Boolean,
    colophonActions: @Composable RowScope.(Dp) -> Unit,
    stagedAttachments: List<StagedAttachment>,
    extraContent: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth()) {
        if (!first) HorizontalDivider(Modifier.padding(horizontal = 16.dp), thickness = 1.dp, color = MoeriseColors.Line)
        Column(Modifier.padding(top = if (first) 10.dp else 14.dp)) {
            FoldableNoteBody(expanded, onExpand, strings,
                body = { selectionHeight ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (presentation.body.isNotBlank()) key(expanded) {
                            SelectionContainer {
                                MarkdownBody(presentation.body, note = note, core = core, accountKey = accountKey,
                                    tags = presentation.inlineTags, onTag = onTag, originalContent = content, strings = strings,
                                    modifier = Modifier.testTag("note_markdown"), selectionHeight = selectionHeight,
                                    sourceLineStarts = presentation.sourceLineStarts, onToggleTask = onToggleTask)
                            }
                        }
                        NoteAttachments(note, core, strings, stagedAttachments, accountKey = accountKey)
                        NoteTags(presentation.tags, onTag = onTag, plain = true)
                    }
                },
                colophon = { hasToggle ->
                    val density = LocalDensity.current
                    val scaledLineHeight = with(density) { 16.sp.toDp() }.coerceAtLeast(16.dp)
                    val enlarged = density.fontScale > 1f
                    val dateHeight = if (enlarged) Modifier.heightIn(min = scaledLineHeight) else Modifier.height(16.dp)
                    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.Top) {
                        Box(Modifier.weight(1f).padding(top = if (hasToggle) 0.dp else 10.dp).then(dateHeight)
                            .testTag("note_card_date").semantics(mergeDescendants = true) {},
                            contentAlignment = Alignment.CenterStart) {
                            Text(date, modifier = Modifier.fillMaxWidth(),
                                style = MaterialTheme.typography.labelSmall.copy(lineHeight = 16.sp, fontFeatureSettings = "tnum",
                                    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)),
                                color = MoeriseColors.InkColophon, maxLines = if (enlarged) Int.MAX_VALUE else 1)
                        }
                        colophonActions((scaledLineHeight - 16.dp) / 2)
                    }
                }
            )
            extraContent()
        }
    }
}

@Composable
private fun FoldableNoteBody(
    expanded: Boolean?, onExpand: (Boolean) -> Unit, strings: Strings, body: @Composable (Int?) -> Unit,
    colophon: @Composable (hasToggle: Boolean) -> Unit,
) {
    val bodyModifier = Modifier.fillMaxWidth().testTag("note_card_body")
    if (expanded == null) {
        Box(bodyModifier) { body(null) }
        colophon(false)
        return
    }
    val lineHeight = MaterialTheme.typography.bodyLarge.lineHeight
    var selectionHeight by remember { mutableStateOf<Int?>(null) }
    SubcomposeLayout(Modifier.fillMaxWidth()) { constraints ->
        val content = subcompose(FoldSlot.Body) {
            Layout(content = { Box { body(selectionHeight.takeUnless { expanded }) } }, modifier = bodyModifier.clipToBounds()) { measurables, available ->
                val note = measurables.single().measure(available.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                val long = note.height > (lineHeight * 17).roundToPx()
                val height = if (long && !expanded) (lineHeight * 11).roundToPx() else note.height
                layout(note.width, height, if (long) mapOf(LongBody to 0) else emptyMap()) { note.placeRelative(0, 0) }
            }
        }.single().measure(constraints.copy(minHeight = 0))
        val long = content[LongBody] == 0
        selectionHeight = if (long && !expanded) content.height - (lineHeight * 2).roundToPx() else null
        val shade = if (long && !expanded) subcompose(FoldSlot.Shade) {
            val paper = MoeriseColors.ScrollPaper
            Box(Modifier.fillMaxWidth().height(with(LocalDensity.current) { (lineHeight * 2f).toDp() }).testTag("note_fold_shade")
                .background(Brush.verticalGradient(0f to paper.copy(alpha = 0f), .5f to paper.copy(alpha = .68f), .84f to paper, 1f to paper)))
        }.single().measure(constraints.copy(minHeight = 0)) else null
        val toggle = if (long) subcompose(FoldSlot.Toggle) {
            val interactions = remember { MutableInteractionSource() }
            val pressed by interactions.collectIsPressedAsState()
            Box(Modifier.sizeIn(minHeight = 36.dp, minWidth = 44.dp).testTag("note_fold_toggle").clip(RoundedCornerShape(6.dp))
                .background(if (pressed) MoeriseColors.AccentSurface else Color.Transparent)
                .clickable(interactionSource = interactions, indication = null, role = Role.Button) { onExpand(!expanded) },
                contentAlignment = Alignment.TopStart) {
                Text(if (expanded) strings.text("收起", "Collapse") else strings.text("展开", "Expand"),
                    modifier = Modifier.padding(top = 4.dp, bottom = 12.dp).testTag("note_fold_label"),
                    style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp,
                        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)),
                    color = MoeriseColors.Accent, maxLines = 1)
            }
        }.single().measure(constraints.copy(minWidth = 0, minHeight = 0)) else null
        val footer = subcompose(FoldSlot.Colophon) { colophon(long) }.single().measure(constraints.copy(minHeight = 0))
        val footerTop = content.height + (toggle?.height ?: 0)
        layout(content.width, footerTop + footer.height) {
            content.placeRelative(0, 0)
            shade?.placeRelative(0, content.height - shade.height)
            toggle?.placeRelative(0, content.height)
            footer.placeRelative(0, footerTop)
        }
    }
}

private val LongBody = HorizontalAlignmentLine(::minOf)
private enum class FoldSlot { Body, Shade, Toggle, Colophon }

internal fun copyNoteText(context: Context, content: String): Boolean = runCatching {
    requireNotNull(context.getSystemService(ClipboardManager::class.java))
        .setPrimaryClip(ClipData.newPlainText("Moerise", content))
}.isSuccess

@Composable
internal fun FreeSelectDialog(content: String, tags: List<String>?, strings: Strings, onDismiss: () -> Unit) {
    val readable by produceState<String?>(null, content, tags) {
        value = withContext(Dispatchers.Default) { plainReadableBody(content, tags) }
    }
    val palette = MoeriseColors
    val inkArgb = palette.Ink.toArgb()
    val highlightArgb = palette.HighlightBg.toArgb()
    val dark = palette.dark
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().testTag("free_select_dialog"), color = palette.Paper) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Row(
                    Modifier.fillMaxWidth().height(56.dp).padding(start = 20.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        strings.text("自由选字", "Select text"),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = palette.HeadingWeight,
                        color = palette.BrandInk,
                        modifier = Modifier.weight(1f),
                    )
                    LightIconButton(WebIcon.Close, strings.text("关闭", "Close"), onDismiss,
                        modifier = Modifier.testTag("free_select_close"))
                }
                HorizontalDivider(color = palette.Line)
                val text = readable
                if (text == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                } else {
                    AndroidView(
                        modifier = Modifier.fillMaxSize().testTag("free_select_text"),
                        factory = { context ->
                            val density = context.resources.displayMetrics.density
                            val horizontal = (20 * density).toInt()
                            val top = (18 * density).toInt()
                            val bottom = (48 * density).toInt()
                            val view = TextView(context).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                )
                                setPadding(horizontal, top, horizontal, bottom)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                                setLineSpacing(0f, 1.6f)
                                letterSpacing = if (dark) 0.018f else 0.012f
                                setTextColor(inkArgb)
                                highlightColor = highlightArgb
                                setTextIsSelectable(true)
                                this.text = text
                            }
                            ScrollView(context).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                )
                                isFillViewport = true
                                addView(view)
                            }
                        },
                        update = { scroll ->
                            val view = scroll.getChildAt(0) as? TextView ?: return@AndroidView
                            view.setTextColor(inkArgb)
                            view.highlightColor = highlightArgb
                            view.letterSpacing = if (dark) 0.018f else 0.012f
                            if (view.text.toString() != text) view.text = text
                        },
                    )
                }
            }
        }
    }
}

internal fun pinnedActionLabel(note: Note, strings: Strings): String = if (note.pinned)
    strings.text("取消珍藏", "Unkeep") else strings.text("珍藏", "Keep")

data class NoteMenuAction(val label: String, val onClick: () -> Unit, val enabled: Boolean = true, val danger: Boolean = false,
    val tag: String? = null)

@Composable
fun WebNoteMenu(strings: Strings, actions: List<NoteMenuAction>, tag: String = "note_more", modifier: Modifier = Modifier,
    onOpen: () -> Unit = {}) {
    val leaveWriting = LocalLeaveWriting.current
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        LightIconButton(WebIcon.More, strings.text("更多操作", "More actions"), onClick = {
            if (!open) {
                leaveWriting()
                onOpen()
            }
            open = !open
        }, modifier = Modifier.testTag(tag).semantics {
            stateDescription = if (open) strings.text("已展开", "Expanded") else strings.text("已收起", "Closed")
        }, showFeedback = !open, glyphSize = 16.dp, tint = MoeriseColors.FieldBorder)
        DropdownMenu(expanded = open, onDismissRequest = { open = false },
            modifier = Modifier.platformTestTags()) {
            actions.forEach { action ->
                val ink = if (action.danger) MaterialTheme.colorScheme.error else MoeriseColors.Ink
                DropdownMenuItem(
                    text = { Text(action.label) },
                    colors = MenuDefaults.itemColors(textColor = ink, disabledTextColor = ink.copy(alpha = .38f)),
                    enabled = action.enabled, onClick = { open = false; action.onClick() },
                    modifier = Modifier.heightIn(min = 44.dp).then(action.tag?.let { Modifier.testTag(it) } ?: Modifier),
                )
            }
        }
    }
}
