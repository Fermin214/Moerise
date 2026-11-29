package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.*
import io.github.fermin214.moerise.domain.Note
import io.ktor.http.HttpMethod
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable data class ReviewItem(
    val name: String, @SerialName("selected_source_hash") val selectedSourceHash: String,
    @SerialName("selected_at") val selectedAt: String, val unavailable: Boolean, val note: Note? = null,
)
@Serializable data class ReviewBatch(
    val id: String, val date: String, val timezone: String, val items: List<ReviewItem>,
)
data class ReviewState(
    val batch: ReviewBatch? = null, val position: Int = 0, val loading: Boolean = false, val error: String? = null,
)

private val noteResource = Regex("^memos/[A-Za-z0-9_-]+$")
private fun Note.belongsTo(account: String) = instanceId == account.split('\u0000')[1] &&
    noteResource.matches(name) && sourceHash.isNotBlank() && state in setOf("NORMAL", "ARCHIVED")

class ReviewController(
    private val core: () -> CoreClient?, private val account: () -> String?, private val scope: CoroutineScope,
    private val privacy: PrivacyController? = null,
    private val repository: (suspend () -> NoteRepository)? = null,
) {
    private val mutable = MutableStateFlow(ReviewState())
    val state = mutable.asStateFlow()
    private var visible = false
    private var generation = 0L
    private var request: Job? = null

    fun visible(value: Boolean) {
        if (value == visible) return
        visible = value
        if (value) refresh() else leave()
    }

    fun clear() { visible = false; leave(); mutable.value = ReviewState() }
    private fun leave() { ++generation; request?.cancel(); mutable.update { it.copy(loading = false) } }

    fun select(position: Int) {
        val count = state.value.batch?.items?.size ?: return
        if (position in 0 until count) mutable.update { it.copy(position = position) }
    }
    fun next() {
        val count = state.value.batch?.items?.size ?: return
        if (count > 0) select((state.value.position + 1) % count)
    }

    private fun validateBatch(batch: ReviewBatch, key: String): ReviewBatch {
        require(batch.id.isNotBlank() && Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(batch.date) && batch.timezone.isNotBlank() &&
            batch.items.map { it.name }.distinct().size == batch.items.size && batch.items.all {
                noteResource.matches(it.name) && (it.unavailable || (it.note?.belongsTo(key) == true && it.note.name == it.name))
            }) { "REVIEW_RESPONSE_INVALID" }
        return batch
    }

    suspend fun prefetch() {
        val key = account() ?: return
        val repo = repository?.invoke() ?: return
        val cached = repo.readCachedSnapshot(key, "review")
        if (cached != null && state.value.batch == null) {
            runCatching { validateBatch(CoreJson.decodeFromString(cached.body), key) }.getOrNull()?.let { batch ->
                if (key == account()) mutable.update { it.copy(batch = it.batch ?: batch) }
            }
        }
        val active = core() ?: return
        if (visible || state.value.loading) return
        val response = runCatching { active.api(HttpMethod.Get, "/reviews/daily") }.getOrNull() ?: return
        val batch = runCatching {
            withContext(Dispatchers.Default) { validateBatch(CoreJson.decodeFromString(response), key) }
        }.getOrNull() ?: return
        if (key == account() && active === core()) {
            repo.putCachedSnapshot(key, "review", response)
            mutable.update { it.copy(batch = batch, position =
                if (it.batch?.id == batch.id) it.position.coerceAtMost((batch.items.size - 1).coerceAtLeast(0)) else 0) }
        }
    }

    fun refresh() {
        if (!visible || state.value.loading) return
        val key = account() ?: return
        val active = core()
        val stamp = ++generation
        val started = epochMillis()
        mutable.update { it.copy(loading = state.value.batch == null, error = null) }
        request = scope.launch {
            try {
                val repo = repository?.invoke()
                if (state.value.batch == null && repo != null) {
                    repo.readCachedSnapshot(key, "review")?.let { cached ->
                        runCatching { validateBatch(CoreJson.decodeFromString(cached.body), key) }.getOrNull()?.let { batch ->
                            if (stamp == generation && key == account()) mutable.update { it.copy(batch = batch, loading = active != null) }
                        }
                    }
                }
                val client = active ?: return@launch
                val response = client.api(HttpMethod.Get, "/reviews/daily")
                val batch = withContext(Dispatchers.Default) { validateBatch(CoreJson.decodeFromString(response), key) }
                if (stamp != generation || key != account() || client !== core()) return@launch
                repo?.putCachedSnapshot(key, "review", response)
                mutable.update { it.copy(batch = batch, position =
                    if (it.batch?.id == batch.id) it.position.coerceAtMost((batch.items.size - 1).coerceAtLeast(0)) else 0,
                    loading = false) }
                privacy?.record("review", started = started)
            } catch (error: Exception) {
                if (key == account()) privacy?.record("review", usageResult(error), started, error = error)
                if (error is CancellationException) throw error
                if (stamp == generation && key == account() && active === core())
                    mutable.update { it.copy(loading = false, error = errorCode(error)) }
            }
        }
    }
}

@Serializable data class WalkHit(val note: Note)
@Serializable data class WalkResult(
    val mode: String, val item: WalkHit? = null, val path: List<String>, val exhausted: Boolean, val warnings: List<String>,
)
data class WalkRequest(val start: Boolean, val name: String = "", val path: List<String> = emptyList()) {
    fun body() = buildJsonObject {
        if (name.isNotBlank()) put("name", name)
        if (!start) put("path", JsonArray(path.map(::JsonPrimitive)))
    }.toString()
}
data class WalkState(
    val result: WalkResult? = null, val history: List<WalkResult> = emptyList(), val cursor: Int = -1,
    val loading: Boolean = false,
    val error: String? = null, val retry: WalkRequest? = null,
    val embeddingEnabled: Boolean? = null,
    val offline: Boolean = false,
) {
    val seedUnavailable: Boolean get() = retry?.let { it.start && it.name.isNotEmpty() } == true &&
        error in setOf("SOURCE_NOT_FOUND", "WALK_ARCHIVED", "NO_SOURCE_VECTORS")
}

class WalkController(
    private val core: () -> CoreClient?, private val account: () -> String?, private val scope: CoroutineScope,
    private val privacy: PrivacyController? = null,
    private val repository: (suspend () -> NoteRepository)? = null,
    private val enablePrefetch: Boolean = false,
    private val online: () -> Boolean = { true },
) {
    private val mutable = MutableStateFlow(WalkState())
    val state = mutable.asStateFlow()
    private var visible = false
    private var generation = 0L
    private var request: Job? = null
    private var prefetchGeneration = 0L
    private var prefetchJob: Job? = null
    private var prefetched: Pair<List<String>, WalkResult>? = null
    private var pendingStart: WalkRequest? = null
    private class InitialWalk(val account: String, val client: CoreClient) {
        var job: Job? = null
        var result: WalkResult? = null
        var disabled: Exception? = null
    }
    private var initial: InitialWalk? = null

    fun visible(value: Boolean) {
        if (value == visible) return
        visible = value
        if (value) {
            mutable.update { it.copy(offline = !online()) }
            resumePath()
        } else {
            ++generation; request?.cancel(); invalidatePrefetch()
            mutable.update {
                if (!it.loading) it else failed(it, "WALK_INTERRUPTED")
            }
        }
    }
    fun clear() { visible(false); pendingStart = null; invalidatePrefetch(); mutable.value = WalkState() }

    fun prefetchInitial() {
        val current = state.value
        if (!enablePrefetch || visible || !online() || current.embeddingEnabled == false || current.result != null ||
            current.retry != null || pendingStart != null || initial != null) return
        val slot = InitialWalk(account() ?: return, core() ?: return)
        initial = slot
        slot.job = scope.launch {
            try {
                val result = fetch(slot.client, WalkRequest(start = true), slot.account, reportFailure = false)
                if (initial === slot && online() && slot.account == account() && slot.client === core() &&
                    (result.item != null || result.exhausted)) slot.result = result
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (initial === slot && slot.account == account() && slot.client === core() && errorCode(error) == "EMBEDDING_DISABLED")
                    slot.disabled = error
            } finally {
                if (initial === slot && slot.result == null && slot.disabled == null) initial = null
            }
        }
    }

    fun invalidatePrefetch() {
        val stale = initial
        initial = null
        stale?.job?.cancel()
        cancelPrefetch()
    }

    fun start(name: String = "") = startPath(name, null)

    fun start(note: Note) = startPath(note.name, note)

    private fun startPath(name: String, note: Note?) {
        ++generation; request?.cancel()
        invalidatePrefetch()
        pendingStart = WalkRequest(start = true, name = name)
        mutable.update { current ->
            val seed = note?.takeIf { account()?.let(it::belongsTo) == true && it.state == "NORMAL" &&
                (!online() || current.embeddingEnabled != false) }
                ?.let { WalkResult("continue", WalkHit(it), listOf(it.name), false, emptyList()) }
            current.copy(result = seed, history = listOfNotNull(seed), cursor = if (seed == null) -1 else 0,
                loading = false, error = null, retry = null)
        }
        enterPath()
    }
    private fun resumePath() {
        if (!enterPath()) {
            val current = state.value
            if (!current.loading && current.cursor == current.history.lastIndex) current.result?.let(::prefetch)
        }
    }

    private fun enterPath(): Boolean {
        val current = state.value
        if (!visible || online() && current.embeddingEnabled == false) return false
        val input = pendingStart ?: WalkRequest(start = true).takeIf { current.result == null && current.retry == null } ?: return false
        pendingStart = null
        val buffered = initial?.takeIf { online() && it.account == account() && it.client === core() }
        if (buffered == null || !consumeInitial(buffered, epochMillis())) send(input, buffered)
        return true
    }
    fun previous() { replay(state.value.cursor - 1) }

    private fun replay(cursor: Int): Boolean {
        val result = state.value.history.getOrNull(cursor) ?: return false
        ++generation; request?.cancel(); cancelPrefetch()
        mutable.update { it.copy(cursor = cursor, result = result, loading = false, error = null, retry = null) }
        if (cursor == state.value.history.lastIndex) prefetch(result)
        return true
    }
    fun next() {
        val current = state.value
        if (!visible || current.loading || (online() && current.embeddingEnabled == false)) return
        if (replay(current.cursor + 1)) return
        val result = state.value.result ?: return
        if (result.exhausted || result.item == null) return
        val buffered = prefetched?.takeIf { it.first == result.path }?.second
        if (buffered != null) {
            prefetched = null
            if (buffered.item != null || buffered.exhausted) {
                privacy?.record("walk")
                prefetch(accept(buffered, start = false))
                return
            }
        }
        send(WalkRequest(false, result.item.note.name, result.path))
    }
    fun retry() { cancelPrefetch(); state.value.retry?.let(::send) }
    fun connectivityChanged() {
        val offline = !online()
        if (state.value.offline == offline) return
        mutable.update { it.copy(offline = offline) }
        invalidatePrefetch()
        if (!visible) return
        if (offline) {
            ++generation; request?.cancel()
            val retry = state.value.retry
            if (retry?.start == true) pendingStart = retry
            mutable.update { it.copy(loading = false, error = null, retry = null) }
            enterPath()
        } else {
            if (state.value.result?.let { it.exhausted && it.item == null } == true)
                mutable.update { it.copy(result = null) }
            resumePath()
        }
    }

    fun configurationChanged(enabled: Boolean?) {
        invalidatePrefetch()
        if (online()) {
            ++generation; request?.cancel()
            state.value.retry?.takeIf { it.start }?.let { pendingStart = it }
            mutable.update {
                val current = if (enabled == false && it.retry?.start == true) failed(it, "EMBEDDING_DISABLED") else it
                current.copy(loading = false, error = null, retry = null, embeddingEnabled = enabled)
            }
            resumePath()
        } else mutable.update { it.copy(embeddingEnabled = enabled) }
    }

    private fun cancelPrefetch() {
        ++prefetchGeneration
        prefetchJob?.cancel()
        prefetchJob = null
        prefetched = null
    }

    private fun consumeInitial(slot: InitialWalk, started: Long): Boolean {
        val result = slot.result
        val disabled = slot.disabled
        if (result == null && disabled == null) return false
        if (initial !== slot || !visible || !online() || slot.account != account() || slot.client !== core()) return false
        initial = null
        if (result != null) {
            privacy?.record("walk", started = started)
            mutable.update { it.copy(embeddingEnabled = true) }
            prefetch(accept(result, start = true))
        } else if (disabled != null) {
            privacy?.record("walk", usageResult(disabled), started, error = disabled)
            mutable.update { failed(it, "EMBEDDING_DISABLED") }
        }
        return true
    }

    private fun failed(current: WalkState, error: String): WalkState {
        val disabled = if (error == "EMBEDDING_DISABLED") false else current.embeddingEnabled
        return if (current.retry?.start == true) current.copy(result = null, history = emptyList(), cursor = -1,
            loading = false, error = error, embeddingEnabled = disabled)
        else current.copy(loading = false, error = error, embeddingEnabled = disabled)
    }

    private fun accept(result: WalkResult, start: Boolean): WalkResult {
        val current = state.value
        val displayed = if (result.item == null && !start) result.copy(item = current.result?.item) else result
        val history = when {
            start -> listOfNotNull(displayed.takeIf { it.item != null })
            result.item != null -> current.history + result
            displayed.item != null -> current.history.dropLast(1) + displayed
            else -> current.history
        }
        mutable.value = current.copy(result = displayed, history = history, cursor = history.lastIndex,
            loading = false, error = null, retry = null)
        return displayed
    }

    private fun prefetch(result: WalkResult) {
        schedulePrefetch(result, account() ?: return, core() ?: return)
    }

    private suspend fun fetch(client: CoreClient, input: WalkRequest, key: String, reportFailure: Boolean = true): WalkResult {
        require(input.name.isEmpty() || noteResource.matches(input.name)) { "INVALID_ARGUMENT" }
        val response = client.api(HttpMethod.Post, if (input.start) "/walks/start" else "/walks/next", input.body(),
            reportFailure = reportFailure)
        return validateWalkResult(withContext(Dispatchers.Default) { CoreJson.decodeFromString<WalkResult>(response) },
            if (input.start) emptyList() else input.path, input, key)
    }

    private fun validateWalkResult(result: WalkResult, prior: List<String>, input: WalkRequest, key: String): WalkResult {
        require(result.mode in setOf("random", "continue") && result.path.all(noteResource::matches) &&
            result.path.distinct().size == result.path.size && result.path.take(prior.size) == prior &&
            if (result.item != null) {
                result.item.note.belongsTo(key) && result.item.note.state == "NORMAL" &&
                    result.path.lastOrNull() == result.item.note.name && result.path.size == prior.size + 1 &&
                    (!input.start || input.name.isEmpty() || input.name == result.item.note.name)
            } else result.path.size == prior.size
        ) { "WALK_RESPONSE_INVALID" }
        return result
    }

    private fun schedulePrefetch(current: WalkResult, key: String, active: CoreClient) {
        if (!online() || !enablePrefetch || state.value.embeddingEnabled == false || current.exhausted || current.item == null || !visible) return
        val input = WalkRequest(false, current.item.note.name, current.path)
        val pStamp = ++prefetchGeneration
        prefetchJob?.cancel()
        prefetched = null
        prefetchJob = scope.launch {
            try {
                val nextResult = fetch(active, input, key, reportFailure = false)
                if (pStamp == prefetchGeneration && visible && key == account() && active === core() &&
                    state.value.result?.path == current.path) {
                    prefetched = current.path to nextResult
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
            }
        }
    }

    private fun send(input: WalkRequest, bufferedStart: InitialWalk? = null) {
        if (!visible || state.value.loading || online() && state.value.embeddingEnabled == false) return
        val active = core()
        val key = account() ?: return
        val stamp = ++generation
        val started = epochMillis()
        mutable.update { it.copy(loading = true, error = null, retry = input) }
        request = scope.launch {
            try {
                require(input.name.isEmpty() || noteResource.matches(input.name)) { "INVALID_ARGUMENT" }
                if (!online()) {
                    val repo = repository?.invoke() ?: throw IllegalArgumentException("NOTE_NOT_FOUND")
                    val prior = if (input.start) emptyList() else input.path
                    val note = if (input.start && input.name.isNotEmpty()) {
                        val seed = requireNotNull(repo.localNote(key, input.name)) { "SOURCE_NOT_FOUND" }
                        require(seed.state == "NORMAL") { "WALK_ARCHIVED" }
                        seed
                    } else repo.localWalkNote(key, prior)
                    if (stamp != generation || key != account()) return@launch
                    val result = WalkResult("random", note?.let(::WalkHit), prior + listOfNotNull(note?.name), note == null, emptyList())
                    accept(result, input.start)
                    return@launch
                }
                val client = active ?: throw IllegalArgumentException("SESSION_REQUIRED")
                if (bufferedStart != null) {
                    bufferedStart.job?.join()
                    if (stamp != generation || key != account() || active !== core()) return@launch
                    if (consumeInitial(bufferedStart, started)) return@launch
                    if (initial === bufferedStart) initial = null
                }
                val pendingPrefetch = if (!input.start) prefetchJob else null
                if (pendingPrefetch?.isActive == true) {
                    pendingPrefetch.join()
                    val buffered = prefetched?.takeIf { it.first == input.path }?.second
                    if (buffered != null && (buffered.item != null || buffered.exhausted)) {
                        prefetched = null
                        if (stamp != generation || key != account() || active !== core()) return@launch
                        privacy?.record("walk", started = started)
                        prefetch(accept(buffered, start = false))
                        return@launch
                    }
                }
                cancelPrefetch()
                val result = fetch(client, input, key)
                if (stamp != generation || key != account() || active !== core()) return@launch
                mutable.update { it.copy(embeddingEnabled = true) }
                if (result.item == null && !result.exhausted) {
                    privacy?.record("walk", "over_limit", started)
                    mutable.update {
                        val failed = failed(it, "WALK_RESOURCE_LIMIT")
                        failed.copy(result = failed.result?.copy(warnings = result.warnings))
                    }
                } else {
                    privacy?.record("walk", started = started)
                    prefetch(accept(result, input.start))
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (stamp == generation && key == account() && active === core()) {
                    privacy?.record("walk", usageResult(error), started, error = error)
                    mutable.update { failed(it, errorCode(error)) }
                }
            }
        }
    }
}
