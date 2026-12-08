package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.CoreClient
import io.github.fermin214.moerise.data.CoreJson
import io.github.fermin214.moerise.data.NoteRepository
import io.github.fermin214.moerise.data.PendingWriteEntity
import io.github.fermin214.moerise.data.StateAction
import io.github.fermin214.moerise.data.StateRequestNotSent
import io.github.fermin214.moerise.data.newLocalId
import io.github.fermin214.moerise.domain.CoreException
import io.github.fermin214.moerise.domain.Note
import io.ktor.http.HttpMethod
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class SearchHit(val query: SearchQuery, val index: Int)

internal data class NoteStateProgress(val action: StateAction, val unknown: Boolean = false, val hit: SearchHit? = null)

internal class ArchiveUndo(private val undo: () -> Unit) : () -> Unit {
    private val failure = CompletableDeferred<Unit>()
    val failed get() = failure.isCompleted
    suspend fun awaitFailure() = failure.await()
    fun reject() { failure.complete(Unit) }
    override fun invoke() { if (!failed) undo() }
}

internal class NoteStateActions(
    private val repository: suspend () -> NoteRepository,
    private val account: () -> String?,
    private val core: () -> CoreClient?,
    private val scope: CoroutineScope,
    private val onChanged: (String, Note?, Note?) -> Unit = { _, _, _ -> },
    private val onNotice: (String, (() -> Unit)?) -> Unit,
    private val onRefresh: () -> Unit,
    private val awaitReplica: suspend (String) -> Unit = {},
    private val onEnqueued: (() -> Unit)? = null,
    private val draftLock: Mutex = Mutex(),
) {
    private val boundary = Mutex()
    private val jobs = mutableMapOf<String, Job>()
    private val undoNotices = mutableMapOf<String, Undo>()
    private val mutable = MutableStateFlow<Map<String, NoteStateProgress>>(emptyMap())
    val state = mutable.asStateFlow()

    private inner class Undo(val key: String, val name: String, val token: String, val hit: SearchHit?, val cancelledRestore: Note?) {
        var receipt: Note? = null
        val notice = ArchiveUndo { undo(this) }
    }

    fun clear() {
        jobs.values.toList().forEach { it.cancel() }
        jobs.clear()
        undoNotices.values.forEach { it.notice.reject() }
        undoNotices.clear()
        mutable.value = emptyMap()
    }

    suspend fun stop() {
        val running = jobs.values.toList()
        clear()
        running.joinAll()
        boundary.withLock { }
    }

    suspend fun recover(key: String, sendPending: Boolean = true): List<Job> {
        val actions = repository().stateActions(key)
        return boundary.withLock {
            if (key != account()) return@withLock emptyList()
            actions.mapNotNull { action ->
                if (action.name in jobs) return@mapNotNull null
                val pending = core() == null || action.write.status != "prepared"
                show(action, unknown = pending)
                if (sendPending && core() != null) launchAction(action.name) { send(action) } else null
            }
        }
    }

    suspend fun reconcile(key: String) {
        for (action in repository().stateActions(key)) {
            if (key != account()) return
            show(action, unknown = action.write.status == "unknown")
            send(action)
        }
    }

    fun change(note: Note, hit: SearchHit? = null) {
        val key = account() ?: return
        scope.launch {
            try {
                val target = if (note.state == "ARCHIVED") "NORMAL" else "ARCHIVED"
                val token = newLocalId()
                val action = boundary.withLock {
                    if (key != account()) return@launch
                    val changed = draftLock.withLock { repository().changeQueuedState(key, note, target, token) }
                    if (key != account() || !changed.changed) return@launch
                    val saved = changed.action
                    if (saved != null) show(saved, unknown = saved.write.status == "unknown", hit = hit)
                    else mutable.update { it - note.name }
                    undoNotices.values.firstOrNull { it.name == note.name }?.let {
                        undoNotices.remove(it.token)
                        it.notice.reject()
                    }
                    if (target == "ARCHIVED") {
                        val undo = Undo(key, note.name, token, hit, note.takeIf { changed.cancelledRestore })
                        undoNotices[token] = undo
                        onNotice("NOTE_ARCHIVED", undo.notice)
                    }
                    saved
                }
                dispatch(action)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (key == account()) onNotice(if (error is IllegalArgumentException) errorCode(error) else "LOCAL_WRITE_FAILED", null)
            }
        }
    }

    fun togglePinned(note: Note) {
        if (!note.name.startsWith("memos/")) return
        val key = account() ?: return
        scope.launch {
            try {
                val action = boundary.withLock {
                    if (key != account()) return@launch
                    val queued = draftLock.withLock { repository().changePinned(key, note) }
                    if (key != account()) return@launch
                    if (queued != null) show(queued)
                    else mutable.update { it - note.name }
                    queued
                }
                dispatch(action)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (key == account()) {
                    val code = if (error is IllegalArgumentException) errorCode(error) else "LOCAL_WRITE_FAILED"
                    onNotice(if (code == "SOURCE_CHANGED") "NOTE_STATE_CONFLICT" else code, null)
                }
            }
        }
    }

    private fun dispatch(action: StateAction?) {
        if (onEnqueued != null) onEnqueued.invoke()
        else if (action != null && action.write.status != "sending" && core() != null) scope.launch {
            jobs[action.name]?.join()
            if (action.write.accountKey == account() && state.value[action.name]?.action?.write?.id == action.write.id) {
                launchAction(action.name) { send(action) }
            }
        }
    }

    private fun undo(token: Undo) {
        scope.launch {
            try {
                val action = boundary.withLock {
                    if (token.key != account() || token.notice.failed) return@launch
                    val repo = repository()
                    val marked = draftLock.withLock {
                        if (token.cancelledRestore != null) {
                            repo.changeQueuedState(token.key, token.cancelledRestore, "NORMAL", newLocalId()).action
                        } else repo.undoQueuedState(token.key, token.name, token.token) ?: token.receipt?.let {
                            val current = repo.effectiveNote(token.key, it.name)
                            if (current?.state == "ARCHIVED") repo.changeQueuedState(token.key, current, "NORMAL", newLocalId()).action
                            else null
                        }
                    }
                    undoNotices.remove(token.token)
                    if (token.key != account()) return@launch
                    if (marked != null) show(marked, unknown = marked.write.status == "unknown", hit = token.hit)
                    else mutable.update { it - token.name }
                    marked
                }
                dispatch(action)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (token.key == account()) onNotice("NOTE_UNDO_FAILED", null)
            }
        }
    }

    private fun launchAction(name: String, block: suspend () -> Unit): Job? {
        if (jobs.containsKey(name)) return null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try { block() }
            finally { if (jobs[name] === coroutineContext[Job]) jobs.remove(name) }
        }
        jobs[name] = job
        job.start()
        return job
    }

    private fun show(action: StateAction, unknown: Boolean = false, hit: SearchHit? = null) {
        mutable.update { it + (action.name to NoteStateProgress(action, unknown, it[action.name]?.hit ?: hit)) }
    }

    private suspend fun send(initial: StateAction) {
        val key = initial.write.accountKey
        val repo = repository()
        var next: StateAction? = initial
        while (next != null && key == account()) {
            val action = next
            val active = core() ?: return
            var claimed: PendingWriteEntity? = null
            try {
                val write = boundary.withLock {
                    if (key != account()) return
                    withContext(NonCancellable) { claimed = repo.claimAction(action.write) }
                    claimed ?: return
                }
                if (key != account() || core() !== active) throw StateRequestNotSent()
                val remote = CoreJson.decodeFromString<Note>(
                    active.patchNoteState(write.path, write.body, write.idempotencyKey) { key == account() && core() === active }
                )
                require(remote.name == action.name && remote.instanceId == key.split('\u0000')[1] &&
                    remote.state in setOf("NORMAL", "ARCHIVED") && remote.sourceHash.isNotBlank())
                next = boundary.withLock {
                    val previous = repo.localNote(key, action.name) ?: action.intent?.note
                    val settlement = repo.settleStateAction(action, remote)
                    val remainder = settlement.next
                    val undo = action.intent?.token?.let(undoNotices::remove)
                    if (key == account()) {
                        onChanged(action.name, previous, remote)
                        if (settlement.deletionConflict) onNotice("NOTE_DELETE_CONFLICT", null)
                        if (remainder == null) {
                            if (undo != null && remote.state == "ARCHIVED") undo.receipt = remote
                        } else show(remainder)
                    }
                    remainder
                }
                if (next == null && key == account()) {
                    awaitReplica(key)
                    if (key == account()) mutable.update { progress ->
                        if (progress[action.name]?.action?.write?.id == write.id) progress - action.name else progress
                    }
                }
            } catch (error: Exception) {
                val write = claimed ?: throw error
                val cancelled = error is CancellationException && !currentCoroutineContext().isActive
                val notSent = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<StateRequestNotSent>().firstOrNull()
                val rejected = error is CoreException && error.status in 400..499 &&
                    error.detail.code != "WRITE_OUTCOME_UNKNOWN" && error.status !in setOf(401, 403, 408, 429)
                if (rejected) {
                    withContext(NonCancellable) {
                        boundary.withLock {
                            val settlement = repo.settleStateAction(action)
                            action.intent?.token?.let { undoNotices.remove(it)?.notice?.reject() }
                            if (key == account()) {
                                mutable.update { it - action.name }
                                val code = errorCode(error)
                                onNotice(when {
                                    settlement.deletionConflict -> "NOTE_DELETE_CONFLICT"
                                    code == "SOURCE_CHANGED" && action.intent?.undo == true -> "NOTE_UNDO_CONFLICT"
                                    code == "SOURCE_CHANGED" -> "NOTE_STATE_CONFLICT"
                                    else -> "NOTE_STATE_REJECTED"
                                }, null)
                            }
                        }
                    }
                    refreshRejected(repo, action, active)
                } else {
                    withContext(NonCancellable) {
                        boundary.withLock {
                            repo.status(write, if (notSent == null) "unknown" else write.status)
                            if (key == account() && !cancelled)
                                show(state.value[action.name]?.action ?: action, unknown = notSent == null)
                        }
                    }
                }
                if (cancelled) throw error
                if (!rejected && onEnqueued != null) throw error
                return
            }
        }
    }

    private suspend fun refreshRejected(repo: NoteRepository, action: StateAction, active: CoreClient) {
        val key = action.write.accountKey
        if (key != account()) return
        try {
            val previous = repo.localNote(key, action.name) ?: action.intent?.note
            val remote = try {
                CoreJson.decodeFromString<Note>(active.api(HttpMethod.Get, action.write.path)).also {
                    require(it.name == action.name && it.instanceId == key.split('\u0000')[1] &&
                        it.state in setOf("NORMAL", "ARCHIVED") && it.sourceHash.isNotBlank())
                }
            } catch (error: CoreException) {
                if (error.status == 404 && error.detail.code in setOf("SOURCE_NOT_FOUND", "NOT_FOUND")) null else throw error
            }
            if (key == account()) {
                repo.finishAction(action.write, remote, action.name)
                if (key == account()) onChanged(action.name, previous, remote)
            }
        } catch (error: Exception) {
            if (error is CancellationException && !currentCoroutineContext().isActive) throw error
        } finally {
            if (key == account()) onRefresh()
        }
    }
}
