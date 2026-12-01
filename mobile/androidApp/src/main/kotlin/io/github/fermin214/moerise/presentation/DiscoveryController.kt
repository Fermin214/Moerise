package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.*
import io.github.fermin214.moerise.domain.Note
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpMethod
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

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
    private val preheatImages: suspend (CoreClient, List<Note>) -> Unit = { _, _ -> },
) {
    private val mutable = MutableStateFlow(ReviewState())
    val state = mutable.asStateFlow()
    private var visible = false
    private var generation = 0L
    private var request: Job? = null
    private var images: Job? = null
    private var sourceBatch: ReviewBatch? = null

    fun visible(value: Boolean) {
        if (value == visible) return
        visible = value
        if (value) { warmImages(); refresh() } else leave()
    }

    fun clear() { visible = false; leave(); sourceBatch = null; mutable.value = ReviewState() }
    private fun leave() { ++generation; request?.cancel(); images?.cancel(); mutable.update { it.copy(loading = false) } }

    fun select(position: Int) {
        val count = state.value.batch?.items?.size ?: return
        if (position in 0 until count && position != state.value.position) {
            mutable.update { it.copy(position = position) }
            warmImages()
        }
    }
    fun next() {
        val count = state.value.batch?.items?.size ?: return
        if (count > 0) select((state.value.position + 1) % count)
    }

    private fun warmImages() {
        images?.cancel()
        val active = core() ?: return
        val current = state.value
        val items = current.batch?.items?.takeIf { it.isNotEmpty() } ?: return
        val notes = List(minOf(3, items.size)) { offset -> items[(current.position + offset) % items.size].note }.filterNotNull()
        if (notes.isNotEmpty()) images = scope.launch { preheatImages(active, notes) }
    }

    private fun validateBatch(batch: ReviewBatch, key: String): ReviewBatch {
        require(batch.id.isNotBlank() && Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(batch.date) && batch.timezone.isNotBlank() &&
            batch.items.map { it.name }.distinct().size == batch.items.size && batch.items.all {
                noteResource.matches(it.name) && (it.unavailable || (it.note?.belongsTo(key) == true && it.note.name == it.name))
            }) { "REVIEW_RESPONSE_INVALID" }
        return batch
    }

    internal suspend fun projectionChanged(key: String) {
        val source = sourceBatch ?: return
        val repo = repository?.invoke() ?: return
        val batch = withReplica(source, key, repo)
        if (key == account() && sourceBatch === source) mutable.update { it.copy(batch = batch) }
    }

    private suspend fun withReplica(batch: ReviewBatch, key: String, repo: NoteRepository?, fetched: Boolean = false): ReviewBatch {
        if (repo == null) return batch
        val local = repo.localNotes(key, batch.items.map { it.name })
        val synced = !fetched && repo.isNotesSynced(key)
        return batch.copy(items = batch.items.map { item ->
            val note = local[item.name]
            when {
                item.unavailable -> item
                note != null && note.revision > requireNotNull(item.note).revision -> item.copy(note = note)
                note == null && synced -> item.copy(note = null, unavailable = true)
                else -> item
            }
        })
    }

    suspend fun prefetch() {
        val key = account() ?: return
        val repo = repository?.invoke() ?: return
        val cached = repo.readCachedSnapshot(key, "review")
        if (cached != null && state.value.batch == null) {
            runCatching { validateBatch(CoreJson.decodeFromString(cached.body), key) }.getOrNull()?.let { source ->
                val batch = withReplica(source, key, repo)
                if (key == account()) {
                    if (state.value.batch == null) {
                        sourceBatch = source
                        mutable.update { it.copy(batch = batch) }
                    }
                    warmImages()
                }
            }
        }
        val active = core() ?: return
        if (visible || state.value.loading) return
        val response = runCatching { active.api(HttpMethod.Get, "/reviews/daily") }.getOrNull() ?: return
        val source = runCatching {
            withContext(Dispatchers.Default) { validateBatch(CoreJson.decodeFromString(response), key) }
        }.getOrNull() ?: return
        val batch = withReplica(source, key, repo, fetched = true)
        if (key == account() && active === core()) {
            repo.putCachedSnapshot(key, "review", response)
            if (key != account() || active !== core()) return
            sourceBatch = source
            mutable.update { it.copy(batch = batch, position =
                if (it.batch?.id == batch.id) it.position.coerceAtMost((batch.items.size - 1).coerceAtLeast(0)) else 0) }
            warmImages()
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
                        runCatching { validateBatch(CoreJson.decodeFromString(cached.body), key) }.getOrNull()?.let { source ->
                            val batch = withReplica(source, key, repo)
                            if (stamp == generation && key == account()) {
                                sourceBatch = source
                                mutable.update { it.copy(batch = batch, loading = active != null) }
                                warmImages()
                            }
                        }
                    }
                }
                val client = active ?: return@launch
                val response = client.api(HttpMethod.Get, "/reviews/daily")
                val source = withContext(Dispatchers.Default) { validateBatch(CoreJson.decodeFromString(response), key) }
                val batch = withReplica(source, key, repo, fetched = true)
                if (stamp != generation || key != account() || client !== core()) return@launch
                repo?.putCachedSnapshot(key, "review", response)
                if (stamp != generation || key != account() || client !== core()) return@launch
                sourceBatch = source
                mutable.update { it.copy(batch = batch, position =
                    if (it.batch?.id == batch.id) it.position.coerceAtMost((batch.items.size - 1).coerceAtLeast(0)) else 0,
                    loading = false) }
                warmImages()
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
    val embeddingCheckError: String? = null,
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
    private val preheatImages: suspend (CoreClient, List<Note>) -> Unit = { _, _ -> },
) {
    private val mutable = MutableStateFlow(WalkState())
    val state = mutable.asStateFlow()
    private var visible = false
    private var generation = 0L
    private var request: Job? = null
    private var embeddingCheck: Job? = null
    private var images: Job? = null
    private var pendingStart: WalkRequest? = null
    private class Prefetch(val input: WalkRequest, val account: String, val client: CoreClient) {
        var job: Job? = null
        var images: Job? = null
        var projection: StateFlow<Long>? = null
        var revision: Long? = null
        var adopted = false
        var result: WalkResult? = null
        var error: Exception? = null
    }
    private var initial: Prefetch? = null
    private var following: Prefetch? = null

    fun visible(value: Boolean) {
        if (value == visible) return
        visible = value
        if (value) {
            mutable.update { it.copy(offline = !online()) }
            resumeOnlineOrLocal()
        } else {
            ++generation; request?.cancel(); invalidatePrefetch()
            images?.cancel()
            cancelEmbeddingCheck()
            mutable.update {
                if (!it.loading) it else failed(it, "WALK_INTERRUPTED")
            }
        }
    }
    fun clear() { visible(false); pendingStart = null; invalidatePrefetch(); mutable.value = WalkState() }

    internal fun prefetchInitial(): Job? {
        val current = state.value
        if (!enablePrefetch || visible || !online() || current.embeddingEnabled == false || current.result != null ||
            current.retry != null || pendingStart != null || initial != null) return null
        return schedulePrefetch(WalkRequest(start = true))
    }

    fun invalidatePrefetch() {
        initial?.let(::discardPrefetch)
        following?.let(::discardPrefetch)
    }

    fun start(name: String = "") = startPath(name, null)

    fun start(note: Note) = startPath(note.name, note)

    private fun startPath(name: String, note: Note?) {
        ++generation; request?.cancel()
        invalidatePrefetch()
        images?.cancel()
        pendingStart = WalkRequest(start = true, name = name)
        mutable.update { current ->
            val seed = note?.takeIf { account()?.let(it::belongsTo) == true && it.state == "NORMAL" &&
                (!online() || current.embeddingEnabled != false) }
                ?.let { WalkResult("continue", WalkHit(it), listOf(it.name), false, emptyList()) }
            current.copy(result = seed, history = listOfNotNull(seed), cursor = if (seed == null) -1 else 0,
                loading = false, error = null, retry = null)
        }
        state.value.result?.let(::warmImages)
        enterPath()
    }
    private fun resumePath() {
        if (!enterPath()) {
            val current = state.value
            if (!current.loading && current.cursor == current.history.lastIndex) current.result?.let(::prefetch)
        }
    }

    private fun resumeOnlineOrLocal() {
        if (!online() || state.value.embeddingEnabled != false) {
            resumePath()
            return
        }
        if (state.value.loading) {
            ++generation; request?.cancel()
            mutable.update { it.copy(loading = false) }
        }
        checkEmbedding()
    }

    private fun cancelEmbeddingCheck() {
        embeddingCheck?.cancel()
        embeddingCheck = null
        mutable.update { if (it.embeddingCheckError == null) it else it.copy(embeddingCheckError = null) }
    }

    fun checkEmbedding() {
        if (!visible || !online() || state.value.embeddingEnabled != false || embeddingCheck?.isActive == true) return
        val client = core() ?: return
        val key = account() ?: return
        val probe = scope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext[Job]
            fun ownsCheck() = embeddingCheck === owner && visible && online() && key == account() && client === core()
            try {
                val models = CoreJson.parseToJsonElement(client.api(HttpMethod.Get, "/models", reportFailure = false)).jsonObject
                val enabled = requireNotNull(models["embedding"]?.jsonObject?.get("enabled")?.jsonPrimitive?.booleanOrNull) {
                    "WALK_RESPONSE_INVALID"
                }
                if (enabled && ownsCheck()) {
                    state.value.retry?.takeIf { it.start }?.let { pendingStart = pendingStart ?: it }
                    mutable.update { it.copy(embeddingEnabled = true,
                        error = it.error.takeUnless { code -> code == "EMBEDDING_DISABLED" || it.result == null },
                        retry = it.retry.takeIf { input -> input?.start == false && it.error != "EMBEDDING_DISABLED" }) }
                    resumePath()
                }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (ownsCheck()) mutable.update { it.copy(embeddingCheckError = walkFailureCode(error)) }
            } finally {
                if (embeddingCheck === owner) embeddingCheck = null
            }
        }
        embeddingCheck = probe
        mutable.update { it.copy(embeddingCheckError = null) }
        probe.start()
    }

    private fun enterPath(): Boolean {
        val current = state.value
        if (!visible || online() && current.embeddingEnabled == false) return false
        val input = pendingStart ?: WalkRequest(start = true).takeIf { current.result == null && current.retry == null } ?: return false
        pendingStart = null
        send(input)
        return true
    }
    fun previous(): Boolean = visible && replay(state.value.cursor - 1)

    internal fun prefetchedNext(): WalkResult? {
        val current = state.value
        val result = current.result?.takeUnless { it.exhausted } ?: return null
        val slot = following ?: return null
        return slot.result?.takeIf { it.item != null && owns(slot) &&
            slot.input == WalkRequest(false, result.item?.note?.name.orEmpty(), result.path) }
    }

    private fun replay(cursor: Int): Boolean {
        val result = state.value.history.getOrNull(cursor) ?: return false
        ++generation; request?.cancel(); invalidatePrefetch()
        mutable.update { it.copy(cursor = cursor, result = result, loading = false, error = null, retry = null) }
        if (cursor == state.value.history.lastIndex) prefetch(result)
        else warmImages(result)
        return true
    }
    fun next(): Boolean {
        val current = state.value
        if (!visible || current.loading || (online() && current.embeddingEnabled == false)) return false
        if (replay(current.cursor + 1)) return true
        val ready = prefetchedNext()
        if (ready != null) {
            val warmed = following?.let(::takePrefetchedImages)
            mutable.update { it.copy(embeddingEnabled = true) }
            privacy?.record("walk", started = epochMillis())
            prefetch(accept(ready, start = false), warmed)
            return true
        }
        val result = state.value.result ?: return false
        if (result.exhausted || result.item == null) return false
        return send(WalkRequest(false, result.item.note.name, result.path))
    }
    fun retry(): Boolean {
        invalidatePrefetch()
        return state.value.retry?.let(::send) == true
    }

    fun connectivityChanged() {
        val offline = !online()
        if (state.value.offline == offline) return
        mutable.update { it.copy(offline = offline) }
        invalidatePrefetch()
        if (!visible) return
        if (offline) {
            ++generation; request?.cancel()
            images?.cancel()
            cancelEmbeddingCheck()
            val retry = state.value.retry
            if (retry?.start == true) pendingStart = retry
            mutable.update { it.copy(loading = false, error = null, retry = null) }
            enterPath()
        } else {
            if (state.value.result?.let { it.exhausted && it.item == null } == true)
                mutable.update { it.copy(result = null) }
            resumeOnlineOrLocal()
        }
    }

    fun configurationChanged(enabled: Boolean?) {
        cancelEmbeddingCheck()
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

    private fun prefetch(result: WalkResult, warmed: Job? = null) {
        val note = result.item?.note ?: return
        if (warmed == null) warmImages(result) else {
            images?.cancel()
            images = warmed
        }
        if (visible && !result.exhausted && state.value.embeddingEnabled != false)
            schedulePrefetch(WalkRequest(false, note.name, result.path))
    }

    private fun warmImages(result: WalkResult) {
        images?.cancel()
        val active = core() ?: return
        val note = result.item?.note ?: return
        if (online()) images = scope.launch { preheatImages(active, listOf(note)) }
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

    private fun currentPrefetch(input: WalkRequest) = if (input.start) initial else following

    private fun owns(slot: Prefetch) = currentPrefetch(slot.input) === slot && online() &&
        slot.account == account() && slot.client === core() && slot.projection?.value == slot.revision

    private fun discardPrefetch(slot: Prefetch) {
        if (currentPrefetch(slot.input) !== slot) return
        if (slot.input.start) initial = null else following = null
        slot.job?.cancel()
        slot.images?.cancel()
    }

    private fun takePrefetchedImages(slot: Prefetch): Job? {
        val warmed = slot.images
        slot.images = null
        discardPrefetch(slot)
        return warmed
    }

    private fun schedulePrefetch(input: WalkRequest): Job? {
        if (!online() || !enablePrefetch) return null
        val slot = Prefetch(input, account() ?: return null, core() ?: return null)
        currentPrefetch(input)?.let(::discardPrefetch)
        if (input.start) initial = slot else following = slot
        val work = scope.launch(start = CoroutineStart.LAZY) {
            try {
                slot.projection = repository?.invoke()?.projection
                slot.revision = slot.projection?.value
                if (!owns(slot)) return@launch
                val result = fetch(slot.client, input, slot.account, reportFailure = false)
                if (owns(slot) && (slot.adopted || result.item != null || result.exhausted)) {
                    slot.result = result
                    result.item?.note?.let { note ->
                        slot.images = scope.launch { preheatImages(slot.client, listOf(note)) }
                    }
                }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (owns(slot) && (slot.adopted || walkFailureCode(error) == "EMBEDDING_DISABLED")) slot.error = error
            } finally {
                if (slot.result == null && slot.error == null) discardPrefetch(slot)
            }
        }
        slot.job = work
        work.start()
        return work
    }

    private fun send(input: WalkRequest): Boolean {
        if (!visible || state.value.loading || online() && state.value.embeddingEnabled == false) return false
        val active = core()
        val key = account() ?: return false
        val stamp = ++generation
        val started = epochMillis()
        val buffered = currentPrefetch(input)?.takeIf { it.input == input && owns(it) }
        buffered?.adopted = true
        mutable.update { it.copy(loading = true, error = null, retry = input) }
        val work = scope.launch(start = CoroutineStart.LAZY) {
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
                buffered?.job?.join()
                if (stamp != generation || key != account() || active !== core()) return@launch
                val owned = buffered?.takeIf(::owns)
                val warmed = owned?.takeIf { it.result?.item != null }?.let(::takePrefetchedImages)
                currentPrefetch(input)?.let(::discardPrefetch)
                owned?.error?.let { throw it }
                val result = owned?.result ?: fetch(client, input, key)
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
                    prefetch(accept(result, input.start), warmed)
                }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (stamp == generation && key == account() && active === core()) {
                    privacy?.record("walk", usageResult(error), started, error = error)
                    mutable.update { failed(it, walkFailureCode(error)) }
                }
            }
        }
        request = work
        work.start()
        return true
    }

    private fun walkFailureCode(error: Exception) = when (error) {
        is HttpRequestTimeoutException, is TimeoutCancellationException -> "REQUEST_TIMEOUT"
        else -> errorCode(error)
    }
}
