package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.CoreClient
import io.github.fermin214.moerise.data.DraftEntity
import io.github.fermin214.moerise.data.NoteRepository
import io.github.fermin214.moerise.data.epochMillis
import io.github.fermin214.moerise.data.noteName
import io.github.fermin214.moerise.data.orderedNotes
import io.github.fermin214.moerise.domain.Note
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class TimelineUiState(
    val notes: List<Note> = emptyList(),
    val nextPageToken: String = "",
    val loading: Boolean = false,
    val fresh: Boolean = false,
    val error: String? = null,
    val snapshotAt: Long = 0,
    val refreshing: Boolean = false,
    val loadingMore: Boolean = false,
    val displayKeys: Map<String, String> = emptyMap(),
    val localDrafts: List<DraftEntity> = emptyList(),
    val pinnedCount: Int = 0,
    val pinnedOnly: Boolean = false,
) {
    val canPageOffline: Boolean get() = nextPageToken.startsWith("local:")
}

private const val timelinePageSize = 20

class TimelineController(
    private val repository: suspend () -> NoteRepository,
    private val core: () -> CoreClient?,
    private val scope: CoroutineScope,
    private val filter: String = "NORMAL",
    private val visible: (String) -> Boolean = { true },
    private val localPage: suspend (NoteRepository, String, String, Int) -> Pair<List<Note>, Boolean> = { repo, account, state, size ->
        repo.localNotesPage(account, state, size, 0)
    },
) {
    private val mutable = MutableStateFlow(TimelineUiState())
    val state = mutable.asStateFlow()
    private var key: String? = null
    private var generation = 0L
    private var request: Job? = null
    private var pageCount = 1
    private var pinnedOnly = false
    private val projectionRead = Mutex()
    private var deliveredProjection: Long? = null
    private fun canRead(account: String, stamp: Long) = key == account && generation == stamp && visible(account)

    fun reset(accountKey: String?) {
        ++generation
        request?.cancel()
        key = accountKey
        deliveredProjection = null
        pageCount = 1
        pinnedOnly = false
        mutable.value = TimelineUiState()
    }

    suspend fun stopForRemoval() {
        val previous = request
        reset(null)
        previous?.join()
    }

    suspend fun refreshProjection() {
        val account = key ?: return
        val stamp = generation
        try { readProjection(account, stamp) }
        catch (error: Exception) {
            if (error is CancellationException) throw error
            if (canRead(account, stamp)) mutable.update { it.copy(error = "LOCAL_READ_FAILED") }
        }
    }

    private suspend fun readProjection(account: String, stamp: Long, append: Boolean = false) = projectionRead.withLock {
        if (!canRead(account, stamp)) return@withLock
        val repo = repository()
        var force = append
        while (canRead(account, stamp)) {
            val revision = repo.projection.value
            if (!force && deliveredProjection == revision) break
            val pinnedCount = if (filter == "NORMAL") repo.activePinnedCount(account) else 0
            val kept = pinnedOnly && pinnedCount > 0
            val count = if (pinnedOnly && !kept) 1 else pageCount + if (append) 1 else 0
            val (notes, more) = if (kept) repo.localNotesPage(account, filter, timelinePageSize * count, 0, pinnedOnly = true)
                else localPage(repo, account, filter, timelinePageSize * count)
            val drafts = repo.queuedNotes(account)
            val confirmed = repo.isNotesSynced(account)
            if (!canRead(account, stamp)) break
            if (repo.projection.value != revision) continue
            pinnedOnly = kept
            val next = if (more) "local:${notes.size}" else ""
            mutable.update { previous ->
                val unchanged = notes == previous.notes && drafts == previous.localDrafts && next == previous.nextPageToken
                previous.copy(notes = if (unchanged) previous.notes else notes, nextPageToken = next,
                    fresh = confirmed, error = null, localDrafts = drafts, pinnedCount = pinnedCount, pinnedOnly = kept,
                    snapshotAt = if (unchanged && previous.snapshotAt != 0L) previous.snapshotAt else epochMillis())
            }
            pageCount = count
            deliveredProjection = revision
            force = false
        }
    }

    fun selectPinned(value: Boolean) {
        if (filter != "NORMAL" || pinnedOnly == value) return
        ++generation
        request?.cancel()
        deliveredProjection = null
        pageCount = 1
        pinnedOnly = value
        mutable.update { it.copy(loading = false, loadingMore = false, refreshing = false) }
        scope.launch { refreshProjection() }
    }

    fun refresh(userInitiated: Boolean = false) = load(false, userInitiated)
    fun more() = load(true, false)

    private fun load(append: Boolean, userInitiated: Boolean) {
        val account = key ?: return
        val stamp = generation
        if (!canRead(account, stamp) || append && !state.value.canPageOffline) return
        if (state.value.loading && (!userInitiated || !state.value.loadingMore)) return
        request?.cancel()
        mutable.update { it.copy(loading = true, loadingMore = append, refreshing = userInitiated, error = null) }
        request = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val repo = repository()
                if (!append && (userInitiated || !repo.isNotesSynced(account))) core()?.let { repo.syncNotes(account, it) }
                readProjection(account, stamp, append)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (canRead(account, stamp)) mutable.update { it.copy(error = errorCode(error)) }
            } finally {
                if (canRead(account, stamp) && request === coroutineContext[Job])
                    mutable.update { it.copy(loading = false, loadingMore = false, refreshing = false) }
            }
        }
        request?.start()
    }

    internal fun acceptChangedNote(account: String, previousName: String, note: Note?, draft: DraftEntity?, displayKey: String? = null) {
        if (!canRead(account, generation)) return
        mutable.update { previous ->
            val name = note?.name ?: previousName
            val selected = note?.takeIf { it.state == filter && (!previous.pinnedOnly || it.pinned) }
            val rows = previous.notes.filterNot { it.name == previousName || it.name == name } + listOfNotNull(selected)
            val notes = orderedNotes(rows).let { if (previous.canPageOffline) it.take(timelinePageSize * pageCount) else it }
            previous.copy(notes = notes,
                localDrafts = previous.localDrafts.filterNot { it.noteName == previousName || it.noteName == name } + listOfNotNull(draft),
                displayKeys = if (displayKey == null) previous.displayKeys else previous.displayKeys + (name to displayKey))
        }
    }
}
