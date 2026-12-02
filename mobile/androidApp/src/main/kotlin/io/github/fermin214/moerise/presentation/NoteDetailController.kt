package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.*
import io.github.fermin214.moerise.domain.CoreException
import io.github.fermin214.moerise.domain.Note
import io.ktor.http.HttpMethod
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class NoteDetailState(
    val name: String? = null, val note: Note? = null, val loading: Boolean = false,
    val busy: Boolean = false, val error: String? = null, val deleteUnknown: Boolean = false, val pendingAction: Boolean = false,
    val cached: Boolean = false, val snapshotAt: Long = 0, val deleting: Boolean = false,
)

class NoteDetailController(
    private val repository: suspend () -> NoteRepository, private val account: () -> String?,
    private val core: () -> CoreClient?, private val scope: CoroutineScope,
    private val awaitDeletionProjection: suspend (String, String) -> Unit = { _, _ -> },
    private val onChanged: (String, Note?, Note?) -> Unit = { _, _, _ -> },
) {
    private val mutable = MutableStateFlow(NoteDetailState())
    val state = mutable.asStateFlow()
    private var generation = 0L
    private var operation: Job? = null
    private var pending: PendingWriteEntity? = null

    fun clear() {
        ++generation
        operation?.cancel(); pending = null; mutable.value = NoteDetailState()
    }
    suspend fun stopForRemoval() {
        ++generation
        operation?.cancelAndJoin(); pending = null; mutable.value = NoteDetailState()
    }

    fun open(name: String, cached: Note? = null, snapshotAt: Long = 0, online: Boolean = true) {
        require(Regex("^memos/[A-Za-z0-9_-]+$").matches(name))
        val active = core()
        val key = account() ?: return
        val fallback = cached?.takeIf { it.name == name && it.instanceId == key.split('\u0000')[1] }
        val stamp = ++generation
        val previous = operation
        previous?.cancel()
        pending = null
        mutable.value = NoteDetailState(name = name, note = fallback, cached = fallback != null,
            snapshotAt = snapshotAt, loading = true)
        operation = scope.launch {
            try {
                previous?.join()
                val restored = repository().action(key, name)?.takeIf { it.method == "DELETE" }
                val local = repository().localNote(key, name) ?: fallback
                if (stamp != generation) return@launch
                pending = restored
                val fetch = online && active != null && (local == null || restored != null)
                mutable.update { it.copy(note = local, cached = local != null, snapshotAt = snapshotAt,
                    deleteUnknown = restored != null, pendingAction = restored != null, loading = fetch) }
                if (!fetch) return@launch
                val note = CoreJson.decodeFromString<Note>(active.api(HttpMethod.Get, path(name)))
                require(note.name == name && note.instanceId == key.split('\u0000')[1])
                if (stamp == generation) mutable.value = NoteDetailState(name = name, note = note,
                    deleteUnknown = restored?.method == "DELETE", pendingAction = restored != null, snapshotAt = epochMillis())
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (stamp == generation) {
                    if (pending?.method == "DELETE" && missing(error)) {
                        val repo = repository()
                        val previous = repo.localNote(key, name) ?: fallback
                        repo.finishAction(pending!!, null, name)
                        mutable.value = NoteDetailState()
                        if (key == account()) onChanged(name, previous, null)
                    } else mutable.update { it.copy(loading = false, error = errorCode(error)) }
                }
            }
        }
    }

    private fun path(name: String) = "/notes/${name.removePrefix("memos/")}"

    fun delete(note: Note) {
        if (!selectAction(note)) return
        delete()
    }

    private fun selectAction(note: Note): Boolean {
        if (state.value.busy || state.value.loading) return false
        val key = account() ?: return false
        require(note.instanceId == key.split('\u0000')[1] && Regex("^memos/[A-Za-z0-9_-]+$").matches(note.name))
        if (state.value.name == note.name && state.value.pendingAction) return true
        ++generation
        pending = null
        mutable.value = NoteDetailState(name = note.name, note = note)
        return true
    }

    fun delete() {
        val note = state.value.note ?: return
        val active = core() ?: return
        if (state.value.busy || state.value.deleteUnknown || pending != null) return
        val key = account() ?: return
        val stamp = generation
        mutable.update { it.copy(busy = true, deleting = true, error = null) }
        operation = scope.launch {
            var write: PendingWriteEntity? = null
            try {
                val repo = repository()
                write = repo.prepareDeletion(key, note)
                if (stamp != generation) throw CancellationException("Page changed")
                pending = write
                mutable.update { it.copy(pendingAction = true) }
                repo.status(write, "sending")
                active.api(HttpMethod.Delete, write.path, write.body)
                val previous = repo.localNote(key, note.name) ?: note
                repo.finishAction(write, null, note.name)
                if (key == account()) {
                    onChanged(note.name, previous, null)
                    awaitDeletionProjection(key, note.name)
                }
                if (stamp == generation) {
                    pending = null
                    mutable.value = NoteDetailState()
                }
            } catch (error: Exception) {
                val conflict = error is CoreException && error.detail.code == "SOURCE_CHANGED"
                withContext(NonCancellable) {
                    write?.let { frozen -> runCatching { repository().status(frozen, if (conflict) "conflict" else "unknown") } }
                }
                if (error is CancellationException) throw error
                if (stamp == generation) {
                    val code = errorCode(error)
                    if (conflict) pending = null
                    mutable.update { it.copy(busy = false, deleting = false, deleteUnknown = write != null && !conflict,
                        pendingAction = write != null && !conflict, error = code) }
                }
            }
        }
    }

    fun checkDeletion() {
        val key = account() ?: return
        val name = state.value.name ?: return
        val previous = state.value.note
        val active = core() ?: return
        if (state.value.busy) return
        val stamp = generation
        mutable.update { it.copy(busy = true, error = null) }
        operation = scope.launch {
            try {
                val note = CoreJson.decodeFromString<Note>(active.api(HttpMethod.Get, path(name)))
                require(note.name == name && note.instanceId == key.split('\u0000')[1])
                if (stamp == generation) {
                    pending?.let {
                        val repo = repository()
                        val indexed = repo.localNote(key, name) ?: previous
                        repo.finishAction(it, note, name)
                        if (key == account()) onChanged(name, indexed, note)
                    }
                    pending = null
                    mutable.update { it.copy(note = note, busy = false, deleteUnknown = false, pendingAction = false) }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (stamp == generation) {
                    if (missing(error)) {
                        val indexed = pending?.let {
                            val repo = repository()
                            val old = repo.localNote(key, name)
                            repo.finishAction(it, null, name)
                            old
                        }
                        if (key == account()) {
                            onChanged(name, indexed ?: previous, null)
                            awaitDeletionProjection(key, name)
                        }
                        if (stamp != generation) return@launch
                        pending = null
                        mutable.value = NoteDetailState()
                    } else mutable.update { it.copy(busy = false, error = errorCode(error)) }
                }
            }
        }
    }

    private fun missing(error: Exception) = error is CoreException && error.status == 404 &&
        error.detail.code in setOf("SOURCE_NOT_FOUND", "NOT_FOUND")

    internal suspend fun projectionChanged(key: String) {
        val name = state.value.name ?: return
        val stamp = generation
        val repo = repository()
        val note = repo.localNote(key, name)
        val unsettled = repo.action(key, name)?.takeIf { it.method == "DELETE" }
        if (key != account() || stamp != generation || state.value.busy) return
        pending = unsettled
        if (note == null && repo.isNotesSynced(key)) {
            if (key == account() && stamp == generation && !state.value.busy) mutable.value = NoteDetailState()
        } else mutable.update {
            it.copy(note = note ?: it.note, snapshotAt = epochMillis(), pendingAction = unsettled != null,
                deleteUnknown = unsettled?.status == "unknown")
        }
    }

    internal suspend fun reconcileDeletions(key: String, active: CoreClient) {
        val repo = repository()
        for (write in repo.unknownDeletions(key)) {
            if (key != account() || active !== core()) return
            val name = "memos/${write.path.substringAfterLast('/')}"
            val note = lookupDeletion(active, key, name)
            if (key == account() && active === core()) {
                repo.finishAction(write, note, name)
                if (note == null) awaitDeletionProjection(key, name)
            }
        }
    }

    private suspend fun lookupDeletion(active: CoreClient, key: String, name: String): Note? =
        try {
            CoreJson.decodeFromString<Note>(active.api(HttpMethod.Get, path(name))).also {
                require(it.name == name && it.instanceId == key.split('\u0000')[1])
            }
        } catch (error: CoreException) {
            if (missing(error)) null else throw error
        }
}
