package io.github.fermin214.moerise.presentation

import androidx.compose.foundation.text.selection.SelectionContainer

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import io.github.fermin214.moerise.domain.Note
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.fermin214.moerise.data.CoreClient
import io.github.fermin214.moerise.domain.BoughPoint
import io.github.fermin214.moerise.domain.BoughView
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
fun StarMapScreen(mobile: MobileController, strings: Strings,
    onMenu: () -> Unit, onTag: ((String) -> Unit)? = null, onWalk: (Note) -> Unit) {
    val connection by mobile.session.state.collectAsState()
    StarMapScreen(mobile.stars, mobile.session.core, connection.profile?.stargazingEnabled != false,
        strings, onMenu, connection.profile?.timezone ?: "UTC", onTag,
        togglePinned = mobile::togglePinned, onOpen = { mobile.openNote(it.name, it) }, onWalk = onWalk)
}

@Composable
internal fun StarMapScreen(controller: StarMapController, core: CoreClient?, enabled: Boolean, strings: Strings,
    onMenu: () -> Unit, timezone: String = "UTC", onTag: ((String) -> Unit)? = null,
    togglePinned: ((Note) -> Unit)? = null, onOpen: ((Note) -> Unit)? = null, onWalk: ((Note) -> Unit)? = null) {
    val current by controller.state.collectAsState()
    val state = if (current.waitingForFresh) current.copy(snapshot = null) else current
    val scope = rememberCoroutineScope()
    val mapFocus = remember { FocusRequester() }
    val dark = LocalMoeriseColors.current.dark
    val reducedMotion = LocalReducedMotion.current
    val density = LocalDensity.current.density
    val map = state.snapshot
    val layoutFrame = map?.layoutFrame
    val growth = remember(layoutFrame) { Animatable(1f) }
    var replaying by remember(layoutFrame) { mutableStateOf(false) }
    var animation by remember(layoutFrame) { mutableStateOf<Job?>(null) }
    DisposableEffect(layoutFrame) { onDispose { animation?.cancel() } }
    val stopMotion: () -> Unit = {
        animation?.cancel()
        replaying = false
    }
    fun moveTo(target: BoughView, after: () -> Unit = {}) {
        stopMotion()
        val start = state.view ?: target
        if (reducedMotion || start == target) {
            if (controller.camera(target, layoutFrame)) after()
            return
        }
        animation = scope.launch {
            Animatable(0f).animateTo(1f, tween(340, easing = FastOutSlowInEasing)) {
                val next = target.copy(x = inkMix(start.x, target.x, value.toDouble()),
                    y = inkMix(start.y, target.y, value.toDouble()), scale = inkMix(start.scale, target.scale, value.toDouble()))
                if (!controller.camera(next, layoutFrame)) {
                    cancel()
                    ensureActive()
                }
            }
            if (controller.camera(target, layoutFrame)) after()
        }
    }
    val resetView: () -> Unit = { if (map?.bounds != null) controller.fit { moveTo(it) } }
    val closeReader: () -> Unit = { controller.closeReader(); mapFocus.requestFocus() }
    PlatformBackHandler(state.selected != null) { closeReader() }
    val message = when {
        state.waitingForFresh -> null
        !enabled || state.status == "disabled" -> strings.text("折枝已关闭。", "Bough is disabled.")
        state.error != null -> mapError(state.error!!, strings)
        state.status == "empty" -> strings.text("还没有可显示的笔记。", "No notes to display yet.")
        state.loading && map == null -> strings.text("正在加载折枝…", "Loading Bough…")
        else -> null
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(MoeriseColors.Paper).safeDrawingPadding().testTag("map_page")) {
        val readerHeight = minOf(maxHeight * .65f, 544.dp)
        val wideReader = maxWidth > 900.dp
        Box(Modifier.fillMaxSize().drawerGestureRegion()) {
            BoughCanvas(state, strings, dark, { if (replaying) growth.value.toDouble() else 1.0 }, mapFocus, controller::size,
                onTransform = { factor, x, y, dx, dy ->
                    if (animation?.isActive == true) stopMotion()
                    controller.transform(factor, x, y, dx, dy)
                },
                onGroup = { controller.group(it)?.let { target -> moveTo(target) } },
                onPick = controller::select, onFit = resetView,
                onRefresh = controller::refresh, onDrawn = controller::drawn, onTouchStart = stopMotion)
        }
        val toolTint = MoeriseColors.Ink.copy(alpha = .48f)
        if (enabled && !state.waitingForFresh && state.status != "disabled") {
            Row(Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 16.dp)) {
                if (state.awayFromOverview(density)) {
                    LightIconButton(WebIcon.MapReset, strings.text("全图复位", "Reset view"), resetView,
                        Modifier.testTag("map_fit"), glyphSize = 18.dp, tint = toolTint)
                }
                LightIconButton(WebIcon.Play, strings.text("生长重演", "Replay growth"), {
                    animation?.cancel()
                    animation = scope.launch {
                        growth.snapTo(0f)
                        replaying = true
                        growth.animateTo(1f, tween(3800, easing = Easing { it * it * (3 - 2 * it) }))
                        replaying = false
                    }
                }, Modifier.testTag("map_replay"), enabled = map?.bounds != null && !reducedMotion, glyphSize = 18.dp, tint = toolTint)
            }
        }
        if (map != null && map.years.size > 1) {
            val underline = if (dark) Color(0xFFEFE3CE) else Color(0xFFB6402A)
            Row(Modifier.align(Alignment.BottomCenter).padding(start = 16.dp, end = 16.dp, bottom = 68.dp)
                .horizontalScroll(rememberScrollState()).selectableGroup()) {
                for (year in listOf(null) + map.years) {
                    val selected = state.focusYear == year
                    Box(Modifier.sizeIn(minWidth = 44.dp, minHeight = 44.dp)
                        .selectable(selected, role = Role.Tab, interactionSource = null, indication = null,
                            onClick = { stopMotion(); controller.year(year) })
                        .testTag("bough_year_${year ?: "all"}").padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center) {
                        Text(year?.toString() ?: strings.text("全岁", "All years"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MoeriseColors.Ink.copy(alpha = if (selected) 1f else .45f))
                        if (selected) Spacer(Modifier.align(Alignment.BottomCenter).padding(bottom = 9.dp)
                            .size(18.dp, 1.dp).background(underline))
                    }
                }
            }
        }
        if (message != null) Surface(Modifier.align(Alignment.BottomStart).padding(start = 16.dp, bottom = 68.dp, end = 16.dp),
            color = MoeriseColors.Surface, shape = RoundedCornerShape(8.dp)) {
            Column(Modifier.padding(8.dp)) {
                Text(message, style = MaterialTheme.typography.bodySmall,
                    color = if (state.error == null) MoeriseColors.Muted else MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("map_status").semantics { liveRegion = LiveRegionMode.Polite })
                if (state.error != null) TextButton(onClick = controller::refresh) { Text(strings.text("重试", "Retry")) }
            }
        }
        if (state.selected != null) BoughReader(state, core, strings, timezone, closeReader, onTag,
            if (wideReader) Modifier.align(Alignment.CenterEnd).padding(8.dp).width(390.dp).fillMaxHeight()
            else Modifier.align(Alignment.BottomCenter).fillMaxWidth().heightIn(max = readerHeight),
            togglePinned = togglePinned, onOpen = onOpen, onWalk = onWalk,
            onEcho = { point ->
                controller.showEcho(point)?.let { target -> moveTo(target) { controller.select(point.name) } }
            })
        CompositionLocalProvider(LocalWebSearchPanel provides null) {
            WebToolbar(strings, onMenu, title = strings.text("折枝", "Bough"))
        }
    }
}

@Composable
private fun BoughReader(state: StarMapState, core: CoreClient?, strings: Strings, timezone: String,
    onClose: () -> Unit, onTag: ((String) -> Unit)?, modifier: Modifier,
    togglePinned: ((Note) -> Unit)?, onOpen: ((Note) -> Unit)?, onWalk: ((Note) -> Unit)?, onEcho: (BoughPoint) -> Unit) {
    val selected = state.selected ?: return
    val snapshot = state.snapshot ?: return
    val point = snapshot.points.firstOrNull { it.name == selected } ?: return
    val echoes = snapshot.links.mapNotNull { link ->
        when (selected) {
            link.source -> snapshot.points.firstOrNull { it.name == link.target }
            link.target -> snapshot.points.firstOrNull { it.name == link.source }
            else -> null
        }
    }
    val context = LocalContext.current
    val notice = LocalMobileNotice.current
    val date = (state.reader?.createTime ?: point.createTime).takeIf { it.isNotBlank() }
    Surface(modifier, color = MoeriseColors.Surface, shape = RoundedCornerShape(16.dp), shadowElevation = 8.dp) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 18.dp, top = 4.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (date != null) Text(displayNoteDate(date, timezone, strings.text("zh", "en") == "en"),
                    style = MaterialTheme.typography.bodySmall, color = MoeriseColors.Muted, modifier = Modifier.weight(1f))
                else Spacer(Modifier.weight(1f))
                state.reader?.let { note ->
                    val actions = buildList {
                        if (state.readerSynced) togglePinned?.let { add(NoteMenuAction(pinnedActionLabel(note, strings), { it(note) }, tag = "map_pin_note")) }
                        onOpen?.let { add(NoteMenuAction(strings.text("打开笔记", "Open note"), { it(note) })) }
                        onWalk?.let { add(NoteMenuAction(strings.text("从这里漫步", "Walk from here"), { it(note) })) }
                        add(NoteMenuAction(strings.text("复制", "Copy"), {
                            notice(if (copyNoteText(context, note.content)) "COPIED" else "COPY_FAILED")
                        }))
                    }
                    key(selected) { WebNoteMenu(strings, actions, tag = "map_note_more") }
                }
                IconButton(onClick = onClose, modifier = Modifier.size(44.dp).testTag("map_close_reader")) {
                    WebIcon(WebIcon.Close, strings.text("关闭阅读卡", "Close reader"))
                }
            }
            key(selected) {
                val scroll = rememberScrollState()
                val focus = LocalFocusManager.current
                LaunchedEffect(scroll) { snapshotFlow { scroll.isScrollInProgress }.collect { if (it) focus.clearFocus() } }
                Column(Modifier.verticalScroll(scroll).padding(horizontal = 18.dp)
                    .padding(bottom = 16.dp).testTag("map_reader"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val note = state.reader
                    if (note != null) {
                        val presentation = rememberNotePresentation(note.content, note.tags)
                        if (presentation.body.isNotBlank()) SelectionContainer {
                            MarkdownBody(presentation.body, note = note, core = core, accountKey = core?.attachmentAccountKey, tags = presentation.inlineTags, onTag = onTag)
                        }
                        NoteAttachments(note, core, strings, accountKey = core?.attachmentAccountKey)
                        NoteTags(presentation.tags, onTag = onTag)
                    }
                    if (state.reading) Text(strings.text("正在读取笔记…", "Loading note…"))
                    state.readerError?.let { Text(editorError(it, strings), color = MaterialTheme.colorScheme.error) }
                    if (echoes.isNotEmpty()) {
                        Text(strings.text("岁月回响", "Echoes"), style = MaterialTheme.typography.titleSmall)
                        for (echo in echoes) TextButton(onClick = { onEcho(echo) }, modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(8.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                            Text(echo.excerpt.ifBlank { echo.tags.joinToString(" ") { "#$it" } }
                                .ifBlank { strings.text("附件笔记", "Attachment note") }, modifier = Modifier.fillMaxWidth(),
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

fun mapError(code: String, strings: Strings): String = when (code) {
    "MAP_INCOMPATIBLE" -> strings.text("折枝版本不匹配，请将 Core 与客户端升级到相互兼容的版本。",
        "Bough versions differ. Upgrade Core and the client to compatible versions.")
    "MAP_PROTOCOL", "MAP_RESPONSE_INVALID" -> strings.text("服务返回的折枝格式无效，请刷新。", "Core returned an invalid Bough layout. Refresh Bough.")
    "MAP_RESOURCE_LIMIT", "REQUEST_TIMEOUT" -> strings.text("折枝读取超时，请稍后刷新。", "Loading Bough timed out. Try refreshing later.")
    "MAP_REQUEST_CANCELED" -> strings.text("折枝读取已取消。", "Bough loading canceled.")
    else -> connectionError(code, strings)
}
