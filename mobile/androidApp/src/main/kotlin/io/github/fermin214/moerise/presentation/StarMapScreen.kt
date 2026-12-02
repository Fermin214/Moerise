package io.github.fermin214.moerise.presentation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.fermin214.moerise.data.CoreClient
import io.github.fermin214.moerise.domain.BoughPoint
import io.github.fermin214.moerise.domain.BoughView
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
fun StarMapScreen(mobile: MobileController, strings: Strings,
    onMenu: () -> Unit, onSearch: () -> Unit, onTag: ((String) -> Unit)? = null) {
    val connection by mobile.session.state.collectAsState()
    StarMapScreen(mobile.stars, mobile.session.core, connection.profile?.stargazingEnabled != false,
        strings, onMenu, onSearch, connection.profile?.timezone ?: "UTC", onTag)
}

@Composable
internal fun StarMapScreen(controller: StarMapController, core: CoreClient?, enabled: Boolean, strings: Strings,
    onMenu: () -> Unit, onSearch: () -> Unit, timezone: String = "UTC", onTag: ((String) -> Unit)? = null) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    val mapFocus = remember { FocusRequester() }
    val dark = LocalMoeriseColors.current.dark
    val palette = remember(dark) { BoughPalette(dark) }
    val map = state.snapshot
    val growth = remember(map?.layoutVersion) { Animatable(1f) }
    var animation by remember { mutableStateOf<Job?>(null) }
    val stopMotion: () -> Unit = {
        animation?.cancel()
        if (growth.value != 1f) scope.launch { growth.snapTo(1f) }
    }
    fun moveTo(target: BoughView, after: () -> Unit = {}) {
        stopMotion()
        val start = state.view ?: target
        animation = scope.launch {
            Animatable(0f).animateTo(1f, tween(340, easing = FastOutSlowInEasing)) {
                controller.camera(target.copy(x = inkMix(start.x, target.x, value.toDouble()),
                    y = inkMix(start.y, target.y, value.toDouble()), scale = inkMix(start.scale, target.scale, value.toDouble())))
            }
            after()
        }
    }
    val closeReader: () -> Unit = { controller.closeReader(); mapFocus.requestFocus() }
    PlatformMapFullscreen(state.fullScreen)
    PlatformBackHandler(state.selected != null) { closeReader() }
    val message = when {
        !enabled || state.status == "disabled" -> strings.text("折枝已关闭。", "Bough is disabled.")
        state.error != null -> mapError(state.error!!, strings)
        state.status == "empty" -> strings.text("还没有可显示的笔记。", "No notes to display yet.")
        state.loading && map == null -> strings.text("正在加载折枝…", "Loading Bough…")
        else -> null
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding().testTag("map_page")) {
        if (!state.fullScreen) WebToolbar(strings, onMenu, onSearch)
        Column(Modifier.fillMaxWidth().weight(1f).then(
            if (state.fullScreen) Modifier else Modifier.padding(horizontal = 16.dp, vertical = 16.dp)),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!state.fullScreen) Text(strings.text("折枝", "Bough"), style = MaterialTheme.typography.titleLarge)
            BoxWithConstraints(Modifier.fillMaxSize().drawerGestureRegion()) {
                val readerHeight = minOf(maxHeight * .65f, 544.dp)
                val wideReader = maxWidth > 900.dp
                Surface(Modifier.fillMaxSize(), color = Color(inkAlpha(palette.paper, 1.0))) {
                    BoughCanvas(state, strings, dark, growth.value.toDouble(), mapFocus, controller::size,
                        onTransform = { factor, x, y, dx, dy ->
                            if (animation?.isActive == true) stopMotion()
                            controller.transform(factor, x, y, dx, dy)
                        },
                        onGroup = { controller.group(it)?.let { target -> moveTo(target) } },
                        onPick = controller::select, onFit = { stopMotion(); controller.fit() },
                        onRefresh = controller::refresh, onDrawn = controller::drawn)
                }
                if (enabled && state.status != "disabled") {
                    Row(Modifier.align(Alignment.TopEnd).padding(8.dp)) {
                        BoughTool("M3 12h4m10 0h4M12 3v4m0 10v4M18 12a6 6 0 1 1-12 0 6 6 0 0 1 12 0",
                            strings.text("全图复位", "Reset view"), "map_fit", map?.bounds != null) {
                            stopMotion()
                            controller.fit()
                        }
                        BoughTool("M3 12a9 9 0 1 0 4-7.5L3 8m0-5v5h5m3 1 5 3-5 3Z",
                            strings.text("生长重演", "Replay growth"), "map_replay", map?.bounds != null) {
                            animation?.cancel()
                            animation = scope.launch {
                                growth.snapTo(0f)
                                growth.animateTo(1f, tween(2200, easing = LinearEasing))
                            }
                        }
                        BoughTool("M21 12a9 9 0 1 1-2.64-6.36L21 8M21 3v5h-5",
                            strings.text("刷新折枝", "Refresh Bough"), "map_rebuild", !state.loading && !state.posting,
                            controller::rebuild)
                        BoughTool("M8 3H3v5M16 3h5v5M21 16v5h-5M8 21H3v-5",
                            if (state.fullScreen) strings.text("退出全屏", "Exit fullscreen") else strings.text("全屏预览", "Fullscreen"),
                            "map_fullscreen", onClick = controller::fullScreen)
                    }
                }
                if (map != null && map.years.size > 1) {
                    Surface(Modifier.align(Alignment.BottomCenter).padding(12.dp),
                        color = MoeriseColors.Surface, shape = RoundedCornerShape(40.dp)) {
                        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp)) {
                            for (year in listOf(null) + map.years) {
                                FilterChip(selected = state.focusYear == year,
                                    onClick = { stopMotion(); controller.year(year) },
                                    modifier = Modifier.padding(horizontal = 2.dp).testTag("bough_year_${year ?: "all"}"),
                                    label = { Text(year?.toString() ?: strings.text("全岁", "All years")) },
                                    shape = RoundedCornerShape(32.dp), border = null)
                            }
                        }
                    }
                }
                if (message != null) Surface(Modifier.align(Alignment.BottomStart).padding(12.dp),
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
                    onEcho = { point ->
                        controller.showEcho(point)?.let { target -> moveTo(target) { controller.select(point.name) } }
                    })
            }
        }
    }
}

@Composable
private fun BoughReader(state: StarMapState, core: CoreClient?, strings: Strings, timezone: String,
    onClose: () -> Unit, onTag: ((String) -> Unit)?, modifier: Modifier, onEcho: (BoughPoint) -> Unit) {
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
    val date = (state.reader?.createTime ?: point.createTime).takeIf { it.isNotBlank() }
    Surface(modifier, color = MoeriseColors.Surface, shape = RoundedCornerShape(16.dp), shadowElevation = 8.dp) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 18.dp, top = 4.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (date != null) Text(displayNoteDate(date, timezone, strings.text("zh", "en") == "en"),
                    style = MaterialTheme.typography.bodySmall, color = MoeriseColors.Muted, modifier = Modifier.weight(1f))
                else Spacer(Modifier.weight(1f))
                IconButton(onClick = onClose, modifier = Modifier.size(44.dp).testTag("map_close_reader")) {
                    WebIcon(WebIcon.Close, strings.text("关闭阅读卡", "Close reader"))
                }
            }
            key(selected) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)
                    .padding(bottom = 16.dp).testTag("map_reader"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val note = state.reader
                    if (note != null) {
                        val presentation = rememberNotePresentation(note.content, note.tags)
                        if (presentation.body.isNotBlank()) MarkdownBody(presentation.body, note = note, core = core,
                            tags = presentation.inlineTags, onTag = onTag)
                        NoteAttachments(note, core, strings)
                        NoteTags(presentation.tags, onTag = onTag)
                    }
                    if (state.reading) Text(strings.text("正在读取笔记…", "Loading note…"))
                    state.readerError?.let { Text(editorError(it, strings), color = MaterialTheme.colorScheme.error) }
                    if (echoes.isNotEmpty()) {
                        Text(strings.text("岁月回响", "Echoes"), style = MaterialTheme.typography.titleSmall)
                        for (echo in echoes) TextButton(onClick = { onEcho(echo) }, modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 6.dp)) {
                            Text(echo.excerpt.ifBlank { echo.tags.joinToString(" ") { "#$it" } }
                                .ifBlank { strings.text("附件笔记", "Attachment note") }, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BoughTool(path: String, label: String, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    val shape = remember(path) { PathParser().parsePathString(path).toPath() }
    val tint = MoeriseColors.Ink
    IconButton(onClick, Modifier.size(44.dp).testTag(tag).semantics {
        contentDescription = label
    }, enabled = enabled) {
        Canvas(Modifier.size(18.dp)) {
            withTransform({ scale(size.width / 24f, size.height / 24f, pivot = androidx.compose.ui.geometry.Offset.Zero) }) {
                drawPath(shape, tint.copy(alpha = if (enabled) .84f else .35f),
                    style = Stroke(width = 1.6f, cap = StrokeCap.Round, join = StrokeJoin.Round))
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
