package io.github.fermin214.moerise.data

import androidx.room.deferredTransaction
import androidx.room.immediateTransaction
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import androidx.room.RoomRawQuery
import io.github.fermin214.moerise.domain.Note
import io.github.fermin214.moerise.presentation.CalendarPage
import io.github.fermin214.moerise.presentation.CalendarSummary
import io.github.fermin214.moerise.presentation.DayCount
import io.github.fermin214.moerise.presentation.SearchQuery
import io.github.fermin214.moerise.presentation.TagCount
import io.github.fermin214.moerise.presentation.TagPage
import io.github.fermin214.moerise.presentation.flipTaskAtOffset
import io.github.fermin214.moerise.presentation.localNotePresentation
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlinx.serialization.json.*
import kotlinx.serialization.Serializable
import kotlin.time.ExperimentalTime
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext


data class RestoredDraft(val draft: DraftEntity, val pending: PendingWriteEntity?)

internal data class QueuedDraft(val frozen: DraftEntity, val home: RestoredDraft)

internal data class SearchReplica(val notes: Map<String, Note>, val overlay: Map<String, Note?>)

private const val MAX_NOTE_JSON_BYTES = 16 * 1024 * 1024

internal class NoteRequestTooLarge : IllegalArgumentException("NOTE_REQUEST_TOO_LARGE")

internal fun checkNoteWriteSize(body: String) {
    if (body.encodeToByteArray().size > MAX_NOTE_JSON_BYTES) throw NoteRequestTooLarge()
}

internal const val ACTIVE_NOTE_EDITOR = "active-note-editor"

@Serializable
internal data class StateActionIntent(val note: Note, val undo: Boolean = false, val token: String? = null, val nextState: String? = null)

@Serializable
private data class QueuedNoteIntent(val state: String? = null, val delete: Boolean = false, val token: String? = null)

@Serializable
private data class DeferredDeletion(val note: Note? = null)

internal val DraftEntity.noteName: String get() = targetName ?: "queued:$id"

internal fun DraftEntity.projectedNote(baseline: Note? = baselineJson?.let { CoreJson.decodeFromString<Note>(it) }): Note {
    val savedAt = createdAt.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).toString() }.orEmpty()
    val original = baseline ?: Note(accountKey.split('\u0000').getOrElse(1) { "" }, noteName, "", "NORMAL", "")
    val presentation = localNotePresentation(content)
    val removed = attachmentEdits().removed
    return original.copy(name = noteName, content = content, tags = presentation.tags + presentation.inlineTags,
        createTime = original.createTime.ifBlank { savedAt }, updateTime = savedAt.ifBlank { original.updateTime },
        attachments = original.attachments.filterNot { it["name"]?.jsonPrimitive?.content in removed })
}

internal data class StateChange(val changed: Boolean, val action: StateAction? = null, val cancelledRestore: Boolean = false)

internal data class UncertainDeletion(val name: String, val content: String?, val createTime: String?)

internal data class StateActionSettlement(val next: StateAction? = null, val deletionConflict: Boolean = false)

internal data class StateAction(val write: PendingWriteEntity, val intent: StateActionIntent?, val fresh: Boolean = false) {
    val name: String get() = "memos/${write.path.substringAfterLast('/')}"
    private val body get() = CoreJson.parseToJsonElement(write.body).jsonObject
    val pinned: Boolean? get() = body["pinned"]?.jsonPrimitive?.boolean
    val target: String? get() = body["state"]?.jsonPrimitive?.content
    val visibleState: String? get() = intent?.nextState ?: if (intent?.undo == true && target == "ARCHIVED") "NORMAL" else target
}

enum class SyncNotesOutcome { UPDATED, NO_CHANGES }

data class LocalRemovalCounts(val queued: Int, val conflicts: Int, val attachments: Int) {
    val requiresConfirmation: Boolean get() = queued > 0 || conflicts > 0 || attachments > 0
}

private fun Note.toEntity(accountKey: String): NoteEntity = NoteEntity(
    accountKey = accountKey,
    name = name,
    instanceId = instanceId,
    content = content,
    state = state,
    sourceHash = sourceHash,
    createTime = sortableTime(createTime),
    updateTime = sortableTime(updateTime),
    noteJson = CoreJson.encodeToString(this),
    revision = revision,
    pinned = this.pinned,
)

private fun Note.tagEntities(accountKey: String): List<NoteTagEntity> =
    tags.asSequence().filter { it.isNotBlank() }.distinct().map { NoteTagEntity(accountKey, name, it) }.toList()

private fun NoteEntity.toNote(): Note = CoreJson.decodeFromString<Note>(noteJson).copy(pinned = pinned)

private fun Note.canRebaseEditFrom(baseline: Note): Boolean =
    isNewerThan(baseline) && sourceHash != baseline.sourceHash &&
        copy(pinned = baseline.pinned, sourceHash = baseline.sourceHash, revision = baseline.revision,
            updateTime = baseline.updateTime, attachmentReceipts = baseline.attachmentReceipts) == baseline

private fun DraftEntity.rebaseTo(note: Note) = copy(sourceHash = note.sourceHash, baselineJson = CoreJson.encodeToString(note))

private fun PendingWriteEntity.rebaseTo(note: Note): PendingWriteEntity {
    val fields = CoreJson.parseToJsonElement(body).jsonObject + ("source_hash" to JsonPrimitive(note.sourceHash))
    val submitted = submittedDraftJson?.let { CoreJson.decodeFromString<DraftEntity>(it).rebaseTo(note) }
    return copy(body = JsonObject(fields).toString(), submittedDraftJson = submitted?.let { CoreJson.encodeToString(it) })
}

class NoteRepository(private val db: LocalDatabase, private val files: AttachmentFiles? = null) {
    private val recoveredAccounts = mutableSetOf<String>()
    private val syncLock = Mutex()
    private val localWrites = AtomicLong()
    private val removalLock = Mutex()
    private val draftReceipts = linkedMapOf<Pair<String, String>, Note>()
    private val pendingRemoval = "pending-account-attachment-removal"
    private val pendingLogout = "pending-account-logout"
    private val mutableProjection = MutableStateFlow(0L)
    internal val projection = mutableProjection.asStateFlow()

    private suspend fun <T> transaction(
        publishesNotes: Boolean = false, localWrite: Boolean = publishesNotes,
        changed: (T) -> Boolean = { true }, block: suspend () -> T,
    ): T {
        val caller = currentCoroutineContext()
        return db.useWriterConnection { connection ->
            if (!publishesNotes) connection.immediateTransaction { block() }
            else {
                caller.ensureActive()
                val result = withContext(NonCancellable) {
                    val committed = connection.immediateTransaction { block() }
                    if (changed(committed)) {
                        if (localWrite) localWrites.incrementAndGet()
                        mutableProjection.update { it + 1 }
                    }
                    committed
                }
                caller.ensureActive()
                result
            }
        }
    }

    suspend fun restore(key: String, note: Note? = null): RestoredDraft = transaction {
        restoreDraft(key, note)
    }

    private suspend fun restoreDraft(key: String, target: Note?): RestoredDraft {
        recoverOnce(key)
        val note = target?.let { value ->
            val confirmed = localNote(key, value.name)
            when {
                confirmed == null -> value
                confirmed.canRebaseEditFrom(value) -> confirmed
                confirmed.sourceHash == value.sourceHash -> value.copy(pinned = confirmed.pinned)
                else -> value
            }
        }
        val slot = note?.name ?: "home"
        val existing = db.dao().draftForSlot(key, slot)
        val pending = existing?.let { db.dao().pending(it.id) }
        val draft = when {
            existing == null -> if (note == null) DraftEntity(newLocalId(), key, "", 0, createdAt = epochMillis()) else
                DraftEntity(newLocalId(), key, note.content, 0, note.name, note.sourceHash,
                    baselineJson = CoreJson.encodeToString(note), slot = slot, createdAt = epochMillis())
            note == null || pending != null || existing.conflictJson != null || existing.sourceHash == note.sourceHash -> existing
            else -> {
                val baseline = existing.baselineJson?.let { CoreJson.decodeFromString<Note>(it) }
                if (baseline != null && note.canRebaseEditFrom(baseline)) existing.rebaseTo(note)
                else if (existing.content == baseline?.content && existing.attachmentEdits() == AttachmentEdits()) {
                    existing.copy(content = note.content, sourceHash = note.sourceHash, baselineJson = CoreJson.encodeToString(note))
                } else existing.copy(conflictJson = buildJsonObject {
                    put("submitted", buildJsonObject { put("content", baseline?.content ?: existing.content) })
                    put("remote", CoreJson.encodeToJsonElement(note))
                }.toString())
            }
        }
        db.dao().putDraft(draft)
        return RestoredDraft(draft, pending)
    }

    suspend fun persist(draft: DraftEntity) { db.dao().putDraft(draft) }

    internal suspend fun persistEditableDraft(draft: DraftEntity) = transaction(publishesNotes = true) {
        persist(draft)
    }

    internal suspend fun persistActiveCapture(draft: DraftEntity): List<DraftEntity> =
        transaction(publishesNotes = true, changed = { it.isNotEmpty() }) {
            val dao = db.dao()
            val preserved = if (draft.slot != "home") emptyList() else
                dao.otherHomeDrafts(draft.accountKey, draft.id).mapNotNull { previous ->
                    if (previous.content.isEmpty() && previous.targetName == null && previous.baselineJson == null &&
                        previous.attachmentEdits() == AttachmentEdits() &&
                        previous.conflictJson == null && previous.queuedRevisionJson == null && dao.pending(previous.id) == null) {
                        dao.deleteDraft(previous.id)
                        null
                    } else {
                        previous.copy(slot = "saved:${previous.id}").also { dao.putDraft(it) }
                    }
                }
            dao.putDraft(draft)
            putFeature(draft.accountKey, ACTIVE_NOTE_EDITOR, buildJsonObject {
                put("kind", "new")
                put("draft_id", draft.id)
            }.toString())
            preserved
        }

    suspend fun storedDraft(key: String, id: String): RestoredDraft =
        requireNotNull(storedDraftOrNull(key, id)) { "DRAFT_NOT_FOUND" }

    internal suspend fun storedDraftOrNull(key: String, id: String): RestoredDraft? = transaction {
        recoverOnce(key)
        val draft = db.dao().draft(id) ?: return@transaction null
        require(draft.accountKey == key) { "ACCOUNT_CHANGED" }
        RestoredDraft(draft, db.dao().pending(id))
    }

    suspend fun drafts(key: String): List<DraftEntity> {
        val pending = db.dao().pendingDraftIds(key).toSet()
        return db.dao().drafts(key).filter { draft ->
            val baseline = draft.baselineJson?.let { runCatching { CoreJson.decodeFromString<Note>(it) }.getOrNull() }
            val changed = draft.content != (baseline?.content ?: "")
            draft.conflictJson != null || draft.id in pending || changed || draft.attachmentEdits() != AttachmentEdits()
        }
    }
    suspend fun pendingDraftIds(key: String): List<String> = db.dao().pendingDraftIds(key)

    suspend fun queuedNotes(key: String): List<DraftEntity> = withLocalSnapshot {
        val hidden = db.dao().noteIntents(key).filter { intent ->
            intent.feature.startsWith("queued-note-action:") && CoreJson.decodeFromString<QueuedNoteIntent>(intent.body).delete
        }.map { it.feature.removePrefix("queued-note-action:") }.toSet()
        queuedDrafts(key).filterNot { it.id in hidden }
    }

    internal suspend fun queuedDrafts(key: String): List<DraftEntity> {
        val pending = db.dao().pendingDraftIds(key).toSet()
        return db.dao().drafts(key).filter {
            it.slot.startsWith("queued:") || it.slot.startsWith("conflict:") ||
                it.id in pending || it.slot.startsWith("saved:") &&
                (it.content != it.baselineJson?.let { body -> CoreJson.decodeFromString<Note>(body).content }.orEmpty() ||
                    it.attachmentEdits() != AttachmentEdits() || it.conflictJson != null || it.queuedRevisionJson != null)
        }.sortedWith(compareByDescending<DraftEntity> { it.createdAt }.thenBy { it.id })
    }

    suspend fun queuedWrites(key: String): List<PendingWriteEntity> = db.dao().queuedWrites(key)
    suspend fun automaticWritesPending(key: String): Boolean {
        val pending = db.dao().pendingDraftIds(key).toSet()
        return queuedDrafts(key).any { it.conflictJson == null && (it.id in pending || it.queuedRevisionJson != null) }
    }

    internal suspend fun enqueue(draft: DraftEntity, write: PendingWriteEntity): QueuedDraft = transaction(publishesNotes = true) {
        enqueueLocked(draft, write)
    }

    internal suspend fun submit(draft: DraftEntity): QueuedDraft {
        val prepared = db.dao().pending(draft.id) ?: prepareWrite(draft)
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            transaction(publishesNotes = true) {
                val pending = db.dao().pending(draft.id)
                val confirmed = if (pending == null) latestEditBaseline(draft) else null
                val frozen = confirmed?.let { draft.rebaseTo(it) } ?: draft
                val write = pending ?: (confirmed?.let { prepared.rebaseTo(it) } ?: prepared).also { db.dao().putWrite(it) }
                enqueueLocked(frozen, write).also { clearActiveEditor(draft.accountKey, draft.id) }
            }
        }
    }

    internal suspend fun submitTaskToggle(draft: DraftEntity, sourceOffset: Int): QueuedDraft? {
        val content = flipTaskAtOffset(draft.content, sourceOffset) ?: return null
        return submit(draft.copy(content = content, revision = draft.revision + 1))
    }

    private suspend fun latestEditBaseline(draft: DraftEntity): Note? {
        val target = draft.targetName ?: return null
        val baseline = draft.baselineJson?.let { CoreJson.decodeFromString<Note>(it) } ?: return null
        return localNote(draft.accountKey, target)?.takeIf { it.canRebaseEditFrom(baseline) }
    }

    internal suspend fun clearActiveEditor(account: String, id: String) {
        val mark = feature(account, ACTIVE_NOTE_EDITOR)?.let {
            runCatching { CoreJson.parseToJsonElement(it).jsonObject["draft_id"]?.jsonPrimitive?.content }.getOrNull()
        }
        if (mark == id) putFeature(account, ACTIVE_NOTE_EDITOR, "{}")
    }

    private suspend fun enqueueLocked(draft: DraftEntity, write: PendingWriteEntity): QueuedDraft {
        require(write.draftId == draft.id && write.accountKey == draft.accountKey)
        require(db.dao().pending(draft.id)?.id == write.id)
        val queued = draft.copy(slot = "queued:${draft.id}",
            createdAt = if (draft.slot.startsWith("queued:") && draft.createdAt > 0) draft.createdAt else epochMillis(),
            queuedRevisionJson = null)
        val frozen = queued.copy(queuedRevisionJson = CoreJson.encodeToString(queued))
        db.dao().putDraft(frozen)
        val home = db.dao().homeDraft(draft.accountKey) ?: DraftEntity(newLocalId(), draft.accountKey, "", 0, createdAt = epochMillis())
        db.dao().putDraft(home)
        return QueuedDraft(frozen, RestoredDraft(home, db.dao().pending(home.id)))
    }

    suspend fun finishQueued(write: PendingWriteEntity, remote: Note) = transaction(publishesNotes = true) {
        require(remote.instanceId == write.accountKey.split('\u0000')[1])
        db.dao().deleteWrite(write.id)
        db.dao().deleteDraft(write.draftId)
        applyNote(write.accountKey, remote)
        recordDraftReceipt(write, remote)
        promoteDraftAction(write, remote)
    }

    suspend fun forkConflict(draft: DraftEntity, content: String, attachments: AttachmentEdits): RestoredDraft = transaction {
        require(draft.conflictJson != null)
        val stored = requireNotNull(db.dao().draft(draft.id))
        require(stored.accountKey == draft.accountKey && stored.revision == draft.revision)
        val home = db.dao().homeDraft(draft.accountKey)
        if (home != null && home.id != draft.id) db.dao().putDraft(home.copy(slot = "saved:${home.id}"))
        db.dao().putDraft(stored.copy(slot = "conflict:${draft.id}"))
        val next = DraftEntity(newLocalId(), draft.accountKey, content, 0,
            attachmentsJson = CoreJson.encodeToString(attachments.copy(removed = emptyList())), slot = "home", createdAt = epochMillis())
        db.dao().putDraft(next)
        putFeature(draft.accountKey, ACTIVE_NOTE_EDITOR, buildJsonObject {
            put("kind", "new")
            put("draft_id", next.id)
        }.toString())
        RestoredDraft(next, null)
    }

    private fun accountAttachments(drafts: List<DraftEntity>, writes: List<PendingWriteEntity>): List<StagedAttachment> =
        (drafts + (drafts.mapNotNull { it.queuedRevisionJson } + writes.mapNotNull { it.submittedDraftJson })
            .map { CoreJson.decodeFromString<DraftEntity>(it) })
            .flatMap { it.attachmentEdits().staged }.distinctBy { it.id }

    suspend fun localRemovalCounts(key: String): LocalRemovalCounts = transaction {
        val drafts = db.dao().drafts(key)
        val writes = db.dao().accountWrites(key)
        val draftIds = drafts.map { it.id }.toSet()
        val draftWrites = writes.filter { it.draftId in draftIds }
        val conflicts = (drafts.filter { it.conflictJson != null }.map { it.id } +
            draftWrites.filter { it.status == "conflict" }.map { it.draftId }).toSet()
        val queued = (drafts.filter { it.queuedRevisionJson != null }.map { it.id } +
            draftWrites.filter { it.status != "conflict" }.map { it.draftId }).toSet() - conflicts
        val actions = writes.count { it.status != "conflict" && it.draftId.startsWith("$key\u0000action:") }
        LocalRemovalCounts(queued.size + actions, conflicts.size, accountAttachments(drafts, writes).size)
    }

    suspend fun clearAccount(key: String) = removalLock.withLock {
        clearAccountData(key, signOut = false)
        finishAttachmentRemoval(key)
    }

    internal suspend fun clearAccountForLogout(key: String) = removalLock.withLock {
        clearAccountData(key, signOut = true)
    }

    private suspend fun clearAccountData(key: String, signOut: Boolean) {
        transaction(publishesNotes = true) {
            val attachments = pendingAttachmentRemoval(key) +
                accountAttachments(db.dao().drafts(key), db.dao().accountWrites(key)).map { it.id }
            val logout = signOut || hasPendingLogout(key)
            draftReceipts.keys.removeAll { it.first == key }
            db.dao().deleteWrites(key); db.dao().deleteDrafts(key)
            db.dao().deleteFeatures(key); db.dao().deleteProfile(key)
            db.dao().deleteAllNoteTags(key); db.dao().deleteAllNotes(key)
            db.dao().deleteSyncState(key); db.dao().deleteCachedSnapshots(key)
            if (attachments.isNotEmpty() && files != null) putFeature(key, pendingRemoval, CoreJson.encodeToString(attachments.distinct()))
            if (logout) putFeature(key, pendingLogout, "")
        }
    }

    internal suspend fun hasPendingLogout(key: String) = feature(key, pendingLogout) != null

    internal suspend fun markPendingLogout(key: String) = putFeature(key, pendingLogout, "")

    internal suspend fun completePendingLogout(key: String) { db.dao().deleteFeature(key, pendingLogout) }

    internal suspend fun finishAccountAttachmentRemoval(key: String) = removalLock.withLock { finishAttachmentRemoval(key) }

    private suspend fun pendingAttachmentRemoval(key: String): List<String> =
        feature(key, pendingRemoval)?.let { CoreJson.decodeFromString<List<String>>(it) }.orEmpty()

    private suspend fun finishAttachmentRemoval(key: String) {
        val storage = files ?: return
        val pending = pendingAttachmentRemoval(key)
        if (pending.isEmpty()) return
        val referenced = attachmentIds()
        for ((index, id) in pending.withIndex()) {
            if (id !in referenced) storage.remove(id)
            val remaining = pending.drop(index + 1)
            if (remaining.isEmpty()) db.dao().deleteFeature(key, pendingRemoval)
            else putFeature(key, pendingRemoval, CoreJson.encodeToString(remaining))
        }
    }

    suspend fun resumeAttachmentRemovals() = removalLock.withLock {
        for (key in db.dao().featureAccounts(pendingRemoval)) finishAttachmentRemoval(key)
    }

    suspend fun prepare(draft: DraftEntity, stored: DraftEntity = draft): PendingWriteEntity {
        db.dao().pending(draft.id)?.let { return it }
        val write = prepareWrite(draft)
        return transaction {
            db.dao().pending(draft.id)?.let { return@transaction it }
            require(stored.id == draft.id && stored.accountKey == draft.accountKey)
            db.dao().putDraft(stored)
            db.dao().putWrite(write)
            write
        }
    }

    private suspend fun prepareWrite(draft: DraftEntity): PendingWriteEntity = withContext(Dispatchers.Default) {
        require(draft.conflictJson == null) { "SOURCE_CHANGED" }
        val edits = draft.attachmentEdits()
        val baseline = draft.baselineJson?.let { CoreJson.decodeFromString<Note>(it) }
        require(draft.content.isNotBlank() || edits.staged.isNotEmpty() ||
            baseline?.attachments?.any { it["name"]?.jsonPrimitive?.content !in edits.removed } == true) { "CONTENT_EMPTY" }
        val target = draft.targetName
        if (target != null) require(Regex("^memos/[A-Za-z0-9_-]+$").matches(target) && !draft.sourceHash.isNullOrBlank())
        val body = buildJsonObject {
            put("content", draft.content)
            if (target != null) put("source_hash", draft.sourceHash)
            if (edits.staged.isNotEmpty()) put("uploaded_attachments", JsonArray(edits.staged.map { JsonNull }))
            if (edits.removed.isNotEmpty()) {
                require(target != null)
                put("remove_attachments", JsonArray(edits.removed.map(::JsonPrimitive)))
            }
        }.toString()
        checkNoteWriteSize(body)
        PendingWriteEntity(newLocalId(), draft.id, draft.accountKey, newLocalId(),
                if (target == null) "POST" else "PATCH", if (target == null) "/notes" else "/notes/${target.removePrefix("memos/")}",
                body, draft.revision,
                submittedDraftJson = CoreJson.encodeToString(draft.copy(queuedRevisionJson = null)),
        )
    }

    internal suspend fun uploadAttachment(core: CoreClient, attachment: StagedAttachment): String =
        core.uploadAttachment(attachment) { requireNotNull(files).original(attachment).inputStream() }

    internal suspend fun checkpointUploads(write: PendingWriteEntity, body: String) {
        checkNoteWriteSize(body)
        check(db.dao().checkpointWriteBody(write.id, write.accountKey, body) == 1) { "LOCAL_WRITE_FAILED" }
    }

    suspend fun status(write: PendingWriteEntity, status: String) {
        if (write.method == "DELETE" && status == "unknown") {
            transaction(publishesNotes = true, localWrite = false) { db.dao().writeStatus(write.id, write.accountKey, status) }
        } else db.dao().writeStatus(write.id, write.accountKey, status)
    }

    suspend fun confirm(write: PendingWriteEntity, next: DraftEntity, remote: Note?, conflict: Boolean) =
        transaction(publishesNotes = true) {
            require(next.accountKey == write.accountKey)
            if (write.draftId != next.id) db.dao().deleteDraft(write.draftId)
            db.dao().putDraft(next)
            if (conflict) {
                db.dao().putWrite(write.copy(status = "conflict"))
                db.dao().deleteFeature(write.accountKey, draftIntentSlot(write.draftId))
            } else db.dao().deleteWrite(write.id)
            if (remote != null) {
                applyNote(write.accountKey, remote)
                if (!conflict) {
                    recordDraftReceipt(write, remote)
                    if (next.queuedRevisionJson == null) promoteDraftAction(write, remote)
                }
            }
        }

    private suspend fun applyNote(key: String, note: Note) =
        applyNotes(key, listOf(note.toEntity(key) to note.tagEntities(key)))

    private suspend fun applyNotes(
        key: String, upserts: List<Pair<NoteEntity, List<NoteTagEntity>>> = emptyList(),
        deletions: Collection<String> = emptyList(), reset: Boolean = false,
    ): Boolean {
        val dao = db.dao()
        if (reset) {
            dao.deleteAllNoteTags(key)
            dao.deleteAllNotes(key)
        } else deletions.chunked(200).forEach { names ->
            dao.deleteNoteTagsByName(key, names)
            dao.deleteNotesByName(key, names)
        }
        var changed = reset || deletions.isNotEmpty()
        upserts.chunked(200).forEach { batch ->
            val names = batch.map { it.first.name }
            val revisions = if (reset) emptyMap() else dao.noteRevisions(key, names).associate { it.name to it.revision }
            val accepted = batch.filter { (row, _) -> row.revision >= (revisions[row.name] ?: 0) }
            if (accepted.isNotEmpty()) {
                if (!reset) dao.deleteNoteTagsByName(key, accepted.map { it.first.name })
                dao.putNotes(accepted.map { it.first })
                accepted.flatMap { it.second }.chunked(200).forEach { dao.putNoteTags(it) }
                changed = true
            }
        }
        return changed
    }

    suspend fun recordLocalNote(key: String, note: Note) {
        transaction(publishesNotes = true) { applyNote(key, note) }
    }

    suspend fun isNotesSynced(key: String): Boolean = db.dao().syncState(key)?.initialized == true
    suspend fun lastNoteSync(key: String): Long? = db.dao().syncState(key)?.updatedAt

    internal suspend fun noteSyncGeneration(key: String): String? = db.dao().syncState(key)?.syncGeneration

    suspend fun syncNotes(key: String, core: CoreClient): SyncNotesOutcome = syncLock.withLock {
        val instance = key.split('\u0000').getOrNull(1).orEmpty()
        while (true) {
            val writesAtStart = localWrites.get()
            if (db.dao().unresolvedCreateIntents(key).any { CoreJson.decodeFromString<QueuedNoteIntent>(it).delete }) {
                return@withLock SyncNotesOutcome.NO_CHANGES
            }
            val initial = db.dao().syncState(key)
            var cursor = initial?.cursor.orEmpty()
            val changes = NoteSyncChanges(instance, initial?.initialized == true, initial?.syncGeneration.orEmpty())
            do {
                val page = core.syncNotes(cursor, limit = 100)
                changes.accept(page)
                cursor = page.nextCursor
            } while (page.hasMore)
            val upserts = withContext(Dispatchers.Default) {
                changes.upserts.values.map { it.toEntity(key) to it.tagEntities(key) }
            }
            val result = transaction(publishesNotes = true, localWrite = false, changed = { it == SyncNotesOutcome.UPDATED }) {
                if (localWrites.get() != writesAtStart) return@transaction null
                val changed = applyNotes(key, upserts, changes.deletions, changes.reset)
                if (changes.reset && initial?.initialized == true && initial.syncGeneration != changes.generation)
                    deleteCachedSnapshot(key, "review")
                db.dao().putSyncState(SyncStateEntity(key, cursor, changes.generation, initialized = true, updatedAt = epochMillis()))
                if (changed) SyncNotesOutcome.UPDATED else SyncNotesOutcome.NO_CHANGES
            }
            if (result != null) return@withLock result
        }
        @Suppress("UNREACHABLE_CODE")
        error("SYNC_PROTOCOL")
    }

    private suspend fun <T> withLocalSnapshot(block: suspend () -> T): T = db.useReaderConnection { connection ->
        connection.deferredTransaction { block() }
    }

    private suspend fun noteOverlay(key: String): Map<String, Note?> {
        val drafts = queuedDrafts(key).distinctBy { it.noteName }
        val intents = db.dao().noteIntents(key).associate { it.feature to it.body }
        val actions = actionWrites(key)
        if (drafts.isEmpty() && actions.isEmpty() && intents.isEmpty()) return emptyMap()
        val names = (drafts.map { it.noteName } + actions.map { it.noteName() }).distinct()
        val confirmed = decodeNotes(noteRows(key, names))
        val projected = mutableMapOf<String, Note?>()
        for (draft in drafts) {
            val name = draft.noteName
            val intent = intents[draftIntentSlot(draft.id)]?.let { CoreJson.decodeFromString<QueuedNoteIntent>(it) }
            if (intent?.delete == true) projected[name] = null
            else {
                val baseline = confirmed[name] ?: draft.baselineJson?.let { CoreJson.decodeFromString<Note>(it) }
                val note = withContext(Dispatchers.Default) { draft.projectedNote(baseline) }
                projected[name] = note.copy(state = intent?.state ?: note.state)
            }
        }
        for (write in actions) {
            val name = write.noteName()
            if (write.method == "DELETE" || deleteIntentSlot(name) in intents) projected[name] = null
            else if (name !in projected || projected[name] != null) {
                val action = stateAction(write)
                val note = projected[name] ?: confirmed[name] ?: action.intent?.note
                val draftState = drafts.firstOrNull { it.noteName == name }?.let { intents[draftIntentSlot(it.id)] }
                if (note != null) projected[name] = note.copy(
                    state = if (draftState == null) action.visibleState ?: note.state else note.state,
                    pinned = action.pinned ?: note.pinned,
                )
            }
        }
        return projected
    }

    private fun Map<String, Note?>.merge(rows: List<NoteEntity>, state: String): Sequence<Note> =
        rows.asSequence().filterNot { it.name in this }.map { it.toNote() } +
            values.asSequence().filterNotNull().filter { state == "ALL" || it.state == state }

    private fun Sequence<Note>.notePage(limit: Int, offset: Int): Pair<List<Note>, Boolean> {
        val page = sortedWith { a, b -> compareNoteOrder(a.createTime, a.name, b.createTime, b.name) }
            .drop(offset).take(limit + 1).toList()
        return page.take(limit) to (page.size > limit)
    }

    suspend fun localWalkNote(key: String, visited: List<String>): Note? = withLocalSnapshot {
        val overlay = noteOverlay(key)
        if (overlay.isEmpty()) return@withLocalSnapshot db.dao().walkNote(key, visited)?.toNote()
        val local = overlay.values.filterNotNull().filter { it.state == "NORMAL" && it.name !in visited }
        val skipped = visited + overlay.keys
        val candidates = db.dao().walkCount(key, skipped) + local.size
        if (candidates == 0) return@withLocalSnapshot null
        val pick = kotlin.random.Random.nextInt(candidates)
        local.getOrNull(pick) ?: db.dao().walkNote(key, skipped)?.toNote()
    }

    internal suspend fun effectiveNote(key: String, name: String): Note? = withLocalSnapshot {
        val overlay = noteOverlay(key)
        if (name in overlay) overlay[name] else localNote(key, name)
    }

    internal suspend fun localSearchSnapshot(key: String, query: SearchQuery, timezone: String, limit: Int, offset: Int): Triple<Pair<List<Note>, Boolean>, List<DraftEntity>, Set<String>> {
        val (candidates, overlay, drafts) = withLocalSnapshot {
            val (rows, ov) = readLocalSearchScope(key, query, timezone)
            Triple(rows, ov, queuedNotes(key))
        }
        val (page, names) = rankLocalSearchScope(candidates, overlay, query, timezone, limit, offset)
        return Triple(page, drafts, names)
    }

    internal suspend fun searchReplica(key: String, names: List<String>): SearchReplica = withLocalSnapshot {
        val selected = names.toSet()
        SearchReplica(localNotes(key, names), noteOverlay(key).filterKeys { it in selected })
    }

    suspend fun localNote(key: String, name: String): Note? = db.dao().note(key, name)?.toNote()
    internal suspend fun localNotes(key: String, names: List<String>): Map<String, Note> =
        decodeNotes(noteRows(key, names))

    internal suspend fun reviewNotes(key: String, names: List<String>): Pair<SyncStateEntity?, Map<String, Note>> {
        val (sync, rows) = db.useReaderConnection { connection ->
            connection.deferredTransaction { db.dao().syncState(key) to noteRows(key, names) }
        }
        return sync to decodeNotes(rows)
    }

    private suspend fun noteRows(key: String, names: List<String>): List<NoteEntity> =
        names.chunked(200).flatMap { db.dao().notesByName(key, it) }

    private suspend fun decodeNotes(rows: List<NoteEntity>): Map<String, Note> =
        withContext(Dispatchers.Default) { rows.associate { it.name to it.toNote() } }

    suspend fun activePinnedCount(key: String): Int = withLocalSnapshot {
        val overlay = noteOverlay(key)
        val replaced = noteRows(key, overlay.keys.toList()).count { it.state == "NORMAL" && it.pinned }
        db.dao().countPinned(key) - replaced + overlay.values.count { it?.state == "NORMAL" && it.pinned }
    }

    suspend fun localNotesPage(key: String, state: String, limit: Int, offset: Int, pinnedOnly: Boolean = false): Pair<List<Note>, Boolean> = withLocalSnapshot {
        val overlay = noteOverlay(key)
        suspend fun rows(size: Int, start: Int) = when {
            pinnedOnly -> db.dao().pinnedPage(key, size, start)
            state == "ALL" -> db.dao().notesForState(key, state)
            else -> db.dao().notesPage(key, state, size, start)
        }
        if (overlay.isEmpty() && state != "ALL") {
            val page = rows(limit + 1, offset)
            page.take(limit).map { it.toNote() } to (page.size > limit)
        } else {
            val source = rows(offset + limit + overlay.size + 1, 0)
            withContext(Dispatchers.Default) {
                overlay.merge(source, state).filter { !pinnedOnly || it.pinned }.notePage(limit, offset)
            }
        }
    }

    suspend fun localTagPage(key: String, state: String): TagPage = withLocalSnapshot {
        val counts = db.dao().tagCounts(key, state).associate { it.tag to it.count }.toMutableMap()
        val overlay = noteOverlay(key)
        fun countTags(note: Note, amount: Int) {
            if (state == "ALL" || note.state == state) for (tag in note.tags.filter { it.isNotBlank() }.distinct()) {
                counts[tag] = (counts[tag] ?: 0) + amount
            }
        }
        noteRows(key, overlay.keys.toList()).forEach { countTags(it.toNote(), -1) }
        overlay.values.filterNotNull().forEach { countTags(it, 1) }
        TagPage(counts.filterValues { it > 0 }.map { TagCount(it.key, it.value) }
            .sortedWith(compareByDescending<TagCount> { it.count }.thenBy { it.tag }))
    }

    internal suspend fun localWritingTags(key: String, now: Instant = Instant.now()): List<TagCount> = withLocalSnapshot {
        val cutoff = sortableTime(now.minus(Duration.ofDays(14)).toString())
        val overlay = noteOverlay(key)
        if (overlay.isEmpty()) return@withLocalSnapshot db.dao().writingTagCounts(key, cutoff).map { TagCount(it.tag, it.count) }
        val rows = db.dao().notesForState(key, "NORMAL")
        withContext(Dispatchers.Default) {
            val tags = mutableMapOf<String, WritingTag>()
            for (note in overlay.merge(rows, "NORMAL")) {
                val latest = maxOf(sortableTime(note.updateTime), sortableTime(note.createTime))
                for (tag in note.tags.filter { it.isNotBlank() }.distinct()) {
                    val stat = tags.getOrPut(tag, ::WritingTag)
                    stat.count++
                    stat.score += if (latest >= cutoff) 4 else 1
                    stat.latest = maxOf(stat.latest, latest)
                }
            }
            tags.entries.sortedWith(compareByDescending<Map.Entry<String, WritingTag>> { it.value.score }
                .thenByDescending { it.value.latest }.thenBy { it.key }).map { TagCount(it.key, it.value.count) }
        }
    }

    private class WritingTag(var count: Int = 0, var score: Int = 0, var latest: String = "")

    @OptIn(ExperimentalTime::class)
    suspend fun localCalendarPage(key: String, state: String, month: String, timezone: String): CalendarPage = withLocalSnapshot {
        val yearMonth = YearMonth.parse(month)
        val zone = ZoneId.of(timezone)
        val start = yearMonth.atDay(1).atStartOfDay(zone).toInstant()
        val end = yearMonth.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant()
        val lower = sortableTime(start.toString())
        val upper = sortableTime(end.toString())
        val times = if (state == "ALL") db.dao().noteTimes(key, lower, upper) else db.dao().noteTimes(key, state, lower, upper)
        fun date(time: String): String {
            val instant = parseSortableTime(time)
            return Instant.ofEpochSecond(instant.epochSeconds, instant.nanosecondsOfSecond.toLong()).atZone(zone).toLocalDate().toString()
        }
        val counts = times.groupingBy(::date).eachCount().toMutableMap()
        fun countDay(noteState: String, time: String, amount: Int) {
            if ((state == "ALL" || noteState == state) && time >= lower && time < upper) {
                val day = date(time)
                counts[day] = (counts[day] ?: 0) + amount
            }
        }
        val overlay = noteOverlay(key)
        noteRows(key, overlay.keys.toList()).forEach { countDay(it.state, it.createTime, -1) }
        overlay.values.filterNotNull().forEach { countDay(it.state, sortableTime(it.createTime), 1) }
        CalendarPage(month, counts.filterValues { it > 0 }.toSortedMap().map { (day, count) -> DayCount(day, count) })
    }

    @OptIn(ExperimentalTime::class)
    suspend fun localCalendarSummary(key: String, state: String, timezone: String): CalendarSummary = withLocalSnapshot {
        val zone = ZoneId.of(timezone)
        val times = db.dao().allNoteTimes(key, state)
        fun yearMonth(time: String): YearMonth {
            val instant = parseSortableTime(time)
            return YearMonth.from(Instant.ofEpochSecond(instant.epochSeconds, instant.nanosecondsOfSecond.toLong()).atZone(zone))
        }
        val months = mutableMapOf<String, Int>()
        val years = mutableMapOf<Int, Int>()
        fun add(noteState: String, time: String, amount: Int) {
            if (noteState != state) return
            val ym = yearMonth(time)
            val keyMonth = ym.toString()
            months[keyMonth] = (months[keyMonth] ?: 0) + amount
            years[ym.year] = (years[ym.year] ?: 0) + amount
        }
        times.forEach { add(state, it, 1) }
        val overlay = noteOverlay(key)
        noteRows(key, overlay.keys.toList()).forEach { add(it.state, it.createTime, -1) }
        overlay.values.filterNotNull().forEach { add(it.state, sortableTime(it.createTime), 1) }
        CalendarSummary(months.filterValues { it > 0 }, years.filterValues { it > 0 })
    }

    private suspend fun readLocalSearchScope(key: String, query: SearchQuery, timezone: String): Pair<List<NoteEntity>, Map<String, Note?>> {
        val arguments = mutableListOf(key)
        val sql = buildString {
            append("SELECT notes.* FROM notes WHERE accountKey = ?")
            if (query.state != "ALL") {
                append(" AND state = ?")
                arguments += query.state
            }
            if (query.date.isNotEmpty()) {
                val date = runCatching { LocalDate.parse(query.date) }.getOrNull() ?: return emptyList<NoteEntity>() to emptyMap()
                val zone = ZoneId.of(timezone)
                append(" AND createTime >= ? AND createTime < ?")
                arguments += sortableTime(date.atStartOfDay(zone).toInstant().toString())
                arguments += sortableTime(date.plusDays(1).atStartOfDay(zone).toInstant().toString())
            }
            for (tag in query.tags) {
                append(" AND EXISTS (SELECT 1 FROM note_tags WHERE accountKey = notes.accountKey AND name = notes.name AND tag = ?)")
                arguments += tag
            }
            append(" ORDER BY createTime DESC, name DESC")
        }
        val candidates = db.dao().searchCandidates(RoomRawQuery(sql) { statement ->
            arguments.forEachIndexed { index, value -> statement.bindText(index + 1, value) }
        })
        return candidates to noteOverlay(key)
    }

    private suspend fun rankLocalSearchScope(
        candidates: List<NoteEntity>,
        overlay: Map<String, Note?>,
        query: SearchQuery,
        timezone: String,
        limit: Int,
        offset: Int,
    ): Pair<Pair<List<Note>, Boolean>, Set<String>> = withContext(Dispatchers.Default) {
        val prepared = io.github.fermin214.moerise.markdown.NoteSearchRanker.prepareQuery(query.text)
        val effective = ArrayList<Note>(candidates.size + overlay.size)
        for (index in candidates.indices) {
            if (index % 64 == 0) currentCoroutineContext().ensureActive()
            val row = candidates[index]
            if (row.name !in overlay) effective.add(row.toNote())
        }
        for (note in overlay.values) {
            if (note != null && query.matchesScope(note, timezone)) effective.add(note)
        }
        val ordered: List<Note> = if (prepared.norm.isEmpty()) {
            if (overlay.isEmpty()) effective
            else effective.sortedWith { a, b -> compareNoteOrder(a.createTime, a.name, b.createTime, b.name) }
        } else {
            val scored = ArrayList<Pair<Note, io.github.fermin214.moerise.markdown.DirectRankKey>>()
            for (index in effective.indices) {
                if (index % 64 == 0) currentCoroutineContext().ensureActive()
                val note = effective[index]
                val rank = io.github.fermin214.moerise.markdown.NoteSearchRanker.score(prepared, note.content, note.tags)
                if (rank != null) scored.add(note to rank)
            }
            scored.sortWith { (aNote, aRank), (bNote, bRank) ->
                val cmp = io.github.fermin214.moerise.markdown.NoteSearchRanker.compareKeys(aRank, bRank)
                if (cmp != 0) cmp else compareNoteOrder(aNote.createTime, aNote.name, bNote.createTime, bNote.name)
            }
            scored.map { it.first }
        }
        val names = ordered.mapTo(HashSet(ordered.size)) { it.name }
        val pageSlice = ordered.drop(offset).take(limit + 1)
        (pageSlice.take(limit) to (pageSlice.size > limit)) to names
    }

    suspend fun localSearch(key: String, query: SearchQuery, timezone: String, limit: Int, offset: Int): Pair<List<Note>, Boolean> {
        val (candidates, overlay) = withLocalSnapshot { readLocalSearchScope(key, query, timezone) }
        return rankLocalSearchScope(candidates, overlay, query, timezone, limit, offset).first
    }

    suspend fun readCachedSnapshot(key: String, kind: String): CachedSnapshotEntity? = db.dao().cachedSnapshot(key, kind)
    suspend fun putCachedSnapshot(key: String, kind: String, body: String, fetchedAt: Long = epochMillis()) =
        db.dao().putCachedSnapshot(CachedSnapshotEntity(key, kind, body, fetchedAt))
    suspend fun deleteCachedSnapshot(key: String, kind: String) = db.dao().deleteCachedSnapshot(key, kind)

    internal suspend fun putReviewSnapshot(key: String, body: String, syncGeneration: String?): Boolean = transaction {
        if (noteSyncGeneration(key) != syncGeneration) return@transaction false
        putCachedSnapshot(key, "review", body)
        true
    }

    suspend fun feature(key: String, feature: String): String? = db.dao().feature(key, feature)
    suspend fun putFeature(key: String, feature: String, body: String) { db.dao().putFeature(FeatureStateEntity(key, feature, body)) }

    suspend fun collectFiles() = withContext(Dispatchers.Default) {
        files?.collect(attachmentIds())
        Unit
    }

    private suspend fun attachmentIds(): Set<String> {
        val visible = db.dao().attachmentReferences().flatMap { body ->
            if (body == "[]") emptyList() else CoreJson.decodeFromString<AttachmentEdits>(body).staged.map { it.id }
        }
        val frozen = (db.dao().queuedRevisions() + db.dao().submittedRevisions()).flatMap { body ->
            CoreJson.decodeFromString<DraftEntity>(body).attachmentEdits().staged.map { it.id }
        }
        return (visible + frozen).toSet()
    }

    private fun actionSlot(key: String, name: String) = "$key\u0000action:$name"
    private fun intentSlot(name: String) = "note-state-action:$name"
    private fun draftIntentSlot(id: String) = "queued-note-action:$id"
    private fun deleteIntentSlot(name: String) = "note-delete:$name"
    private fun PendingWriteEntity.noteName() = "memos/${path.substringAfterLast('/')}"

    private suspend fun stateAction(write: PendingWriteEntity): StateAction {
        val intent = feature(write.accountKey, intentSlot(write.noteName()))?.let { CoreJson.decodeFromString<StateActionIntent>(it) }
        return StateAction(write, intent)
    }

    private suspend fun actionWrites(key: String) = db.dao().noteActionWrites(key, "$key\u0000action:")

    internal suspend fun stateActions(key: String): List<StateAction> = transaction {
        recoverOnce(key)
        actionWrites(key).filter { it.method == "PATCH" }.map { stateAction(it) }
    }

    internal suspend fun pendingDeletions(key: String): List<PendingWriteEntity> = transaction {
        recoverOnce(key)
        actionWrites(key).filter { it.method == "DELETE" && it.status in setOf("prepared", "unknown") }
    }

    internal suspend fun uncertainDeletions(key: String): List<UncertainDeletion> = transaction {
        recoverOnce(key)
        actionWrites(key).filter { it.method == "DELETE" && it.status == "unknown" }.map { write ->
            val name = write.noteName()
            val note = localNote(key, name)
            UncertainDeletion(name, note?.content?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim(), note?.createTime)
        }
    }

    internal suspend fun hasUnsettledActions(key: String): Boolean = transaction {
        recoverOnce(key)
        db.dao().hasUnsettledActions(key, "$key\u0000action:")
    }

    internal suspend fun claimDraftWrite(key: String): PendingWriteEntity? = transaction {
        recoverOnce(key)
        val blocked = actionWrites(key).filter { it.status != "prepared" }.map { it.path }.toSet()
        val write = db.dao().queuedWrites(key).firstOrNull { it.path !in blocked } ?: return@transaction null
        db.dao().writeStatus(write.id, key, "sending")
        write
    }

    internal suspend fun claimAction(expected: PendingWriteEntity): PendingWriteEntity? = transaction {
        val write = db.dao().pending(expected.draftId)?.takeIf { it.id == expected.id && it.status in setOf("prepared", "unknown") }
            ?: return@transaction null
        if (write.status == "prepared" && automaticDraft(write.accountKey, write.noteName()) != null) return@transaction null
        db.dao().writeStatus(write.id, write.accountKey, "sending")
        write
    }

    private fun stateWrite(key: String, note: Note, target: String) =
        PendingWriteEntity(newLocalId(), actionSlot(key, note.name), key, newLocalId(), "PATCH",
            "/notes/${note.name.removePrefix("memos/")}", buildJsonObject {
                put("source_hash", note.sourceHash)
                put("state", target)
            }.toString(), 0)

    private suspend fun putStateAction(key: String, note: Note, target: String, intent: StateActionIntent): StateAction {
        val write = stateWrite(key, note, target)
        db.dao().putWrite(write)
        putFeature(key, intentSlot(note.name), CoreJson.encodeToString(intent))
        return StateAction(write, intent, fresh = true)
    }

    private suspend fun removeStateAction(action: StateAction) {
        db.dao().deleteWrite(action.write.id)
        db.dao().deleteFeature(action.write.accountKey, intentSlot(action.name))
    }

    private suspend fun automaticDraft(key: String, name: String): DraftEntity? = db.dao().drafts(key).firstOrNull {
        it.noteName == name && it.conflictJson == null && (it.queuedRevisionJson != null || db.dao().pending(it.id) != null)
    }

    private fun validateRemote(key: String, note: Note) {
        require(note.instanceId == key.split('\u0000')[1] && Regex("^memos/[A-Za-z0-9_-]+$").matches(note.name))
    }

    internal suspend fun prepareStateAction(key: String, note: Note, target: String, undo: Boolean = false): StateAction =
        transaction(publishesNotes = true) {
            recoverOnce(key)
            validateRemote(key, note)
            val existing = db.dao().pending(actionSlot(key, note.name))
            if (existing == null) putStateAction(key, note, target, StateActionIntent(note, undo))
            else {
                require(!undo && existing.method == "PATCH") { "WRITE_OUTCOME_UNKNOWN" }
                stateAction(existing)
            }
        }

    internal suspend fun changePinned(key: String, note: Note): StateAction? = transaction(publishesNotes = true) {
        recoverOnce(key)
        validateRemote(key, note)
        val confirmed = requireNotNull(localNote(key, note.name)) { "SOURCE_CHANGED" }
        require(confirmed.sourceHash == note.sourceHash) { "SOURCE_CHANGED" }
        val draft = automaticDraft(key, note.name)
        require(draft == null || feature(key, draftIntentSlot(draft.id)) == null) { "WRITE_OUTCOME_UNKNOWN" }
        val existing = db.dao().pending(actionSlot(key, note.name))
        if (existing != null) {
            val action = existing.takeIf { it.method == "PATCH" }?.let { stateAction(it) }
            require(action?.pinned != null && existing.status == "prepared") { "WRITE_OUTCOME_UNKNOWN" }
            require(note.pinned == action.pinned) { "SOURCE_CHANGED" }
            removeStateAction(action)
            return@transaction null
        }
        require(confirmed.pinned == note.pinned) { "SOURCE_CHANGED" }
        val write = PendingWriteEntity(newLocalId(), actionSlot(key, confirmed.name), key, newLocalId(), "PATCH",
            "/notes/${confirmed.name.removePrefix("memos/")}", buildJsonObject {
                put("source_hash", confirmed.sourceHash)
                put("pinned", !confirmed.pinned)
            }.toString(), 0)
        val intent = StateActionIntent(confirmed)
        db.dao().putWrite(write)
        putFeature(key, intentSlot(note.name), CoreJson.encodeToString(intent))
        StateAction(write, intent, fresh = true)
    }

    internal suspend fun changeQueuedState(key: String, note: Note, target: String, token: String): StateChange =
        transaction(publishesNotes = true, changed = { it.changed }) {
            recoverOnce(key)
            val queuedId = note.name.takeIf { it.startsWith("queued:") }?.removePrefix("queued:")
            val draft = queuedId?.let { db.dao().draft(it)?.takeIf { row -> row.accountKey == key } }
                ?: automaticDraft(key, note.name)
            val name = draft?.targetName ?: note.name
            val pending = db.dao().pending(actionSlot(key, name))
            if (pending?.method == "DELETE" || feature(key, deleteIntentSlot(name)) != null) return@transaction StateChange(false)
            require(pending == null || stateAction(pending).pinned == null) { "WRITE_OUTCOME_UNKNOWN" }
            if (name.startsWith("queued:") && draft == null) {
                val receipt = draftReceipts[key to requireNotNull(queuedId)] ?: return@transaction StateChange(false)
                val remote = localNote(key, receipt.name) ?: return@transaction StateChange(false)
                return@transaction changeRemoteState(key, remote, target, token)
            }
            if (draft != null && (pending == null || pending.status == "prepared")) {
                val slot = draftIntentSlot(draft.id)
                val intent = feature(key, slot)?.let { CoreJson.decodeFromString<QueuedNoteIntent>(it) }
                val baseline = draft.targetName?.let { localNote(key, it) }?.state
                    ?: draft.baselineJson?.let { CoreJson.decodeFromString<Note>(it).state } ?: "NORMAL"
                val stateAction = pending?.let { stateAction(it) }
                if (intent?.delete == true || target == (intent?.state ?: stateAction?.visibleState ?: baseline)) {
                    return@transaction StateChange(false)
                }
                if (stateAction != null) removeStateAction(stateAction)
                if (baseline == target) db.dao().deleteFeature(key, slot)
                else putFeature(key, slot, CoreJson.encodeToString(QueuedNoteIntent(target, token = token)))
                return@transaction StateChange(true, cancelledRestore = target == "ARCHIVED" && baseline == target)
            }
            changeRemoteState(key, localNote(key, name) ?: note, target, token)
        }

    private suspend fun changeRemoteState(key: String, note: Note, target: String, token: String): StateChange {
        validateRemote(key, note)
        val write = db.dao().pending(actionSlot(key, note.name))
        if (write == null) {
            return if (target == note.state) StateChange(false)
            else StateChange(true, putStateAction(key, note, target, StateActionIntent(note, token = token)))
        }
        if (write.method != "PATCH") return StateChange(false)
        val action = stateAction(write)
        if (action.visibleState == target) return StateChange(false)
        if (write.status == "prepared") {
            removeStateAction(action)
            if (target == note.state) return StateChange(true, cancelledRestore = target == "ARCHIVED")
            return StateChange(true, putStateAction(key, note, target, StateActionIntent(note, token = token)))
        }
        val intent = (action.intent ?: StateActionIntent(note)).copy(nextState = target, undo = target == "NORMAL", token = token)
        putFeature(key, intentSlot(note.name), CoreJson.encodeToString(intent))
        return StateChange(true, action.copy(intent = intent))
    }

    internal suspend fun undoQueuedState(key: String, name: String, token: String): StateAction? = transaction(publishesNotes = true) {
        val draft = if (name.startsWith("queued:")) db.dao().draft(name.removePrefix("queued:"))?.takeIf { it.accountKey == key }
            else automaticDraft(key, name)
        if (draft != null) {
            val slot = draftIntentSlot(draft.id)
            val intent = feature(key, slot)?.let { CoreJson.decodeFromString<QueuedNoteIntent>(it) }
            if (intent?.token == token) {
                db.dao().deleteFeature(key, slot)
                return@transaction null
            }
        }
        val action = actionWrites(key).filter { it.method == "PATCH" }.map { stateAction(it) }
            .firstOrNull { it.intent?.token == token } ?: return@transaction null
        requestStateUndoLocked(action)
    }

    internal suspend fun requestStateUndo(action: StateAction): StateAction? = transaction(publishesNotes = true) {
        requestStateUndoLocked(action)
    }

    private suspend fun requestStateUndoLocked(action: StateAction): StateAction? {
        val write = db.dao().pending(action.write.draftId)?.takeIf { it.id == action.write.id } ?: return null
        val state = stateAction(write)
        if (write.status == "prepared" && action.target == "ARCHIVED") {
            removeStateAction(state)
            return null
        }
        val intent = (state.intent ?: action.intent ?: return null).copy(undo = true, nextState = "NORMAL")
        putFeature(write.accountKey, intentSlot(action.name), CoreJson.encodeToString(intent))
        return state.copy(intent = intent)
    }

    internal suspend fun settleStateAction(action: StateAction, remote: Note? = null): StateActionSettlement =
        transaction(publishesNotes = true) {
            val write = db.dao().pending(action.write.draftId)?.takeIf { it.id == action.write.id }
                ?: return@transaction StateActionSettlement()
            val key = write.accountKey
            val current = stateAction(write)
            val intent = current.intent
            removeStateAction(current)
            val accepted = if (remote != null) {
                val applied = applyNote(key, remote)
                val original = intent?.note
                if (current.pinned == null || applied && original != null && remote.canRebaseEditFrom(original)) {
                    rebasePreparedEdits(key, remote, original)
                }
                applied
            } else false
            val deleteSlot = deleteIntentSlot(action.name)
            val deletion = feature(key, deleteSlot)?.let { CoreJson.decodeFromString<DeferredDeletion>(it) }
            if (deletion != null) {
                db.dao().deleteFeature(key, deleteSlot)
                val confirmed = deletion.note ?: intent?.note
                if (remote != null && accepted && confirmed != null && current.matchesDeletionVersion(confirmed, remote)) {
                    putDeletion(key, remote)
                    return@transaction StateActionSettlement()
                }
                return@transaction StateActionSettlement(deletionConflict = true)
            }
            val target = current.visibleState
            if (remote == null || target == null || remote.state == target || target == current.target) {
                return@transaction StateActionSettlement()
            }
            val next = putStateAction(key, remote, target,
                StateActionIntent(remote, undo = intent?.undo == true, token = intent?.token))
            StateActionSettlement(next)
        }

    private fun StateAction.matchesDeletionVersion(confirmed: Note, remote: Note): Boolean {
        if (remote.state != (target ?: confirmed.state) || pinned?.let { it != remote.pinned } == true ||
            remote.content != confirmed.content || remote.attachments != confirmed.attachments ||
            remote.tags != confirmed.tags) return false
        if (remote.sourceHash == confirmed.sourceHash) return remote.revision == confirmed.revision
        val baseline = intent?.note ?: return false
        return baseline.sourceHash == confirmed.sourceHash && baseline.revision == confirmed.revision &&
            (confirmed.revision == 0L || remote.revision == confirmed.revision + 1)
    }

    private suspend fun rebasePreparedEdits(key: String, remote: Note, original: Note?) {
        if (original == null || original.content != remote.content || original.attachments != remote.attachments) return
        val draft = automaticDraft(key, remote.name)?.takeIf { it.sourceHash == original.sourceHash } ?: return
        val pending = db.dao().pending(draft.id)
        if (pending != null && pending.status != "prepared") return
        val queued = draft.queuedRevisionJson?.let { CoreJson.decodeFromString<DraftEntity>(it).rebaseTo(remote) }
        db.dao().putDraft(draft.rebaseTo(remote).copy(queuedRevisionJson = queued?.let { CoreJson.encodeToString(it) }))
        if (pending != null) db.dao().putWrite(pending.rebaseTo(remote))
    }

    suspend fun action(key: String, name: String): PendingWriteEntity? = transaction {
        recoverOnce(key)
        db.dao().pending(actionSlot(key, name))
    }

    internal suspend fun queueDeletion(key: String, note: Note) = transaction(publishesNotes = true) {
        recoverOnce(key)
        val queuedId = note.name.takeIf { it.startsWith("queued:") }?.removePrefix("queued:")
        val accountDrafts = db.dao().drafts(key)
        val localDraft = queuedId?.let { id -> accountDrafts.firstOrNull { it.id == id } }
        val receipt = queuedId?.let { draftReceipts[key to it] }
        val resolved = localDraft?.targetName ?: receipt?.name ?: note.name
        val drafts = accountDrafts.filter { it.id == queuedId || it.targetName == resolved }
        val inFlight = drafts.firstOrNull { db.dao().pending(it.id)?.status in setOf("sending", "unknown") }
        for (draft in drafts) if (draft.id != inFlight?.id) removeDraft(key, draft.id)
        if (inFlight != null) {
            db.dao().putDraft(inFlight.copy(queuedRevisionJson = null))
            putFeature(key, draftIntentSlot(inFlight.id), CoreJson.encodeToString(QueuedNoteIntent(delete = true)))
        } else if (!resolved.startsWith("queued:")) {
            val confirmed = localNote(key, resolved)
            val baseline = drafts.firstNotNullOfOrNull { it.baselineJson?.let { body -> CoreJson.decodeFromString<Note>(body) } }
            val source = if (resolved != note.name) receipt ?: baseline ?: return@transaction
                else if (confirmed == null) baseline ?: note else note
            enqueueRemoteDeletion(key, source)
            if (confirmed == null) applyNote(key, source)
        }
    }

    private suspend fun removeDraft(key: String, id: String) {
        db.dao().accountWrites(key).filter { it.draftId == id }.forEach { db.dao().deleteWrite(it.id) }
        db.dao().deleteDraft(id)
        db.dao().deleteFeature(key, draftIntentSlot(id))
        clearActiveEditor(key, id)
    }

    private suspend fun enqueueRemoteDeletion(key: String, note: Note) {
        validateRemote(key, note)
        val write = db.dao().pending(actionSlot(key, note.name))
        if (write?.method == "DELETE") return
        if (write != null) {
            if (write.status != "prepared") {
                putFeature(key, deleteIntentSlot(note.name), CoreJson.encodeToString(DeferredDeletion(note)))
                return
            }
            removeStateAction(stateAction(write))
        }
        putDeletion(key, note)
    }

    private suspend fun putDeletion(key: String, note: Note): PendingWriteEntity {
        val body = buildJsonObject { put("source_hash", note.sourceHash) }.toString()
        return PendingWriteEntity(newLocalId(), actionSlot(key, note.name), key, newLocalId(), "DELETE",
            "/notes/${note.name.removePrefix("memos/")}", body, note.revision).also { db.dao().putWrite(it) }
    }

    suspend fun prepareDeletion(key: String, note: Note): PendingWriteEntity = transaction(publishesNotes = true) {
        recoverOnce(key)
        validateRemote(key, note)
        val existing = db.dao().pending(actionSlot(key, note.name))
        require(existing == null || existing.method == "DELETE") { "WRITE_OUTCOME_UNKNOWN" }
        existing ?: putDeletion(key, note)
    }

    internal suspend fun settleWithdrawnDraft(write: PendingWriteEntity, remote: Note?, matches: Boolean, missing: Boolean): Boolean =
        transaction(publishesNotes = true, changed = { it }) {
            val key = write.accountKey
            val intent = feature(key, draftIntentSlot(write.draftId))?.let { CoreJson.decodeFromString<QueuedNoteIntent>(it) }
            if (intent?.delete != true) return@transaction false
            removeDraft(key, write.draftId)
            if (remote != null) {
                applyNote(key, remote)
                if (matches) enqueueRemoteDeletion(key, remote)
            } else if (write.method == "PATCH" && missing) applyNotes(key, deletions = listOf(write.noteName()))
            true
        }

    private fun recordDraftReceipt(write: PendingWriteEntity, remote: Note) {
        val draft = write.accountKey to write.draftId
        if (write.method == "POST" || draft in draftReceipts) {
            draftReceipts[draft] = remote
            if (draftReceipts.size > 100) draftReceipts.remove(draftReceipts.keys.first())
        }
    }

    private suspend fun promoteDraftAction(write: PendingWriteEntity, remote: Note) {
        val key = write.accountKey
        val slot = draftIntentSlot(write.draftId)
        val intent = feature(key, slot)?.let { CoreJson.decodeFromString<QueuedNoteIntent>(it) }
        db.dao().deleteFeature(key, slot)
        val pending = db.dao().pending(actionSlot(key, remote.name))
        val prepared = pending?.takeIf { it.method == "PATCH" && it.status == "prepared" }?.let { stateAction(it) }
        if (prepared?.pinned != null) {
            val body = CoreJson.parseToJsonElement(prepared.write.body).jsonObject + ("source_hash" to JsonPrimitive(remote.sourceHash))
            db.dao().putWrite(prepared.write.copy(body = JsonObject(body).toString()))
            putFeature(key, intentSlot(remote.name), CoreJson.encodeToString(StateActionIntent(remote)))
            return
        }
        if (prepared != null) removeStateAction(prepared)
        val target = intent?.state ?: prepared?.visibleState ?: return
        if (target != remote.state) {
            val stateIntent = StateActionIntent(remote, token = intent?.token ?: prepared?.intent?.token)
            putStateAction(key, remote, target, stateIntent)
        }
    }

    internal suspend fun rejectDeletion(write: PendingWriteEntity) = transaction(publishesNotes = true) {
        db.dao().deleteWrite(write.id)
    }

    suspend fun finishAction(write: PendingWriteEntity, remote: Note?, name: String) = transaction(publishesNotes = true) {
        if (write.method == "DELETE" && db.dao().pending(write.draftId)?.id != write.id) return@transaction
        db.dao().deleteWrite(write.id)
        if (remote != null) applyNote(write.accountKey, remote)
        else {
            val existing = db.dao().note(write.accountKey, name)
            if (write.method == "DELETE" && existing != null) {
                val changed = if (write.draftRevision > 0 && existing.revision > 0) {
                    existing.revision > write.draftRevision
                } else {
                    val sourceHash = CoreJson.parseToJsonElement(write.body).jsonObject["source_hash"]?.jsonPrimitive?.content
                    sourceHash != null && existing.sourceHash != sourceHash
                }
                if (changed) return@transaction
            }
            applyNotes(write.accountKey, deletions = listOf(name))
        }
    }

    private suspend fun recoverOnce(key: String) {
        if (key !in recoveredAccounts) {
            db.dao().recoverSending(key)
            recoveredAccounts.add(key)
        }
    }
}
