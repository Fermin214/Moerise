package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.CoreClient
import io.github.fermin214.moerise.data.NoteRepository
import io.github.fermin214.moerise.data.epochMillis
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
    private val projectionRead = Mutex()
    private var deliveredProjection: Long? = null
    private fun canRead(account: String, stamp: Long) = key == account && generation == stamp && visible(account)

    fun reset(accountKey: String?) {
        ++generation
        request?.cancel()
        key = accountKey
        deliveredProjection = null
        pageCount = 1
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
        val count = pageCount + if (append) 1 else 0
        var force = append
        while (canRead(account, stamp)) {
            val revision = repo.projection.value
            if (!force && deliveredProjection == revision) break
            val (notes, more) = localPage(repo, account, filter, timelinePageSize * count)
            val confirmed = repo.isNotesSynced(account)
            if (!canRead(account, stamp)) break
            if (repo.projection.value != revision) continue
            val next = if (more) "local:${notes.size}" else ""
            mutable.update { previous ->
                val unchanged = notes == previous.notes && next == previous.nextPageToken
                previous.copy(notes = if (unchanged) previous.notes else notes, nextPageToken = next,
                    fresh = confirmed, error = null,
                    snapshotAt = if (unchanged && previous.snapshotAt != 0L) previous.snapshotAt else epochMillis())
            }
            pageCount = count
            deliveredProjection = revision
            force = false
        }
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

    internal fun acceptCreatedNote(account: String, note: Note, displayKey: String) {
        if (!canRead(account, generation)) return
        mutable.update { previous ->
            val notes = if (previous.notes.any { it.name == note.name }) previous.notes else listOf(note) + previous.notes
            previous.copy(notes = notes, displayKeys = previous.displayKeys + (note.name to displayKey))
        }
    }
}
