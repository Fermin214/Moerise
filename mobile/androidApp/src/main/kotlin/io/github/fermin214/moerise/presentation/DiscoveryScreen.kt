package io.github.fermin214.moerise.presentation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.fermin214.moerise.domain.Note
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs

private const val immersiveHint = "immersive-reading-hint-seen"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DiscoveryScreen(page: String, mobile: MobileController, strings: Strings,
    onMenu: () -> Unit, onSearch: () -> Unit, onWalk: (Note) -> Unit, onSettings: () -> Unit,
    onCompose: (() -> Unit)? = null, onTag: ((String) -> Unit)? = null, composerEcho: Boolean = false) {
    val review by mobile.review.state.collectAsState()
    val walk by mobile.walk.state.collectAsState()
    val connection by mobile.session.state.collectAsState()
    val isReview = page == "review"
    val batch = review.batch
    val count = batch?.items?.size ?: 0
    val reviewItem = batch?.items?.getOrNull(review.position)
    val note = if (isReview) reviewItem?.note?.takeUnless { reviewItem.unavailable } else walk.result?.item?.note
    val timezone = if (isReview) batch?.timezone.orEmpty() else connection.profile?.timezone ?: "UTC"
    val date = note?.let { displayNoteDay(it.createTime, timezone, strings.text("zh", "en") == "en") }.orEmpty()
    val hasPage = if (isReview) reviewItem != null else note != null
    val progress = if (isReview) "${review.position + 1} / $count"
        else strings.text("第 ${walk.cursor + 1} 步", "Step ${walk.cursor + 1}")
    val title = if (isReview) strings.text("回顾", "Review") else strings.text("漫步", "Walk")
    val reduced = LocalReducedMotion.current
    val duration = if (reduced) 80 else 180
    val searchOpen = LocalWebSearchOpen.current
    var immersive by remember(page, connection.profile?.accountKey) { mutableStateOf(false) }
    val context = LocalContext.current
    val preferences = remember(context) { context.getSharedPreferences("ui-preferences", android.content.Context.MODE_PRIVATE) }
    var hintSeen by remember(preferences) { mutableStateOf(preferences.getBoolean(immersiveHint, false)) }
    val haptic = rememberMoeriseHaptic()
    var turnDirection by remember(page) { mutableIntStateOf(1) }
    val readingScope = rememberCoroutineScope()
    var hintTurn by remember(page, connection.profile?.accountKey) { mutableStateOf<Job?>(null) }
    fun finishHint() {
        if (!hintSeen) {
            hintSeen = true
            preferences.edit().putBoolean(immersiveHint, true).apply()
        }
    }
    fun selectReview(index: Int) {
        if (index != review.position) { haptic(); mobile.review.select(index) }
    }
    fun turn(direction: Int): Boolean {
        turnDirection = direction
        if (isReview) {
            if (count < 2) return false
            selectReview((review.position + direction + count) % count)
        } else if (direction < 0) {
            if (walk.cursor <= 0) return false
            haptic(); mobile.walk.previous()
        } else {
            if (walk.loading || walk.result?.exhausted != false || !walk.offline && walk.embeddingEnabled != true) return false
            haptic(); mobile.walk.next()
        }
        return true
    }
    fun gesture(direction: Int) {
        if (direction == 0) {
            if (immersive) { hintTurn?.cancel(); finishHint() }
            immersive = !immersive
        } else {
            val from = if (isReview) mobile.review.state.value.position else mobile.walk.state.value.cursor
            val turned = turn(direction)
            if (immersive && turned && !hintSeen) {
                hintTurn?.cancel()
                hintTurn = readingScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    if (isReview) mobile.review.state.first { it.position != from }
                    else mobile.walk.state.first { it.cursor >= 0 && it.cursor != from }
                    if (immersive) finishHint()
                }
            }
            immersive = true
        }
    }
    LaunchedEffect(hasPage) {
        if (!hasPage) { hintTurn?.cancel(); immersive = false }
    }
    PlatformBackHandler(immersive) { hintTurn?.cancel(); finishHint(); immersive = false }
    val error = if (isReview) review.error else walk.configurationError ?: walk.error
    val disabled = !isReview && (!walk.offline && walk.embeddingEnabled == false || error == "EMBEDDING_DISABLED")
    val canStartWalk = !disabled && !isReview && (walk.offline || walk.embeddingEnabled == true)
    val canReplaceSeed = canStartWalk && walk.seedUnavailable && !walk.loading
    val retry = when {
        disabled || error == null -> null
        isReview -> mobile.review::refresh
        walk.configurationError != null -> mobile.walk::retryConfiguration
        walk.retry != null && !walk.seedUnavailable -> mobile.walk::retry
        else -> null
    }
    val message = when {
        disabled -> strings.text("请在设置中启用 Embedding，再开始漫步。", "Enable embeddings in Settings before starting a walk.")
        error != null -> discoveryError(error, strings)
        isReview && !hasPage && review.loading -> strings.text("正在加载回顾…", "Loading review…")
        isReview && batch?.items?.isEmpty() == true -> strings.text("今天没有可回顾的旧笔记。", "No old notes to review today.")
        !isReview && !hasPage && (walk.loading || walk.initialConfigurationLoading) -> strings.text("翻找中…", "Looking…")
        !isReview && walk.result?.exhausted == true -> if (hasPage) strings.text("能走的路都走完了。", "You've reached the end of this walk.")
            else strings.text("没有可漫步的笔记。", "No notes available for a walk.")
        else -> null
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding().testTag("${page}_page"), horizontalAlignment = Alignment.CenterHorizontally) {
        AnimatedVisibility(!immersive, enter = fadeIn(tween(duration)), exit = fadeOut(tween(duration))) {
            WebToolbar(strings, onMenu, onSearch, title = title, onCompose = onCompose, composerEcho = composerEcho)
        }
        if (hasPage) {
            val key = if (isReview) "${batch?.id}:${review.position}" else note?.name.orEmpty()
            ReadingPage(key, turnDirection, immersive, !searchOpen, Modifier.weight(1f), ::gesture) {
                if (note == null) {
                    DiscoveryMessage(strings.text("这条笔记已不存在或无法访问。", "This note was deleted or is no longer accessible."))
                } else {
                    val presentation = rememberNotePresentation(note.content, note.tags)
                    MarkdownBody(presentation.body, note = note, core = mobile.session.core, tags = presentation.inlineTags,
                        onTag = onTag, strings = strings)
                    NoteAttachments(note, mobile.session.core, strings)
                    AnimatedVisibility(!immersive, enter = fadeIn(tween(duration)), exit = fadeOut(tween(duration))) {
                        FlowRow(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Box(Modifier.weight(1f)) { NoteTags(presentation.tags, plain = true, onTag = onTag) }
                            Text(date, color = MoeriseColors.InkColophon, style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.align(Alignment.CenterVertically).testTag("discovery_date"))
                        }
                    }
                }
            }
        } else Box(Modifier.weight(1f).fillMaxWidth())

        AnimatedVisibility(!immersive && (hasPage || canReplaceSeed), enter = fadeIn(tween(duration)), exit = fadeOut(tween(duration))) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                walk.result?.warnings?.takeUnless { isReview }?.distinct()?.forEach { DiscoveryMessage(discoveryError(it, strings)) }
                if (hasPage && message != null) DiscoveryState(message, error != null && !disabled, disabled, strings, onSettings, retry)
                HorizontalDivider(color = MoeriseColors.Line)
                Row(Modifier.widthIn(max = 800.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (isReview) {
                        FlowRow(Modifier.weight(1f)) {
                            repeat(count) { index ->
                                val selected = index == review.position
                                Box(Modifier.size(if (selected) 22.dp else 15.dp, 44.dp).testTag("review_item_$index")
                                    .semantics { contentDescription = strings.text("第 ${index + 1} / $count 条", "Note ${index + 1} of $count") }
                                    .selectable(selected, role = Role.RadioButton) { selectReview(index) }, contentAlignment = Alignment.Center) {
                                    Box(Modifier.size(if (selected) 16.dp else 5.dp, 5.dp).background(
                                        if (selected) MoeriseColors.Accent else MoeriseColors.FieldBorder.copy(alpha = .45f), RoundedCornerShape(4.dp)))
                                }
                            }
                        }
                        if (note?.state == "NORMAL") ReadingAction(strings.text("从这条漫步", "Walk from here"),
                            { onWalk(note) }, Modifier.testTag("review_walk"))
                        WebAction(strings.text("下一条", "Next note"), { turn(1) }, Modifier.testTag("review_next"), enabled = count > 1)
                    } else {
                        if (hasPage) Text(progress, Modifier.weight(1f), color = MoeriseColors.InkColophon, style = MaterialTheme.typography.labelSmall)
                        else Spacer(Modifier.weight(1f))
                        ReadingAction(strings.text("换一条路", "New path"), { mobile.walk.start() }, Modifier.testTag("walk_new"),
                            enabled = canStartWalk)
                        if (hasPage) WebAction(strings.text("继续漫步", "Continue walk"), { turn(1) }, Modifier.testTag("walk_next"),
                            enabled = !walk.loading && walk.result?.exhausted == false && canStartWalk)
                    }
                }
            }
        }
        AnimatedVisibility(immersive && hasPage, enter = fadeIn(tween(duration)), exit = fadeOut(tween(duration))) {
            Column(Modifier.widthIn(max = 800.dp).fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!hintSeen) Text(strings.text("轻点两侧或滑动翻页 · 点中央唤回菜单", "Tap the sides or swipe to turn · Tap the center for menus"),
                    Modifier.testTag("immersive_hint"), color = MoeriseColors.InkColophon.copy(alpha = .75f), style = MaterialTheme.typography.labelSmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(date, Modifier.testTag("immersive_date"), color = MoeriseColors.InkColophon.copy(alpha = .66f), style = MaterialTheme.typography.labelSmall)
                    Text(progress, color = MoeriseColors.InkColophon.copy(alpha = .66f), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
    if (!hasPage && message != null) Box(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
        DiscoveryState(message, error != null && !disabled, disabled, strings, onSettings, retry)
    }
}

@Composable
private fun ReadingPage(key: String, direction: Int, immersive: Boolean, gestures: Boolean, modifier: Modifier,
    onGesture: (Int) -> Unit, piece: @Composable () -> Unit) {
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var pieceBounds by remember(key) { mutableStateOf<Rect?>(null) }
    val selectedGesture by rememberUpdatedState(onGesture)
    val motion = remember { Animatable(1f) }
    var displayed by remember { mutableStateOf(key) }
    val reduced = LocalReducedMotion.current
    LaunchedEffect(key, reduced) {
        if (displayed != key) {
            displayed = key
            motion.snapTo(0f)
            motion.animateTo(1f, tween(if (reduced) 80 else 160))
        }
    }
    BoxWithConstraints(modifier.fillMaxWidth().testTag("reading_page").drawerGestureRegion()
        .onGloballyPositioned { coordinates = it }
        .pointerInput(immersive, gestures) {
            if (!gestures) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (down.isConsumed) return@awaitEachGesture
                var horizontal = false
                val slop = viewConfiguration.touchSlop
                val inPiece = pieceBounds?.contains(coordinates?.localToRoot(down.position) ?: down.position) == true
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.changes.count { it.pressed } > 1) break
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed) break
                    val distance: Offset = change.position - down.position
                    if (!horizontal && abs(distance.y) > slop && abs(distance.y) >= abs(distance.x)) break
                    if (abs(distance.x) > slop && abs(distance.x) > abs(distance.y)) horizontal = true
                    if (!change.pressed) {
                        if (horizontal && abs(distance.x) >= minOf(72.dp.toPx(), size.width / 4f)) {
                            change.consume()
                            selectedGesture(if (distance.x < 0) 1 else -1)
                        } else if (!horizontal && abs(distance.y) <= slop &&
                            change.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis && (immersive || !inPiece)) {
                            change.consume()
                            val fraction = down.position.x / size.width.coerceAtLeast(1)
                            selectedGesture(if (!immersive || fraction in 0.28f..0.72f) 0 else if (fraction < .28f) -1 else 1)
                        }
                        break
                    }
                    if (horizontal) change.consume()
                }
            }
        }, contentAlignment = Alignment.TopCenter) {
        val viewport = maxHeight
        key(key) {
            Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().fillMaxHeight().verticalScroll(rememberScrollState())
                .heightIn(min = viewport).padding(horizontal = 24.dp, vertical = 12.dp), verticalArrangement = ReadingPlacement) {
                Column(Modifier.fillMaxWidth().onGloballyPositioned { pieceBounds = it.boundsInRoot() }.graphicsLayer {
                    alpha = motion.value
                    if (!reduced) translationX = 12.dp.toPx() * direction * (1f - motion.value)
                }, verticalArrangement = Arrangement.spacedBy(8.dp)) { piece() }
            }
        }
    }
}

private object ReadingPlacement : Arrangement.Vertical {
    override fun Density.arrange(totalSize: Int, sizes: IntArray, outPositions: IntArray) {
        outPositions[0] = ((totalSize - sizes[0]) * .4f).toInt().coerceAtLeast(0)
    }
}

@Composable
private fun ReadingAction(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    TextButton(onClick, modifier, enabled = enabled, colors = ButtonDefaults.textButtonColors(contentColor = MoeriseColors.Muted)) { Text(text) }
}

@Composable
private fun DiscoveryState(message: String, error: Boolean, settings: Boolean, strings: Strings,
    onSettings: () -> Unit, retry: (() -> Unit)?) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        DiscoveryMessage(message, error, Modifier.testTag(if (error) "discovery_error" else "discovery_message"))
        if (settings) ReadingAction(strings.text("打开设置", "Open Settings"), onSettings, Modifier.testTag("walk_settings"))
        else if (retry != null) ReadingAction(strings.text("重试", "Retry"), retry, Modifier.testTag("discovery_retry"))
    }
}

@Composable
private fun DiscoveryMessage(text: String, error: Boolean = false, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.bodySmall,
        color = if (error) MaterialTheme.colorScheme.error else MoeriseColors.Muted,
        modifier = modifier.semantics { liveRegion = if (error) LiveRegionMode.Assertive else LiveRegionMode.Polite })
}

fun discoveryError(code: String, strings: Strings): String = when (code) {
    "EMBEDDING_DISABLED" -> strings.text("请在设置中启用 Embedding。", "Enable embeddings in Settings.")
    "EMBEDDING_UNAVAILABLE" -> strings.text("Embedding 暂时无法连接，请重试或在设置中检查连接。", "The embedding service is unavailable. Retry or check the connection in Settings.")
    "EMBEDDING_RATE_LIMITED" -> strings.text("Embedding 调用受限，请稍后重试。", "Embedding requests are rate limited. Please try again later.")
    "EMBEDDING_PROTOCOL" -> strings.text("Embedding 返回格式或维度与配置不符，请在设置中检查连接。", "The embedding response format or dimensions do not match. Check the connection in Settings.")
    "INDEX_NOT_READY" -> strings.text("语义索引尚未就绪，请在设置中查看构建进度后重试。", "The semantic index is not ready. Check its progress in Settings.")
    "NO_SOURCE_VECTORS" -> strings.text("这条笔记没有可用的正文向量，请从其他笔记开始。", "This note has no usable text embedding. Start from another note.")
    "SEMANTIC_UNAVAILABLE" -> strings.text("语义索引暂时不可用，请稍后重试。", "The semantic index is unavailable. Please try again later.")
    "WALK_ARCHIVED" -> strings.text("归档笔记不参与漫步，请选择其他笔记。", "Archived notes are excluded from walks. Choose another note.")
    "SOURCE_NOT_FOUND" -> strings.text("这条笔记已不存在或无法访问。", "This note was deleted or is no longer accessible.")
    "SOURCE_CHANGED" -> strings.text("笔记发生了变化，请重新读取。", "This note changed. Read it again.")
    "WALK_INTERRUPTED" -> strings.text("漫步读取已中断，可以重试。", "The walk was interrupted. You can retry.")
    "WALK_RESOURCE_LIMIT", "RESOURCE_LIMIT" -> strings.text("漫步暂时达到技术资源限制，请重试。", "The walk reached a resource limit. Please try again.")
    "WALK_RESPONSE_INVALID" -> strings.text("服务返回的漫步内容不完整，请重试。", "The walk response is incomplete. Please try again.")
    "REVIEW_RESPONSE_INVALID" -> strings.text("服务返回的回顾内容不完整，请重试。", "The review response is incomplete. Please try again.")
    "REQUEST_TIMEOUT" -> strings.text("读取超时，请重试。", "Reading timed out. Please try again.")
    else -> connectionError(code, strings)
}
