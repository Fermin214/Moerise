package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.*
import io.github.fermin214.moerise.domain.Note
import kotlinx.serialization.json.*
import java.security.MessageDigest

data class EditorUiState(
    val accountKey: String? = null,
    val draft: DraftEntity? = null,
    val pending: PendingWriteEntity? = null,
    val savedRevision: Long = -1,
    val busy: Boolean = false,
    val error: String? = null,
    val importing: Boolean = false,
)

internal fun completedDraft(draft: DraftEntity, write: PendingWriteEntity, remote: Note): DraftEntity {
    require(draft.id == write.draftId && draft.accountKey == write.accountKey)
    require(remote.instanceId == draft.accountKey.split('\u0000')[1])
    require(Regex("^memos/[A-Za-z0-9_-]+$").matches(remote.name) && remote.sourceHash.isNotBlank())
    require(write.method != "PATCH" || remote.name == draft.targetName)
    if (draft.revision == write.draftRevision && draft.slot == "home")
        return DraftEntity(draft.id, draft.accountKey, "", 0, createdAt = epochMillis())
    val submitted = write.submittedDraftJson?.let { CoreJson.decodeFromString<DraftEntity>(it) } ?: draft
    val sentFiles = submitted.attachmentEdits().staged.map { it.id }.toSet()
    val remoteNames = remote.attachments.mapNotNull { it["name"]?.jsonPrimitive?.content }.toSet()
    val remaining = draft.attachmentEdits().let { edits ->
        edits.copy(staged = edits.staged.filter { it.id !in sentFiles }, removed = edits.removed.filter { it in remoteNames })
    }
    return draft.copy(targetName = remote.name, sourceHash = remote.sourceHash,
        attachmentsJson = CoreJson.encodeToString(remaining), baselineJson = CoreJson.encodeToString(remote))
}

suspend fun expectedSubmittedResult(draft: DraftEntity, write: PendingWriteEntity, remote: Note, core: CoreClient): Boolean {
    val submitted = CoreJson.parseToJsonElement(write.body).jsonObject
    val baseline = draft.baselineJson?.let { CoreJson.decodeFromString<Note>(it) }
    if (remote.content != submitted.getValue("content").jsonPrimitive.content ||
        remote.state != (submitted["state"]?.jsonPrimitive?.content ?: baseline?.state ?: "NORMAL")) return false
    val edits = draft.attachmentEdits()
    val kept = (baseline?.attachments ?: emptyList()).filter { it["name"]?.jsonPrimitive?.content !in edits.removed }
    val keptNames = kept.map { it["name"]?.jsonPrimitive?.content }.toSet()
    if (remote.attachments.filter { it["name"]?.jsonPrimitive?.content in keptNames } != kept) return false
    val added = remote.attachments.filter { it["name"]?.jsonPrimitive?.content !in keptNames }.toMutableList()
    if (added.size != edits.staged.size) return false
    if (edits.staged.isEmpty()) return true
    if (remote.attachmentReceipts.isNotEmpty()) {
        if (remote.attachmentReceipts.size != edits.staged.size) return false
        val addedNames = added.mapNotNull { it["name"]?.jsonPrimitive?.content }.toMutableSet()
        for ((position, file) in edits.staged.withIndex()) {
            val receipt = remote.attachmentReceipts.firstOrNull { it.position == position } ?: return false
            if (!addedNames.remove(receipt.name) || receipt.contentSha256 != file.sha256) return false
            val payload = "[${JsonPrimitive(write.idempotencyKey)}, $position, ${JsonPrimitive(receipt.name)}, ${JsonPrimitive(file.sha256)}]"
            if (receipt.receiptDigest != sha256(payload.encodeToByteArray())) return false
        }
        return addedNames.isEmpty()
    }
    for (file in edits.staged) {
        var match: JsonObject? = null
        for (item in added) {
            if (item["filename"]?.jsonPrimitive?.content != file.filename || item["type"]?.jsonPrimitive?.content != file.type ||
                item["size"]?.jsonPrimitive?.longOrNull != file.size) continue
            val digest = MessageDigest.getInstance("SHA-256")
            core.downloadAttachment(remote, item) { buffer, count -> digest.update(buffer, 0, count) }
            if (digest.digest().hexDigest() == file.sha256) { match = item; break }
        }
        if (match == null) return false
        added.remove(match)
    }
    return added.isEmpty()
}

fun conflictBody(write: PendingWriteEntity, remote: Note?): String = buildJsonObject {
    put("submitted", JsonObject(CoreJson.parseToJsonElement(write.body).jsonObject.filterKeys { it != "attachments" }))
    remote?.let { put("remote", CoreJson.encodeToJsonElement(it)) }
}.toString()
