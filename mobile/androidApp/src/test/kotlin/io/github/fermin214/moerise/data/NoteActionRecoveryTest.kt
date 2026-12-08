package io.github.fermin214.moerise.data

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import io.github.fermin214.moerise.presentation.EditorController
import io.github.fermin214.moerise.presentation.NoteDeleteActions
import io.github.fermin214.moerise.presentation.NoteDetailController
import io.github.fermin214.moerise.presentation.NoteStateActions
import io.github.fermin214.moerise.presentation.SearchHit
import io.github.fermin214.moerise.presentation.SearchQuery
import io.github.fermin214.moerise.presentation.TimelineEntry
import io.github.fermin214.moerise.presentation.applyStateActions
import io.github.fermin214.moerise.presentation.withoutDeleting
import io.github.fermin214.moerise.domain.CoreException
import io.github.fermin214.moerise.domain.Note
import io.github.fermin214.moerise.domain.SyncNotesResponse
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class NoteActionRecoveryTest {
    private val identity = """{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}"""

    @Test
    fun editorOpenedWhileKeepIsSendingUsesTheConfirmedHashWhenQueued() = editAcrossKeepReceipt(settleBeforeOpen = false)

    @Test
    fun editorOpenedAfterKeepSettlesUsesTheConfirmedHashDespiteAnOptimisticTarget() = editAcrossKeepReceipt(settleBeforeOpen = true)

    private fun editAcrossKeepReceipt(settleBeforeOpen: Boolean) = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-keep-edit-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val origin = "https://notes.example"
        val key = "$origin\u0000one\u0000users/owner"
        val attachment = "attachments/one"
        val note = Note("one", "memos/one", "原正文", "NORMAL", "original", revision = 1,
            attachments = listOf(buildJsonObject { put("name", attachment) }))
        val kept = note.copy(pinned = true, sourceHash = "kept", revision = 2)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath.substringAfter("/api/app/v1")) {
                "/session" -> respond(identity)
                "/notes/one" -> {
                    assertEquals(HttpMethod.Patch, request.method)
                    assertEquals(buildJsonObject { put("source_hash", note.sourceHash); put("pinned", true) },
                        CoreJson.parseToJsonElement(request.body.toByteArray().decodeToString()))
                    started.complete(Unit)
                    release.await()
                    respond(CoreJson.encodeToString(kept))
                }
                else -> error("Unexpected request: ${request.url.encodedPath}")
            }
        })
        try {
            repo.recordLocalNote(key, note)
            val actions = NoteStateActions({ repo }, { key }, { core }, scope, onNotice = { _, _ -> }, onRefresh = {})
            actions.togglePinned(note)
            withTimeout(10_000) { started.await() }
            val optimistic = assertNotNull(repo.effectiveNote(key, note.name))
            assertTrue(optimistic.pinned)
            assertEquals(note.sourceHash, optimistic.sourceHash)
            if (settleBeforeOpen) {
                release.complete(Unit)
                withTimeout(10_000) { actions.state.first { it.isEmpty() } }
            }
            val editor = EditorController({ repo }, { core }, scope)
            editor.open(key, optimistic)
            assertEquals(if (settleBeforeOpen) kept.sourceHash else note.sourceHash, editor.state.value.draft?.sourceHash)
            assertTrue(editor.change("编辑后的正文"))
            editor.toggleRemoval(attachment)
            assertNull(editor.state.value.pending)
            release.complete(Unit)
            withTimeout(10_000) { actions.state.first { it.isEmpty() } }
            assertEquals(kept, repo.localNote(key, note.name))
            assertTrue(editor.enqueue(returnHome = false))
            val queued = repo.queuedWrites(key).single()
            assertEquals(buildJsonObject {
                put("content", "编辑后的正文")
                put("source_hash", kept.sourceHash)
                put("remove_attachments", buildJsonArray { add(attachment) })
            }, CoreJson.parseToJsonElement(queued.body))
            val frozen = CoreJson.decodeFromString<DraftEntity>(assertNotNull(queued.submittedDraftJson))
            assertEquals(kept, CoreJson.decodeFromString<Note>(assertNotNull(frozen.baselineJson)))
        } finally {
            release.complete(Unit)
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun editorOpenedFromANewerSearchHitKeepsItsHashWhenQueued() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-ranked-edit-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val key = "https://notes.example\u0000one\u0000users/owner"
        val local = Note("one", "memos/one", "正文", "NORMAL", "local", revision = 1)
        val hit = local.copy(pinned = true, sourceHash = "ranked", revision = 2)
        try {
            repo.recordLocalNote(key, local)
            val editor = EditorController({ repo }, { null }, scope)
            editor.open(key, hit)
            assertTrue(editor.change("修改正文"))
            assertTrue(editor.enqueue(returnHome = false))
            val queued = repo.queuedWrites(key).single()
            assertEquals("ranked", CoreJson.parseToJsonElement(queued.body).jsonObject.getValue("source_hash").jsonPrimitive.content)
            val frozen = CoreJson.decodeFromString<DraftEntity>(assertNotNull(queued.submittedDraftJson))
            assertEquals(hit, CoreJson.decodeFromString<Note>(assertNotNull(frozen.baselineJson)))
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun lateDeletionReceiptKeepsTheNoteAlreadyRestoredBySync() = lateDeletionReceipt(versioned = true)

    @Test
    fun lateUnversionedDeletionReceiptUsesTheOriginalSourceHash() = lateDeletionReceipt(versioned = false)

    private fun lateDeletionReceipt(versioned: Boolean) = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-delete-receipt-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val origin = "https://notes.example"
        val key = "$origin\u0000one\u0000users/owner"
        val note = Note("one", "memos/one", "待删除", "NORMAL", "original",
            tags = listOf("原标签"), revision = if (versioned) 1 else 0)
        val restored = note.copy(content = "已恢复", tags = listOf("恢复标签"),
            sourceHash = if (versioned) note.sourceHash else "restored", revision = if (versioned) 3 else 0)
        val deleting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath.substringAfter("/api/app/v1")) {
                "/session" -> respond(identity)
                "/notes/one" -> {
                    assertEquals(HttpMethod.Delete, request.method)
                    assertEquals("""{"source_hash":"original"}""", request.body.toByteArray().decodeToString())
                    deleting.complete(Unit)
                    release.await()
                    respond("", HttpStatusCode.NoContent)
                }
                "/sync/notes" -> {
                    assertEquals("before-delete", request.url.parameters["cursor"])
                    respond(CoreJson.encodeToString(SyncNotesResponse("delta", listOf(restored),
                        nextCursor = "restored", syncGeneration = "generation")))
                }
                else -> error("Unexpected request: ${request.url.encodedPath}")
            }
        })
        try {
            repo.recordLocalNote(key, note)
            db.dao().putSyncState(SyncStateEntity(key, "before-delete", "generation", true, 1))
            val detail = NoteDetailController({ repo }, { key }, { core }, scope)
            val entries = listOf(TimelineEntry.Remote(note))
            detail.delete(note)
            assertTrue(entries.withoutDeleting(detail.state.value).isEmpty())
            withTimeout(10_000) { deleting.await() }
            assertTrue(entries.withoutDeleting(detail.state.value).isEmpty())
            assertEquals(note.revision, repo.action(key, note.name)?.draftRevision)
            assertEquals(SyncNotesOutcome.UPDATED, withTimeout(10_000) { repo.syncNotes(key, core) })
            assertEquals("restored", db.dao().syncState(key)?.cursor)
            release.complete(Unit)
            withTimeout(10_000) { detail.state.first { !it.busy } }
            assertNull(repo.action(key, note.name))
            assertEquals(restored, repo.localNote(key, note.name))
            assertEquals(listOf("恢复标签"), repo.localTagPage(key, "NORMAL").tags.map { it.tag })
            assertEquals("restored", db.dao().syncState(key)?.cursor)
        } finally {
            release.complete(Unit)
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun unknownStateChangeReplaysSameBodyAndDeletionIsCheckedAfterReopen() = runBlocking {
        val folder = Files.createTempDirectory("moerise-actions-").toFile()
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val path = folder.resolve("data.sqlite3").absolutePath
        var db = testDatabase(path)
        var repo = NoteRepository(db)
        val key = "https://notes.example\u0000one\u0000users/owner"
        var state = "NORMAL"
        var deleted = false
        var deleteCount = 0
        val patches = mutableListOf<Pair<String?, String>>()
        val engine = MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) respond("""{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2027-01-01T00:00:00Z","csrf_token":"token"}""")
            else when (request.method) {
                HttpMethod.Patch -> {
                    patches += request.headers["Idempotency-Key"] to request.body.toByteArray().decodeToString()
                    state = CoreJson.parseToJsonElement(patches.last().second).jsonObject.getValue("state").jsonPrimitive.content
                    if (patches.size in setOf(1, 3)) throw IOException("Response lost")
                    respond("""{"instance_id":"one","name":"memos/one","content":"A","state":"$state","source_hash":"hash","create_time":"2026-11-14T00:00:00Z"}""")
                }
                HttpMethod.Delete -> { deleteCount++; deleted = true; throw IOException("Delete response lost") }
                else -> if (deleted) respond("""{"error":{"code":"SOURCE_NOT_FOUND"}}""", HttpStatusCode.NotFound)
                    else respond("""{"instance_id":"one","name":"memos/one","content":"A","state":"$state","source_hash":"hash","create_time":"2026-11-14T00:00:00Z"}""")
            }
        }
        val core = CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), engine)
        try {
            fun actions() = NoteStateActions({ repo }, { key }, { core }, scope, { _, _, _ -> }, { _, _ -> }, {})
            val note = Note("one", "memos/one", "A", "NORMAL", "hash", createTime = "2026-11-14T00:00:00Z")
            repo.recordLocalNote(key, note)
            var changes = actions()
            for ((index, target) in listOf("ARCHIVED", "NORMAL").withIndex()) {
                withContext(dispatcher) { changes.change(requireNotNull(repo.localNote(key, note.name))) }
                withTimeout(10_000) { changes.state.first { it[note.name]?.unknown == true } }
                val pending = assertNotNull(repo.action(key, note.name))
                assertEquals("unknown", pending.status)
                assertEquals(patches[index * 2], pending.idempotencyKey to pending.body)
                assertNotEquals(target, repo.localNote(key, note.name)?.state)
                withContext(dispatcher) { changes.stop() }
                db.close(); db = testDatabase(path); repo = NoteRepository(db)
                changes = actions()
                withContext(dispatcher) { changes.recover(key) }
                withTimeout(10_000) { changes.state.first { it.isEmpty() } }
                assertEquals(target, repo.localNote(key, note.name)?.state)
                assertEquals(patches[index * 2], patches[index * 2 + 1])
                assertNull(repo.action(key, note.name))
            }
            fun controller() = NoteDetailController({ repo }, { key }, { core }, scope) { _, _, _ -> }
            val reopened = controller()
            withContext(dispatcher) { reopened.open(note.name) }
            withTimeout(10_000) { reopened.state.first { !it.loading } }
            withContext(dispatcher) { reopened.delete() }
            withTimeout(10_000) { reopened.state.first { !it.busy } }
            assertTrue(reopened.state.value.deleteUnknown)
            val restoredCard = listOf(TimelineEntry.Remote(note))
            assertEquals(restoredCard, restoredCard.withoutDeleting(reopened.state.value))
            db.close(); db = testDatabase(path); repo = NoteRepository(db)
            assertEquals(listOf(note.name), repo.uncertainDeletions(key).map { it.name })
            assertNull(repo.effectiveNote(key, note.name))
            val afterDelete = controller()
            withContext(dispatcher) { afterDelete.open("memos/one") }
            withTimeout(10_000) { afterDelete.state.first { !it.loading } }
            assertNull(afterDelete.state.value.name)
            assertEquals(1, deleteCount)
            assertNull(NoteRepository(db).action(key, "memos/one"))
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close(); dispatcher.close(); db.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun checkingADeletionCanSettleItWhileAnEarlierDeletionRemainsUnknown() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-check-deletion").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val origin = "https://notes.example"
        val key = "$origin\u0000one\u0000users/owner"
        val earlier = Note("one", "memos/earlier", "Earlier", "NORMAL", "earlier-hash")
        val selected = earlier.copy(name = "memos/selected", content = "Selected", sourceHash = "selected-hash")
        val requests = mutableListOf<String>()
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            val path = request.url.encodedPath.substringAfter("/api/app/v1")
            if (path != "/session") requests += path
            when (path) {
                "/session" -> respond(identity)
                "/notes/earlier" -> respond("""{"error":{"code":"HTTP_503","retryable":true}}""", HttpStatusCode.ServiceUnavailable)
                "/notes/selected" -> respond("""{"error":{"code":"SOURCE_NOT_FOUND"}}""", HttpStatusCode.NotFound)
                else -> error("Unexpected request: $path")
            }
        })
        try {
            for (note in listOf(earlier, selected)) {
                repo.recordLocalNote(key, note)
                repo.status(repo.prepareDeletion(key, note), "unknown")
            }
            val deletions = NoteDeleteActions({ repo }, { key }, { error(it) }, { _, _ -> })
            deletions.check(key, core, selected.name)
            assertEquals(503, assertFailsWith<CoreException> { deletions.reconcile(key, core) }.status)
            assertEquals(listOf("/notes/selected", "/notes/earlier"), requests)
            assertNull(repo.localNote(key, selected.name))
            assertEquals(listOf(earlier.name), repo.uncertainDeletions(key).map { it.name })
        } finally {
            core.close(); db.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun deletionUsesTheMatchingArchiveReceiptAfterReopen() = replayStateBeforeDeleting("ARCHIVED", changed = false)

    @Test
    fun deletionRejectsAnArchiveReplayAfterAnotherClientEditsTheNote() = replayStateBeforeDeleting("ARCHIVED", changed = true)

    @Test
    fun deletionRejectsARestoreReplayAfterAnotherClientEditsTheNote() = replayStateBeforeDeleting("NORMAL", changed = true)

    private fun replayStateBeforeDeleting(target: String, changed: Boolean) = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-state-before-delete").toFile()
        val path = folder.resolve("data.sqlite3").absolutePath
        var db = testDatabase(path)
        var repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val origin = "https://notes.example"
        val key = "$origin\u0000one\u0000users/owner"
        val note = Note("one", "memos/one", "original", if (target == "NORMAL") "ARCHIVED" else "NORMAL",
            "original", revision = 4)
        val applied = note.copy(state = target, sourceHash = "state-changed", revision = 5)
        val replayed = if (changed && target == "ARCHIVED") applied.copy(content = "edited elsewhere", sourceHash = "edited", revision = 6)
            else if (changed) applied.copy(attachments = listOf(buildJsonObject { put("name", "attachments/new") }),
                sourceHash = "attachment-added", revision = 6)
            else applied
        val patches = mutableListOf<Pair<String?, String>>()
        val notices = mutableListOf<String>()
        var deletes = 0
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath.substringAfter("/api/app/v1") to request.method) {
                "/session" to HttpMethod.Get -> respond(identity)
                "/notes/one" to HttpMethod.Patch -> {
                    patches += request.headers["Idempotency-Key"] to request.body.toByteArray().decodeToString()
                    if (patches.size == 1) throw IOException("State change applied; receipt lost")
                    respond(CoreJson.encodeToString(replayed))
                }
                "/notes/one" to HttpMethod.Delete -> {
                    deletes++
                    assertFalse(changed)
                    assertEquals("""{"source_hash":"state-changed"}""", request.body.toByteArray().decodeToString())
                    respond("", HttpStatusCode.NoContent)
                }
                else -> error("Unexpected request: ${request.method} ${request.url}")
            }
        })
        try {
            fun stateActions() = NoteStateActions({ repo }, { key }, { core }, scope,
                onNotice = { code, _ -> notices += code }, onRefresh = {}, onEnqueued = {})
            repo.recordLocalNote(key, note)
            repo.prepareStateAction(key, note, target)
            assertFailsWith<IOException> { stateActions().reconcile(key) }
            assertEquals("unknown", repo.action(key, note.name)?.status)
            repo.queueDeletion(key, assertNotNull(repo.effectiveNote(key, note.name)))
            assertNull(repo.effectiveNote(key, note.name))
            db.close()
            db = testDatabase(path)
            repo = NoteRepository(db)
            assertNull(repo.effectiveNote(key, note.name))

            stateActions().reconcile(key)
            assertEquals(2, patches.size)
            assertEquals(patches[0], patches[1])
            assertEquals(if (changed) replayed else null, repo.effectiveNote(key, note.name))
            NoteDeleteActions({ repo }, { key }, { error(it) }, { _, _ -> }).reconcile(key, core)
            assertEquals(if (changed) 0 else 1, deletes)
            assertEquals(if (changed) replayed else null, repo.localNote(key, note.name))
            assertEquals(if (changed) listOf("NOTE_DELETE_CONFLICT") else emptyList(), notices)
            assertNull(repo.action(key, note.name))
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close(); db.close(); folder.deleteRecursively()
        }
    }

    @Test fun earlyUndoSurvivesRestartBeforeArchiveResponse() = earlyUndo(disconnectAfterReceipt = false)

    @Test fun earlyUndoSurvivesRestartAfterConversionBeforeRestoreRequest() = earlyUndo(disconnectAfterReceipt = true)

    @Test
    fun undoAfterConfirmedArchiveStaysLocalAndRetriesOnReconnect() = runBlocking<Unit> {
        val directory = Files.createTempDirectory("moerise-offline-undo").toFile()
        val db = testDatabase(directory.resolve("notes.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val origin = "https://notes.example"
        val key = "$origin\u0000one\u0000users/owner"
        val note = Note("one", "memos/one", "original", "NORMAL", "original")
        val archived = note.copy(state = "ARCHIVED", sourceHash = "archived")
        val changed = CompletableDeferred<Note>()
        val undo = CompletableDeferred<() -> Unit>()
        var online = true
        val patches = mutableListOf<String>()
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.method == HttpMethod.Get) respond(identity) else {
                val body = request.body.toByteArray().decodeToString()
                patches += body
                respond(CoreJson.encodeToString(if ("\"ARCHIVED\"" in body) archived else note))
            }
        })
        try {
            repo.recordLocalNote(key, note)
            val actions = NoteStateActions({ repo }, { key }, { core.takeIf { online } }, scope,
                { _, _, result -> if (result != null) changed.complete(result) },
                { code, callback -> if (callback != null) undo.complete(callback) else error(code) }, {})
            actions.change(note)
            assertEquals(archived, withTimeout(10_000) { changed.await() })
            withTimeout(10_000) { actions.state.first { it.isEmpty() } }
            online = false
            undo.await().invoke()
            withTimeout(10_000) { actions.state.first { it[note.name]?.action?.target == "NORMAL" } }
            assertEquals("prepared", repo.action(key, note.name)?.status)
            assertEquals("NORMAL", repo.effectiveNote(key, note.name)?.state)
            assertEquals(1, patches.size)
            online = true
            actions.recover(key).joinAll()
            assertEquals(2, patches.size)
            assertTrue("\"source_hash\":\"archived\"" in patches.last())
            assertEquals(note, repo.localNote(key, note.name))
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun undoOfAnOfflineArchiveThatCancelledRestoreRequeuesTheRestore() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-offline-cancel-restore").toFile()
        val db = testDatabase(folder.resolve("notes.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val key = "https://notes.example\u0000one\u0000users/owner"
        val archived = Note("one", "memos/one", "archived", "ARCHIVED", "archive-hash")
        val undo = CompletableDeferred<() -> Unit>()
        val enqueued = Channel<Unit>(Channel.UNLIMITED)
        try {
            repo.recordLocalNote(key, archived)
            val actions = NoteStateActions({ repo }, { key }, { null }, scope,
                onNotice = { code, callback ->
                    assertEquals("NOTE_ARCHIVED", code)
                    undo.complete(requireNotNull(callback))
                },
                onRefresh = {}, onEnqueued = { enqueued.trySend(Unit) })
            suspend fun change(note: Note) {
                actions.change(note)
                withTimeout(10_000) { enqueued.receive() }
            }
            change(archived)
            val restored = requireNotNull(repo.effectiveNote(key, archived.name))
            assertEquals("NORMAL", restored.state)
            change(restored)
            assertEquals("ARCHIVED", repo.effectiveNote(key, archived.name)?.state)
            assertNull(repo.action(key, archived.name))
            undo.await().invoke()
            withTimeout(10_000) { enqueued.receive() }
            val pending = assertNotNull(repo.action(key, archived.name))
            assertEquals("prepared", pending.status)
            assertEquals("""{"source_hash":"archive-hash","state":"NORMAL"}""", pending.body)
            assertEquals("NORMAL", repo.effectiveNote(key, archived.name)?.state)
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun replayWithLatestOppositeStateSettlesArchiveAndRestore() = runBlocking<Unit> {
        val directory = Files.createTempDirectory("moerise-opposite-replay").toFile()
        val db = testDatabase(directory.resolve("notes.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val origin = "https://notes.example"
        val key = "$origin\u0000one\u0000users/owner"
        val normal = Note("one", "memos/one", "original", "NORMAL", "original")
        val archived = normal.copy(state = "ARCHIVED", sourceHash = "archived")
        val attempts = mutableListOf<Pair<String?, String>>()
        val receipt = CompletableDeferred<Note>()
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.method == HttpMethod.Get) respond(identity) else {
                attempts += request.headers["Idempotency-Key"] to request.body.toByteArray().decodeToString()
                when (attempts.size) {
                    1, 3 -> throw IOException("Response lost")
                    2 -> respond(CoreJson.encodeToString(normal.copy(sourceHash = "web-restored")))
                    else -> respond(CoreJson.encodeToString(archived.copy(sourceHash = "web-archived")))
                }
            }
        })
        try {
            val undo = CompletableDeferred<() -> Unit>()
            val actions = NoteStateActions({ repo }, { key }, { core }, scope,
                { _, _, note -> if (note != null) receipt.complete(note) },
                { _, callback -> if (callback != null) undo.complete(callback) }, {})
            for ((index, note) in listOf(normal, archived).withIndex()) {
                repo.recordLocalNote(key, note)
                actions.change(note)
                withTimeout(10_000) { actions.state.first { it[note.name]?.unknown == true } }
                if (index == 0) withTimeout(10_000) { undo.await().invoke() } else actions.recover(key).joinAll()
                withTimeout(10_000) { actions.state.first { it.isEmpty() } }
                val latest = assertNotNull(repo.localNote(key, note.name))
                assertEquals(note.state, latest.state)
                assertEquals(if (index == 0) "web-restored" else "web-archived", latest.sourceHash)
                assertEquals(attempts[index * 2], attempts[index * 2 + 1])
                assertEquals((index + 1) * 2, attempts.size)
                assertNull(repo.action(key, note.name))
            }
            assertEquals("web-restored", receipt.await().sourceHash)
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            directory.deleteRecursively()
        }
    }

    @Test fun goingOfflineWhileMarkingSendingKeepsTheNewActionPrepared() = checkUnsent(offlineBeforeSend = true)

    @Test fun connectionFailureBeforeSendingKeepsTheNewActionPrepared() = checkUnsent(offlineBeforeSend = false)

    private fun checkUnsent(offlineBeforeSend: Boolean) = runBlocking<Unit> {
        val directory = Files.createTempDirectory("moerise-unsent-action").toFile()
        val db = testDatabase(directory.resolve("notes.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody(identity))
        server.start()
        val origin = server.url("/").toString().removeSuffix("/")
        val key = "$origin\u0000one\u0000users/owner"
        val note = Note("one", "memos/one", "original", "NORMAL", "original")
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()))
        try {
            core.session()
            if (!offlineBeforeSend) server.shutdown()
            repo.recordLocalNote(key, note)
            var checks = 0
            val actions = NoteStateActions({ repo }, { key },
                { core.takeIf { !offlineBeforeSend || ++checks <= 2 } }, scope,
                { _, _, _ -> error("Unexpected state change") },
                { code, callback -> if (callback == null) error(code) }, {})
            actions.change(note)
            withTimeout(10_000) {
                while (checks < 3 && offlineBeforeSend || repo.action(key, note.name)?.status != "prepared") delay(5)
            }
            assertEquals(1, server.requestCount)
            assertEquals(note, repo.localNote(key, note.name))
            assertEquals("ARCHIVED", repo.effectiveNote(key, note.name)?.state)
            assertTrue(repo.hasUnsettledActions(key))
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            if (offlineBeforeSend) server.shutdown()
            db.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun earlyUndoKeepsTheOriginalRankWhenItsRestoreReplyIsLost() = runBlocking<Unit> {
        val directory = Files.createTempDirectory("moerise-search-undo").toFile()
        val db = testDatabase(directory.resolve("notes.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val origin = "https://notes.example"
        val key = "$origin\u0000one\u0000users/owner"
        val note = Note("one", "memos/one", "meaning", "NORMAL", "original")
        val before = note.copy(name = "memos/before")
        val after = note.copy(name = "memos/after")
        val archived = note.copy(state = "ARCHIVED", sourceHash = "archived")
        val releaseArchive = CompletableDeferred<Unit>()
        val undo = CompletableDeferred<() -> Unit>()
        val archiveStarted = CompletableDeferred<Unit>()
        val restoreStarted = CompletableDeferred<Unit>()
        val releaseRestore = CompletableDeferred<Unit>()
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when {
                request.method == HttpMethod.Get -> respond(identity)
                "\"ARCHIVED\"" in request.body.toByteArray().decodeToString() -> {
                    archiveStarted.complete(Unit)
                    releaseArchive.await()
                    respond(CoreJson.encodeToString(archived))
                }
                else -> {
                    restoreStarted.complete(Unit)
                    releaseRestore.await()
                    throw IOException("Response lost")
                }
            }
        })
        try {
            repo.recordLocalNote(key, note)
            val query = SearchQuery(text = "concept", mode = "hybrid")
            val remaining = listOf(before, after)
            val actions = NoteStateActions({ repo }, { key }, { core }, scope, { _, _, _ -> },
                { _, callback -> if (callback != null) undo.complete(callback) }, {})
            actions.change(note, SearchHit(query, 1))
            withTimeout(10_000) { archiveStarted.await() }
            withTimeout(10_000) { undo.await().invoke() }
            withTimeout(10_000) { actions.state.first { it[note.name]?.action?.intent?.undo == true } }
            releaseArchive.complete(Unit)
            withTimeout(10_000) { restoreStarted.await() }
            val expected = listOf(before, archived.copy(state = "NORMAL"), after)
            assertEquals(expected, applyStateActions(remaining, actions.state.value, "NORMAL", query, "UTC"))
            releaseRestore.complete(Unit)
            val pending = withTimeout(10_000) { actions.state.first { it[note.name]?.unknown == true } }
            assertEquals(expected, applyStateActions(remaining, pending, "NORMAL", query, "UTC"))
            assertEquals(remaining, applyStateActions(remaining, pending, "NORMAL", query.copy(text = "different"), "UTC"))
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            directory.deleteRecursively()
        }
    }

    private fun earlyUndo(disconnectAfterReceipt: Boolean) = runBlocking<Unit> {
        val directory = Files.createTempDirectory("moerise-early-undo").toFile()
        val path = directory.resolve("notes.sqlite3").absolutePath
        var db = testDatabase(path)
        var repo = NoteRepository(db)
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val origin = "https://notes.example"
        val key = "$origin\u0000one\u0000users/owner"
        val note = Note("one", "memos/one", "draft", "NORMAL", "original", createTime = "2026-11-14T00:00:00Z")
        val archived = note.copy(state = "ARCHIVED", sourceHash = "archive-receipt")
        val restored = note.copy(sourceHash = "restore-receipt")
        val archiveStarted = CompletableDeferred<Unit>()
        val releaseArchive = CompletableDeferred<Unit>()
        val undo = CompletableDeferred<() -> Unit>()
        val archives = mutableListOf<Pair<String?, String>>()
        val restores = mutableListOf<Pair<String?, String>>()
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) {
                respond("""{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
            } else {
                val body = request.body.toByteArray().decodeToString()
                val attempt = request.headers["Idempotency-Key"] to body
                if (CoreJson.parseToJsonElement(body).jsonObject.getValue("state").jsonPrimitive.content == "ARCHIVED") {
                    archives += attempt
                    archiveStarted.complete(Unit)
                    releaseArchive.await()
                    respond(CoreJson.encodeToString(archived))
                } else {
                    restores += attempt
                    respond(CoreJson.encodeToString(restored))
                }
            }
        })
        try {
            repo.recordLocalNote(key, note)
            var online = true
            val actions = NoteStateActions({ repo }, { key }, { core.takeIf { online } }, scope,
                { _, _, result -> if (disconnectAfterReceipt && result?.state == "ARCHIVED") online = false },
                { _, action -> if (action != null) undo.complete(action) }, {})
            withContext(dispatcher) { actions.change(note) }
            withTimeout(10_000) { archiveStarted.await() }
            val archiveAttempt = assertNotNull(repo.action(key, note.name))
            assertEquals("ARCHIVED", actions.state.value.getValue(note.name).action.visibleState)
            withContext(dispatcher) { undo.await().invoke() }
            withTimeout(10_000) { actions.state.first { it[note.name]?.action?.visibleState == "NORMAL" } }
            assertTrue(repo.stateActions(key).single().intent?.undo == true)
            if (disconnectAfterReceipt) {
                releaseArchive.complete(Unit)
                withTimeout(10_000) { actions.state.first { it[note.name]?.action?.target == "NORMAL" } }
                val pending = assertNotNull(repo.action(key, note.name))
                assertEquals("prepared", pending.status)
                assertEquals(archived, repo.localNote(key, note.name))
                assertEquals("""{"source_hash":"archive-receipt","state":"NORMAL"}""", pending.body)
                assertNotEquals(archiveAttempt.idempotencyKey, pending.idempotencyKey)
                assertTrue(restores.isEmpty())
            }
            withContext(dispatcher) { actions.stop() }
            db.close(); db = testDatabase(path); repo = NoteRepository(db)
            releaseArchive.complete(Unit)
            val resumed = NoteStateActions({ repo }, { key }, { core }, scope, { _, _, _ -> }, { _, _ -> }, {})
            withContext(dispatcher) { resumed.recover(key) }
            withTimeout(10_000) { resumed.state.first { it.isEmpty() } }
            assertEquals(restored, repo.localNote(key, note.name))
            assertNull(repo.action(key, note.name))
            assertEquals(1, restores.size)
            assertEquals("""{"source_hash":"archive-receipt","state":"NORMAL"}""", restores.single().second)
            assertEquals(if (disconnectAfterReceipt) 1 else 2, archives.size)
            assertTrue(archives.all { it == (archiveAttempt.idempotencyKey to archiveAttempt.body) })
        } finally {
            releaseArchive.complete(Unit)
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close(); dispatcher.close(); db.close(); directory.deleteRecursively()
        }
    }
}
