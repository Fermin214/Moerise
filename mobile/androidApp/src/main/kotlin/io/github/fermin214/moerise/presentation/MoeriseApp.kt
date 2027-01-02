package io.github.fermin214.moerise.presentation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.fermin214.moerise.R
import io.github.fermin214.moerise.data.*
import io.github.fermin214.moerise.domain.Note
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import kotlin.math.ceil
import kotlin.math.floor

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoeriseApp(mobile: MobileController, onFirstScreenReady: () -> Unit = {}, onHomeReady: () -> Unit = {}) {
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val leaveWriting: () -> Unit = {
        mobile.leaveWriting()
        focusManager.clearFocus()
        keyboard?.hide()
    }
    ClearWritingOnStop(leaveWriting)
    val session = mobile.session
    val theme by session.theme.collectAsState()
    val themeError by session.themeError.collectAsState()
    val darkTheme = theme.resolveDark(LocalContext.current, LocalConfiguration.current, useSystemSetting = themeError != null)
    val window = LocalView.current.context.activity()?.window
    SideEffect { window?.applyMoeriseTheme(darkTheme) }
    val language by session.language.collectAsState()
    val strings = remember(language) { Strings(language) }
    val connection by session.state.collectAsState()
    val composer by mobile.editor.state.collectAsState()
    val (pickAttachments, pickingAttachments) = AttachmentPicker(mobile)
    val noteEditors by mobile.noteEditors.collectAsState()
    val composerOpen by mobile.composerOpen.collectAsState()
    val home by mobile.timeline.state.collectAsState()
    val archive by mobile.archive.state.collectAsState()
    val homeNote by mobile.homeNote.state.collectAsState()
    val clearing by mobile.clearing.collectAsState()
    val logout by mobile.logoutState.collectAsState()
    val localError by mobile.localError.collectAsState()
    val sync by mobile.sync.state.collectAsState()
    val manualSync by mobile.sync.manualSync.collectAsState()
    val search by mobile.search.state.collectAsState()
    val account = connection.profile?.accountKey
    val uncertainDeletions by mobile.uncertainDeletions.collectAsState()
    val deletionsToCheck = uncertainDeletions?.takeIf { it.first == account && !clearing }?.second.orEmpty()
    val newTimelineKey by mobile.newTimelineKey.collectAsState()
    val reducedMotion = rememberReducedMotion()
    val snackbar = remember(account) { SnackbarHostState() }
    val currentStrings by rememberUpdatedState(strings)
    LaunchedEffect(mobile, account, snackbar) {
        mobile.notices.collect(account) { notice ->
            val labels = currentStrings
            val message = when (notice.code) {
                "NOTE_ARCHIVED" -> labels.text("笔记已归档。", "Note archived.")
                "NOTE_UNDO_CONFLICT" -> labels.text("笔记已在服务器上变化，无法撤销归档。", "The note changed on the server. Archiving could not be undone.")
                "NOTE_DELETE_CONFLICT" -> labels.text("服务器笔记已变化，请刷新后再删除。", "The server note changed. Refresh before deleting.")
                "NOTE_STATE_CONFLICT" -> labels.text("笔记已在服务器上变化，请刷新后重试。", "The note changed on the server. Refresh and try again.")
                "NOTE_STATE_REJECTED" -> labels.text("服务器拒绝了笔记状态变更。", "The server rejected the note state change.")
                "NOTE_UNDO_FAILED" -> labels.text("撤销归档失败，请刷新笔记后重试。", "Undo failed. Refresh the note and try again.")
                "WRITE_OUTCOME_UNKNOWN" -> editorError(notice.code, labels)
                "COPIED" -> labels.text("已复制", "Copied")
                "COPY_FAILED" -> labels.text("复制失败", "Copy failed")
                else -> settingsMessage(notice.code, labels)
            }
            snackbar.showMobileNotice(message, labels.text("撤销", "Undo"), notice.undo)
        }
    }
    val timezone = connection.profile?.timezone ?: "UTC"
    val serviceDay = rememberServiceDay(timezone)
    var page by rememberSaveable(account) { mutableStateOf("home") }
    var searchOpen by rememberSaveable(account) { mutableStateOf(false) }
    var sourceTimeline by rememberSaveable(account) { mutableStateOf("home") }
    val sidebarTagState = if (page == "archive") "ARCHIVED" else "NORMAL"
    var conflictKey by remember(account) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val drawer = remember(account, scope) { NavigationDrawerState(scope) }
    val drawerVisible = drawer.visible
    val sidebar = mobile.sidebar
    val sidebarFilters by sidebar.state.collectAsState()
    val filterRevision by mobile.filterReads.revision.collectAsState()
    var month by rememberSaveable(account, timezone) { mutableStateOf(serviceDay.take(7)) }
    var currentMonth by remember(account, timezone) { mutableStateOf(serviceDay.take(7)) }
    LaunchedEffect(serviceDay) {
        val nextMonth = serviceDay.take(7)
        if (month == currentMonth) month = nextMonth
        currentMonth = nextMonth
    }
    val homeScroll = key(account) { rememberLazyListState() }
    val archiveScroll = key(account) { rememberLazyListState() }
    val query = search.query
    val filtered = query.filtered
    val rankedSearch = query.text.isNotBlank() && query.mode != "keyword"
    val showKeptFilter = page == "home" && !filtered && home.pinnedCount > 0
    val timeline = if (page == "archive") archive else home
    val timelineController = if (page == "archive") mobile.archive else mobile.timeline
    val timelineScroll = if (page == "archive") archiveScroll else homeScroll
    LaunchedEffect(timelineScroll) {
        snapshotFlow { timelineScroll.isScrollInProgress }.collect { if (it) focusManager.clearFocus() }
    }
    val expandedNotes = remember(account, page) { mutableStateMapOf<String, Boolean>() }
    val editorStates = noteEditors.mapValues { (_, controller) ->
        key(controller) { controller.state.collectAsState().value }
    }
    val editorsByKey = buildMap<String, EditorController> {
        noteEditors.forEach { (key, controller) ->
            editorStates[key]?.draft?.let { draft ->
                put(key, controller)
                put(draft.id, controller)
                draft.targetName?.let { put(it, controller) }
            }
        }
    }
    val visibleQueue = remember(sync, account, connection.needsLogin, clearing) {
        sync.notesFor(account.takeUnless { connection.needsLogin || clearing })
    }
    val entries = remember(timeline, visibleQueue, search, filtered, page, homeNote) {
        val notes = if (filtered) search.notes else timeline.notes
        val focused = homeNote.note?.takeIf { page == "home" && !filtered && it.state == "NORMAL" && !homeNote.pendingAction &&
            (!timeline.pinnedOnly || it.pinned) }
        val visible = if (focused != null && notes.none { it.name == focused.name }) listOf(focused) + notes else notes
        val drafts = when {
            !filtered -> timeline.localDrafts
            query.text.isBlank() || query.mode == "keyword" -> search.localDrafts
            else -> visibleQueue
        }
        filteredTimelineEntries(visible, drafts, timeline.displayKeys)
    }
    if (page in setOf("home", "archive") && rankedSearch) {
        val cardNames by rememberUpdatedState(remember(entries) {
            entries.associate<TimelineEntry, Any, String?> { entry ->
                entry.key to when (entry) {
                    is TimelineEntry.Remote -> entry.note.name
                    is TimelineEntry.Local -> entry.draft.targetName
                }
            }
        })
        LaunchedEffect(account, query, page, timelineScroll) {
            snapshotFlow { timelineScroll.layoutInfo.visibleItemsInfo.mapNotNull { cardNames[it.key] } }
                .collect { mobile.search.visibleCards(query, it) }
        }
    }
    val homeStatusVisible = homeNote.loading || homeNote.error != null || localError != null
    val focusTarget = homeNote.name
    var targetPositioned by remember(focusTarget, account, page) { mutableStateOf(false) }
    val composerReady = connection.captureAccount != null && !clearing
    val editingEntry = noteEditors.entries.firstOrNull { editorStates[it.key]?.draft != null }
    val writing = composerReady && (composerOpen && composer.accountKey == account || editingEntry != null)
    LaunchedEffect(writing) { if (writing) focusManager.clearFocus() }
    val canDraw = !connection.loading
    val capsuleVisible = page == "home" && canDraw && account != null && !connection.needsLogin && !clearing
    val capsuleEnabled = capsuleVisible && composerReady && !writing && !drawerVisible && conflictKey == null && logout == null
    val firstContent = canDraw && (account == null || connection.needsLogin || page == "connect" ||
        page == "home" && !filtered && (entries.isNotEmpty() || home.fresh))
    val firstScreenReady = canDraw && (firstContent || home.snapshotAt != 0L || home.error != null ||
        writing || page != "home" || filtered)
    var homeReported by remember(account) { mutableStateOf(false) }
    var initialListDrawn by remember(account) { mutableStateOf(false) }
    var savedEcho by remember(account, page) { mutableIntStateOf(0) }
    var echoVisible by remember(account, page) { mutableStateOf(false) }
    var revealSaved by remember(account, page) { mutableStateOf<String?>(null) }
    val latestUnfilteredHome by rememberUpdatedState(page == "home" && !filtered && !home.pinnedOnly)
    val saveHaptic = rememberMoeriseHaptic()
    LaunchedEffect(account, page, savedEcho) {
        if (savedEcho == 0) return@LaunchedEffect
        echoVisible = true
        delay(1000)
        echoVisible = false
    }
    LaunchedEffect(newTimelineKey, entries, revealSaved) {
        if (revealSaved != null && newTimelineKey == revealSaved && entries.any { it.key == revealSaved }) {
            if (page == "home" && !filtered) {
                homeScroll.requestScrollToItem(0)
            }
            revealSaved = null
        }
    }
    val openComposer: (() -> Unit)? = if (composerReady && page in setOf("archive", "review", "walk")) {
        mobile::openComposer
    } else null
    fun navigate(next: String) {
        leaveWriting()
        mobile.flush()
        mobile.closeNote()
        page = next
        if (next in setOf("home", "archive")) {
            sourceTimeline = next
            mobile.search.change(SearchQuery(state = if (next == "archive") "ARCHIVED" else "NORMAL"))
        }
        mobile.page(next)
    }
    fun beginDrawer() {
        leaveWriting()
        searchOpen = false
    }
    fun openDrawer() {
        beginDrawer()
        drawer.open()
    }
    fun showFilter(value: SearchQuery, target: String = if (page in setOf("home", "archive")) page else sourceTimeline) {
        mobile.flush()
        val switched = page != target
        page = target
        sourceTimeline = target
        mobile.homeNote.clear()
        mobile.search.change(value.copy(state = if (target == "archive") "ARCHIVED" else "NORMAL"))
        mobile.search.search()
        if (switched) mobile.page(target)
        if (drawer.visible) drawer.close()
    }
    fun closeSearch() {
        leaveWriting()
        searchOpen = false
        if (query.text.isNotEmpty()) showFilter(query.copy(text = ""))
    }
    fun toggleSearch() {
        if (searchOpen) closeSearch() else searchOpen = true
    }
    val tagFromReading: (String) -> Unit = { tag -> showFilter(SearchQuery(tags = setOf(tag)), "home") }
    fun startWalk(note: Note) { mobile.walk.start(note); navigate("walk") }
    LaunchedEffect(homeNote.name) {
        if (homeNote.name != null) {
            mobile.timeline.selectPinned(false)
            page = "home"
            sourceTimeline = "home"
            searchOpen = false
            mobile.page("home")
        }
    }
    LaunchedEffect(focusTarget, entries.map { it.key }, page, showKeptFilter, deletionsToCheck.size, homeStatusVisible, writing) {
        if (page != "home" || targetPositioned || writing) return@LaunchedEffect
        val target = focusTarget ?: return@LaunchedEffect
        val entryIndex = entries.indexOfFirst { entry ->
            when (entry) {
                is TimelineEntry.Remote -> entry.note.name == target
                is TimelineEntry.Local -> entry.draft.id == target || entry.draft.targetName == target
            }
        }
        val prefix = (if (query.tags.isNotEmpty() || query.date.isNotEmpty()) 1 else 0) +
            (if (filtered) 1 else 0) + (if (homeStatusVisible) 1 else 0) +
            (if (showKeptFilter) 1 else 0) + deletionsToCheck.size
        val index = if (entryIndex >= 0) {
            entryIndex + prefix
        } else return@LaunchedEffect
        val targetKey = entries[entryIndex].key
        if (homeScroll.layoutInfo.visibleItemsInfo.none { it.key == targetKey }) homeScroll.scrollToItem(index)
        targetPositioned = true
    }
    val activeCore = connection.activeCore ?: session.core
    val localImageAccount = connection.localImageAccount
    val appContext = LocalContext.current.applicationContext
    LaunchedEffect(localImageAccount, home.notes.take(40).map { it.name }) {
        val acct = localImageAccount ?: return@LaunchedEffect
        val candidates = home.notes.take(40)
        if (candidates.isNotEmpty()) ProtectedImageCache.preheatCachedOnly(appContext, acct, candidates)
    }
    LaunchedEffect(connection.connected) { mobile.search.onConnectionChanged(connection.connected) }
    LaunchedEffect(query.text) { if (searchOpen) showFilter(query) }
    LaunchedEffect(drawerVisible, account) { if (drawerVisible) mobile.recoverConnection() }
    LaunchedEffect(drawerVisible, account, connection.connected, connection.needsLogin, connection.profile?.stargazingEnabled) {
        if (drawerVisible) mobile.prefetchWalk()
        mobile.prefetchBough(drawerVisible)
    }
    LaunchedEffect(drawerVisible, month, account, connection.connected, connection.needsLogin, sidebarTagState, timezone, filterRevision) {
        if (drawerVisible && account != null && !connection.needsLogin) {
            sidebar.change(SearchQuery(state = sidebarTagState))
            sidebar.filters(month)
        } else sidebar.leave()
    }
    LaunchedEffect(page, connection.connected) { mobile.page(page) }
    DisposableEffect(sidebar) { onDispose { sidebar.clear() } }
    DisposableEffect(mobile) { onDispose { mobile.prefetchBough(false); mobile.page(null) } }
    val modalBack = clearing || drawerVisible || searchOpen || conflictKey != null || writing
    PlatformBackHandler(!modalBack && page != "home") {
        mobile.flush()
        if (page != "map" || !mobile.stars.back()) navigate("home")
    }
    PlatformLanguage(language) {
    MoeriseTheme(darkTheme) {
        WelcomeDialog(mobile.privacy, strings)
        CompositionLocalProvider(
            LocalReducedMotion provides reducedMotion,
            LocalMobileNotice provides { mobile.notice(it) },
            LocalLeaveWriting provides leaveWriting,
            LocalWebSyncAction provides { if (sync.status == SyncStatus.SIGN_IN) navigate("connect") else mobile.synchronize() },
            LocalWebSearchOpen provides searchOpen, LocalWebSearchPanel provides {
            if (searchOpen) Box(Modifier.motionEnter("search", distance = -8f)) {
                WebSearchPanel(query, strings, onChange = mobile.search::change,
                    onClose = ::closeSearch, onSubmit = {
                        showFilter(query)
                        if (query.text.isNotBlank()) mobile.search.requestRelated(explicit = true)
                    })
            }
        }) {
            val sidebarScroll = remember(account, sidebarTagState) { ScrollState(0) }
            NavigationDrawer(
                drawer, account != null && !clearing && !writing && conflictKey == null && logout == null && page != "connect", strings,
                onDragStart = ::beginDrawer,
                modifier = Modifier.platformTestTags().testTag(if (platformImeVisible()) "ime_visible" else "ime_hidden"),
                sheet = {
                    WebSidebar(page, strings, connection.profile?.let { it.displayName.trim().ifBlank { it.userName.removePrefix("users/") } }.orEmpty(),
                        sidebarFilters.let { if (it.query.state == sidebarTagState) it else it.copy(tags = emptyList()) },
                        month, onClose = drawer::close,
                        onNavigate = { target -> drawer.close(); navigate(target) },
                        onMonth = { month = it }, onDate = { date ->
                            val next = if (page == "home") query.copy(date = if (query.date == date) "" else date)
                                else SearchQuery(date = date)
                            showFilter(next, "home")
                        },
                        onTag = { tag ->
                            val value = if (page in setOf("home", "archive")) query else SearchQuery(state = sidebarTagState)
                            showFilter(value.copy(tags = if (tag in value.tags) value.tags - tag else value.tags + tag),
                                if (sidebarTagState == "ARCHIVED") "archive" else "home")
                        },
                        selectedTags = if (page in setOf("home", "archive") && query.state == sidebarTagState) query.tags else emptySet(),
                        selectedDate = if (page == "home") query.date else "", today = serviceDay,
                        stargazingEnabled = connection.profile?.stargazingEnabled != false,
                        scroll = sidebarScroll)
                }
            ) {
                Surface(Modifier.fillMaxSize().platformTestTags(), color = MoeriseColors.Paper) {
                    Box(Modifier.fillMaxSize().then(if (firstScreenReady) Modifier.onGloballyPositioned {
                        onFirstScreenReady()
                    } else Modifier).then(if (canDraw) Modifier.onGloballyPositioned {
                        if (account != null && composerReady && page == "home") {
                            mobile.timelineFrameReady(account)
                            if (firstContent && !initialListDrawn) initialListDrawn = true
                        }
                    } else Modifier)) {
                    when {
                        !canDraw -> Unit
                        account == null || connection.needsLogin || page == "connect" -> ConnectionScreen(session, strings) { page = "home" }
                        page == "settings" -> SettingsScreen(mobile, strings, onMenu = ::openDrawer,
                            onSearch = ::toggleSearch, onPairAgain = { navigate("connect") })
                        page in setOf("review", "walk") -> key(page) { DiscoveryScreen(page, mobile, strings, onMenu = ::openDrawer,
                            onSearch = ::toggleSearch, onWalk = ::startWalk,
                            onSettings = { navigate("settings") }, onCompose = openComposer, onTag = tagFromReading, composerEcho = echoVisible) }
                        page == "map" -> StarMapScreen(mobile, strings,
                            onMenu = ::openDrawer, onTag = tagFromReading, onWalk = ::startWalk)
                        else -> Column(Modifier.safeDrawingPadding().imePadding().fillMaxSize().testTag("home")) {
                            WebToolbar(strings, onMenu = ::openDrawer, onSearch = ::toggleSearch,
                                syncStatus = sync.status, onSync = { if (sync.status == SyncStatus.SIGN_IN) navigate("connect") else mobile.synchronize() },
                                onCompose = openComposer, composerEcho = echoVisible)
                            PullToRefreshBox(isRefreshing = if (filtered) search.refreshing else timeline.refreshing || manualSync,
                                onRefresh = {
                                    if (filtered) mobile.search.refresh()
                                    else mobile.synchronize()
                                },
                                modifier = Modifier.weight(1f).fillMaxWidth().timelineFocusExit(leaveWriting),
                                contentAlignment = androidx.compose.ui.Alignment.TopCenter) {
                                LazyColumn(Modifier.fillMaxHeight().widthIn(max = 800.dp).fillMaxWidth().testTag("${page}_timeline"),
                                    state = timelineScroll,
                                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 6.dp,
                                        bottom = if (capsuleVisible) 34.dp else 24.dp), verticalArrangement = Arrangement.spacedBy(0.dp)) {
                                    if (page == "archive") item { Text(strings.text("归档", "Archive"),
                                        style = MaterialTheme.typography.titleLarge, modifier = Modifier.testTag("archive_page")) }
                                    if (showKeptFilter) item(key = "kept-filter") {
                                        KeptFilter(home.pinnedCount, home.pinnedOnly, strings) { pinned ->
                                            homeScroll.requestScrollToItem(0)
                                            mobile.timeline.selectPinned(pinned)
                                        }
                                    }
                                    items(deletionsToCheck, key = { "delete-check:${it.name}" }) { deletion ->
                                        DeletionCheckRow(deletion, strings, timezone, serviceDay) { mobile.checkNoteDeletion(deletion.name) }
                                    }
                                    if (query.tags.isNotEmpty() || query.date.isNotEmpty()) item { WebFilterBar(query, strings) { showFilter(it) } }
                                    if (filtered) item { SearchStatus(search, strings) }
                                    if (page == "home" && homeStatusVisible) item(key = "note_status") {
                                        if (homeNote.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                                        (localError ?: homeNote.error)?.let { code ->
                                            Text(editorError(code, strings), color = MaterialTheme.colorScheme.error)
                                            PaperSecondaryButton(strings.text("重试", "Retry"), onClick = {
                                                val name = homeNote.name
                                                if (localError != null || name == null) mobile.retryDraft()
                                                else mobile.openNote(name, homeNote.note)
                                            })
                                        }
                                    }
                                    itemsIndexed(if (connection.needsLogin || clearing) emptyList() else entries, key = { _, entry -> entry.key }) { index, entry ->
                                        Box(if (reducedMotion || !initialListDrawn) Modifier else Modifier.animateItem(
                                            fadeInSpec = MoeriseMotion.tactile(),
                                            placementSpec = null,
                                            fadeOutSpec = null,
                                        )) {
                                        val noteAction = homeNote.takeIf { it.name == entry.actionNote.name } ?: NoteDetailState()
                                        val recent = !filtered && entry.key == newTimelineKey
                                        val entrance = if (recent) {
                                            val finish = { mobile.consumeNewTimelineKey(entry.key) }
                                            DisposableEffect(mobile, entry.key) { onDispose(finish) }
                                            Modifier.motionEnter(entry.key, distance = -18f, initialScale = .985f, spatial = true,
                                                onFinished = finish)
                                        } else Modifier
                                        Box(entrance) {
                                        TimelineNoteCard(
                                            entry = entry,
                                            timezone = connection.profile!!.timezone,
                                            today = serviceDay,
                                            first = index == 0,
                                            strings = strings,
                                            core = activeCore,
                                            accountKey = localImageAccount,
                                            onTag = { showFilter(query.copy(tags = query.tags + it)) },
                                            onOpenLocal = { local ->
                                                mobile.openDraft(local.id, onComposer = {
                                                    if (local.conflictJson != null) conflictKey = local.id
                                                }) {
                                                    if (mobile.getNoteEditor(local.id)?.state?.value?.draft?.conflictJson != null) {
                                                        leaveWriting()
                                                        conflictKey = local.id
                                                    }
                                                }
                                            },
                                            onEdit = { mobile.editNote(it) },
                                            onToggleTask = mobile::toggleNoteTask,
                                            onToggleLocalTask = mobile::toggleLocalTask,
                                            taskBusy = (connection.connected && sync.status == SyncStatus.SYNCING) ||
                                                entry.actionNote.name in editorsByKey ||
                                                (entry as? TimelineEntry.Local)?.draft?.id?.let(editorsByKey::containsKey) == true ||
                                                composerOpen && composer.draft?.targetName == entry.actionNote.name,
                                            onState = { mobile.changeNoteState(it) },
                                            onPin = if (!rankedSearch || search.hasReplicaVersion(entry.actionNote)) mobile::togglePinned else null,
                                            onDelete = { mobile.deleteNote(it) },
                                            onWalk = { startWalk(it) },
                                            online = connection.connected,
                                            busy = noteAction.busy,
                                            error = noteAction.error,
                                            pendingAction = noteAction.pendingAction,
                                            expanded = if (query.text.isBlank() && !noteAction.pendingAction)
                                                expandedNotes[entry.key] == true else null,
                                            onExpand = { expanded ->
                                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                    val layout = timelineScroll.layoutInfo
                                                    val item = layout.visibleItemsInfo.firstOrNull { it.key == entry.key }
                                                    expandedNotes[entry.key] = expanded
                                                    if (!expanded && item != null && item.offset < layout.viewportStartOffset) {
                                                        timelineScroll.scrollToItem(item.index)
                                                    }
                                                }
                                            },
                                        )
                                        }
                                        }
                                    }
                                    item {
                                        val error = if (filtered) search.error else timeline.error
                                        if (error != null) {
                                            Text(searchError(error, strings), color = MaterialTheme.colorScheme.error)
                                            PaperSecondaryButton(strings.text("重试", "Retry"), onClick = {
                                                if (filtered) mobile.search.search(search.next.isNotEmpty())
                                                else if (timeline.nextPageToken.isNotBlank()) timelineController.more() else timelineController.refresh()
                                            })
                                        }
                                        val loading = if (filtered) search.loading else timeline.loading
                                        val next = if (filtered) search.next else timeline.nextPageToken
                                        if (loading && (filtered || entries.isEmpty() || timeline.loadingMore)) LinearProgressIndicator(Modifier.fillMaxWidth())
                                        else if (next.isNotBlank() && error == null) {
                                            val canLoadMore = connection.connected || next.startsWith("local:")
                                            LaunchedEffect(next, canLoadMore, loading) {
                                                if (canLoadMore && !loading) {
                                                    if (filtered) mobile.search.search(true) else timelineController.more()
                                                }
                                            }
                                            PaperSecondaryButton(strings.text("加载更多", "Load more"),
                                                onClick = { if (filtered) mobile.search.search(true) else timelineController.more() },
                                                enabled = canLoadMore)
                                        } else if (entries.isEmpty() && (if (filtered) search.responseMode != null && !search.relatedLoading && search.relatedNotes.isEmpty() else timeline.fresh)) {
                                            Text(strings.text("没有匹配的笔记", "No matching notes"), color = MoeriseColors.Muted)
                                        }
                                    }
                                    if (filtered && query.text.isNotBlank() && query.mode == "keyword") {
                                        val showTrigger = entries.isNotEmpty() && !search.relatedLoading && !search.relatedDone &&
                                            search.semanticAvailable && connection.connected
                                        if (showTrigger) {
                                            item(key = "related_trigger") {
                                                TextButton(
                                                    onClick = { mobile.search.requestRelated(explicit = true) },
                                                    modifier = Modifier.testTag("related_search_trigger"),
                                                ) {
                                                    Text(strings.text("查看语义相关随笔", "Show semantically related notes"), color = MoeriseColors.Muted)
                                                }
                                            }
                                        }
                                        if (search.relatedNotes.isNotEmpty()) {
                                            item(key = "related_header") {
                                                Column(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 4.dp)) {
                                                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), thickness = 1.dp, color = MoeriseColors.Line)
                                                    Text(
                                                        strings.text("相关随笔", "Related notes"),
                                                        style = MaterialTheme.typography.labelMedium,
                                                        color = MoeriseColors.Muted,
                                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp).testTag("related_search_header"),
                                                    )
                                                }
                                            }
                                            itemsIndexed(search.relatedNotes, key = { _, note -> "related:${note.name}" }) { relIndex, relatedNote ->
                                                TimelineNoteCard(
                                                    entry = TimelineEntry.Remote(relatedNote, key = "related:${relatedNote.name}"),
                                                    timezone = connection.profile!!.timezone,
                                                    today = serviceDay,
                                                    first = relIndex == 0,
                                                    strings = strings,
                                                    core = activeCore,
                                                    accountKey = localImageAccount,
                                                    onTag = { showFilter(query.copy(tags = query.tags + it)) },
                                                    onOpenLocal = {},
                                                    onEdit = { mobile.editNote(it) },
                                                    onToggleTask = mobile::toggleNoteTask,
                                                    onState = { mobile.changeNoteState(it) },
                                                    onPin = if (search.hasReplicaVersion(relatedNote)) mobile::togglePinned else null,
                                                    onDelete = { mobile.deleteNote(it) },
                                                    onWalk = { startWalk(it) },
                                                    online = connection.connected,
                                                )
                                            }
                                        }
                                        val relError = search.relatedError
                                        if (search.relatedLoading) {
                                            item(key = "related_loading") {
                                                Text(
                                                    strings.text("正在查找相关随笔…", "Finding related notes…"),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MoeriseColors.Muted,
                                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                                )
                                            }
                                        } else if (relError != null && search.relatedRequested) {
                                            item(key = "related_error") {
                                                Text(
                                                    searchError(relError, strings),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.error,
                                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                                )
                                            }
                                        } else if (search.relatedDone && search.relatedRequested && search.relatedNotes.isEmpty() && entries.isNotEmpty()) {
                                            item(key = "related_empty") {
                                                Text(
                                                    strings.text("没有找到更多相关随笔。", "No additional related notes found."),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MoeriseColors.Muted,
                                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                                if (capsuleVisible) PaperFeather(26.dp, Modifier.align(Alignment.BottomCenter).testTag("composer_feather"))
                            }
                            if (capsuleVisible) ComposerDock(composer.draft?.takeIf { composerReady }?.content.orEmpty(), echoVisible, strings,
                                capsuleEnabled, mobile::openComposer, onPlaced = {
                                    if (capsuleEnabled && !homeReported && mobile.isHomeCapsuleAvailable(account)) {
                                        homeReported = true
                                        onHomeReady()
                                    }
                                })
                        }
                    }
                    Box(Modifier.align(Alignment.BottomCenter).safeDrawingPadding().imePadding()
                        .padding(horizontal = 16.dp).padding(bottom = if (capsuleVisible) 60.dp else 12.dp)
                        .widthIn(max = 560.dp).fillMaxWidth()) {
                        val data = snackbar.currentSnackbarData
                        AnimatedVisibility(data != null, enter = fadeIn(tween(if (reducedMotion) 80 else 120)),
                            exit = fadeOut(tween(if (reducedMotion) 80 else 90))) {
                            val last = remember { mutableStateOf(data) }
                            SideEffect { if (data != null) last.value = data }
                            (data ?: last.value)?.let { MobileSnackbar(it) }
                        }
                    }
                    }
                }
            }
            PlatformBackHandler(modalBack && !writing) {
                if (clearing) return@PlatformBackHandler
                when {
                    drawerVisible -> { mobile.flush(); drawer.close() }
                    conflictKey != null -> { mobile.flush(); conflictKey = null }
                    searchOpen -> {
                        if (query.text.isEmpty()) mobile.flush()
                        closeSearch()
                    }
                }
            }
            logout?.takeIf { it.account == account }?.let {
                LogoutDialog(it, clearing, strings, mobile::confirmLogout, mobile::dismissLogout)
            }
            if (writing) {
                val editing = editingEntry?.takeUnless { composerOpen }
                val active = editing?.value ?: mobile.editor
                val editorId = editing?.key
                val state by active.state.collectAsState()
                state.draft?.let { draft ->
                    key(draft.id) {
                        NoteComposerSheet(state.copy(error = state.error ?: localError), active, mobile.filterReads, mobile.session.core, strings, pickAttachments, filterRevision,
                            editorId, picking = { pickingAttachments(draft.id) }, onConflict = { conflictKey = editorId ?: draft.id },
                            onSave = {
                                if (editorId == null) {
                                    val reveal = latestUnfilteredHome && homeScroll.firstVisibleItemIndex == 0
                                    mobile.saveComposer(reveal = { reveal && latestUnfilteredHome }) { result ->
                                        if (result == SaveOutcome.COMMITTED) {
                                            saveHaptic()
                                            if (reveal && latestUnfilteredHome) revealSaved = mobile.newTimelineKey.value else savedEcho++
                                        }
                                    }
                                } else mobile.saveNote(editorId)
                            },
                            onClose = { result ->
                                if (editorId == null) mobile.closeComposer(result) else mobile.finishEditing(editorId, result)
                            })
                    }
                }
            }
            conflictKey?.let { id ->
                val target = editorsByKey[id] ?: mobile.editor.takeIf { composer.draft?.id == id }
                target?.let { controller ->
                    val state by controller.state.collectAsState()
                    ConflictDialog(state, controller, strings, onFork = { content, attachments ->
                        mobile.forkConflict(id, content, attachments) { conflictKey = null }
                    }) { conflictKey = null }
                }
            }
        }
    }
    }
}

@Composable
private fun DeletionCheckRow(deletion: UncertainDeletion, strings: Strings, timezone: String, today: String, onCheck: () -> Unit) {
    val preview = deletion.content ?: deletion.createTime?.takeIf { it.isNotBlank() }?.let {
        displayTimelineTime(it, timezone, today, strings.text("zh", "en") == "en")
    } ?: strings.text("笔记", "Note")
    Column(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(preview, Modifier.weight(1f).padding(end = 6.dp), color = MoeriseColors.Ink,
                style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            PaperPromptAction(strings.text("检查删除结果", "Check deletion"), onCheck,
                Modifier.heightIn(min = 44.dp).testTag("check_delete_${deletion.name}"))
        }
        HorizontalDivider(color = MoeriseColors.Line)
    }
}

@Composable
private fun ComposerDock(draft: String, saved: Boolean, strings: Strings, enabled: Boolean, onClick: () -> Unit, onPlaced: () -> Unit) {
    val preview = draft.lineSequence().firstOrNull { it.isNotBlank() }
    Column(Modifier.fillMaxWidth().background(MoeriseColors.ScrollPaper), horizontalAlignment = Alignment.CenterHorizontally) {
        val line = MoeriseColors.Line
        Row(Modifier.widthIn(max = 800.dp).fillMaxWidth().height(51.dp).testTag("compose_capsule").drawWithContent {
            drawContent()
            val inset = 20.dp.toPx()
            val stroke = 1.dp.toPx()
            drawLine(line, Offset(inset, stroke / 2), Offset(size.width - inset, stroke / 2), stroke)
        }
            .then(if (enabled) Modifier.onGloballyPositioned { onPlaced() } else Modifier)
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.animation.Crossfade(saved, Modifier.weight(1f), animationSpec = tween(80), label = "saved echo") { echo ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!echo && preview == null) {
                        Spacer(Modifier.size(1.5.dp, 15.dp)
                            .background(MoeriseColors.Accent.copy(alpha = .72f), RoundedCornerShape(1.dp)))
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(if (echo) strings.text("已记录", "Saved") else preview ?: strings.text("此刻……", "Right now…"),
                        color = if (echo || preview == null) MoeriseColors.InkColophon else MoeriseColors.Ink,
                        modifier = if (echo) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 15.sp)
                }
            }
        }
    }
}

@Composable
private fun KeptFilter(count: Int, pinnedOnly: Boolean, strings: Strings, onSelect: (Boolean) -> Unit) {
    Row(Modifier.selectableGroup().testTag("kept_filter"), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        for (pinned in listOf(false, true)) {
            val selected = pinned == pinnedOnly
            val accent = MoeriseColors.Accent
            Box(Modifier.heightIn(min = 44.dp).selectable(selected, role = Role.Tab, onClick = { onSelect(pinned) })
                .padding(end = 8.dp).drawWithContent {
                    drawContent()
                    if (selected) {
                        val stroke = 1.5.dp.toPx()
                        val y = size.height - stroke / 2
                        drawLine(accent, Offset(0f, y), Offset(size.width, y), stroke)
                    }
                }, contentAlignment = Alignment.Center) {
                Text(if (pinned) strings.text("珍藏 $count", "Kept $count") else strings.text("全部", "All"),
                    color = MoeriseColors.Ink, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

internal suspend fun SnackbarHostState.showMobileNotice(message: String, undoLabel: String, undo: (() -> Unit)?) {
    val archiveUndo = undo as? ArchiveUndo
    if (archiveUndo?.failed == true) return
    val result = withTimeoutOrNull(3000) {
        if (archiveUndo == null) {
            showSnackbar(message, undo?.let { undoLabel }, duration = SnackbarDuration.Indefinite)
        } else coroutineScope {
            val shown = async { showSnackbar(message, undoLabel, duration = SnackbarDuration.Indefinite) }
            val rejected = async { archiveUndo.awaitFailure() }
            try {
                select {
                    shown.onAwait { it }
                    rejected.onAwait { SnackbarResult.Dismissed }
                }
            } finally {
                shown.cancel()
                rejected.cancel()
            }
        }
    }
    if (result == SnackbarResult.ActionPerformed) undo?.invoke()
}

@Composable
private fun MobileSnackbar(data: SnackbarData) {
    Surface(Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { liveRegion = LiveRegionMode.Polite }, shape = RoundedCornerShape(14.dp),
        color = MoeriseColors.SheetSurface, border = BorderStroke(1.dp, MoeriseColors.CardBorder), shadowElevation = 4.dp) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(data.visuals.message, Modifier.weight(1f), color = MoeriseColors.Ink, fontSize = 15.sp)
            data.visuals.actionLabel?.let {
                TextButton(onClick = data::performAction, colors = ButtonDefaults.textButtonColors(contentColor = MoeriseColors.Accent)) {
                    Text(it)
                }
            }
        }
    }
}

@Composable
private fun NoteComposerSheet(state: EditorUiState, controller: EditorController, filters: FilterReads, core: CoreClient?, strings: Strings,
    pick: (DraftEntity) -> Unit, filterRevision: Long, editorId: String?, picking: () -> Boolean,
    onConflict: () -> Unit, onSave: () -> Unit,
    onClose: ((Boolean) -> Unit) -> Unit) {
    fun requestDismiss(onResult: (Boolean) -> Unit) {
        if (!state.busy && !state.importing) onClose(onResult) else onResult(false)
    }
    val dismiss: () -> Unit = { requestDismiss {} }
    val reducedMotion = LocalReducedMotion.current
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val palette = MoeriseColors
        SideEffect {
            window?.setDimAmount(0f)
            window?.setWindowAnimations(if (reducedMotion) 0 else R.style.Moerise_ComposerWindowAnimation)
            window?.applyMoeriseTheme(palette.dark, dialog = true)
        }
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        val leave: () -> Unit = { focus.clearFocus(); keyboard?.hide() }
        ClearWritingOnStop(leave)
        val id = state.draft?.id ?: return@Dialog
        var lightboxOpen by remember(id) { mutableStateOf(false) }
        val (frozenImeBottom, exitAlpha) = rememberComposerImeExit({ picking() || lightboxOpen }, {
            val current = controller.state.value
            current.canDismissOnImeHide(id)
        }, ::requestDismiss)
        CompositionLocalProvider(LocalLeaveWriting provides leave) {
            ComposerEntrance(strings, dismiss, frozenImeBottom, { exitAlpha.value }) { motion ->
                SheetEditor(state, controller, core, strings, onSave, onConflict, dismiss, editorId,
                    pick, { lightboxOpen = it }, filters, filterRevision, motion)
            }
        }
    }
}

private fun writingPrefix(
    field: TextFieldValue, scanner: NoteTagScanner? = null, insertedMarker: Int?,
): NoteTagSpan? {
    if (!field.selection.collapsed || '#' !in field.text) return null
    val cursor = field.selection.start
    val composition = field.composition
    if (composition != null && cursor in composition.min..composition.max) {
        val normalized = field.text.replaceRange(composition.min, composition.max, "a")
        return NoteTagScanner(normalized).prefixAt(composition.min + 1)?.let {
            it.copy(end = it.end + composition.length - 1)
        }
    }
    return (scanner ?: NoteTagScanner(field.text)).prefixAt(cursor)
        ?: insertedMarker?.takeIf { it + 1 == cursor && field.text.getOrNull(it) == '#' }
            ?.let { NoteTagSpan(it, cursor, "") }
}

@Composable
internal fun ClearWritingOnStop(leaveWriting: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val exitFocus by rememberUpdatedState(leaveWriting)
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) exitFocus()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
}

@Composable
internal fun ComposerEntrance(strings: Strings, dismiss: () -> Unit, frozenImeBottom: Int? = null, exitAlpha: () -> Float = { 1f },
    sheet: @Composable (Modifier) -> Unit) {
    val reducedMotion = LocalReducedMotion.current
    val progress = remember { Animatable(if (reducedMotion) 1f else 0f) }
    LaunchedEffect(reducedMotion) {
        if (reducedMotion) progress.snapTo(1f)
        else progress.animateTo(1f, MoeriseMotion.responsive())
    }
    val palette = MoeriseColors
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.matchParentSize().graphicsLayer { alpha = exitAlpha() * (if (reducedMotion) 1f else progress.value.coerceIn(0f, 1f)) }
            .background(palette.Scrim)
            .clickable(interactionSource = null, indication = null, onClick = dismiss)
            .semantics { contentDescription = strings.text("关闭写作", "Close writing") })
        val imeInsets = if (frozenImeBottom == null) WindowInsets.ime else WindowInsets(bottom = frozenImeBottom)
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().statusBarsPadding().displayCutoutPadding().windowInsetsPadding(imeInsets),
            contentAlignment = Alignment.BottomCenter) {
            sheet(Modifier.graphicsLayer {
                val fraction = if (reducedMotion) 1f else progress.value.coerceIn(0f, 1f)
                alpha = exitAlpha() * fraction
                translationY = 24.dp.toPx() * (1f - fraction)
            })
        }
    }
}

internal fun EditorUiState.canDismissOnImeHide(id: String): Boolean {
    val draft = draft ?: return false
    if (draft.id != id || busy || importing || pending != null || draft.conflictJson != null ||
        draft.attachmentEdits() != AttachmentEdits()) return false
    val baseline = draft.baselineJson?.let { CoreJson.decodeFromString<Note>(it) }
    return if (draft.targetName == null) draft.content.isBlank() else baseline?.content == draft.content
}

@Composable
private fun SheetEditor(
    state: EditorUiState, controller: EditorController, core: CoreClient?, strings: Strings, onSave: () -> Unit, onConflict: () -> Unit,
    onCancel: () -> Unit, editorId: String?,
    pick: (DraftEntity) -> Unit, onLightbox: (Boolean) -> Unit, filters: FilterReads, filterRevision: Long, modifier: Modifier,
) {
    val haptic = rememberMoeriseHaptic()
    val draft = state.draft ?: return
    val leaveWriting = LocalLeaveWriting.current
    val editorFocus = remember(draft.id) { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val requestFocus = remember(draft.id) {
        editorId == null || draft.content.length <= 280 && draft.content.count { it == '\n' } <= 8
    }
    val editorTag = editorId?.let { "note_editor_$it" } ?: "quick_editor"
    val saveTag = editorId?.let { "save_note_$it" } ?: "quick_save"
    val cancelTag = editorId?.let { "cancel_note_$it" } ?: "quick_cancel"
    var focused by remember(draft.id) { mutableStateOf(false) }
    LaunchedEffect(draft.id) {
        if (requestFocus) {
            withFrameNanos { }
            editorFocus.requestFocus()
            keyboard?.show()
        }
    }
    val edits = draft.attachmentEdits()
    val baseline = remember(draft.baselineJson) {
        draft.baselineJson?.let { runCatching { CoreJson.decodeFromString<Note>(it) }.getOrNull() }
    }
    var field by remember(draft.id) {
        mutableStateOf(TextFieldValue(draft.content, TextRange(if (requestFocus) initialEditorSelection(draft.content) else 0)))
    }
    val editorScroll = rememberScrollState()
    var textLayout by remember(draft.id) { mutableStateOf<TextLayoutResult?>(null) }
    val viewport = editorScroll.viewportSize
    val cursorInset = with(LocalDensity.current) { 4.dp.roundToPx() }
    LaunchedEffect(focused, field.text, field.selection.end, textLayout, viewport, editorScroll.maxValue, cursorInset) {
        val layout = textLayout ?: return@LaunchedEffect
        if (!focused || viewport == 0 || layout.layoutInput.text.text != field.text) return@LaunchedEffect
        val cursor = layout.getCursorRect(field.selection.end)
        val top = floor(cursor.top).toInt()
        val bottom = ceil(cursor.bottom).toInt() + cursorInset
        val position = editorScroll.value
        if (bottom > position + viewport) editorScroll.scrollTo(bottom - viewport)
        else if (top < position) editorScroll.scrollTo(top)
    }
    var suggestionsActive by remember(draft.id) { mutableStateOf(false) }
    LaunchedEffect(draft.content) {
        if (field.text != draft.content) {
            suggestionsActive = false
            field = if (draft.content.isEmpty()) TextFieldValue("", TextRange.Zero)
            else field.copy(text = draft.content, selection = TextRange(initialEditorSelection(draft.content).coerceIn(0, draft.content.length)))
        }
    }
    val canSave = !state.busy && !state.importing && draft.conflictJson == null &&
        (draft.content.isNotBlank() || edits.staged.isNotEmpty() ||
            baseline?.attachments?.any { it["name"]?.jsonPrimitive?.content !in edits.removed } == true || state.pending != null)
    val scanner = remember(field.text) { if ('#' in field.text) NoteTagScanner(field.text) else null }
    val palette = MoeriseColors
    val highlightSpans = remember(field.text) { markdownHighlightSpans(field.text) }
    val quoteSpans = remember(highlightSpans) { highlightSpans.filter { it.style == MarkdownHighlightStyle.QuoteBody } }
    val activeLines = if (focused && field.composition == null) markdownEditorActiveLines(field.text, field.selection) else null
    val transformation = remember(field.text, palette, activeLines) {
        markdownEditorTransformation(field.text, palette, activeLines, highlightSpans)
    }
    var insertedMarker by remember(draft.id) { mutableStateOf<Int?>(null) }
    val prefix = if (focused && suggestionsActive) writingPrefix(field, scanner, insertedMarker) else null
    var tags by remember(draft.accountKey, filterRevision) { mutableStateOf<List<TagCount>>(emptyList()) }
    LaunchedEffect(draft.accountKey, prefix != null, filterRevision) {
        if (prefix != null) {
            tags = try { filters.writingTags(draft.accountKey) }
            catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                emptyList()
            }
        }
    }
    var frozenTags by remember(draft.id) { mutableStateOf<Pair<Int, List<TagCount>>?>(null) }
    val matching = if (field.composition != null) {
        frozenTags?.takeIf { it.first == prefix?.start }?.second.orEmpty()
    } else remember(scanner, prefix, tags) {
        if (prefix == null) emptyList() else {
            val used = scanner?.spans().orEmpty().filter { it.start != prefix.start }.map { it.tag.lowercase() }.toSet()
            val (starts, contains) = tags.filter {
                it.tag.lowercase() !in used && it.tag.contains(prefix.tag, ignoreCase = true)
            }.partition { it.tag.startsWith(prefix.tag, ignoreCase = true) }
            (starts + contains).take(20).takeUnless { it.singleOrNull()?.tag.equals(prefix.tag, ignoreCase = true) }.orEmpty()
        }
    }
    fun changeField(next: TextFieldValue) {
        val current = controller.state.value
        if (current.busy || current.draft?.id != draft.id) return
        if (next.text != current.draft.content && !controller.change(next.text)) return
        if (next.composition == null) frozenTags = null
        else {
            if (field.composition == null) frozenTags = prefix?.start?.let { it to matching }
            frozenTags?.let { (start, _) ->
                if (writingPrefix(next, insertedMarker = insertedMarker)?.start != start) frozenTags = null
            }
        }
        if (next.text != field.text) {
            insertedMarker = null
            suggestionsActive = writingPrefix(next, insertedMarker = null) != null
        } else if (next.selection != field.selection && next.composition == null) {
            suggestionsActive = false
        }
        field = next
    }
    val actionContent: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth()) {
            if (matching.isNotEmpty() && prefix != null) Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 10.dp)
                .horizontalScroll(rememberScrollState()).testTag("writing_tags"), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                matching.forEach { choice -> WebTag(choice.tag, {
                    val next = field.text.getOrNull(prefix.end)
                    val text = "#${choice.tag}" + if (next?.isWhitespace() == true) "" else " "
                    changeField(TextFieldValue(field.text.replaceRange(prefix.start, prefix.end, text),
                        TextRange(prefix.start + text.length + if (next == ' ') 1 else 0)))
                    suggestionsActive = false
                }, Modifier.heightIn(min = 32.dp)) }
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { pick(draft) }, enabled = !state.busy && !state.importing && state.pending == null && draft.conflictJson == null,
                    modifier = Modifier.size(40.dp, 44.dp).testTag("add_attachment")) {
                    WebIcon(WebIcon.Plus, if (state.importing) strings.text("读取附件…", "Reading files…") else strings.text("添加附件", "Add files"), tint = MoeriseColors.Muted)
                }
                IconButton(enabled = !state.busy && field.composition == null, onClick = {
                    suggestionsActive = true
                    if (field.selection.collapsed && scanner?.prefixAt(field.selection.start) != null) {
                        editorFocus.requestFocus()
                        return@IconButton
                    }
                    val start = field.selection.min
                    val insertion = tagMarkerAt(field.text, start, field.selection.max)
                    val marker = start + insertion.indexOf('#')
                    changeField(TextFieldValue(field.text.replaceRange(start, field.selection.max, insertion),
                        TextRange(marker + 1)))
                    val preview = field.text.replaceRange(marker + 1, marker + 1, "a")
                    suggestionsActive = true
                    insertedMarker = marker.takeIf { NoteTagScanner(preview).prefixAt(marker + 2)?.start == marker }
                    editorFocus.requestFocus()
                }, modifier = Modifier.size(40.dp, 44.dp).testTag("insert_tag")) {
                    WebIcon(WebIcon.Hash, strings.text("添加标签", "Add tag"), tint = MoeriseColors.Muted)
                }
                IconButton(onClick = { changeField(toggleQuoteSelection(field)); editorFocus.requestFocus() },
                    enabled = !state.busy && field.composition == null,
                    modifier = Modifier.size(40.dp, 44.dp).testTag("insert_quote")) {
                    WebIcon(WebIcon.Quote, strings.text("引用", "Quote"), tint = MoeriseColors.Muted)
                }
                Spacer(Modifier.weight(1f))
                PaperSecondaryButton(strings.text("取消", "Cancel"), onClick = onCancel,
                    modifier = Modifier.testTag(cancelTag), enabled = !state.busy && !state.importing)
                Spacer(Modifier.width(8.dp))
                if (draft.conflictJson != null) {
                    WebAction(strings.text("处理冲突", "Resolve conflict"), onClick = { leaveWriting(); onConflict() })
                } else WebAction(strings.text("保存", "Save"), onClick = { if (editorId != null) haptic(); onSave() },
                    modifier = Modifier.testTag(saveTag), enabled = canSave)
            }
        }
    }
    Surface(modifier = modifier.widthIn(max = 800.dp).fillMaxWidth().testTag("quick_editor_sheet")
        .then(if (LocalReducedMotion.current) Modifier else Modifier.animateContentSize(tween(140))),
        shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 0.dp, bottomEnd = 0.dp),
        color = MoeriseColors.SheetSurface, shadowElevation = 3.dp) {
        Column(Modifier.drawWithContent {
            drawContent()
            val edge = 18.dp.toPx()
            val line = 1.dp.toPx()
            drawLine(palette.CardBorder, Offset(edge, line / 2), Offset(size.width - edge, line / 2), strokeWidth = line)
        }.navigationBarsPadding().padding(start = 20.dp, top = 14.dp, end = 20.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(editorScroll).testTag("writing_scroll")) {
            BasicTextField(
                value = field, onValueChange = { changeField(continueMarkdownInput(field, it)) }, visualTransformation = transformation,
                onTextLayout = { textLayout = it },
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 8.dp, bottom = 4.dp)
                    .testTag(editorTag).onPreviewKeyEvent {
                        if (it.type == KeyEventType.KeyDown && it.key == Key.Escape) {
                            onCancel(); true
                        } else if (it.type == KeyEventType.KeyDown && it.key == Key.Enter &&
                            (it.isCtrlPressed || it.isMetaPressed) && canSave) { if (editorId != null) haptic(); onSave(); true } else false
                    }.focusRequester(editorFocus).onFocusChanged {
                        focused = it.isFocused
                        if (!focused) { frozenTags = null; suggestionsActive = false }
                    }.semantics {
                        contentDescription = strings.text("写点什么", "Write a note")
                },
                readOnly = state.busy,
                cursorBrush = SolidColor(MoeriseColors.Accent),
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MoeriseColors.Ink),
                decorationBox = { input ->
                    Box(Modifier.testTag(if (draft.content.isEmpty()) "${editorTag}_empty" else "${editorTag}_filled").drawBehind {
                        val layout = textLayout ?: return@drawBehind
                        if (layout.layoutInput.text.text != field.text) return@drawBehind
                        val stroke = 2.dp.toPx()
                        val left = -6.dp.toPx()
                        val fontSize = layout.layoutInput.style.fontSize.toPx()
                        var first = 0
                        for ((index, span) in quoteSpans.withIndex()) {
                            if (quoteSpans.getOrNull(index - 1)?.end?.plus(1) != span.start) {
                                first = layout.getLineForOffset(span.start)
                            }
                            if (quoteSpans.getOrNull(index + 1)?.start == span.end + 1) continue
                            val last = layout.getLineForOffset(span.end - 1)
                            val top = maxOf(layout.getLineTop(first), layout.getLineBaseline(first) - .85f * fontSize)
                            val bottom = minOf(layout.getLineBottom(last), layout.getLineBaseline(last) + .15f * fontSize)
                            drawLine(palette.QuoteBar, Offset(left, top + stroke / 2),
                                Offset(left, bottom - stroke / 2), stroke, StrokeCap.Round)
                        }
                    }) {
                        if (draft.content.isEmpty()) Text(
                            strings.text("此刻……", "Right now…"),
                            color = MoeriseColors.InkColophon, style = MaterialTheme.typography.bodyLarge,
                        )
                        input()
                    }
                },
            )
            val attachmentsEnabled = !state.busy && state.pending == null && draft.conflictJson == null
            ComposerAttachmentPreviews(baseline, core, edits, strings, attachmentsEnabled,
                controller::removeStaged, controller::toggleRemoval, onLightbox)
            edits.staged.filterNot { it.type.startsWith("image/") }.forEach { file ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(file.filename, modifier = Modifier.weight(1f).padding(top = 12.dp))
                    TextButton(onClick = { controller.removeStaged(file.id) }, enabled = attachmentsEnabled) {
                        Text(strings.text("移除", "Remove"))
                    }
                }
            }
            baseline?.attachments?.filterNot { core != null && it.isImageAttachment() }?.forEach { item ->
                val name = item["name"]?.jsonPrimitive?.content ?: return@forEach
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(item["filename"]?.jsonPrimitive?.content ?: name, modifier = Modifier.weight(1f).padding(top = 12.dp))
                    TextButton(onClick = { controller.toggleRemoval(name) }, enabled = attachmentsEnabled) {
                        Text(if (name in edits.removed) strings.text("保留", "Keep") else strings.text("移除", "Remove"))
                    }
                }
            }
            state.error?.let { Text(editorError(it, strings), color = MaterialTheme.colorScheme.error) }
            }
            actionContent()
        }
    }
}

@Composable
internal fun ConflictDialog(state: EditorUiState, controller: EditorController, strings: Strings,
    onFork: (String, AttachmentEdits) -> Unit, onClose: () -> Unit) {
    val draft = state.draft ?: return
    val body = draft.conflictJson?.let { runCatching { CoreJson.parseToJsonElement(it).jsonObject }.getOrNull() } ?: return
    val remote = body["remote"]?.let { runCatching { CoreJson.decodeFromJsonElement<Note>(it) }.getOrNull() }
    val submitted = body["submitted"]?.jsonObject?.get("content")?.jsonPrimitive?.content.orEmpty()
    var merged by remember(draft.id, draft.conflictJson) { mutableStateOf(draft.content) }
    val attachments = draft.attachmentEdits()
    var selectedFiles by remember(draft.id, draft.conflictJson) { mutableStateOf(attachments.staged.map { it.id }.toSet()) }
    var selectedRemovals by remember(draft.id, draft.conflictJson) { mutableStateOf(attachments.removed.toSet()) }
    PaperPrompt(strings.text("合并笔记", "Merge note"), onClose, body = {
                Text(strings.text("提交的版本", "Submitted version"), style = MaterialTheme.typography.titleSmall)
                SelectionContainer { Text(submitted) }
                if (submitted != draft.content) {
                    Text(strings.text("本机版本", "Local version"), style = MaterialTheme.typography.titleSmall)
                    SelectionContainer { Text(draft.content) }
                }
                Text(strings.text("服务器版本", "Server version"), style = MaterialTheme.typography.titleSmall)
                SelectionContainer { Text(remote?.content ?: strings.text("无法读取服务器版本。", "Could not read the server version.")) }
                if (remote == null && draft.targetName != null) TextButton(onClick = controller::refreshConflict) {
                    Text(strings.text("重新读取", "Read again"))
                }
                PaperTextField(merged, { merged = it }, strings.text("合并后的正文", "Merged content"), "conflict_merge_content",
                    enabled = !state.busy, minLines = 3)
                attachments.staged.forEach { file ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("conflict_add_${file.id}")
                        .toggleable(file.id in selectedFiles, role = Role.Checkbox) {
                            selectedFiles = if (it) selectedFiles + file.id else selectedFiles - file.id
                        }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Checkbox(file.id in selectedFiles, onCheckedChange = null)
                        Text(strings.text("重新添加：", "Add again: ") + file.filename)
                    }
                }
                remote?.attachments?.forEach { item ->
                    val name = item["name"]?.jsonPrimitive?.content ?: return@forEach
                    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("conflict_remove_$name")
                        .toggleable(name in selectedRemovals, role = Role.Checkbox) {
                            selectedRemovals = if (it) selectedRemovals + name else selectedRemovals - name
                        }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Checkbox(name in selectedRemovals, onCheckedChange = null)
                        Text(strings.text("移除：", "Remove: ") + (item["filename"]?.jsonPrimitive?.content ?: name))
                    }
                }
        }, actions = {
            PaperPromptAction(strings.text("返回", "Back"), onClose)
            PaperPromptAction(strings.text("作为新笔记编辑", "Edit as a new note"), enabled = !state.busy, onClick = {
                onFork(merged, AttachmentEdits(staged = attachments.staged.filter { it.id in selectedFiles }))
            }, modifier = Modifier.testTag("conflict_fork"))
            PaperPromptAction(strings.text("应用合并", "Apply merge"), primary = true,
                enabled = !state.busy && remote != null && draft.targetName == remote.name, onClick = {
                if (remote != null) {
                    val remoteNames = remote.attachments.mapNotNull { it["name"]?.jsonPrimitive?.content }.toSet()
                    controller.merge(merged, remote, AttachmentEdits(attachments.staged.filter { it.id in selectedFiles },
                        selectedRemovals.filter { it in remoteNames }))
                    onClose()
                }
            }, modifier = Modifier.testTag("conflict_apply"))
        })
}

fun editorError(code: String, strings: Strings): String = when (code) {
    "LOCAL_REMOVE_FAILED" -> strings.text("本机数据未能全部删除，请重试。", "Could not delete all local data. Try again.")
    "LOCAL_READ_FAILED" -> strings.text("无法读取本机笔记，请重试。", "Could not read local notes. Try again.")
    "LOCAL_WRITE_FAILED" -> strings.text("本机保存失败，请释放存储空间后重试。", "Could not save on this device. Free storage and retry.")
    "NOTE_REQUEST_TOO_LARGE" -> strings.text("笔记超过可提交的大小。", "This note is too large to submit.")
    "CONTENT_EMPTY" -> strings.text("请先写下笔记。", "Write a note first.")
    "SOURCE_CHANGED" -> strings.text("服务器笔记已变化，请合并后再保存。", "The server note changed. Merge before saving.")
    "WRITE_OUTCOME_UNKNOWN" -> strings.text("操作结果待核对。请重试操作。", "The result is unconfirmed. Retry the action.")
    "IDEMPOTENCY_CONFLICT" -> strings.text("保存请求发生冲突，请编辑笔记并合并。", "The save request conflicts. Edit the note to merge.")
    "ATTACHMENT_QUOTA" -> strings.text("附件存储空间已满。", "Attachment storage is full.")
    "ATTACHMENT_UPLOAD_EXPIRED" -> strings.text("部分附件已过期，请重试。", "Some attachments expired. Try again.")
    "ATTACHMENT_EMPTY" -> strings.text("请选择非空附件。", "Select a nonempty attachment.")
    "ATTACHMENT_READ_FAILED", "ATTACHMENT_MISSING", "ATTACHMENT_CHANGED" -> strings.text("附件无法读取，请重新选择文件。", "Could not read the file. Select it again.")
    "ATTACHMENT_REFERENCED", "ATTACHMENT_DELETE_REJECTED" -> strings.text("正文仍引用要移除的图片，请修改引用后再保存。", "Content still references a removed image. Edit the reference before saving.")
    else -> connectionError(code, strings)
}
