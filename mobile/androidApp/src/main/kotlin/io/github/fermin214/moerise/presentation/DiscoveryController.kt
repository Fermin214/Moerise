package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.*
import io.github.fermin214.moerise.domain.Note
import io.ktor.http.HttpMethod
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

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
    val embeddingEnabled: Boolean? = null, val embeddingConfigured: Boolean? = null,
    val configurationLoading: Boolean = false, val configurationError: String? = null,
    val offline: Boolean = false,
) {
    val initialConfigurationLoading: Boolean get() = configurationLoading && embeddingEnabled == null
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
    private var configurationJob: Job? = null
    private var configurationGeneration = 0L
    private var pendingStart: WalkRequest? = null

    fun visible(value: Boolean) {
        if (value == visible) return
        visible = value
        if (value) {
            mutable.update { it.copy(offline = !online()) }
            if (online()) loadConfiguration() else enterPath()
        } else {
            ++generation; request?.cancel(); cancelPrefetch()
            ++configurationGeneration; configurationJob?.cancel()
            mutable.update { it.copy(loading = false, configurationLoading = false,
                error = if (it.loading) "WALK_INTERRUPTED" else it.error) }
        }
    }
    fun clear() { visible(false); pendingStart = null; cancelPrefetch(); mutable.value = WalkState() }
    fun start(name: String = "") {
        ++generation; request?.cancel()
        cancelPrefetch()
        pendingStart = WalkRequest(start = true, name = name)
        mutable.update { it.copy(result = null, history = emptyList(), cursor = -1, loading = false, error = null, retry = null) }
        if (visible) {
            if (online() && state.value.embeddingEnabled == null) loadConfiguration()
            else enterPath()
        }
    }
    private fun enterPath() {
        if (!visible || online() && state.value.embeddingEnabled != true) return
        val input = pendingStart ?: WalkRequest(start = true, name = "").takeIf {
            state.value.result == null && state.value.retry == null
        }
        if (input != null) {
            pendingStart = null
            send(input)
        }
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
        if (!visible || current.loading || (online() && current.embeddingEnabled != true)) return
        if (replay(current.cursor + 1)) return
        val result = state.value.result ?: return
        if (result.exhausted || result.item == null) return
        val buffered = prefetched?.takeIf { it.first == result.path }?.second
        if (buffered != null) {
            prefetched = null
            if (buffered.item != null || buffered.exhausted) {
                prefetch(accept(buffered, start = false))
                return
            }
        }
        send(WalkRequest(false, result.item.note.name, result.path))
    }
    fun retry() { cancelPrefetch(); state.value.retry?.let(::send) }
    fun retryConfiguration() = loadConfiguration()
    fun connectivityChanged() {
        val offline = !online()
        if (state.value.offline == offline) return
        mutable.update { it.copy(offline = offline) }
        cancelPrefetch()
        if (!visible) return
        if (offline) {
            ++configurationGeneration; configurationJob?.cancel()
            mutable.update { it.copy(configurationLoading = false, configurationError = null) }
            if (state.value.result == null) {
                ++generation; request?.cancel()
                val retry = state.value.retry
                if (retry?.start == true) pendingStart = retry
                mutable.update { it.copy(loading = false, error = null, retry = null) }
                enterPath()
            }
        } else {
            if (state.value.result?.let { it.exhausted && it.item == null } == true)
                mutable.update { it.copy(result = null) }
            loadConfiguration()
        }
    }

    fun configurationChanged() {
        mutable.update { it.copy(embeddingEnabled = null, embeddingConfigured = null) }
        if (visible) loadConfiguration()
    }

    private fun cancelPrefetch() {
        ++prefetchGeneration
        prefetchJob?.cancel()
        prefetchJob = null
        prefetched = null
    }

    private fun loadConfiguration() {
        if (!visible || !online()) return
        val active = core() ?: return
        val key = account() ?: return
        val stamp = ++configurationGeneration
        configurationJob?.cancel()
        mutable.update { it.copy(configurationLoading = true, configurationError = null) }
        configurationJob = scope.launch {
            try {
                val models = CoreJson.parseToJsonElement(active.api(HttpMethod.Get, "/models")).jsonObject
                val embedding = models.getValue("embedding").jsonObject
                val enabled = requireNotNull(embedding["enabled"]?.jsonPrimitive?.booleanOrNull) { "WALK_RESPONSE_INVALID" }
                val configured = embedding["configured"]?.jsonPrimitive?.booleanOrNull
                if (stamp != configurationGeneration || key != account() || active !== core()) return@launch
                mutable.update { it.copy(embeddingEnabled = enabled, embeddingConfigured = configured, configurationLoading = false) }
                if (enabled) {
                    enterPath()
                    if (state.value.cursor == state.value.history.lastIndex && !state.value.loading)
                        state.value.result?.let(::prefetch)
                } else cancelPrefetch()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (stamp == configurationGeneration && key == account() && active === core())
                    mutable.update { it.copy(configurationLoading = false, configurationError = errorCode(error)) }
            }
        }
    }

    private fun accept(result: WalkResult, start: Boolean): WalkResult {
        val current = state.value
        val displayed = if (result.item == null && !start) result.copy(item = current.result?.item) else result
        val history = when {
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
        if (!online() || !enablePrefetch || current.exhausted || current.item == null || !visible) return
        val input = WalkRequest(false, current.item.note.name, current.path)
        val pStamp = ++prefetchGeneration
        prefetchJob?.cancel()
        prefetched = null
        prefetchJob = scope.launch {
            try {
                require(noteResource.matches(input.name)) { "INVALID_ARGUMENT" }
                val response = active.api(HttpMethod.Post, "/walks/next", input.body())
                val nextResult = validateWalkResult(
                    withContext(Dispatchers.Default) { CoreJson.decodeFromString<WalkResult>(response) },
                    input.path, input, key,
                )
                if (pStamp == prefetchGeneration && visible && key == account() && active === core() &&
                    state.value.result?.path == current.path) {
                    prefetched = current.path to nextResult
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
            }
        }
    }

    private fun send(input: WalkRequest) {
        if (!visible || state.value.loading || online() && state.value.embeddingEnabled != true) return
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
                val response = client.api(HttpMethod.Post, if (input.start) "/walks/start" else "/walks/next", input.body())
                val result = validateWalkResult(
                    withContext(Dispatchers.Default) { CoreJson.decodeFromString<WalkResult>(response) },
                    if (input.start) emptyList() else input.path, input, key,
                )
                if (stamp != generation || key != account() || active !== core()) return@launch
                if (result.item == null && !result.exhausted) {
                    privacy?.record("walk", "over_limit", started)
                    mutable.update { it.copy(loading = false, error = "WALK_RESOURCE_LIMIT",
                        result = it.result?.copy(warnings = result.warnings), retry = input) }
                } else {
                    privacy?.record("walk", started = started)
                    prefetch(accept(result, input.start))
                }
            } catch (error: Exception) {
                if (key == account()) privacy?.record("walk", usageResult(error), started, error = error)
                if (error is CancellationException) throw error
                if (stamp == generation && key == account() && active === core())
                    mutable.update { it.copy(loading = false, error = errorCode(error)) }
            }
        }
    }
}
