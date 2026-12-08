package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.CoreClient
import io.github.fermin214.moerise.data.CoreJson
import io.github.fermin214.moerise.data.NoteRepository
import io.github.fermin214.moerise.data.epochMillis
import io.github.fermin214.moerise.domain.*
import io.ktor.http.HttpMethod
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.hypot

internal const val boughCacheKind = "map-bough-v1"

data class StarMapState(
    val snapshot: StarMap? = null, val status: String = "", val view: BoughView? = null, val fitScale: Double = 1.0,
    val selected: String? = null, val reader: Note? = null, val reading: Boolean = false, val readerError: String? = null,
    val loading: Boolean = false, val posting: Boolean = false, val error: String? = null,
    val waitingForFresh: Boolean = false, val readerSynced: Boolean = false,
    val focusYear: Int? = null, val activeGroup: String? = null, val disabledReason: String = "",
) {
    fun awayFromOverview(density: Float): Boolean {
        val bounds = snapshot?.bounds ?: return false
        val camera = view ?: return false
        val zoom = camera.scale / fitScale
        val dx = (camera.x - (bounds.minX + bounds.maxX) / 2) * camera.squeeze
        val dy = camera.y - (bounds.minY + bounds.maxY) / 2
        return activeGroup != null || zoom !in .85..1.20 || hypot(dx, dy) * camera.scale > 40 * density
    }
}

data class MapMetric(val kind: String, val value: Long, val version: String)

internal fun decodeBough(body: String): StarMap {
    val json = try { CoreJson.parseToJsonElement(body).jsonObject } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("MAP_PROTOCOL")
    }
    val algorithm = try { json["algorithm"]?.jsonPrimitive?.content } catch (_: IllegalArgumentException) { null }
    require(algorithm == BoughAlgorithm) { "MAP_INCOMPATIBLE" }
    return try { CoreJson.decodeFromJsonElement(StarMap.serializer(), json).validate() } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("MAP_PROTOCOL")
    }
}

class StarMapController(
    private val repository: suspend () -> NoteRepository, private val core: () -> CoreClient?,
    private val account: () -> String?, private val scope: CoroutineScope,
    private val privacy: PrivacyController? = null, private val online: () -> Boolean = { true },
) {
    private val mutable = MutableStateFlow(StarMapState())
    val state = mutable.asStateFlow()
    private val mutableMetrics = MutableSharedFlow<MapMetric>(extraBufferCapacity = 128, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val metrics = mutableMetrics.asSharedFlow()
    private var owner: String? = null
    private var visible = false
    private var drawerIntent = false
    private var stale = false
    private var prefetchedForEntry = false
    private var cachedLayoutVersion: String? = null
    private var epoch = 0L
    private var readJob: Job? = null
    private var revealJob: Job? = null
    private var postJob: Job? = null
    private var readerJob: Job? = null
    private var readerGeneration = 0L
    private var width = 0.0
    private var height = 0.0
    private var density = 1.0
    private var firstDrawVersion = ""
    private var receivedAt = 0L
    private var openedAt: Long? = null
    private var wasOnline = online()
    private var refreshAfterLoad = false

    private suspend fun cached(account: String): StarMap? {
        val repo = repository()
        repo.deleteCachedSnapshot(account, "map")
        val body = repo.readCachedSnapshot(account, boughCacheKind)?.body ?: return null
        return try { withContext(Dispatchers.Default) { decodeBough(body).takeIf { it.readable } } }
        catch (_: IllegalArgumentException) {
            repo.deleteCachedSnapshot(account, boughCacheKind)
            null
        }
    }

    internal suspend fun restoreCache(account: String) {
        val stamp = epoch
        val snapshot = cached(account) ?: return
        if (stamp == epoch && owner == null && !state.value.loading && account == this.account()) {
            owner = account
            stale = true
            cachedLayoutVersion = snapshot.layoutVersion
            apply(snapshot)
        }
    }

    internal fun prefetch(intent: Boolean) {
        drawerIntent = intent
        if (!intent) prefetchedForEntry = false
        if (intent && !visible && online() && (stale || state.value.snapshot == null)) {
            load()
        } else if (!intent && !visible && state.value.loading) {
            ++epoch
            stopRead()
        }
    }

    fun connectivityChanged() {
        val connected = online()
        if (!connected) endWait()
        if (connected && !wasOnline && visible) refresh()
        wasOnline = connected
    }

    fun visible(value: Boolean) {
        if (value == visible) return
        visible = value
        if (value) {
            openedAt = epochMillis()
            val connected = online()
            if (connected && account() != null && (stale && state.value.snapshot != null || owner != account()) && core() != null) {
                mutable.update { it.copy(waitingForFresh = true) }
                revealJob = scope.launch {
                    delay(180)
                    mutable.update { it.copy(waitingForFresh = false) }
                }
            }
            if (state.value.snapshot == null || owner != account() || connected && (!prefetchedForEntry || stale)) refresh()
            prefetchedForEntry = false
        } else {
            ++epoch
            openedAt?.let { privacy?.record("stars", "canceled", it) }
            openedAt = null
            stopRead()
            postJob?.cancel()
            closeReader()
            mutable.update { it.copy(posting = false) }
        }
    }

    private fun endWait() {
        revealJob?.cancel()
        mutable.update { it.copy(waitingForFresh = false) }
    }

    private fun stopRead() {
        readJob?.cancel()
        refreshAfterLoad = false
        endWait()
        mutable.update { it.copy(loading = false) }
    }

    fun clear() {
        visible(false)
        ++epoch
        prefetch(false)
        owner = null
        stale = false
        cachedLayoutVersion = null
        firstDrawVersion = ""
        mutable.value = StarMapState()
    }

    suspend fun stopForRemoval() {
        clear()
        listOfNotNull(readJob, postJob, readerJob).forEach { it.join() }
    }

    fun back(): Boolean = when {
        state.value.selected != null -> { closeReader(); true }
        else -> false
    }

    private fun fitViewport(bounds: BoughBounds?, width: Double, height: Double, density: Double): BoughView {
        val fitted = fitBough(bounds, width, height, density)
        if (bounds == null) return fitted
        val scale = (height - 128 * density) / (bounds.maxY - bounds.minY)
        return fitted.copy(scale = minOf(fitted.scale, scale.coerceAtLeast(.01)))
    }

    fun size(width: Double, height: Double, density: Double) {
        if (width <= 0 || height <= 0 || (this.width == width && this.height == height && this.density == density)) return
        val bounds = state.value.snapshot?.bounds
        val previous = fitViewport(bounds, this.width, this.height, this.density)
        this.width = width
        this.height = height
        this.density = density
        val next = fitViewport(bounds, width, height, density)
        mutable.update { state ->
            val view = state.view?.takeUnless { it == previous }?.let {
                it.copy(scale = it.scale * next.scale / state.fitScale, squeeze = next.squeeze)
            } ?: next
            state.copy(view = view, fitScale = next.scale)
        }
    }

    fun fit(move: (BoughView) -> Unit = { camera(it) }) {
        val view = fitViewport(state.value.snapshot?.bounds, width, height, density)
        mutable.update { it.copy(fitScale = view.scale, activeGroup = null) }
        move(view)
    }

    fun year(value: Int?) { mutable.update { it.copy(focusYear = value) } }

    fun group(id: String): BoughView? {
        val next = if (state.value.activeGroup == id) null else id
        mutable.update { it.copy(activeGroup = next) }
        val state = state.value
        val view = state.view ?: return null
        if (next == null) return fitViewport(state.snapshot?.bounds, width, height, density)
        val chain = state.snapshot?.branches?.firstOrNull { it.id == id }?.points ?: return null
        val anchor = chain[chain.size / 2]
        return view.copy(x = anchor.x, y = anchor.y, scale = maxOf(view.scale, state.fitScale * 1.3))
    }

    fun showEcho(point: BoughPoint): BoughView? {
        mutable.update { it.copy(focusYear = null, activeGroup = null) }
        val state = state.value
        val view = state.view ?: return null
        val scale = maxOf(view.scale, state.fitScale * 1.7)
        val room = if (width / density <= 900) height * .2 else 0.0
        return view.copy(x = point.x, y = point.y + room / scale, scale = scale)
    }

    internal fun camera(view: BoughView, layoutFrame: String? = state.value.snapshot?.layoutFrame): Boolean =
        mutable.updateAndGet { if (it.snapshot?.layoutFrame == layoutFrame) it.copy(view = view) else it }
            .snapshot?.layoutFrame == layoutFrame

    fun transform(factor: Double, beforeX: Double = 0.0, beforeY: Double = 0.0, panX: Double = 0.0, panY: Double = 0.0) {
        if (!factor.isFinite() || factor <= 0) return
        mutable.update { it.copy(view = it.view?.transform(factor, beforeX, beforeY, panX, panY, it.fitScale)) }
    }

    private fun current(stamp: Long, account: String, active: CoreClient?) =
        stamp == epoch && visible && account == this.account() && active === core()

    private fun apply(map: StarMap) {
        val old = state.value
        val changed = map.layoutFrame != old.snapshot?.layoutFrame
        val selected = map.points.firstOrNull { it.name == old.selected }
        val lost = old.selected != null && selected == null
        if (lost) closeReader()
        mutable.update {
            it.copy(snapshot = map.takeIf { map.readable }, status = map.status, disabledReason = map.disabledReason, error = null,
                focusYear = it.focusYear?.takeIf { year -> !changed && year in map.years },
                activeGroup = it.activeGroup?.takeIf { id -> !changed && map.labels.any { label -> label.id == id } })
        }
        if ((changed || old.view == null) && width > 0 && height > 0) fit()
        if (selected != null && old.snapshot?.points?.firstOrNull { it.name == selected.name }?.sourceHash != selected.sourceHash) {
            select(selected.name)
        }
    }

    fun refresh() {
        if (visible) load()
    }

    private fun load(background: Boolean = false) {
        if (state.value.loading || state.value.posting) return
        val account = account() ?: return
        val active = core()
        val stamp = epoch
        val previous = readJob
        val started = epochMillis()
        fun reading() = stamp == epoch && (visible || drawerIntent) && account == this.account() && active === core()
        refreshAfterLoad = false
        mutable.update { it.copy(loading = true, error = if (visible) null else it.error) }
        readJob = scope.launch {
            try {
                previous?.join()
                if (!reading()) return@launch
                if (owner != account) {
                    mutable.value = StarMapState(loading = true, waitingForFresh = state.value.waitingForFresh)
                    val cache = cached(account)
                    if (!reading()) return@launch
                    owner = account
                    cachedLayoutVersion = cache?.layoutVersion
                    if (cache == null) endWait()
                    else {
                        stale = true
                        apply(cache)
                    }
                }
                if (!online() || active == null) return@launch
                val prefetched = !visible
                val body = if (prefetched) active.boundedMap()
                    ?: if (visible) active.api(HttpMethod.Get, "/map") else return@launch
                else active.api(HttpMethod.Get, "/map")
                receivedAt = epochMillis()
                metric("response_bytes", body.encodeToByteArray().size.toLong())
                val map = withContext(Dispatchers.Default) { decodeBough(body) }
                if (!reading() || refreshAfterLoad) return@launch
                metric("parse_ms", (epochMillis() - receivedAt).coerceAtLeast(0))
                if (!map.readable) {
                    repository().deleteCachedSnapshot(account, boughCacheKind)
                    if (!reading()) return@launch
                    cachedLayoutVersion = null
                    if (refreshAfterLoad) return@launch
                }
                stale = false
                prefetchedForEntry = prefetched && !visible
                apply(map)
                endWait()
                if (prefetchedForEntry) privacy?.record("stars", started = started, source = "prefetch")
                if (map.readable && map.layoutVersion != cachedLayoutVersion && body.length <= 8 * 1024 * 1024) {
                    try {
                        repository().putCachedSnapshot(account, boughCacheKind, body, receivedAt)
                        if (reading()) cachedLayoutVersion = map.layoutVersion
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (current(stamp, account, active) && (!background || state.value.snapshot == null)) {
                    val code = errorCode(error)
                    if (code == "MAP_INCOMPATIBLE") {
                        repository().deleteCachedSnapshot(account, boughCacheKind)
                        cachedLayoutVersion = null
                        closeReader()
                    }
                    mutable.update { it.copy(error = code, snapshot = it.snapshot.takeUnless { code == "MAP_INCOMPATIBLE" }) }
                    openedAt?.let { privacy?.record("stars", usageResult(error), it, error = error) }
                    openedAt = null
                }
            } finally {
                if (reading()) {
                    mutable.update { it.copy(loading = false) }
                    if (refreshAfterLoad && visible && online()) {
                        refreshAfterLoad = false
                        readJob = null
                        load(background = background)
                    } else endWait()
                }
            }
        }
    }

    fun rebuild() {
        if (!visible || state.value.posting || state.value.loading || state.value.status == "disabled" ||
            state.value.error == "MAP_INCOMPATIBLE") return
        val active = core() ?: return
        val account = account() ?: return
        val stamp = epoch
        mutable.update { it.copy(posting = true, error = null) }
        postJob = scope.launch {
            try {
                val json = CoreJson.parseToJsonElement(active.api(HttpMethod.Post, "/map/rebuild", "{}")).jsonObject
                require(json["status"]?.jsonPrimitive?.content == "queued") { "MAP_PROTOCOL" }
                if (current(stamp, account, active)) {
                    mutable.update { it.copy(posting = false) }
                    refresh()
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (current(stamp, account, active)) mutable.update { it.copy(error = errorCode(error)) }
            } finally {
                if (current(stamp, account, active)) mutable.update { it.copy(posting = false) }
            }
        }
    }

    fun closeReader() {
        ++readerGeneration
        readerJob?.cancel()
        mutable.update { it.copy(selected = null, reader = null, reading = false, readerError = null, readerSynced = false) }
    }

    fun select(name: String) {
        val point = state.value.snapshot?.points?.firstOrNull { it.name == name } ?: return
        val active = core()
        val account = account() ?: return
        if (!visible) return
        val stamp = epoch
        val ticket = ++readerGeneration
        readerJob?.cancel()
        mutable.update { state ->
            val retained = state.reader?.takeIf { state.selected == name }
            state.copy(selected = name, reader = retained, reading = retained == null, readerError = null,
                readerSynced = retained != null && state.readerSynced)
        }
        readerJob = scope.launch {
            try {
                val local = repository().effectiveNote(account, name)
                if (ticket != readerGeneration || !current(stamp, account, active)) return@launch
                val note = local ?: if (online() && active != null) {
                    val server = CoreJson.decodeFromString<Note>(active.api(HttpMethod.Get, "/notes/${name.removePrefix("memos/")}"))
                    require(server.instanceId == account.split('\u0000')[1] && server.name == name) { "ACCOUNT_CHANGED" }
                    server
                } else null
                if (ticket == readerGeneration && current(stamp, account, active) &&
                    state.value.snapshot?.points?.firstOrNull { it.name == name }?.sourceHash == point.sourceHash) {
                    val normal = note?.takeIf { it.state == "NORMAL" }
                    mutable.update { it.copy(reader = normal, readerSynced = local != null, reading = false, readerError = if (normal == null) "NOTE_NOT_FOUND" else null) }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (ticket == readerGeneration && current(stamp, account, active))
                    mutable.update { it.copy(reader = null, reading = false, readerError = errorCode(error)) }
            }
        }
    }

    internal suspend fun projectionChanged(key: String) {
        if (key != account()) return
        stale = true
        if (!visible) {
            if (state.value.loading) refreshAfterLoad = true
            return
        }
        if (online()) {
            if (state.value.loading || state.value.posting) refreshAfterLoad = true else load(background = true)
        }
        val name = state.value.selected ?: return
        val ticket = readerGeneration
        val repo = repository()
        val local = repo.effectiveNote(key, name)
        if (local == null && !repo.isNotesSynced(key)) return
        if (ticket == readerGeneration && key == account() && visible) {
            val note = local?.takeIf { it.state == "NORMAL" }
            readerJob?.cancel()
            mutable.update { it.copy(reader = note, readerSynced = note != null, reading = false, readerError = if (note == null) "NOTE_NOT_FOUND" else null) }
        }
    }

    fun drawn(duration: Long) {
        val version = state.value.snapshot?.layoutVersion ?: return
        if (firstDrawVersion == version) return
        firstDrawVersion = version
        metric("draw_ms", duration)
        metric("first_draw_ms", (epochMillis() - receivedAt).coerceAtLeast(0))
        openedAt?.let { privacy?.record("stars", started = it) }
        openedAt = null
    }

    private fun metric(kind: String, value: Long) {
        mutableMetrics.tryEmit(MapMetric(kind, value, state.value.snapshot?.layoutVersion.orEmpty()))
    }
}
