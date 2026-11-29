package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.*
import io.github.fermin214.moerise.domain.Note
import io.github.fermin214.moerise.domain.NotePage
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLQueryComponent
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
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
    val canPageOffline: Boolean get() = nextPageToken.startsWith("local:") || nextPageToken == "cached"
}

private const val timelinePageSize = 20

internal data class LocalTimelinePage(val notes: List<Note>, val next: String, val snapshotAt: Long,
    val confirmed: Boolean, val legacyTail: List<Note> = emptyList())

internal suspend fun NoteRepository.firstLocalTimelinePage(account: String): LocalTimelinePage {
    val synced = isNotesSynced(account)
    val (notes, more) = localNotesPage(account, "NORMAL", timelinePageSize, 0)
    if (synced) {
        return LocalTimelinePage(notes, if (more) "local:${notes.size}" else "", epochMillis(), confirmed = true)
    }
    val cached = datedSnapshot(account)
    val cachedNotes = cached?.first?.notes ?: return LocalTimelinePage(notes, "", 0, confirmed = false)
    val tail = cachedNotes.drop(timelinePageSize)
    return LocalTimelinePage(cachedNotes.take(timelinePageSize), if (tail.isNotEmpty()) "cached" else "", cached.second,
        confirmed = cached.first.nextPageToken.isBlank() || cachedNotes.isNotEmpty(), legacyTail = tail)
}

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
    private var legacyTail = emptyList<Note>()
    private val cursors = mutableSetOf<String>()
    private val projectionRead = Mutex()
    private var deliveredProjection: Pair<String, Long>? = null
    private fun canRead(account: String) = key == account && visible(account)

    fun reset(accountKey: String?) {
        ++generation
        request?.cancel()
        key = accountKey
        deliveredProjection = null
        pageCount = 1
        legacyTail = emptyList()
        cursors.clear()
        mutable.value = TimelineUiState()
    }

    suspend fun stopForRemoval() {
        ++generation
        request?.cancelAndJoin()
        key = null
        legacyTail = emptyList()
        mutable.value = TimelineUiState()
    }

    internal fun acceptStartup(account: String, page: LocalTimelinePage) {
        if (!canRead(account) || state.value.fresh) return
        legacyTail = page.legacyTail
        mutable.value = TimelineUiState(notes = page.notes, nextPageToken = page.next, fresh = page.confirmed, snapshotAt = page.snapshotAt)
    }

    internal fun startupFailure(account: String) {
        if (canRead(account) && !state.value.fresh) mutable.update { it.copy(error = "LOCAL_READ_FAILED") }
    }

    suspend fun refreshProjection(legacyFallback: Boolean = true) {
        val account = key?.takeIf(::canRead) ?: return
        val stamp = generation
        val repo = repository()
        if (repo.isNotesSynced(account)) {
            if (deliveredProjection != (account to repo.projection.value)) readProjection(account, stamp)
        }
        else if (legacyFallback && stamp == generation && canRead(account)) refresh()
    }

    suspend fun reloadLocal() {
        val account = key?.takeIf(::canRead) ?: return
        readProjection(account, generation)
    }

    private suspend fun readProjection(account: String, stamp: Long, append: Boolean = false) = projectionRead.withLock {
        if (!canRead(account) || stamp != generation) return@withLock
        val repo = repository()
        if (!canRead(account) || stamp != generation || !repo.isNotesSynced(account)) return@withLock
        var force = append
        val count = pageCount + if (append) 1 else 0
        while (canRead(account) && stamp == generation) {
            val readProjection = account to repo.projection.value
            if (!force && deliveredProjection == readProjection) break
            val (local, hasMore) = localPage(repo, account, filter, timelinePageSize * count)
            if (!canRead(account) || stamp != generation) break
            pageCount = count
            applyNotes(local, if (hasMore) "local:${local.size}" else "", stamp)
            deliveredProjection = readProjection
            force = false
            if (repo.projection.value == readProjection.second) break
        }
    }

    private fun applyNotes(loaded: List<Note>, next: String, expectedGen: Long) {
        if (expectedGen != generation) return
        legacyTail = emptyList()
        val previous = state.value
        val byName = previous.notes.associateBy { it.name }
        val notes = loaded.map { note -> byName[note.name]?.takeIf { it == note } ?: note }
        val unchanged = notes == previous.notes && next == previous.nextPageToken
        mutable.value = previous.copy(
            notes = if (unchanged) previous.notes else notes,
            nextPageToken = next,
            fresh = true,
            error = null,
            snapshotAt = if (unchanged && previous.snapshotAt != 0L) previous.snapshotAt else epochMillis(),
        )
    }

    fun refresh(userInitiated: Boolean = false) = load(false, userInitiated)
    fun more() = load(true, false)

    private fun load(append: Boolean, userInitiated: Boolean) {
        val account = key?.takeIf(::canRead) ?: return
        val token = if (append) state.value.nextPageToken.takeIf { it.isNotBlank() } ?: return else ""
        if (state.value.loading && (!userInitiated || !state.value.loadingMore)) return
        if (token == "cached") {
            val next = legacyTail.take(timelinePageSize)
            legacyTail = legacyTail.drop(timelinePageSize)
            pageCount++
            mutable.update { it.copy(notes = (it.notes + next).distinctBy(Note::name),
                nextPageToken = if (legacyTail.isEmpty()) "" else "cached", error = null) }
            return
        }
        val active = core()
        if (active == null && !(append && token.startsWith("local:"))) return
        val stamp = ++generation
        request?.cancel()
        if (append && token.startsWith("local:")) {
            mutable.update { it.copy(loading = true, error = null, loadingMore = true) }
            request = scope.launch {
                try {
                    readProjection(account, stamp, append = true)
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    if (stamp == generation) mutable.update { it.copy(error = errorCode(error)) }
                } finally {
                    if (stamp == generation) mutable.update { it.copy(loading = false, loadingMore = false) }
                }
            }
            return
        }
        mutable.update { it.copy(loading = true, error = null, loadingMore = append,
            refreshing = !append && (userInitiated || it.refreshing)) }
        request = scope.launch {
            try {
                val repo = repository()
                if (!canRead(account)) return@launch
                if (repo.isNotesSynced(account)) {
                    if (userInitiated && active != null) repo.syncNotes(account, active)
                    readProjection(account, stamp, append)
                    return@launch
                }
                val client = active ?: return@launch
                if (filter == "NORMAL" && repo.hasPendingCreation(account)) return@launch
                val rows = mutableListOf<Note>()
                val seen = if (append) cursors.toMutableSet() else mutableSetOf()
                var next = token
                var loaded = 0
                val tail = state.value.notes.lastOrNull()?.name.takeIf { !append && pageCount > 1 }
                val oldNames = state.value.notes.mapTo(mutableSetOf()) { it.name }
                var added = 0
                do {
                    if (!canRead(account)) return@launch
                    val body = client.api(HttpMethod.Get,
                        "/notes?state=$filter&order=created_desc&page_size=20" +
                            if (next.isEmpty()) "" else "&page_token=${next.encodeURLQueryComponent(encodeFull = true)}")
                    val page = withContext(Dispatchers.Default) { CoreJson.decodeFromString<NotePage>(body) }
                    require(page.notes.all { it.instanceId == account.split('\u0000')[1] && it.state == filter }) { "ACCOUNT_CHANGED" }
                    rows.addAll(page.notes)
                    added += page.notes.count { it.name !in oldNames }
                    next = page.nextPageToken.takeIf { it.isNotBlank() && seen.add(it) }.orEmpty()
                    loaded++
                } while (!append && next.isNotBlank() && (loaded < pageCount ||
                        tail != null && rows.none { it.name == tail } && rows.size < state.value.notes.size + added && loaded < pageCount + 2))
                if (filter == "NORMAL" && repo.hasPendingCreation(account) || stamp != generation || !canRead(account)) return@launch
                if (repo.isNotesSynced(account)) {
                    readProjection(account, stamp, append)
                    return@launch
                }
                val previous = state.value
                val byName = previous.notes.associateBy { it.name }
                val notes = (if (append) previous.notes + rows else rows).distinctBy { it.name }
                    .map { note -> byName[note.name]?.takeIf { it == note } ?: note }
                val unchanged = notes == previous.notes && next == previous.nextPageToken
                if (filter == "NORMAL" && (!unchanged || !previous.fresh))
                    repo.cache(account, NotePage(notes, next))
                if (stamp == generation && canRead(account) && deliveredProjection == null) {
                    deliveredProjection = null
                    legacyTail = emptyList()
                    pageCount = if (append) pageCount + 1 else loaded
                    cursors.clear(); cursors.addAll(seen)
                    mutable.value = previous.copy(notes = if (unchanged) previous.notes else notes, nextPageToken = next, fresh = true,
                        snapshotAt = if (unchanged && previous.snapshotAt != 0L) previous.snapshotAt else epochMillis())
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (stamp == generation) mutable.update { it.copy(fresh = false, error = errorCode(error)) }
            } finally {
                if (stamp == generation) mutable.update { it.copy(loading = false, refreshing = false, loadingMore = false) }
            }
        }
    }

    fun remove(name: String) {
        legacyTail = legacyTail.filterNot { it.name == name }
        deliveredProjection = null
        ++generation
        request?.cancel()
        mutable.update { it.copy(notes = it.notes.filterNot { note -> note.name == name }, displayKeys = it.displayKeys - name,
            loading = false, refreshing = false, loadingMore = false) }
    }

    fun onSaved(accountKey: String, note: Note, displayKey: String? = null) {
        if (!canRead(accountKey) || accountKey.split('\u0000').getOrNull(1) != note.instanceId) return
        legacyTail = legacyTail.filterNot { it.name == note.name }
        ++generation
        request?.cancel()
        mutable.update { it.copy(notes = orderedNotes((listOf(note) + it.notes.filter { old -> old.name != note.name }).filter { it.state == filter }),
            loading = false, refreshing = false, loadingMore = false,
            displayKeys = if (displayKey == null) it.displayKeys else it.displayKeys + (note.name to displayKey)) }
    }
}
