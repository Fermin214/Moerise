package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.*
import io.github.fermin214.moerise.domain.Note
import io.github.fermin214.moerise.markdown.NoteSearchRanker
import io.ktor.http.HttpMethod
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.*

@Serializable data class TagCount(val tag: String, val count: Int)
@Serializable data class TagPage(val tags: List<TagCount>)
@Serializable data class DayCount(val date: String, val count: Int)
@Serializable data class CalendarPage(val month: String, val days: List<DayCount>)
data class CalendarSummary(val months: Map<String, Int> = emptyMap(), val years: Map<Int, Int> = emptyMap())
@Serializable data class SearchSemantic(val used: Boolean = false, val reason: String = "")
@Serializable data class SearchPage(
    val notes: List<Note>, @SerialName("next_page_token") val nextPageToken: String = "",
    val mode: String, val semantic: SearchSemantic,
)

data class SearchQuery(
    val text: String = "", val mode: String = "keyword", val tags: Set<String> = emptySet(),
    val state: String = "NORMAL", val date: String = "",
) {
    internal val filtered: Boolean get() = text.isNotBlank() || tags.isNotEmpty() || date.isNotEmpty()

    internal fun matchesScope(note: Note, timezone: String): Boolean =
        (state == "ALL" || state == note.state) && tags.all { it in note.tags } &&
            (date.isEmpty() || displayServiceTime(note.createTime, timezone).take(10) == date)

    internal fun matchesKeyword(note: Note): Boolean = NoteSearchRanker.matches(text, note.content, note.tags)
}

data class SearchState(
    val query: SearchQuery = SearchQuery(), val notes: List<Note> = emptyList(), val next: String = "",
    val directNames: Set<String> = emptySet(),
    val relatedNotes: List<Note> = emptyList(),
    val relatedLoading: Boolean = false,
    val relatedRequested: Boolean = false,
    val relatedDone: Boolean = false,
    val relatedError: String? = null,
    val semanticAvailable: Boolean = true,
    val tags: List<TagCount> = emptyList(), val calendar: CalendarPage? = null,
    val calendarSummary: CalendarSummary = CalendarSummary(),
    val loading: Boolean = false, val refreshing: Boolean = false, val filtersLoading: Boolean = false, val error: String? = null,
    val filtersError: String? = null, val responseMode: String? = null, val semantic: SearchSemantic? = null,
    val tab: Int = 0, val month: String? = null,
    val localDrafts: List<DraftEntity> = emptyList(),
    val replicaHashes: Map<String, String> = emptyMap(),
) {
    internal fun hasReplicaVersion(note: Note): Boolean = replicaHashes[note.name] == note.sourceHash
}

class SearchController(
    private val core: () -> CoreClient?, private val account: () -> String?, private val scope: CoroutineScope,
    private val reads: FilterReads? = null,
    private val privacy: PrivacyController? = null,
    private val repository: (suspend () -> NoteRepository)? = null,
    private val online: () -> Boolean = { true },
    private val timezone: () -> String = { "UTC" },
) {
    private val mutable = MutableStateFlow(SearchState())
    val state = mutable.asStateFlow()
    private var generation = 0L
    private var queryGeneration = 0L
    private var relatedGeneration = 0L
    private var filterGeneration = 0L
    private var request: Job? = null
    private var relatedJob: Job? = null
    private var autoRelatedJob: Job? = null
    private var refreshPending = false
    private var loadedPages = 0
    private var visibleCards = emptyList<String>()
    private var indexedHits = emptySet<String>()
    private var rankedNotes = emptyList<Note>()
    private var rankedOverlay = emptyMap<String, Note?>()
    private var relatedSources = emptyList<Note>()
    private var relatedIndexedHits = emptySet<String>()
    private var editedAnchor: String? = null
    private var filters: Job? = null
    private val cursors = mutableSetOf<String>()

    fun clear() {
        cursors.clear()
        refreshPending = false
        loadedPages = 0
        visibleCards = emptyList()
        indexedHits = emptySet()
        rankedNotes = emptyList()
        rankedOverlay = emptyMap()
        relatedSources = emptyList()
        relatedIndexedHits = emptySet()
        editedAnchor = null
        ++generation; ++queryGeneration; ++relatedGeneration; ++filterGeneration
        request?.cancel(); filters?.cancel(); relatedJob?.cancel(); autoRelatedJob?.cancel()
        mutable.value = SearchState()
    }

    fun setSemanticAvailable(available: Boolean) {
        if (mutable.value.semanticAvailable == available) return
        if (!available) {
            ++relatedGeneration
            autoRelatedJob?.cancel()
            relatedJob?.cancel()
        }
        mutable.update {
            it.copy(
                semanticAvailable = available,
                relatedLoading = if (available) it.relatedLoading else false,
                relatedDone = if (available) false else it.relatedDone,
                relatedError = if (available) null else it.relatedError,
            )
        }
        if (available && state.value.query.text.isNotBlank() && state.value.directNames.isEmpty()) {
            search()
        }
    }

    fun onConnectionChanged(connected: Boolean) {
        if (!connected) {
            ++relatedGeneration
            autoRelatedJob?.cancel()
            relatedJob?.cancel()
            mutable.update { it.copy(relatedLoading = false) }
        } else if (state.value.query.text.isNotBlank()) {
            if (!state.value.semanticAvailable) {
                mutable.update { it.copy(semanticAvailable = true, relatedDone = false, relatedError = null) }
            }
            if (state.value.directNames.isEmpty() && !state.value.relatedDone) {
                search()
            }
        }
    }

    fun refresh() {
        search(append = false, manualRefresh = true)
    }

    fun change(query: SearchQuery) {
        if (query == state.value.query) return
        refreshPending = false
        loadedPages = 0
        visibleCards = emptyList()
        indexedHits = emptySet()
        rankedNotes = emptyList()
        rankedOverlay = emptyMap()
        relatedSources = emptyList()
        relatedIndexedHits = emptySet()
        editedAnchor = null
        ++generation; ++queryGeneration; ++relatedGeneration
        request?.cancel(); relatedJob?.cancel(); autoRelatedJob?.cancel()
        val stateChanged = query.state != state.value.query.state
        if (stateChanged) {
            ++filterGeneration; filters?.cancel()
            mutable.update { it.copy(tags = emptyList(), filtersLoading = false, filtersError = null) }
        }
        val keepLocalList = !stateChanged && query.mode == "keyword" && state.value.query.mode == "keyword"
        mutable.update {
            it.copy(
                query = query,
                notes = if (keepLocalList) it.notes else emptyList(),
                localDrafts = if (keepLocalList) it.localDrafts else emptyList(),
                directNames = if (keepLocalList) it.directNames else emptySet(),
                relatedNotes = emptyList(),
                relatedLoading = false,
                relatedRequested = false,
                relatedDone = false,
                relatedError = null,
                replicaHashes = emptyMap(),
                next = "",
                loading = false,
                error = null,
                responseMode = if (keepLocalList) it.responseMode else null,
                semantic = if (keepLocalList) it.semantic else null,
            )
        }
    }

    fun tab(value: Int) { mutable.update { it.copy(tab = value) } }
    fun month(value: String) { mutable.update { it.copy(month = value) } }

    internal fun visibleCards(query: SearchQuery, names: List<String>) {
        if (query == state.value.query) visibleCards = names
    }

    internal fun refreshIfNeeded() {
        if (refreshPending && request?.isActive != true) search()
    }

    internal suspend fun projectionChanged(key: String, refreshRanked: Boolean, awaitLocal: Boolean = false,
        deletedName: String? = null) {
        val query = state.value.query
        if (!query.filtered || key != account()) return
        val local = query.text.isBlank() || query.mode == "keyword"
        var restartRanked = false
        if (!local) {
            val stamp = generation
            var source: List<Note>
            var replica: SearchReplica
            do {
                source = rankedNotes
                replica = readReplica(key, source)
                if (key != account() || stamp != generation) return
            } while (source !== rankedNotes)
            val candidates = source.filterNot { it.name == deletedName && it.name !in replica.notes }
            val current = state.value
            val rows = withReplica(query, candidates, replica, indexedHits)
            indexedHits = indexedHits + replica.notes.keys
            if (candidates != source) rankedNotes = candidates
            restartRanked = deletedName != null && current.loading && request?.isActive == true
            val settled = (rankedOverlay.keys - replica.overlay.keys).isNotEmpty()
            val pendingChanged = rankedOverlay != replica.overlay
            rankedOverlay = replica.overlay
            val refresh = settled || !pendingChanged && rows != current.notes || restartRanked
            if (rows != current.notes) {
                val prior = current.notes.associateBy { it.name }
                editedAnchor = rows.firstOrNull {
                    it != prior[it.name] && (visibleCards.isEmpty() || it.name in visibleCards)
                }?.name
            }
            mutable.update { it.copy(notes = rows, replicaHashes = replica.notes.mapValues { row -> row.value.sourceHash },
                next = if (refresh) "" else it.next) }
            if (!refresh) return
        } else if (relatedSources.isNotEmpty()) {
            val stamp = generation
            val source = relatedSources
            val replica = readReplica(key, source)
            if (key != account() || stamp != generation) return
            val candidates = source.filterNot { it.name == deletedName && it.name !in replica.notes }
            relatedSources = candidates
            val projected = withReplica(query, candidates, replica, relatedIndexedHits)
                .filterNot { it.name in state.value.directNames }
                .take(8)
            relatedIndexedHits = relatedIndexedHits + replica.notes.keys
            mutable.update {
                it.copy(
                    relatedNotes = projected,
                    replicaHashes = it.replicaHashes + replica.notes.mapValues { row -> row.value.sourceHash },
                )
            }
        }
        ++generation
        request?.cancel()
        request = null
        mutable.update { it.copy(loading = false) }
        refreshPending = true
        if (local || refreshRanked || restartRanked) search()
        if (local && awaitLocal) while (request?.isActive == true) request?.join()
    }

    private suspend fun readReplica(key: String, notes: List<Note>): SearchReplica =
        if (notes.isEmpty()) SearchReplica(emptyMap(), emptyMap())
        else repository?.invoke()?.searchReplica(key, notes.map { it.name }) ?: SearchReplica(emptyMap(), emptyMap())

    private fun withReplica(
        query: SearchQuery, notes: List<Note>, replica: SearchReplica, indexed: Set<String> = emptySet(),
    ): List<Note> {
        val zone = timezone()
        return notes.mapNotNull { note ->
            if (note.name in replica.overlay) return@mapNotNull replica.overlay[note.name]?.takeIf { query.matchesScope(it, zone) }
            val local = replica.notes[note.name] ?: return@mapNotNull note.takeUnless { it.name in indexed }
            if (local.isNewerThan(note)) local.takeIf { query.matchesScope(it, zone) } else note
        }
    }

    fun requestRelated(explicit: Boolean = true) {
        val key = account() ?: return
        val query = state.value.query
        if (query.text.isBlank() || query.mode != "keyword") return
        autoRelatedJob?.cancel()
        if (explicit && !state.value.relatedRequested) {
            mutable.update { it.copy(relatedRequested = true) }
        }
        val active = core()
        if (active == null || !online() || !state.value.semanticAvailable) {
            if (explicit) {
                mutable.update {
                    it.copy(
                        relatedRequested = true,
                        relatedLoading = false,
                        relatedError = if (!it.semanticAvailable) "EMBEDDING_DISABLED" else "NETWORK_ERROR",
                    )
                }
            }
            return
        }
        if (relatedJob?.isActive == true) return
        if (state.value.relatedDone && state.value.relatedError == null) return
        val qGen = queryGeneration
        val relGen = ++relatedGeneration
        val pendingLocal = request
        val started = epochMillis()
        mutable.update {
            it.copy(
                relatedLoading = true,
                relatedRequested = it.relatedRequested || explicit,
                relatedError = null,
            )
        }
        relatedJob = scope.launch {
            try {
                if (pendingLocal?.isActive == true) pendingLocal.join()
                if (qGen != queryGeneration || relGen != relatedGeneration || key != account()) return@launch
                val collected = mutableListOf<Note>()
                val seen = mutableSetOf<String>()
                var cursor = ""
                var latestReplica = SearchReplica(emptyMap(), emptyMap())
                for (attempt in 0 until 2) {
                    val body = buildJsonObject {
                        put("query", query.text); put("mode", "semantic"); put("state", query.state)
                        put("tags", JsonArray(query.tags.sorted().map(::JsonPrimitive)))
                        put("date", query.date); put("page_size", 20); put("page_token", cursor)
                    }.toString()
                    val response = active.api(HttpMethod.Post, "/search", body)
                    val page = withContext(Dispatchers.Default) { CoreJson.decodeFromString<SearchPage>(response) }
                    if (qGen != queryGeneration || relGen != relatedGeneration || key != account()) return@launch
                    require(page.notes.all { it.instanceId == key.split('\u0000')[1] &&
                        Regex("^memos/[A-Za-z0-9_-]+$").matches(it.name) && it.sourceHash.isNotBlank() &&
                        it.state in setOf("NORMAL", "ARCHIVED") && (query.state == "ALL" || it.state == query.state)
                    }) { "ACCOUNT_CHANGED" }
                    for (note in page.notes) {
                        if (seen.add(note.name)) collected.add(note)
                    }
                    latestReplica = readReplica(key, collected)
                    if (qGen != queryGeneration || relGen != relatedGeneration || key != account()) return@launch
                    val direct = state.value.directNames
                    val visibleExtra = withReplica(query, collected, latestReplica, latestReplica.notes.keys)
                        .count { it.name !in direct }
                    cursor = page.nextPageToken.takeIf { it.isNotBlank() && it != cursor }.orEmpty()
                    if (visibleExtra >= 8 || cursor.isEmpty()) break
                }
                if (qGen != queryGeneration || relGen != relatedGeneration || key != account()) return@launch
                relatedSources = collected
                relatedIndexedHits = latestReplica.notes.keys
                val direct = state.value.directNames
                val projected = withReplica(query, collected, latestReplica, relatedIndexedHits)
                    .filterNot { it.name in direct }
                    .take(8)
                mutable.update {
                    it.copy(
                        relatedNotes = projected,
                        relatedLoading = false,
                        relatedDone = true,
                        relatedError = null,
                        replicaHashes = it.replicaHashes + latestReplica.notes.mapValues { row -> row.value.sourceHash },
                    )
                }
                privacy?.record("search_semantic", started = started)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (qGen != queryGeneration || relGen != relatedGeneration || key != account()) return@launch
                val code = errorCode(error)
                privacy?.record("search_semantic", usageResult(error), started, error = error)
                if (code == "EMBEDDING_DISABLED") {
                    mutable.update {
                        it.copy(
                            semanticAvailable = false,
                            relatedLoading = false,
                            relatedDone = true,
                            relatedError = null,
                        )
                    }
                } else {
                    mutable.update {
                        it.copy(
                            relatedLoading = false,
                            relatedDone = it.relatedRequested,
                            relatedError = if (it.relatedRequested) code else null,
                        )
                    }
                }
            } finally {
                if (relatedGeneration == relGen) {
                    mutable.update { it.copy(relatedLoading = false) }
                }
            }
        }
    }

    fun search(append: Boolean = false, manualRefresh: Boolean = false) {
        val key = account() ?: return
        if (state.value.loading) return
        val query = state.value.query
        val token = if (append) state.value.next.takeIf { it.isNotEmpty() } ?: return else ""
        val mutationRefresh = !append && refreshPending
        val pagesToRead = if (mutationRefresh) maxOf(1, loadedPages) else 1
        val stamp = ++generation
        val qGen = queryGeneration
        request?.cancel()
        if (!append) autoRelatedJob?.cancel()
        val effectiveMode = if (query.text.isBlank()) "keyword" else query.mode
        val localCandidate = effectiveMode == "keyword"
        val operation = "search_${if (query.text.isBlank()) "keyword" else query.mode}"
        val started = epochMillis()
        mutable.update { it.copy(loading = !localCandidate || append, refreshing = manualRefresh, error = null) }
        request = scope.launch {
            try {
                require(query.mode in setOf("keyword", "semantic", "hybrid")) { "SEARCH_MODE_INVALID" }
                if (localCandidate) {
                    val repo = requireNotNull(repository).invoke()
                    val offset = if (append) token.removePrefix("local:").toInt() else 0
                    val (page, drafts, directNames) = repo.localSearchSnapshot(key, query, timezone(), 20 * pagesToRead, offset)
                    val (rows, hasMore) = page
                    val synced = repo.isNotesSynced(key)
                    val reprojRelated = if (!append && relatedSources.isNotEmpty()) {
                        val rep = readReplica(key, relatedSources)
                        withReplica(query, relatedSources, rep, relatedIndexedHits)
                            .filterNot { it.name in directNames }
                            .take(8)
                    } else null
                    if (stamp != generation || key != account()) return@launch
                    val next = if (hasMore) "local:${offset + rows.size}" else ""
                    loadedPages = if (append) loadedPages + 1 else maxOf(1, (rows.size + 19) / 20)
                    if (!append) refreshPending = false
                    mutable.update {
                        it.copy(
                            notes = (if (append) it.notes + rows else rows).distinctBy { note -> note.name },
                            directNames = directNames,
                            localDrafts = drafts,
                            relatedNotes = reprojRelated ?: it.relatedNotes.filterNot { note -> note.name in directNames },
                            replicaHashes = if (it.relatedNotes.isEmpty() && reprojRelated.isNullOrEmpty()) emptyMap() else it.replicaHashes,
                            next = next,
                            responseMode = "keyword",
                            semantic = SearchSemantic(),
                            loading = false,
                            refreshing = false,
                            error = null,
                        )
                    }
                    if (!append) privacy?.record(operation, started = started)
                    if (!append && query.text.isNotBlank() && directNames.isEmpty() && synced && online() &&
                        state.value.semanticAvailable && core() != null && !state.value.relatedDone && relatedJob?.isActive != true) {
                        autoRelatedJob?.cancel()
                        autoRelatedJob = scope.launch {
                            delay(400)
                            if (qGen == queryGeneration && key == account() && online() && state.value.directNames.isEmpty()) {
                                requestRelated(explicit = false)
                            }
                        }
                    }
                    return@launch
                }
                val active = core() ?: return@launch
                val replicaHashes = mutableMapOf<String, String>()
                val source = mutableListOf<Note>()
                val overlay = mutableMapOf<String, Note?>()
                suspend fun readPage(cursor: String): SearchPage {
                    val body = buildJsonObject {
                        put("query", query.text); put("mode", effectiveMode); put("state", query.state)
                        put("tags", JsonArray(query.tags.sorted().map(::JsonPrimitive)))
                        put("date", query.date); put("page_size", 20); put("page_token", cursor)
                    }.toString()
                    val response = active.api(HttpMethod.Post, "/search", body)
                    val page = withContext(Dispatchers.Default) { CoreJson.decodeFromString<SearchPage>(response) }
                    require(page.mode in setOf("keyword", "semantic", "hybrid")) { "INCOMPATIBLE_CORE" }
                    require(page.notes.all { it.instanceId == key.split('\u0000')[1] &&
                        Regex("^memos/[A-Za-z0-9_-]+$").matches(it.name) && it.sourceHash.isNotBlank() &&
                        it.state in setOf("NORMAL", "ARCHIVED") && (query.state == "ALL" || it.state == query.state)
                    }) { "ACCOUNT_CHANGED" }
                    val replica = readReplica(key, page.notes)
                    replicaHashes.putAll(replica.notes.mapValues { it.value.sourceHash })
                    source.addAll(page.notes)
                    overlay.putAll(replica.overlay)
                    return page.copy(notes = withReplica(query, page.notes, replica, indexedHits))
                }
                val visited = if (append) cursors.toMutableSet() else mutableSetOf()
                val pages = mutableListOf<SearchPage>()
                val names = mutableSetOf<String>()
                fun missingAnchor(): Boolean {
                    if (!mutationRefresh || pages.first().mode == "keyword") return false
                    val retained = state.value.notes.map { it.name }.toSet()
                    val firstVisible = visibleCards.firstOrNull { it in retained }
                    return listOfNotNull(firstVisible, editedAnchor).any { it in retained && it !in names }
                }
                var next = token
                do {
                    val page = readPage(next)
                    if (stamp != generation || key != account()) return@launch
                    pages.add(page)
                    names.addAll(page.notes.map { it.name })
                    next = page.nextPageToken.takeIf { it.isNotBlank() && visited.add(it) }.orEmpty()
                } while (next.isNotEmpty() && (pages.size < pagesToRead || missingAnchor()))
                cursors.clear()
                cursors.addAll(visited)
                loadedPages = if (append) loadedPages + 1 else pages.size
                if (!append) {
                    refreshPending = false
                    editedAnchor = null
                }
                val rows = (state.value.notes.takeIf { append }.orEmpty() + pages.flatMap { it.notes }).distinctBy { it.name }
                rankedNotes = (rankedNotes.takeIf { append }.orEmpty() + source).distinctBy { it.name }
                rankedOverlay = rankedOverlay.takeIf { append }.orEmpty() + overlay
                indexedHits = (indexedHits + replicaHashes.keys).intersect(rankedNotes.map { it.name }.toSet())
                val first = pages.first()
                mutable.update { it.copy(notes = rows,
                    replicaHashes = it.replicaHashes.takeIf { append }.orEmpty() + replicaHashes,
                    next = next, responseMode = first.mode, semantic = first.semantic, loading = false, refreshing = false) }
                if (!append) privacy?.record(operation, started = started)
            } catch (error: Exception) {
                if (!append && key == account()) privacy?.record(operation, usageResult(error), started, error = error)
                if (error is CancellationException) throw error
                if (stamp == generation && key == account()) mutable.update { it.copy(loading = false, refreshing = false, error = errorCode(error)) }
            } finally {
                if (stamp == generation && key == account()) mutable.update { it.copy(refreshing = false) }
            }
        }
    }

    fun filters(month: String) {
        val reads = reads ?: return
        val key = account() ?: return
        val sourceState = state.value.query.state
        val stamp = ++filterGeneration
        filters?.cancel()
        val tags = reads.cachedTags(sourceState)
        val calendar = reads.cachedCalendar(month)
        val summary = reads.cachedCalendarSummary()
        fun current() = stamp == filterGeneration && key == account() && sourceState == state.value.query.state
        mutable.update {
            it.copy(
                tags = tags?.tags ?: it.tags,
                calendar = calendar ?: it.calendar?.takeIf { page -> page.month == month },
                calendarSummary = summary ?: it.calendarSummary,
                filtersLoading = tags == null || calendar == null || summary == null,
                filtersError = null,
            )
        }
        if (tags != null && calendar != null && summary != null) return
        filters = scope.launch {
            suspend fun <T> publish(load: suspend () -> T, apply: SearchState.(T) -> SearchState) {
                try {
                    val value = load()
                    if (current()) mutable.update { it.apply(value) }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    if (current()) mutable.update { it.copy(filtersError = errorCode(error)) }
                }
            }
            coroutineScope {
                if (tags == null) launch {
                    publish(load = { reads.tags(sourceState) }) { page -> copy(tags = page.tags) }
                }
                if (calendar == null) launch {
                    publish(load = { reads.calendar(month) }) { page -> copy(calendar = page) }
                }
                if (summary == null) launch {
                    publish(load = { reads.calendarSummary() }) { data -> copy(calendarSummary = data) }
                }
            }
            if (current()) mutable.update { it.copy(filtersLoading = false) }
        }
    }

    fun leave() {
        ++generation; ++relatedGeneration; ++filterGeneration
        request?.cancel(); filters?.cancel(); relatedJob?.cancel(); autoRelatedJob?.cancel()
        request = null; relatedJob = null; autoRelatedJob = null
        mutable.update { it.copy(loading = false, refreshing = false, relatedLoading = false, filtersLoading = false) }
    }
}
