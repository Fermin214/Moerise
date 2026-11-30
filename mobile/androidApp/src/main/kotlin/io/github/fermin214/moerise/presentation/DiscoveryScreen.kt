package io.github.fermin214.moerise.presentation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.github.fermin214.moerise.domain.Note
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs

private const val immersiveHint = "immersive-reading-hint-seen"
private val readingHeaderHeight = 56.dp
private val readingFooterHeight = 64.dp
private val readingFeatherHeight = 12.dp

private data class PageSnapshot(val key: String, val note: Note?, val date: String, val position: Int)
private data class PageDestination(
    val page: PageSnapshot,
    val available: () -> Boolean = { true },
    val commit: (() -> Boolean)? = null,
)
private data class PageCover(val from: PageSnapshot, val destination: PageDestination, val direction: Int)

private class ReadingTurn(private val scope: CoroutineScope) {
    var width by mutableIntStateOf(0)
    var cover by mutableStateOf<PageCover?>(null)
        private set
    var distance by mutableFloatStateOf(0f)
        private set
    var waiting by mutableStateOf<PageSnapshot?>(null)
    private var settling = false
    val busy get() = cover != null || waiting != null

    fun begin(from: PageSnapshot, destination: PageDestination, direction: Int): Boolean {
        if (cover != null || width == 0 || from.key == destination.page.key) return false
        if (waiting?.let { direction >= 0 || it.key != from.key } == true) return false
        cover = PageCover(from, destination, direction)
        return true
    }

    fun drag(pixels: Float) {
        if (!settling) distance = pixels.coerceIn(0f, width.toFloat())
    }

    fun settle(complete: Boolean, reduced: Boolean, onCommitted: () -> Unit) {
        val turn = cover ?: return
        if (settling) return
        settling = true
        scope.launch {
            suspend fun move(target: Float) {
                if (reduced) distance = target
                else animate(distance, target, animationSpec = MoeriseMotion.flip) { value, _ ->
                    if (cover === turn) distance = value
                }
            }
            val forward = complete && turn.destination.available()
            move(if (forward) width.toFloat() else 0f)
            if (cover !== turn) return@launch
            if (forward && turn.destination.commit?.invoke() != false) {
                onCommitted()
                if (turn.destination.commit == null) synchronize(turn.destination.page)
            } else {
                if (forward) move(0f)
                if (cover === turn) synchronize(null)
            }
        }
    }

    fun synchronize(page: PageSnapshot?) {
        if (cover == null || cover?.from?.key == page?.key) return
        cover = null
        distance = 0f
        settling = false
    }

    fun cancelDrag() {
        if (!settling) synchronize(null)
    }
}

private enum class ReadingLayer { Canvas, Controls, Colophon, Status, FooterPaper }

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
    fun snapshot(key: String, content: Note?, position: Int) = PageSnapshot(key, content,
        content?.let { displayNoteDay(it.createTime, timezone, strings.text("zh", "en") == "en") }.orEmpty(), position)
    val hasPage = if (isReview) reviewItem != null else note != null
    val current = when {
        !hasPage -> null
        isReview -> snapshot("${batch?.id}:${review.position}", note, review.position)
        else -> snapshot("${walk.cursor}:${note?.name}", note, walk.cursor)
    }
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
    val reserveHint = remember(preferences) { !hintSeen }
    val haptic = rememberMoeriseHaptic()
    val readingScope = rememberCoroutineScope()
    val reading = remember(page, connection.profile?.accountKey) { ReadingTurn(readingScope) }
    fun finishHint() {
        if (!hintSeen) {
            hintSeen = true
            preferences.edit().putBoolean(immersiveHint, true).apply()
        }
    }
    fun reviewDestination(index: Int): PageDestination? {
        val item = batch?.items?.getOrNull(index) ?: return null
        return PageDestination(snapshot("${batch.id}:$index", item.note.takeUnless { item.unavailable }, index)) {
            val latest = mobile.review.state.value
            if (latest.batch != batch || latest.position != review.position) false
            else { mobile.review.select(index); true }
        }
    }
    fun destination(direction: Int, from: PageSnapshot): PageDestination? {
        if (isReview) return if (count < 2) null else reviewDestination((review.position + direction + count) % count)
        if (direction < 0 && reading.waiting?.key == from.key) {
            val source = walk.history.getOrNull(from.position) ?: return null
            if (source.item?.note?.name != from.note?.name) return null
            val index = from.position - 1
            val previous = walk.history.getOrNull(index) ?: return null
            val previousNote = previous.item?.note ?: return null
            fun ownsHistory(): Boolean {
                val latest = mobile.walk.state.value
                return latest.cursor in from.position..(from.position + 1) &&
                    latest.history.getOrNull(from.position)?.path == source.path && latest.history.getOrNull(index) == previous
            }
            return PageDestination(snapshot("$index:${previousNote.name}", previousNote, index), available = ::ownsHistory) {
                (ownsHistory() && mobile.walk.commitHistory(index, previous)).also { if (it) reading.waiting = null }
            }
        }
        val next = mobile.walk.adjacent(direction) ?: return null
        val nextNote = next.item?.note ?: return null
        val position = walk.cursor + direction
        fun ownsSource(): Boolean {
            val latest = mobile.walk.state.value
            return latest.cursor == walk.cursor && latest.result?.path == walk.result?.path
        }
        return PageDestination(snapshot("$position:${nextNote.name}", nextNote, position),
            available = { ownsSource() && mobile.walk.adjacent(direction) == next }) {
            ownsSource() && mobile.walk.commitAdjacent(direction, next)
        }
    }
    fun completeTurn() {
        if (immersive) finishHint()
    }
    fun settleTurn(complete: Boolean) {
        if (complete) {
            val cover = reading.cover
            if (reading.waiting != null && cover?.direction == -1 && cover.destination.available()) mobile.walk.cancelAdvance()
            haptic()
        }
        reading.settle(complete, reduced, ::completeTurn)
    }
    fun requestAdvance(from: PageSnapshot, request: () -> Boolean) {
        if (!reading.busy && request()) reading.waiting = from
    }
    fun turn(direction: Int) {
        val from = reading.waiting ?: current ?: return
        val target = destination(direction, from)
        if (target != null) {
            if (reading.begin(from, target, direction)) settleTurn(true)
        } else if (!isReview && direction > 0 && !walk.loading && walk.result?.exhausted == false &&
            (walk.offline || walk.embeddingEnabled != false)) {
            if (reading.busy) return
            haptic()
            requestAdvance(from, mobile.walk::next)
        }
    }
    LaunchedEffect(reading, current?.key, walk, reading.waiting, reading.cover) {
        if (!isReview && walk != mobile.walk.state.value) return@LaunchedEffect
        val pending = reading.waiting
        if (current == null) {
            reading.waiting = null
            reading.synchronize(null)
            immersive = false
        } else if (pending != null) {
            if (reading.cover == null && (current.key != pending.key || !walk.loading)) {
                reading.waiting = null
                if (current.key != pending.key && reading.begin(pending, PageDestination(current), 1))
                    reading.settle(true, reduced, ::completeTurn)
            }
        } else if (reading.cover?.destination?.commit != null) {
            reading.synchronize(current)
        }
    }
    val error = if (isReview) review.error else walk.error
    val embeddingCheckError = walk.embeddingCheckError.takeUnless { isReview || walk.offline }
    val disabled = !isReview && !walk.offline && (walk.embeddingEnabled == false || error == "EMBEDDING_DISABLED")
    val openEmbeddingSettings = disabled && embeddingCheckError == null
    val showError = embeddingCheckError != null || error != null && !disabled
    val canStartWalk = !disabled && !isReview
    val canReplaceSeed = canStartWalk && walk.seedUnavailable && !walk.loading
    val walkRetry = walk.retry
    val retry: (() -> Unit)? = when {
        embeddingCheckError != null -> mobile.walk::checkEmbedding
        disabled || error == null -> null
        isReview -> mobile.review::refresh
        walkRetry != null && !walk.seedUnavailable -> {
            {
                if (walkRetry.start || current == null) mobile.walk.retry()
                else requestAdvance(current, mobile.walk::retry)
            }
        }
        else -> null
    }
    val message = when {
        embeddingCheckError != null -> discoveryError(embeddingCheckError, strings)
        disabled -> strings.text("请在设置中启用 Embedding，再开始漫步。", "Enable embeddings in Settings before starting a walk.")
        error != null -> discoveryError(error, strings)
        isReview && !hasPage && review.loading -> strings.text("正在加载回顾…", "Loading review…")
        isReview && batch?.items?.isEmpty() == true -> strings.text("今天没有可回顾的旧笔记。", "No old notes to review today.")
        !isReview && walk.result?.exhausted == true -> if (hasPage) strings.text("能走的路都走完了。", "You've reached the end of this walk.")
            else strings.text("没有可漫步的笔记。", "No notes available for a walk.")
        else -> null
    }

    val warnings = if (isReview) emptyList() else walk.result?.warnings.orEmpty().distinct()
    ReadingLayers(Modifier.fillMaxSize().safeDrawingPadding().testTag("${page}_page"),
        showControls = !immersive && (hasPage || canReplaceSeed), showColophon = immersive && hasPage, duration = duration,
        status = if (hasPage && (message != null || warnings.isNotEmpty())) {
            {
                Column {
                    PaperFeather(readingFeatherHeight)
                    Column(Modifier.fillMaxWidth().background(MoeriseColors.ScrollPaper).padding(horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        warnings.forEach { DiscoveryMessage(discoveryError(it, strings)) }
                        if (message != null) DiscoveryState(message, showError, openEmbeddingSettings, strings, onSettings, retry,
                            actionsEnabled = !immersive)
                    }
                }
            }
        } else null,
        controls = {
            Row(Modifier.widthIn(max = 800.dp).fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (isReview) {
                    Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                        repeat(count) { index ->
                            val selected = index == review.position
                            Box(Modifier.size(if (selected) 22.dp else 15.dp, 44.dp).testTag("review_item_$index")
                                .semantics { contentDescription = strings.text("第 ${index + 1} / $count 条", "Note ${index + 1} of $count") }
                                .selectable(selected, enabled = !immersive, role = Role.RadioButton) {
                                    val target = reviewDestination(index)
                                    if (current != null && target != null &&
                                        reading.begin(current, target, if (index < review.position) -1 else 1)) settleTurn(true)
                                }, contentAlignment = Alignment.Center) {
                                Box(Modifier.size(if (selected) 16.dp else 5.dp, 5.dp).background(
                                    if (selected) MoeriseColors.Accent else MoeriseColors.FieldBorder.copy(alpha = .45f), RoundedCornerShape(4.dp)))
                            }
                        }
                    }
                    if (note?.state == "NORMAL") ReadingAction(strings.text("从这条漫步", "Walk from here"),
                        { onWalk(note) }, Modifier.testTag("review_walk"), enabled = !immersive)
                    WebAction(strings.text("下一条", "Next note"), { turn(1) }, Modifier.testTag("review_next"), enabled = !immersive && count > 1)
                } else {
                    if (hasPage) Text(progress, Modifier.weight(1f), color = MoeriseColors.InkColophon, style = MaterialTheme.typography.labelSmall)
                    else Spacer(Modifier.weight(1f))
                    ReadingAction(strings.text("换一条路", "New path"), { mobile.walk.start() }, Modifier.testTag("walk_new"),
                        enabled = !immersive && canStartWalk)
                    if (hasPage) WebAction(strings.text("继续漫步", "Continue walk"), { turn(1) }, Modifier.testTag("walk_next"),
                        enabled = !immersive && !walk.loading && walk.result?.exhausted == false && canStartWalk)
                }
            }
        },
        colophon = {
            Column(Modifier.widthIn(max = 800.dp).fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (reserveHint) Text(strings.text("轻点两侧或滑动翻页 · 点中央唤回菜单", "Tap the sides or swipe to turn · Tap the center for menus"),
                    if (!hintSeen) Modifier.testTag("immersive_hint") else Modifier.graphicsLayer { alpha = 0f }.clearAndSetSemantics {},
                    color = MoeriseColors.InkColophon.copy(alpha = .75f), style = MaterialTheme.typography.labelSmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
                    val shown = reading.cover?.from ?: reading.waiting ?: current
                    val step = (shown?.position ?: 0) + 1
                    val caption = if (isReview) "$step / $count" else strings.text("第 $step 步", "Step $step")
                    Text(shown?.date.orEmpty(),
                        Modifier.weight(2f).testTag("immersive_date"), color = MoeriseColors.InkColophon.copy(alpha = .66f),
                        style = MaterialTheme.typography.labelSmall)
                    Text(caption, Modifier.weight(1f).testTag("immersive_progress"), color = MoeriseColors.InkColophon.copy(alpha = .66f),
                        style = MaterialTheme.typography.labelSmall, textAlign = androidx.compose.ui.text.style.TextAlign.End)
                }
            }
        },
    ) { bottomPadding ->
      Box(Modifier.fillMaxSize()) {
        if (current != null) {
            val readingFrom = reading.waiting ?: current
            ReadingPage(readingFrom, reading, immersive, !searchOpen, bottomPadding,
                onDragStart = { direction -> destination(direction, readingFrom)?.let { reading.begin(readingFrom, it, direction) } == true },
                onDragEnd = { direction, started, complete ->
                    if (complete) immersive = true
                    if (started) settleTurn(complete) else if (complete) turn(direction)
                },
                onTap = { direction ->
                    if (direction == 0) {
                        if (immersive) finishHint()
                        immersive = !immersive
                    } else turn(direction)
                },
            ) { snapshot, active ->
                val metadataAlpha by animateFloatAsState(if (immersive) 0f else 1f, tween(duration), label = "reading metadata")
                val metadata = Modifier.graphicsLayer { alpha = metadataAlpha }
                    .then(if (immersive || !active) Modifier.semantics { hideFromAccessibility() } else Modifier)
                val pageNote = snapshot.note
                if (pageNote == null) {
                    DiscoveryMessage(strings.text("这条笔记已不存在或无法访问。", "This note was deleted or is no longer accessible."))
                } else {
                    val presentation = rememberNotePresentation(pageNote.content, pageNote.tags)
                    SelectionContainer {
                        MarkdownBody(presentation.body, note = pageNote, core = mobile.session.core, tags = presentation.inlineTags,
                            onTag = onTag.takeIf { active }, strings = strings)
                    }
                    NoteAttachments(pageNote, mobile.session.core, strings)
                    FlowRow(metadata.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(Modifier.weight(1f)) { NoteTags(presentation.tags, plain = true, onTag = onTag.takeIf { !immersive && active }) }
                        Text(snapshot.date, color = MoeriseColors.InkColophon, style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.align(Alignment.CenterVertically).testTag("discovery_date"))
                    }
                }
            }
        } else if (message != null) Box(Modifier.fillMaxSize().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
            DiscoveryState(message, showError, openEmbeddingSettings, strings, onSettings, retry)
        }

        AnimatedVisibility(!immersive, Modifier.align(Alignment.TopCenter), enter = fadeIn(tween(duration)), exit = fadeOut(tween(duration))) {
            Column {
                WebToolbar(strings, onMenu, onSearch, Modifier.background(MoeriseColors.ScrollPaper),
                    title = title, onCompose = onCompose, composerEcho = composerEcho)
                PaperFeather(readingFeatherHeight, paperAtBottom = false)
            }
        }
      }
    }
}

@Composable
internal fun PaperFeather(height: Dp, modifier: Modifier = Modifier, paperAtBottom: Boolean = true) {
    val paper = MoeriseColors.ScrollPaper
    val colors = if (paperAtBottom) listOf(paper.copy(alpha = 0f), paper) else listOf(paper, paper.copy(alpha = 0f))
    Box(modifier.fillMaxWidth().height(height).background(Brush.verticalGradient(colors)))
}

@Composable
private fun ReadingLayers(modifier: Modifier, showControls: Boolean, showColophon: Boolean, duration: Int,
    controls: @Composable () -> Unit, colophon: @Composable () -> Unit, status: (@Composable () -> Unit)?,
    canvas: @Composable (Dp) -> Unit) {
    val navAlpha = animateFloatAsState(if (showControls) 1f else 0f, tween(duration), label = "reading controls")
    val colophonAlpha = animateFloatAsState(if (showColophon) 1f else 0f, tween(duration), label = "reading colophon")
    SubcomposeLayout(modifier) { constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val nav = subcompose(ReadingLayer.Controls) {
            Box(if (showControls) Modifier else Modifier.clearAndSetSemantics {}) { controls() }
        }.single().measure(loose)
        val foot = subcompose(ReadingLayer.Colophon) {
            Box(if (showColophon) Modifier else Modifier.clearAndSetSemantics {}) { colophon() }
        }.single().measure(loose)
        val notice = subcompose(ReadingLayer.Status) {
            if (status != null) Box(if (showControls) Modifier else Modifier.clearAndSetSemantics {}) { status() }
        }.singleOrNull()?.measure(loose)
        val footerHeight = maxOf(readingFooterHeight.roundToPx(), nav.height, foot.height)
        val featherHeight = readingFeatherHeight.roundToPx()
        val reserve = footerHeight + featherHeight
        val paper = subcompose(ReadingLayer.FooterPaper) {
            val color = MoeriseColors.ScrollPaper
            Column {
                PaperFeather(readingFeatherHeight)
                Spacer(Modifier.fillMaxWidth().height(footerHeight.toDp()).background(color))
            }
        }.single().measure(loose)
        val page = subcompose(ReadingLayer.Canvas) { canvas(reserve.toDp()) }.single().measure(constraints)
        layout(page.width, page.height) {
            page.placeRelative(0, 0)
            val navigation = navAlpha.value
            val reading = colophonAlpha.value
            val bottom = page.height - footerHeight
            if (navigation > 0f || reading > 0f) {
                val opacity = (navigation + reading).coerceAtMost(1f)
                paper.placeRelativeWithLayer(0, bottom - featherHeight) { alpha = opacity }
            }
            if (navigation > 0f) {
                if (notice != null) notice.placeRelativeWithLayer((page.width - notice.width) / 2,
                    bottom - notice.height) { alpha = navigation }
                nav.placeRelativeWithLayer((page.width - nav.width) / 2, bottom + (footerHeight - nav.height) / 2) { alpha = navigation }
            }
            if (reading > 0f) foot.placeRelativeWithLayer((page.width - foot.width) / 2, bottom + (footerHeight - foot.height) / 2) {
                alpha = reading
            }
        }
    }
}

@Composable
private fun ReadingPage(page: PageSnapshot, reading: ReadingTurn, immersive: Boolean, gestures: Boolean, bottomPadding: Dp,
    onDragStart: (Int) -> Boolean, onDragEnd: (Int, Boolean, Boolean) -> Unit, onTap: (Int) -> Unit,
    piece: @Composable (PageSnapshot, Boolean) -> Unit) {
    val beginDrag by rememberUpdatedState(onDragStart)
    val endDrag by rememberUpdatedState(onDragEnd)
    val tap by rememberUpdatedState(onTap)
    val reduced = LocalReducedMotion.current
    val paper = MoeriseColors.ScrollPaper
    val shadow = Color.Black.copy(alpha = if (paper.red < .5f) .28f else .11f)
    val drawerRegion = if (immersive) Modifier.drawerGestureRegion() else Modifier
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds().testTag("reading_page").then(drawerRegion)
        .onSizeChanged { reading.width = it.width }
        .pointerInput(reading, immersive, gestures, page.key, reduced) {
            if (!gestures) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val childPressed = down.isConsumed
                var direction = 0
                var started = false
                try {
                    val velocity = VelocityTracker().apply { addPointerInputChange(down) }
                    val slop = viewConfiguration.touchSlop
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.changes.count { it.pressed } > 1) break
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (change.isConsumed) break
                        val distance = change.position - down.position
                        velocity.addPointerInputChange(change)
                        if (direction == 0) {
                            if (change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) break
                            if (abs(distance.y) > slop && abs(distance.y) >= abs(distance.x)) break
                            if (abs(distance.x) > slop && abs(distance.x) > abs(distance.y)) {
                                if (!immersive && distance.x > 0) break
                                direction = if (distance.x < 0) 1 else -1
                                if (!reduced) started = beginDrag(direction)
                            }
                        }
                        val travel = -direction * distance.x - slop
                        if (!change.pressed) {
                            if (direction != 0) {
                                change.consume()
                                val fling = -direction * velocity.calculateVelocity().x
                                val handedOff = started
                                started = false
                                endDrag(direction, handedOff, travel >= size.width * .2f || (travel > 0f && fling >= 450.dp.toPx()))
                            } else if (!childPressed && abs(distance.y) <= slop && abs(distance.x) <= slop) {
                                change.consume()
                                val fraction = down.position.x / size.width.coerceAtLeast(1)
                                tap(when {
                                    fraction > .72f -> 1
                                    immersive && fraction < .28f -> -1
                                    else -> 0
                                })
                            }
                            return@awaitEachGesture
                        }
                        if (direction != 0) {
                            change.consume()
                            if (started) reading.drag(travel)
                        }
                    }
                } finally {
                    if (started) reading.cancelDrag()
                }
            }
        }, contentAlignment = Alignment.TopCenter) {
        val viewport = maxHeight
        val cover = reading.cover
        val current = cover?.from ?: reading.waiting ?: page
        val target = cover?.destination?.page
        for (snapshot in listOfNotNull(current, target)) key(snapshot.key) {
            val active = snapshot.key == current.key
            val direction = cover?.direction ?: 0
            val top = direction > 0 && active || direction < 0 && !active
            val layer = if (top) Modifier.zIndex(1f).graphicsLayer {
                translationX = if (direction > 0) -reading.distance else reading.distance - size.width
            } else Modifier
            Box(Modifier.fillMaxSize().then(layer).background(paper)
                .testTag(if (top) "reading_cover" else "reading_paper")
                .then(if (active) Modifier else Modifier.clearAndSetSemantics { hideFromAccessibility() }
                    .focusProperties { onEnter = { cancelFocusChange() } }.focusGroup()),
                contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().fillMaxHeight()
                    .verticalScroll(rememberScrollState(), enabled = active && cover == null)
                    .heightIn(min = viewport).padding(start = 24.dp, end = 24.dp,
                        top = readingHeaderHeight + readingFeatherHeight, bottom = bottomPadding),
                    verticalArrangement = ReadingPlacement) {
                    Column(Modifier.fillMaxWidth().then(if (active) Modifier.testTag("reading_piece") else Modifier),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        piece(snapshot, active)
                    }
                }
                if (!active) Box(Modifier.matchParentSize().pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) awaitPointerEvent(PointerEventPass.Initial)
                    }
                })
            }
        }
        if (cover != null) Spacer(Modifier.align(AbsoluteAlignment.TopLeft).fillMaxHeight().width(10.dp).zIndex(2f)
            .graphicsLayer {
                translationX = if (cover.direction > 0) reading.width - reading.distance else reading.distance
            }.background(Brush.horizontalGradient(listOf(shadow, Color.Transparent))))
    }
}

private object ReadingPlacement : Arrangement.Vertical {
    override fun Density.arrange(totalSize: Int, sizes: IntArray, outPositions: IntArray) {
        outPositions[0] = ((totalSize - sizes[0]) * .48f).toInt().coerceAtLeast(0)
    }
}

@Composable
private fun ReadingAction(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    TextButton(onClick, modifier, enabled = enabled, colors = ButtonDefaults.textButtonColors(contentColor = MoeriseColors.Muted)) { Text(text) }
}

@Composable
private fun DiscoveryState(message: String, error: Boolean, settings: Boolean, strings: Strings,
    onSettings: () -> Unit, retry: (() -> Unit)?, actionsEnabled: Boolean = true) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        DiscoveryMessage(message, error, Modifier.testTag(if (error) "discovery_error" else "discovery_message"))
        if (settings) ReadingAction(strings.text("打开设置", "Open Settings"), onSettings, Modifier.testTag("walk_settings"), actionsEnabled)
        else if (retry != null) ReadingAction(strings.text("重试", "Retry"), retry, Modifier.testTag("discovery_retry"), actionsEnabled)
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
