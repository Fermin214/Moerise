package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.*
import io.github.fermin214.moerise.domain.Note
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

data class LogoutState(val account: String, val counts: LocalRemovalCounts? = null, val error: String? = null)

enum class SaveOutcome { COMMITTED, NOT_COMMITTED }

internal data class MobileNotice(val account: String?, val code: String, val undo: (() -> Unit)? = null)

internal class MobileNotices {
    private val undo = Channel<MobileNotice>(Channel.UNLIMITED)
    private val ordinary = Channel<MobileNotice>(Channel.UNLIMITED)

    fun offer(notice: MobileNotice) {
        (if (notice.undo == null) ordinary else undo).trySend(notice)
    }

    suspend fun collect(account: String?, show: suspend (MobileNotice) -> Unit) = coroutineScope {
        fun canShow(notice: MobileNotice) = notice.account == account && (notice.undo as? ArchiveUndo)?.failed != true
        var priority: MobileNotice? = null
        while (isActive) {
            val notice = priority ?: select {
                undo.onReceive { it }
                ordinary.onReceive { it }
            }
            priority = null
            if (!canShow(notice)) continue
            if (notice.undo != null) {
                show(notice)
            } else {
                val showing = launch { show(notice) }
                try {
                    do {
                        priority = select {
                            undo.onReceive { it }
                            showing.onJoin { null }
                        }
                    } while (priority?.let { !canShow(it) } == true)
                } finally {
                    showing.cancelAndJoin()
                }
            }
        }
    }
}

class MobileController(
    val session: SessionController,
    private val repository: suspend () -> NoteRepository,
    private val scope: CoroutineScope,
    private val clearFiles: suspend () -> Unit = {},
    private val onQueueChanged: () -> Unit = {},
    initialForeground: Boolean = true,
    installPreferences: InstallPreferences? = null,
    preheatImages: suspend (CoreClient, List<Note>) -> Unit = { _, _ -> },
    readHomePage: suspend (NoteRepository, String, String, Int) -> Pair<List<Note>, Boolean> = { repo, key, state, size ->
        repo.localNotesPage(key, state, size, 0)
    },
    private val loadDrafts: suspend () -> NoteRepository = repository,
) {
    val privacy = PrivacyController(installPreferences, session, scope)
    private val editorLock = Mutex()
    private val registryLock = Mutex()
    private val mutableNoteEditors = MutableStateFlow<Map<String, EditorController>>(emptyMap())
    val noteEditors = combine(mutableNoteEditors, session.state.map { it.profile?.accountKey }.distinctUntilChanged()) { editors, key ->
        editors.filterValues { it.state.value.accountKey == key && key != null }
    }.stateIn(scope, SharingStarted.Eagerly, emptyMap())
    private var focusedEditor: String? = null
    private var editorFocusRevision = 0L
    private val mutableComposerOpen = MutableStateFlow(false)
    val composerOpen = mutableComposerOpen.asStateFlow()

    fun leaveWriting() {
        editorFocusRevision++
    }

    val noteEditor: EditorController get() = focusedEditor?.let(::getNoteEditor) ?: editor
    private fun accountVisible(account: String) = session.state.value.let {
        it.profile?.accountKey == account && !it.needsLogin && !clearing.value
    }
    val timeline = TimelineController(repository, { session.core }, scope, visible = ::accountVisible, localPage = readHomePage)
    val archive = TimelineController(repository, { session.core }, scope, "ARCHIVED", ::accountVisible)
    val filterReads = FilterReads(repository, { session.state.value.profile?.accountKey?.takeIf(::accountVisible) },
        { session.state.value.profile?.timezone ?: "UTC" }, scope)
    val search = SearchController({ session.core }, { session.state.value.profile?.accountKey?.takeIf(::accountVisible) }, scope, filterReads, privacy, repository, online = { session.state.value.connected }) {
        session.state.value.profile?.timezone ?: "UTC"
    }
    val sidebar = SearchController({ session.core }, { session.state.value.profile?.accountKey }, scope, filterReads, repository = repository) {
        session.state.value.profile?.timezone ?: "UTC"
    }
    val review = ReviewController({ session.core }, { session.state.value.profile?.accountKey }, scope, privacy, repository, preheatImages)
    val walk = WalkController({ session.core }, { session.state.value.profile?.accountKey }, scope, privacy, repository,
        enablePrefetch = true, online = { session.state.value.connected }, preheatImages = preheatImages)
    val stars = StarMapController(repository, { session.core }, { session.state.value.profile?.accountKey }, scope, privacy, online = { session.state.value.connected })
    internal val notices = MobileNotices()
    private val mutableNewTimelineKey = MutableStateFlow<String?>(null)
    internal val newTimelineKey = mutableNewTimelineKey.asStateFlow()
    internal fun consumeNewTimelineKey(key: String) {
        mutableNewTimelineKey.compareAndSet(key, null)
    }
    internal fun notice(code: String, undo: (() -> Unit)? = null) {
        notices.offer(MobileNotice(session.state.value.profile?.accountKey, code, undo))
    }
    val settings = SettingsController({ session.core }, {
        session.state.value.takeUnless { it.busy }?.profile?.accountKey?.takeIf(::accountVisible)
    }, scope,
        ::settingsChanged, { notice(it) }, onSnapshot = { snapshot ->
            val enabled = snapshot["settings"]?.jsonObject?.get("embedding")?.jsonObject?.get("enabled")?.jsonPrimitive?.boolean
            if (enabled != walk.state.value.embeddingEnabled) walk.configurationChanged(enabled)
            if (enabled != null) search.setSemanticAvailable(enabled)
        }, repository = repository)
    private var settingsLists: Pair<String, SettingsLists>? = null
    internal fun settingsLists(): SettingsLists? {
        val key = session.state.value.profile?.accountKey?.takeIf(::accountVisible) ?: return null
        val active = session.core ?: return null
        settingsLists?.let { (owner, lists) -> if (owner == key && lists.client === active) return lists }
        return SettingsLists(active).also { settingsLists = key to it }
    }
    internal fun refreshSettingsNotes(lists: SettingsLists) {
        synchronize()
        scope.launch { if (settingsLists()?.let { it === lists } == true) lists.refreshNotes() }
    }
    val homeNote = NoteDetailController(repository, { session.state.value.profile?.accountKey }, { session.core }, scope)
    private val mutableUncertainDeletions = MutableStateFlow<Pair<String, List<UncertainDeletion>>?>(null)
    internal val uncertainDeletions = mutableUncertainDeletions.asStateFlow()
    private val noteActions = NoteDeleteActions(repository,
        { session.state.value.captureAccount?.takeIf(::accountVisible) }, { notice(it) }, ::awaitStateActionProjection)
    internal val stateActions = NoteStateActions(repository,
        { session.state.value.profile?.accountKey?.takeIf(::accountVisible) },
        { session.core?.takeIf { session.state.value.connected } }, scope, onNotice = ::notice,
        onRefresh = ::scheduleActions, awaitReplica = { awaitStateActionProjection(it) },
        onEnqueued = ::scheduleActions, draftLock = editorLock)
    private fun settingsChanged(before: JsonObject, after: JsonObject, changedSecrets: Set<String>) {
        val key = session.state.value.profile?.accountKey ?: return
        val previous = before.getValue("settings").jsonObject
        val current = after.getValue("settings").jsonObject
        val zoneChanged = previous["timezone"] != current["timezone"]
        val starsChanged = previous["stargazing"] != current["stargazing"]
        val embeddingChanged = "embedding_api_key" in changedSecrets || previous["embedding"] != current["embedding"] ||
            before["secrets"]?.jsonObject?.get("embedding_api_key") != after["secrets"]?.jsonObject?.get("embedding_api_key")
        val timezone = current.getValue("timezone").jsonPrimitive.content
        val enabled = current.getValue("stargazing").jsonObject.getValue("enabled").jsonPrimitive.boolean
        if (zoneChanged || starsChanged) session.acceptSettings(key, timezone, enabled)
        if (zoneChanged || starsChanged || embeddingChanged) stars.clear()
        if (zoneChanged) {
            filterReads.clear()
            sidebar.clear()
            refreshTimelines()
        }
        if (zoneChanged || previous["review"] != current["review"]) review.clear()
        if (embeddingChanged) {
            val embEnabled = current["embedding"]?.jsonObject?.get("enabled")?.jsonPrimitive?.boolean
            walk.configurationChanged(embEnabled)
            if (embEnabled != null) search.setSemanticAvailable(embEnabled)
        } else walk.invalidatePrefetch()
        if ((zoneChanged || embeddingChanged) && search.state.value.query != SearchQuery()) search.search()
        if (zoneChanged || starsChanged || embeddingChanged) updateDiscovery()
    }
    private fun newEditor() = EditorController(repository, { session.core }, scope, editorLock) { draft ->
        if (accountVisible(draft.accountKey)) sync.updateDraft(draft.id, draft)
    }
    val editor = newEditor()
    private val writes = NoteWriteQueue(repository, editorLock, { listOf(editor) + mutableNoteEditors.value.values },
        { session.state.value.captureAccount?.takeIf(::accountVisible) }, privacy, onNotice = { notice(it) }, onCommitted = ::writeCommitted)
    val sync: SyncController = SyncController(session, repository, writes, scope, {}, initialForeground, privacy,
        draftLock = editorLock, reconcileActions = { key, client ->
            stateActions.reconcile(key)
            noteActions.reconcile(key, client)
        }, reconcileDeletionCheck = noteActions::check)

    fun prefetchWalk() {
        val state = session.state.value
        if (inForeground && !clearing.value && !state.needsLogin && state.connected) walk.prefetchInitial()
    }

    fun prefetchBough(intent: Boolean) {
        val state = session.state.value
        stars.prefetch(intent && inForeground && !clearing.value && !state.needsLogin && state.connected &&
            state.profile?.stargazingEnabled == true)
    }

    fun recoverConnection() {
        val connection = session.state.value
        if (connection.captureAccount != null && !connection.connected && !clearing.value) {
            sync.request(SyncTrigger.NETWORK_RECOVERED)
        }
    }

    private suspend fun writeCommitted(key: String, remaining: DraftEntity?, write: PendingWriteEntity, remote: Note?) {
        if (!accountVisible(key)) return
        val previousName = if (write.method == "POST") "queued:${write.draftId}" else "memos/${write.path.substringAfterLast('/')}"
        val name = remote?.name ?: remaining?.noteName ?: previousName
        val note = repository().effectiveNote(key, name)
        val stableKey = previousName.takeIf { it != name && write.method == "POST" }
        publishLocalNote(key, previousName, note, remaining, stableKey)
        sync.updateDraft(write.draftId, remaining)
    }

    private fun publishLocalNote(key: String, previousName: String, note: Note?, draft: DraftEntity?, displayKey: String? = null) {
        if (!accountVisible(key)) return
        timeline.acceptChangedNote(key, previousName, note, draft, displayKey)
        archive.acceptChangedNote(key, previousName, note, draft, displayKey)
    }
    private val mutableEditing = MutableStateFlow(false)
    val editing = mutableEditing.asStateFlow()
    private val editorRestoreFinished = MutableStateFlow<String?>(null)
    val restoredEditors = editorRestoreFinished.asStateFlow()
    private val editorFrameAccount = MutableStateFlow<String?>(null)
    private val mutableClearing = MutableStateFlow(false)
    val clearing = mutableClearing.asStateFlow()
    private val mutableLogout = MutableStateFlow<LogoutState?>(null)
    val logoutState = mutableLogout.asStateFlow()
    private val mutableLocalError = MutableStateFlow<String?>(null)
    val localError = mutableLocalError.asStateFlow()
    private var visiblePage: String? = null
    private val foregroundState = MutableStateFlow(initialForeground)
    private val inForeground get() = foregroundState.value
    private val prefetchAllowed = MutableStateFlow(initialForeground)
    private val filterSource = MutableStateFlow("NORMAL")
    private var refreshJob: Job? = null

    private suspend fun awaitStateActionProjection(key: String, deletedName: String? = null) {
        if (!accountVisible(key)) return
        try {
            if (deletedName != null && homeNote.state.value.name == deletedName) {
                val remains = repository().localNote(key, deletedName) != null
                if (accountVisible(key) && homeNote.state.value.name == deletedName) {
                    if (remains) homeNote.projectionChanged(key) else homeNote.clear()
                }
            }
            if (visiblePage == "archive") archive.refreshProjection() else timeline.refreshProjection()
            search.projectionChanged(key, refreshRanked = false, awaitLocal = true, deletedName = deletedName)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            notice("LOCAL_READ_FAILED")
        }
    }

    private fun refreshTimelines(active: String? = visiblePage) {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            timeline.refreshProjection()
            if (active == "archive" || archive.state.value.snapshotAt != 0L) archive.refreshProjection()
        }
    }

    fun page(value: String?) {
        val switched = visiblePage != value
        visiblePage = value
        if (value != "home") mutableNewTimelineKey.value = null
        if (switched && value in setOf("home", "archive")) refreshTimelines(value)
        if (value == "home" || value == "archive") filterSource.value = if (value == "home") "NORMAL" else "ARCHIVED"
        refreshVisibleSearch()
        prefetchAllowed.value = inForeground && (value == null || value == "home")
        updateDiscovery()
        if (value == "drafts" && !clearing.value) scope.launch {
            editor.flushForLifecycle()
        }
    }
    fun foreground(value: Boolean) {
        if (value && !inForeground) refreshTimelines()
        foregroundState.value = value
        privacy.foreground(value)
        settings.foreground(value)
        prefetchAllowed.value = value && (visiblePage == null || visiblePage == "home")
        sync.foreground(value)
        if (!value) { search.leave(); walk.invalidatePrefetch(); prefetchBough(false) }
        else refreshVisibleSearch()
        if (!value) onQueueChanged()
        updateDiscovery()
    }

    private fun refreshVisibleSearch() {
        if (inForeground && visiblePage in setOf("home", "archive") &&
            search.state.value.query.state == filterSource.value) search.refreshIfNeeded()
    }
    private fun updateDiscovery() {
        val available = session.state.value.profile != null && !session.state.value.needsLogin && inForeground && !clearing.value
        review.visible(available && visiblePage == "review")
        walk.connectivityChanged()
        walk.visible(available && visiblePage == "walk")
        stars.connectivityChanged()
        stars.visible(available && visiblePage == "map" && session.state.value.profile?.stargazingEnabled != false)
    }

    init {
        session.clearSettingsSnapshot = settings::clearCachedSnapshot
        session.onRequestFailure = { started, error ->
            privacy.record("request_error", usageResult(error), started, if (inForeground) "user" else "background", error)
        }
        scope.launch {
            stars.state.map { it.disabledReason }.distinctUntilChanged().collect { reason ->
                if (reason == "stargazing") session.state.value.profile?.let {
                    session.acceptSettings(it.accountKey, it.timezone, false)
                }
            }
        }
        scope.launch {
            var previousAccount: String? = null
            session.state.map { it.profile?.accountKey to it.needsLogin }.distinctUntilChanged().collectLatest { (account, rejected) ->
                val key = account.takeUnless { rejected }
                val switched = previousAccount != null && account != null && previousAccount != account
                previousAccount = key
                mutableNewTimelineKey.value = null
                leaveWriting()
                filterSource.value = "NORMAL"
                filterReads.clear(); sidebar.clear()
                if (logoutState.value?.account != key) mutableLogout.value = null
                editorRestoreFinished.value = null
                editorFrameAccount.value = null
                timeline.reset(key)
                archive.reset(key)
                search.clear()
                review.clear()
                walk.clear()
                stars.clear()
                settings.clear()
                settingsLists = settingsLists?.takeIf { it.first == key && it.second.client === session.core }
                homeNote.clear()
                mutableUncertainDeletions.value = null
                stateActions.clear()
                closeEditors()
                if (editor.state.value.accountKey != key) editor.close()
                if (switched) clearDownloadsAfterSessionChange()
                if (key != null && accountVisible(key)) coroutineScope {
                    launch { restoreEditors(key) }
                    if (session.state.value.profile?.stargazingEnabled == true) launch {
                        try { stars.restoreCache(key) }
                        catch (error: Exception) { if (error is CancellationException) throw error }
                    }
                    launch {
                        val repo = repository()
                        repo.projection.collect { revision ->
                            if (!accountVisible(key)) return@collect
                            val deletions = repo.uncertainDeletions(key)
                            if (!accountVisible(key)) return@collect
                            mutableUncertainDeletions.value = key to deletions
                            if (revision != 0L) {
                                walk.invalidatePrefetch()
                                launch { search.projectionChanged(key, inForeground && visiblePage in setOf("home", "archive")) }
                                launch { homeNote.projectionChanged(key) }
                                sync.refreshQueue(key)
                                launch { review.projectionChanged(key) }
                                launch { stars.projectionChanged(key) }
                            }
                            timeline.refreshProjection()
                            if (visiblePage == "archive" || archive.state.value.snapshotAt != 0L) archive.refreshProjection()
                        }
                    }
                }
            }
        }
        scope.launch {
            combine(session.state.map { it.captureAccount }.distinctUntilChanged(), clearing) { account, removing ->
                account.takeUnless { removing }
            }.distinctUntilChanged().collectLatest { key ->
                if (key == null) return@collectLatest
                try { stateActions.recover(key, sendPending = false) }
                catch (error: Exception) {
                    if (error is CancellationException) throw error
                    notice("LOCAL_READ_FAILED")
                }
            }
        }
        scope.launch {
            session.state.map { it.profile?.timezone }.distinctUntilChanged().collect {
                filterReads.clear(); sidebar.clear()
            }
        }
        scope.launch {
            val firstScreen = combine(editorFrameAccount, foregroundState, filterSource,
                session.state.map { it.profile?.takeUnless { _ -> it.needsLogin } to it.connected }.distinctUntilChanged()) { frame, foreground, source, connection ->
                val (profile, connected) = connection
                profile?.takeIf { foreground && frame == it.accountKey }?.let { Triple(it, source, connected) }
            }.distinctUntilChanged()
            combine(firstScreen, filterReads.revision) { target, revision -> target to revision }.collectLatest { (target) ->
                val (profile, state) = target ?: return@collectLatest
                try { filterReads.filters(state, serviceMonth(profile.timezone)) }
                catch (error: Exception) { if (error is CancellationException) throw error }
            }
        }
        scope.launch {
            combine(editorFrameAccount, prefetchAllowed, timeline.state.map { it.fresh }.distinctUntilChanged(),
                session.state.map { it.profile?.takeIf { _ -> it.connected && !it.needsLogin } }.distinctUntilChanged()) { frame, allowed, fresh, profile ->
                profile?.takeIf { allowed && fresh && frame == it.accountKey }
            }.distinctUntilChanged().collectLatest { profile ->
                if (profile == null) return@collectLatest
                delay(250)
                try {
                    coroutineScope {
                        launch { settings.prefetch() }
                        review.prefetch()
                    }
                } catch (error: Exception) { if (error is CancellationException) throw error }
            }
        }
        scope.launch {
            combine(
                session.state.map { Triple(it.profile, it.connected, it.needsLogin) }.distinctUntilChanged(),
                editorFrameAccount,
            ) { connection, ready -> connection to ready }.collect { (connection, ready) ->
                if (!connection.third && !clearing.value && connection.second && connection.first?.accountKey == ready && ready != null)
                    refreshTimelines()
                if (connection.first?.stargazingEnabled == false) stars.clear()
                updateDiscovery()
            }
        }
    }

    fun askLogout() {
        if (clearing.value) return
        session.state.value.profile?.accountKey?.let { mutableLogout.value = LogoutState(it) }
    }

    fun dismissLogout() {
        if (clearing.value) return
        val account = logoutState.value?.account ?: return
        mutableLogout.value = null
        if (accountVisible(account) && editorRestoreFinished.value != account)
            scope.launch { restoreEditors(account, ifPending = true) }
    }

    fun flush() {
        if (clearing.value) return
        scope.launch {
            if (clearing.value) return@launch
            flushEditors()
        }
    }
    fun retryDraft() {
        scope.launch {
            if (clearing.value) return@launch
            mutableLocalError.value = null
            val account = session.state.value.profile?.accountKey
            restoreEditors(account)
        }
    }
    fun save() {
        val key = focusedEditor
        if (key != null && getNoteEditor(key) != null) saveNote(key) else saveComposer()
    }
    fun openComposer() {
        val account = session.state.value.captureAccount?.takeIf(::accountVisible) ?: return
        if (logoutState.value != null || mutableComposerOpen.value || mutableNoteEditors.value.isNotEmpty()) return
        mutableLocalError.value = null
        editor.startCapture(account, restoring = editorRestoreFinished.value != account)
        mutableComposerOpen.value = true
    }

    fun closeComposer(onResult: (Boolean) -> Unit = {}) {
        leaveWriting()
        scope.launch {
            val closed = registryLock.withLock {
                if (clearing.value) return@withLock false
                editor.dismiss(::clearEditorMarker) {
                    mutableComposerOpen.value = false
                    mutableLocalError.value = null
                }
            }
            onResult(closed)
        }
    }

    fun saveComposer(reveal: () -> Boolean = { false }, onResult: (SaveOutcome) -> Unit = {}) {
        leaveWriting()
        scope.launch {
            if (clearing.value) { onResult(SaveOutcome.NOT_COMMITTED); return@launch }
            registryLock.withLock {
                val draft = editor.state.value.draft
                if (enqueue(editor, true)) {
                    mutableComposerOpen.value = false
                    if (draft != null && draft.targetName == null && visiblePage == "home" && reveal()) {
                        mutableNewTimelineKey.value = "queued:${draft.id}"
                    }
                    sync.request(SyncTrigger.ENQUEUED)
                    onResult(SaveOutcome.COMMITTED)
                    onQueueChanged()
                } else onResult(SaveOutcome.NOT_COMMITTED)
            }
        }
    }
    fun saveNote(key: String) {
        scope.launch {
            if (clearing.value) return@launch
            registryLock.withLock {
                val active = getNoteEditor(key) ?: return@withLock
                if (enqueue(active, false)) {
                    sync.request(SyncTrigger.ENQUEUED)
                    removeEditor(active, persist = false)
                    mutableLocalError.value = null
                    onQueueChanged()
                }
            }
        }
    }
    fun synchronize() {
        if (!clearing.value) sync.userRequest()
    }
    private suspend fun enqueue(editor: EditorController, returnHome: Boolean): Boolean {
        val draft = editor.state.value.draft ?: return false
        val started = epochMillis()
        val queued = editor.enqueue(returnHome) { frozen ->
            sync.publishEnqueued(frozen)
            val effective = repository().effectiveNote(frozen.accountKey, frozen.noteName)
            publishLocalNote(frozen.accountKey, frozen.noteName, effective, frozen)
            runCatching { privacy.beginWrite("${frozen.id}:${frozen.revision}", started) }
        }
        val result = if (queued) "success" else "failure"
        runCatching {
            privacy.record(if (draft.targetName == null) "create" else "edit", result, started)
            privacy.record("enqueue", result, started, code = editor.state.value.error)
        }
        return queued
    }
    private fun scheduleActions() {
        if (session.state.value.connected) sync.request(SyncTrigger.ENQUEUED)
        onQueueChanged()
    }

    fun togglePinned(note: Note) {
        if (!clearing.value) stateActions.togglePinned(note)
    }

    fun changeNoteState(note: Note) {
        if (!clearing.value) stateActions.change(note)
    }

    fun deleteNote(note: Note) {
        val key = session.state.value.captureAccount?.takeIf(::accountVisible) ?: return
        scope.launch {
            try {
                registryLock.withLock {
                    if (!accountVisible(key)) return@launch
                    getNoteEditor(note.name.removePrefix("queued:"))?.let { removeEditor(it, persist = false) }
                    editorLock.withLock {
                        if (!accountVisible(key)) return@launch
                        repository().queueDeletion(key, note)
                    }
                    if (homeNote.state.value.name == note.name) homeNote.clear()
                }
                scheduleActions()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (accountVisible(key)) notice("LOCAL_WRITE_FAILED")
            }
        }
    }

    fun checkNoteDeletion(name: String) {
        val (key, deletions) = uncertainDeletions.value ?: return
        if (accountVisible(key) && deletions.any { it.name == name }) {
            sync.checkDeletion(key, name)
        }
    }

    fun timelineFrameReady(account: String) {
        if (accountVisible(account)) editorFrameAccount.value = account
    }

    internal fun isHomeCapsuleAvailable(account: String): Boolean =
        accountVisible(account) && !mutableComposerOpen.value &&
            mutableNoteEditors.value.values.none { it.state.value.draft != null }

    fun openNote(name: String, cached: Note? = null) {
        if (clearing.value) return
        val fallback = cached ?: (timeline.state.value.notes + archive.state.value.notes + search.state.value.notes +
            review.state.value.batch?.items.orEmpty().mapNotNull { it.note } +
            listOfNotNull(walk.state.value.result?.item?.note, stars.state.value.reader)).firstOrNull { it.name == name }
        val at = if (timeline.state.value.notes.any { it.name == name }) timeline.state.value.snapshotAt else 0
        flush(); search.clear(); page("home")
        homeNote.open(name, fallback, at, online = session.state.value.connected)
    }
    fun closeNote() { flush(); homeNote.clear() }
    fun editNote(note: Note, onComposer: () -> Unit = {}) {
        openEditing(note.name, note, onComposer = onComposer) {}
    }

    fun toggleNoteTask(note: Note, sourceOffset: Int) {
        if (note.state != "NORMAL") return
        queueTaskToggle(note.name, sourceOffset) { repo, key ->
            if (repo.queuedNotes(key).any { it.targetName == note.name }) null
            else repo.restore(key, note).takeIf { it.pending == null }?.draft?.takeIf { it.content == note.content }
        }
    }

    fun toggleLocalTask(id: String, sourceOffset: Int) {
        queueTaskToggle(id, sourceOffset) { repo, key ->
            repo.storedDraftOrNull(key, id)?.takeUnless { it.pending?.status in setOf("sending", "unknown", "conflict") }?.draft
        }
    }

    private fun queueTaskToggle(id: String, sourceOffset: Int, load: suspend (NoteRepository, String) -> DraftEntity?) {
        val key = session.state.value.captureAccount?.takeIf(::accountVisible) ?: return
        scope.launch {
            try {
                registryLock.withLock {
                    if (!accountVisible(key) || getNoteEditor(id) != null) return@launch
                    val open = editor.state.value.draft
                    if (mutableComposerOpen.value && (open?.targetName == id || open?.id == id)) return@launch
                    editorLock.withLock {
                        if (!accountVisible(key) || session.state.value.connected && sync.state.value.status == SyncStatus.SYNCING) return@launch
                        val repo = repository()
                        val draft = load(repo, key)?.takeIf { it.conflictJson == null } ?: return@launch
                        val queued = repo.submitTaskToggle(draft, sourceOffset)?.frozen ?: return@launch
                        sync.publishEnqueued(queued)
                        publishLocalNote(key, queued.noteName, repo.effectiveNote(key, queued.noteName), queued)
                    }
                }
                scheduleActions()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (accountVisible(key)) notice("LOCAL_WRITE_FAILED")
            }
        }
    }
    fun finishEditing() {
        focusedEditor?.let { finishEditing(it) }
    }
    fun finishEditing(key: String, onResult: (Boolean) -> Unit = {}) {
        scope.launch {
            val closed = registryLock.withLock {
                if (clearing.value) return@withLock false
                val active = getNoteEditor(key) ?: return@withLock false
                active.dismiss(::clearEditorMarker) {
                    removeEditor(active, persist = false)
                    mutableLocalError.value = null
                }
            }
            onResult(closed)
        }
    }

    fun openDraft(id: String, onComposer: () -> Unit = {}, onOpened: () -> Unit) {
        openEditing(id, draftId = id, onComposer = onComposer, onOpened = onOpened)
    }

    fun getNoteEditor(key: String): EditorController? {
        val account = session.state.value.profile?.accountKey ?: return null
        return mutableNoteEditors.value[key]?.takeIf { it.state.value.accountKey == account } ?:
            mutableNoteEditors.value.values.firstOrNull {
                it.state.value.accountKey == account && (it.state.value.draft?.id == key || it.state.value.draft?.targetName == key)
            }
    }

    internal fun attachmentTarget(account: String, id: String): EditorController? =
        if (!accountVisible(account)) null else (listOf(editor) + mutableNoteEditors.value.values).firstOrNull {
            it.state.value.draft?.let { draft -> draft.accountKey == account && draft.id == id } == true
        }

    internal suspend fun awaitAttachmentTarget(account: String, id: String): EditorController? {
        combine(session.state, editorRestoreFinished, clearing, editor.state, mutableNoteEditors) { connection, finished, removing, _, _ ->
            !connection.loading && (connection.profile?.accountKey != account || connection.needsLogin ||
                !connection.busy && !removing && (attachmentTarget(account, id) != null || finished == account))
        }.first { it }
        return attachmentTarget(account, id)
    }

    private fun openEditing(
        key: String,
        note: Note? = null,
        draftId: String? = null,
        onComposer: () -> Unit,
        onOpened: () -> Unit,
    ) {
        val focusRevision = ++editorFocusRevision
        scope.launch {
            if (clearing.value) return@launch
            registryLock.withLock {
                val account = session.state.value.profile?.accountKey ?: return@withLock
                try {
                    mutableLocalError.value = null
                    if (!editor.flushForLifecycle()) return@withLock
                    val repo = repository()
                    val restored = draftId?.let { repo.storedDraftOrNull(account, it) }
                    val stored = restored?.draft ?: if (draftId == null) repo.queuedNotes(account).firstOrNull { it.targetName == note?.name } else null
                    if (!accountVisible(account) || focusRevision != editorFocusRevision) return@withLock
                    if (stored?.slot == "home" || note != null && editor.state.value.draft?.let {
                            it.accountKey == account && it.targetName == note.name
                        } == true) {
                        if (restored != null && !editor.adoptDraft(restored, preservePrevious = true)) return@withLock
                        editor.startCapture(account, restoring = false)
                        mutableComposerOpen.value = true
                        onComposer()
                        return@withLock
                    }
                    if (draftId != null && stored == null) {
                        mutableLocalError.value = "LOCAL_READ_FAILED"
                        return@withLock
                    }
                    val existing = getNoteEditor(key)
                    for (previous in mutableNoteEditors.value.values.distinct()) {
                        if (previous !== existing && !removeEditor(previous)) return@withLock
                    }
                    val active = existing ?: newEditor()
                    if (existing == null) {
                        if (stored != null) active.openStored(account, stored.id)
                        else active.open(account, requireNotNull(note))
                    }
                    if (clearing.value || account != session.state.value.profile?.accountKey || active.state.value.draft == null) {
                        if (!clearing.value && account == session.state.value.profile?.accountKey)
                            mutableLocalError.value = active.state.value.error ?: "LOCAL_READ_FAILED"
                        if (existing == null) removeEditor(active)
                        return@withLock
                    }
                    if (focusRevision != editorFocusRevision) {
                        removeEditor(active)
                        return@withLock
                    }
                    editor.stopCapture()
                    rememberEditing(account, "edit", requireNotNull(active.state.value.draft).id, key)
                    focusedEditor = key
                    mutableNoteEditors.value = mapOf(key to active)
                    mutableComposerOpen.value = false
                    mutableEditing.value = true
                    onOpened()
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    mutableLocalError.value = "LOCAL_WRITE_FAILED"
                }
            }
        }
    }

    private suspend fun rememberEditing(account: String, kind: String, id: String, key: String? = null) {
        repository().putFeature(account, ACTIVE_NOTE_EDITOR, buildJsonObject {
            put("kind", kind)
            put("draft_id", id)
            key?.let { put("key", it) }
        }.toString())
    }

    private suspend fun restoreEditors(account: String?, ifPending: Boolean = false) {
        if (account == null || !accountVisible(account) || ifPending && editorRestoreFinished.value == account) return
        val focus = editorFocusRevision
        try {
            val repo = loadDrafts()
            val marker = repo.feature(account, ACTIVE_NOTE_EDITOR)
            val parsed = runCatching { marker?.let { CoreJson.parseToJsonElement(it).jsonObject } }
            val saved = parsed.getOrNull()
            val id = saved?.get("draft_id")?.jsonPrimitive?.content
            val stored = id?.let { repo.storedDraftOrNull(account, it) }
            val homeActive = stored?.draft?.slot == "home" && saved?.get("kind")?.jsonPrimitive?.content != "edit"
            val home = if (homeActive) requireNotNull(stored) else repo.restore(account)
            if (!accountVisible(account) || logoutState.value?.account == account) return
            if (focus == editorFocusRevision && mutableNoteEditors.value.isEmpty() && editor.canRestoreCapture(account)) {
                val restoreEdit = stored != null && !homeActive
                val captureOpen = !restoreEdit && (mutableComposerOpen.value || homeActive)
                editor.acceptRestored(home, captureOpen)
                mutableComposerOpen.value = captureOpen
                if (restoreEdit) {
                    val draft = requireNotNull(stored).draft
                    val key = saved?.get("key")?.jsonPrimitive?.content ?: draft.targetName ?: draft.id
                    val active = newEditor()
                    active.acceptRestored(stored, captureOpen = false)
                    mutableNoteEditors.value = mapOf(key to active)
                    focusedEditor = key
                    mutableEditing.value = true
                }
            }
            if (id != null && stored == null) repo.clearActiveEditor(account, id)
            if (accountVisible(account) && parsed.isFailure) mutableLocalError.value = "LOCAL_READ_FAILED"
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (accountVisible(account)) mutableLocalError.value = "LOCAL_READ_FAILED"
        } finally {
            if (currentCoroutineContext().isActive && accountVisible(account) && logoutState.value?.account != account)
                editorRestoreFinished.value = account
        }
    }

    private suspend fun clearEditorMarker(draft: DraftEntity) =
        repository().clearActiveEditor(draft.accountKey, draft.id)

    private suspend fun removeEditor(active: EditorController, persist: Boolean = true): Boolean {
        if (!active.close(persist)) return false
        mutableNoteEditors.update { entries -> entries.filterValues { it !== active } }
        if (focusedEditor !in mutableNoteEditors.value) focusedEditor = mutableNoteEditors.value.keys.lastOrNull()
        mutableEditing.value = mutableNoteEditors.value.isNotEmpty()
        return true
    }

    private suspend fun flushEditors(): Boolean {
        if (!editor.flushForLifecycle()) return false
        for (active in mutableNoteEditors.value.values.distinct()) if (!active.flushForLifecycle()) return false
        return true
    }

    private suspend fun closeEditors(): Boolean = registryLock.withLock {
        mutableComposerOpen.value = false
        var success = true
        for (active in mutableNoteEditors.value.values.distinct()) if (!removeEditor(active)) success = false
        success
    }

    fun forkConflict(content: String, attachments: AttachmentEdits, onCreated: () -> Unit) {
        val key = focusedEditor ?: editor.state.value.draft?.id ?: return
        forkConflict(key, content, attachments, onCreated)
    }
    fun forkConflict(key: String, content: String, attachments: AttachmentEdits, onCreated: () -> Unit) {
        scope.launch {
            if (clearing.value) return@launch
            registryLock.withLock {
                val active = getNoteEditor(key) ?: editor.takeIf { it.state.value.draft?.id == key } ?: return@withLock
                if (active === editor) {
                    if (active.forkConflict(content, attachments)) {
                        mutableComposerOpen.value = true
                        onCreated(); sync.changed(); onQueueChanged()
                    }
                    return@withLock
                }
                if (editor.flushForLifecycle() && active.forkConflict(content, attachments)) {
                    val restored = active.state.value
                    if (editor.adoptDraft(RestoredDraft(requireNotNull(restored.draft), restored.pending), preservePrevious = true)) {
                        if (!removeEditor(active, persist = false)) return@withLock
                        mutableComposerOpen.value = true
                        onCreated(); sync.changed(); onQueueChanged()
                    }
                }
            }
        }
    }
    private suspend fun clearDownloadsAfterSessionChange() {
        try { clearFiles() }
        catch (error: Exception) { if (error is CancellationException) throw error }
    }

    fun confirmLogout(clearLocal: Boolean) {
        val request = logoutState.value ?: return
        val account = request.account
        if (clearing.value || account != session.state.value.profile?.accountKey) return
        mutableClearing.value = true
        mutableLogout.value = request.copy(error = null)
        scope.launch {
            var stopped = false
            var removing = false
            var purged = false
            try {
                if (!flushEditors()) error("LOCAL_WRITE_FAILED")
                if (account != session.state.value.profile?.accountKey) return@launch
                if (clearLocal && request.counts == null) {
                    val counts = repository().localRemovalCounts(account)
                    if (counts.requiresConfirmation) {
                        mutableLogout.update { request.copy(counts = counts, error = null) }
                        return@launch
                    }
                }
                stopped = true
                session.stopForRemoval()
                sync.stop()
                stateActions.stop()
                if (account != session.state.value.profile?.accountKey) return@launch
                if (clearLocal) {
                    removing = true
                    mutableLocalError.value = null
                    editorRestoreFinished.value = null
                    visiblePage = null
                    editorFrameAccount.value = null
                    updateDiscovery()
                    search.clear(); sidebar.clear(); filterReads.clear(); review.clear(); walk.clear(); settings.clear()
                    if (!closeEditors()) error("LOCAL_WRITE_FAILED")
                    editor.stopForRemoval(); homeNote.stopForRemoval()
                    stars.stopForRemoval()
                    timeline.stopForRemoval(); archive.stopForRemoval()
                    mutableEditing.value = false
                    val repo = repository()
                    val counts = repo.localRemovalCounts(account)
                    if (counts.requiresConfirmation && counts != request.counts) {
                        mutableLogout.value = request.copy(counts = counts, error = null)
                        return@launch
                    }
                    repo.clearAccountForLogout(account)
                    purged = true
                    session.logoutAfterRemoval(account, repo, clearFiles)
                    repo.finishAccountAttachmentRemoval(account)
                } else {
                    session.logout(clearFiles)
                }
                mutableLogout.value = null
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (account == session.state.value.profile?.accountKey)
                    mutableLogout.value = request.copy(error = if (clearLocal) "LOCAL_REMOVE_FAILED" else "LOGOUT_FAILED")
                else if (purged) session.reportRemovalFailure()
            } finally {
                mutableClearing.value = false
                if (currentCoroutineContext().isActive && !purged && account == session.state.value.profile?.accountKey) {
                    if (stopped) {
                        session.recoverAfterRemovalFailure()
                        if (removing) { timeline.reset(account); archive.reset(account) }
                        if (inForeground) sync.foreground(true)
                    }
                    if (logoutState.value?.account != account) restoreEditors(account, ifPending = true)
                }
            }
        }
    }
}
