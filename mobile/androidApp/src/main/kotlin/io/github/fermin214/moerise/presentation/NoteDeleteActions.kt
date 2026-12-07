package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.CoreClient
import io.github.fermin214.moerise.data.CoreJson
import io.github.fermin214.moerise.data.NoteRepository
import io.github.fermin214.moerise.data.PendingWriteEntity
import io.github.fermin214.moerise.domain.CoreException
import io.github.fermin214.moerise.domain.Note
import io.ktor.http.HttpMethod
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class NoteDeleteActions(
    private val repository: suspend () -> NoteRepository,
    private val account: () -> String?,
    private val onNotice: (String) -> Unit,
    private val onSettled: suspend (String, String) -> Unit,
) {
    private val requestedCheck = AtomicReference<Pair<String, String>?>()

    fun prioritizeCheck(key: String, name: String) {
        requestedCheck.set(key to "/notes/${name.removePrefix("memos/")}")
    }

    suspend fun reconcile(key: String, client: CoreClient) {
        val repo = repository()
        val requestedPath = requestedCheck.getAndUpdate { it?.takeUnless { request -> request.first == key } }
            ?.takeIf { it.first == key }?.second
        val pendingWrites = repo.pendingDeletions(key)
        val ordered = if (requestedPath == null) pendingWrites else pendingWrites.sortedBy { it.path != requestedPath }
        for (pending in ordered) {
            if (key != account()) return
            var claimed: PendingWriteEntity? = null
            val name = "memos/${pending.path.substringAfterLast('/')}"
            try {
                withContext(NonCancellable) { claimed = repo.claimAction(pending) }
                val write = claimed ?: continue
                val current = if (write.status == "unknown") {
                    CoreJson.decodeFromString<Note>(client.api(HttpMethod.Get, write.path)).also {
                        require(it.name == name && it.instanceId == key.split('\u0000')[1])
                    }
                } else null
                if (key != account()) {
                    repo.status(write, write.status)
                    return
                }
                val hash = CoreJson.parseToJsonElement(write.body).jsonObject["source_hash"]?.jsonPrimitive?.content
                if (current != null && (current.sourceHash != hash || write.draftRevision > 0 && current.revision > write.draftRevision)) {
                    repo.finishAction(write, current, name)
                    onNotice("NOTE_DELETE_CONFLICT")
                } else {
                    client.api(HttpMethod.Delete, write.path, write.body)
                    repo.finishAction(write, null, name)
                }
            } catch (error: Exception) {
                val write = claimed ?: throw error
                when {
                    error is CoreException && error.status == 404 && error.detail.code in setOf("SOURCE_NOT_FOUND", "NOT_FOUND") ->
                        withContext(NonCancellable) { repo.finishAction(write, null, name) }
                    error is CoreException && error.status in 400..499 && error.status !in setOf(401, 403, 408, 429) &&
                        (!error.detail.retryable || error.detail.code == "SOURCE_CHANGED") -> {
                        withContext(NonCancellable) { repo.rejectDeletion(write) }
                        if (key == account()) {
                            onNotice(if (error.detail.code == "SOURCE_CHANGED") "NOTE_DELETE_CONFLICT" else errorCode(error))
                        }
                    }
                    else -> {
                        withContext(NonCancellable) { repo.status(write, "unknown") }
                        throw error
                    }
                }
            }
            if (key == account()) onSettled(key, name)
        }
    }
}
