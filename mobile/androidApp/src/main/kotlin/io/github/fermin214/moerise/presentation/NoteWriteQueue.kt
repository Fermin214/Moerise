package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.*
import io.github.fermin214.moerise.domain.CoreException
import io.github.fermin214.moerise.domain.Note
import io.ktor.http.HttpMethod
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

internal data class DrainResult(val drained: Boolean, val committedCount: Int, val hadNewConflict: Boolean)

internal class NoteWriteQueue(
    private val repository: suspend () -> NoteRepository,
    private val draftLock: Mutex,
    private val editors: () -> Collection<EditorController>,
    private val account: () -> String?,
    private val privacy: PrivacyController? = null,
    private val onNotice: (String) -> Unit = {},
    private val onCommitted: suspend (String, DraftEntity?, PendingWriteEntity, Note?) -> Unit = { _, _, _, _ -> },
) {
    private val sendLock = Mutex()
    private var received: WriteResult? = null

    suspend fun reset() = sendLock.withLock { received = null }

    suspend fun drain(key: String, client: CoreClient): DrainResult = sendLock.withLock {
        val repo = repository()
        var committed = 0
        var newConflict = false
        repeat(100) {
            if (key != account()) return@withLock DrainResult(false, committed, newConflict)
            var claimed: PendingWriteEntity? = null
            try {
                draftLock.withLock {
                    for (draft in repo.queuedDrafts(key)) {
                        val frozen = draft.queuedRevisionJson ?: continue
                        if (draft.conflictJson == null && repo.storedDraft(key, draft.id).pending == null) {
                            checkAccount(key)
                            val submitted = CoreJson.decodeFromString<DraftEntity>(frozen)
                            try {
                                repo.prepare(submitted, draft)
                            } catch (failure: NoteRequestTooLarge) {
                                withContext(NonCancellable) { returnOversizedDraft(repo, draft) }
                                privacy?.endWrite("${draft.id}:${submitted.revision}", "failure", failure)
                            }
                        }
                    }
                    withContext(NonCancellable) { claimed = repo.claimDraftWrite(key) }
                }
                val write = claimed ?: return@withLock DrainResult(!repo.automaticWritesPending(key), committed, newConflict)
                checkAccount(key)
                val result = received?.takeIf { it.write.id == write.id } ?: send(repo, client, write).also { received = it }
                draftLock.withLock {
                    currentCoroutineContext().ensureActive()
                    withContext(NonCancellable) {
                        val next = commit(repo, result)
                        if (key == account()) {
                            onCommitted(key, next, write, result.remote.takeIf { result.matches && !result.withdrawn })
                        }
                        received = null
                    }
                }
                if (result.matches) committed++
                if (!result.matches && !result.tooLarge && !result.withdrawn) newConflict = true
                privacy?.endWrite("${write.draftId}:${write.draftRevision}", when {
                    result.matches -> "success"
                    result.error == null || result.error in setOf("WRITE_CONFLICT", "SOURCE_CHANGED", "IDEMPOTENCY_CONFLICT") -> "conflict"
                    else -> "failure"
                })
            } catch (failure: Exception) {
                claimed?.let { write ->
                    privacy?.endWrite("${write.draftId}:${write.draftRevision}", if (failure is CancellationException) "unknown" else usageResult(failure), failure)
                    withContext(NonCancellable) { repo.status(write, "unknown") }
                }
                throw failure
            }
        }
        DrainResult(!repo.automaticWritesPending(key), committed, newConflict)
    }

    private fun checkAccount(key: String) {
        if (account() != key) throw CancellationException("Account changed")
    }

    private suspend fun send(repo: NoteRepository, client: CoreClient, write: PendingWriteEntity): WriteResult {
        val saved = write.submittedDraftJson?.let { CoreJson.decodeFromString<DraftEntity>(it) }
            ?: repo.storedDraft(write.accountKey, write.draftId).draft
        checkAccount(write.accountKey)
        privacy?.sendingWrite("${write.draftId}:${write.draftRevision}")
        val response = try {
            sendWithUploads(repo, client, write, saved.attachmentEdits().staged)
        } catch (error: NoteRequestTooLarge) {
            return WriteResult(write, null, false, error.message)
        } catch (error: CoreException) {
            if (!error.rejectedNoteWrite()) throw error
            if (error.detail.code == "NOTE_REQUEST_TOO_LARGE") return WriteResult(write, null, false, error.detail.code)
            val remote = if (write.method == "PATCH") try {
                CoreJson.decodeFromString<Note>(client.api(HttpMethod.Get, write.path))
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                null
            } else null
            if (remote != null) validateRemote(write, remote)
            return WriteResult(write, remote, false, error.detail.code)
        }
        val remote = CoreJson.decodeFromString<Note>(response)
        validateRemote(write, remote)
        val matches = expectedSubmittedResult(saved, write, remote, client)
        return WriteResult(write, remote, matches)
    }

    private suspend fun sendWithUploads(repo: NoteRepository, client: CoreClient, write: PendingWriteEntity,
        attachments: List<StagedAttachment>): String {
        val method = HttpMethod.parse(write.method)
        var payload = write.body
        checkNoteWriteSize(payload)
        val body = CoreJson.parseToJsonElement(write.body).jsonObject
        val uploads = body["uploaded_attachments"] as? JsonArray
            ?: return client.api(method, write.path, payload, write.idempotencyKey)
        val tokens = uploads.map { (it as? JsonObject)?.get("token")?.jsonPrimitive?.content }.toMutableList()
        require(tokens.size == attachments.size)
        suspend fun checkpoint() = withContext(NonCancellable) {
            checkAccount(write.accountKey)
            payload = JsonObject(body + ("uploaded_attachments" to JsonArray(tokens.map { token ->
                token?.let { buildJsonObject { put("token", it) } } ?: JsonNull
            }))).toString()
            repo.checkpointUploads(write, payload)
        }
        var renewed = false
        while (true) {
            for ((index, attachment) in attachments.withIndex()) {
                checkAccount(write.accountKey)
                if (tokens[index] != null) continue
                tokens[index] = repo.uploadAttachment(client, attachment)
                checkpoint()
            }
            checkAccount(write.accountKey)
            try { return client.api(method, write.path, payload, write.idempotencyKey) }
            catch (failure: CoreException) {
                val missing = failure.detail.positions.filter { it in tokens.indices && tokens[it] != null }
                if (failure.detail.code != "ATTACHMENT_UPLOAD_EXPIRED" || missing.isEmpty()) throw failure
                for (index in missing) tokens[index] = null
                checkpoint()
                if (renewed) throw failure
                renewed = true
            }
        }
    }

    private fun validateRemote(write: PendingWriteEntity, remote: Note) {
        require(remote.instanceId == write.accountKey.split('\u0000')[1]) { "ACCOUNT_CHANGED" }
        require(Regex("^memos/[A-Za-z0-9_-]+$").matches(remote.name) && remote.sourceHash.isNotBlank())
        require(write.method != "PATCH" || write.path == "/notes/${remote.name.removePrefix("memos/")}")
    }

    private fun editorFor(draft: DraftEntity): EditorController? = editors().firstOrNull {
        it.state.value.accountKey == draft.accountKey && it.state.value.draft?.id == draft.id
    }

    private suspend fun returnOversizedDraft(repo: NoteRepository, stored: DraftEntity, write: PendingWriteEntity? = null): DraftEntity {
        checkAccount(stored.accountKey)
        val holder = editorFor(stored)
        val latest = holder?.state?.value?.draft ?: stored
        val editable = latest.withQueuedRevision(null)
        if (write == null) repo.persistEditableDraft(editable) else repo.confirm(write, editable, null, conflict = false)
        holder?.acceptConfirmation(latest, editable, "NOTE_REQUEST_TOO_LARGE") { it.withQueuedRevision(null) }
        if (holder == null && stored.accountKey == account()) onNotice("NOTE_REQUEST_TOO_LARGE")
        return editable
    }

    private suspend fun commit(repo: NoteRepository, result: WriteResult): DraftEntity? {
        val write = result.write
        checkAccount(write.accountKey)
        val missing = result.error in setOf("SOURCE_NOT_FOUND", "NOT_FOUND")
        if (repo.settleWithdrawnDraft(write, result.remote, result.matches, missing)) {
            result.withdrawn = true
            if (!result.matches && !missing && write.accountKey == account()) {
                onNotice(when (result.error) {
                    null, "SOURCE_CHANGED", "WRITE_CONFLICT", "IDEMPOTENCY_CONFLICT" -> "NOTE_DELETE_CONFLICT"
                    else -> result.error
                })
            }
            return null
        }
        val stored = repo.storedDraft(write.accountKey, write.draftId).draft
        checkAccount(write.accountKey)
        if (result.tooLarge) return returnOversizedDraft(repo, stored, write)
        val holder = editorFor(stored)
        val latest = holder?.state?.value?.draft ?: stored
        val continuation = stored.queuedRevisionJson?.let { CoreJson.decodeFromString<DraftEntity>(it) }
            ?.takeIf { result.matches && it.revision > write.draftRevision }
            ?.let { result.rebase(it).copy(queuedRevisionJson = null) }

        fun confirmed(draft: DraftEntity) = result.rebase(draft).withQueuedRevision(continuation)

        if (holder == null && result.matches && continuation == null &&
            latest.slot.startsWith("queued:") && latest.revision == write.draftRevision) {
            repo.finishQueued(write, requireNotNull(result.remote))
            return null
        } else {
            val next = confirmed(latest)
            repo.confirm(write, next, result.remote, next.conflictJson != null)
            holder?.acceptConfirmation(latest, next, result.error, ::confirmed)
            return next.takeIf { it.conflictJson != null || it.queuedRevisionJson != null ||
                it.slot.startsWith("saved:") && (it.content != result.remote?.content || it.attachmentEdits() != AttachmentEdits()) }
        }
    }
}

private fun DraftEntity.withQueuedRevision(continuation: DraftEntity?): DraftEntity {
    val finished = slot.startsWith("queued:") && conflictJson == null && continuation == null
    return copy(slot = if (finished) "saved:$id" else slot,
        queuedRevisionJson = continuation?.let { CoreJson.encodeToString(it) })
}

private data class WriteResult(
    val write: PendingWriteEntity,
    val remote: Note?,
    val matches: Boolean,
    val error: String? = null,
) {
    var withdrawn = false
    val tooLarge get() = error == "NOTE_REQUEST_TOO_LARGE"

    fun rebase(draft: DraftEntity): DraftEntity = when {
        matches -> completedDraft(draft, write, requireNotNull(remote))
        else -> draft.copy(targetName = remote?.name ?: draft.targetName, conflictJson = conflictBody(write, remote))
    }
}

private fun CoreException.rejectedNoteWrite(): Boolean =
    detail.code in setOf("SOURCE_CHANGED", "SOURCE_NOT_FOUND", "NOT_FOUND", "IDEMPOTENCY_CONFLICT",
        "ATTACHMENT_REFERENCED", "ATTACHMENT_DELETE_REJECTED", "WRITE_CONFLICT") ||
        status in 400..499 && status !in setOf(401, 429) && !detail.retryable
