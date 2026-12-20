package io.github.fermin214.moerise.data

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import io.github.fermin214.moerise.domain.Note
import io.github.fermin214.moerise.presentation.EditorController
import io.github.fermin214.moerise.presentation.NoteDeleteActions
import io.github.fermin214.moerise.presentation.NoteStateActions
import io.github.fermin214.moerise.presentation.NoteWriteQueue
import kotlinx.coroutines.sync.Mutex
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import java.io.IOException
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class QueueSyncTest {
    private val origin = "https://notes.example"
    private val account = "$origin\u0000one\u0000users/owner"
    private val identity = """{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2027-01-01T00:00:00Z","csrf_token":"token"}"""
    private fun note(content: String, name: String = "memos/one") =
        Note("one", name, content, "NORMAL", "hash-$content", "2026-11-15T00:00:00Z")

    @Test
    fun withdrawingAPreparedCreateLeavesNoRequestOrVisibleDraft() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-withdraw-create").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { error("Unexpected request: ${it.url}") })
        try {
            val draft = repo.submit(repo.restore(account).draft.copy(content = "撤回 #临时", revision = 1)).frozen
            val pending = requireNotNull(repo.effectiveNote(account, draft.noteName))
            val revision = repo.projection.value
            repo.queueDeletion(account, pending)
            assertTrue(repo.projection.value > revision)
            assertNull(repo.storedDraftOrNull(account, draft.id))
            assertTrue(repo.queuedNotes(account).isEmpty())
            assertTrue(repo.localNotesPage(account, "NORMAL", 20, 0).first.isEmpty())
            assertTrue(NoteWriteQueue({ repo }, Mutex(), { emptyList() }, { account }).drain(account, core).drained)
            assertTrue(db.dao().accountWrites(account).isEmpty())
        } finally {
            core.close(); db.close(); folder.deleteRecursively()
        }
    }

    @Test fun deletingAnInFlightCreateDoesNotRevealTheReceipt() = actOnInFlightWrite(delete = true, editing = false)
    @Test fun archivingAnInFlightCreateUsesTheReceiptHash() = actOnInFlightWrite(delete = false, editing = false)
    @Test fun archivingAnInFlightEditUsesTheReceiptHash() = actOnInFlightWrite(delete = false, editing = true)

    private fun actOnInFlightWrite(delete: Boolean, editing: Boolean) = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-queued-action").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val requests = mutableListOf<Pair<HttpMethod, String>>()
        val original = note("original #previous")
        val receipt = original.copy(content = "queued #local", sourceHash = "receipt-hash", tags = listOf("local"), revision = 2)
        val archived = receipt.copy(state = "ARCHIVED", sourceHash = "archived", revision = 3)
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) respond(identity)
            else {
                val method = request.method
                val body = request.body.toByteArray().decodeToString()
                requests += method to body
                when (requests.size) {
                    1 -> {
                        assertEquals(if (editing) HttpMethod.Patch else HttpMethod.Post, method)
                        entered.complete(Unit)
                        release.await()
                        respond(CoreJson.encodeToString(receipt))
                    }
                    2 -> {
                        assertEquals(if (delete) HttpMethod.Delete else HttpMethod.Patch, method)
                        assertTrue("\"source_hash\":\"receipt-hash\"" in body)
                        if (delete) respond("", HttpStatusCode.NoContent)
                        else {
                            assertTrue("\"state\":\"ARCHIVED\"" in body)
                            respond(CoreJson.encodeToString(archived))
                        }
                    }
                    else -> error("Unexpected request: ${request.url}")
                }
            }
        })
        try {
            if (editing) repo.recordLocalNote(account, original)
            val base = repo.restore(account, original.takeIf { editing }).draft
            val draft = repo.submit(base.copy(content = receipt.content, revision = 1)).frozen
            val queue = NoteWriteQueue({ repo }, Mutex(), { emptyList() }, { account })
            val sending = scope.async { queue.drain(account, core) }
            withTimeout(10_000) { entered.await() }
            val projected = requireNotNull(repo.effectiveNote(account, draft.noteName))
            if (delete) repo.queueDeletion(account, projected) else repo.changeQueuedState(account, projected, "ARCHIVED", "undo")
            assertTrue(repo.localNotesPage(account, "NORMAL", 20, 0).first.isEmpty())
            assertEquals(if (delete) null else "ARCHIVED", repo.effectiveNote(account, draft.noteName)?.state)
            if (delete && !editing) assertEquals(SyncNotesOutcome.NO_CHANGES, repo.syncNotes(account, core))
            release.complete(Unit)
            assertTrue(withTimeout(10_000) { sending.await() }.drained)
            assertTrue(repo.localNotesPage(account, "NORMAL", 20, 0).first.isEmpty())
            assertEquals(if (delete) null else "ARCHIVED", repo.effectiveNote(account, receipt.name)?.state)
            if (delete) NoteDeleteActions({ repo }, { account }, { error(it) }, { _, _ -> }).reconcile(account, core)
            else NoteStateActions({ repo }, { account }, { core }, scope, onNotice = { code, _ -> error(code) }, onRefresh = {}).reconcile(account)
            assertEquals(if (delete) null else archived, repo.localNote(account, receipt.name))
            assertTrue(db.dao().accountWrites(account).isEmpty())
            assertEquals(2, requests.size)
        } finally {
            release.complete(Unit)
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close(); db.close(); folder.deleteRecursively()
        }
    }

    @Test fun deletingAnEditRejectedByCoreRestoresTheRemoteNote() = actOnConflictingEdit(delete = true, rejected = true)
    @Test fun deletingAnEditWithAMismatchedReceiptRestoresTheRemoteNote() = actOnConflictingEdit(delete = true, rejected = false)
    @Test fun anEditConflictClearsItsArchiveIntentAcrossReopen() = actOnConflictingEdit(delete = false, rejected = true)

    private fun actOnConflictingEdit(delete: Boolean, rejected: Boolean) = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-edit-action-conflict").toFile()
        val path = folder.resolve("data.sqlite3").absolutePath
        var db = testDatabase(path)
        var repo = NoteRepository(db)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val original = note("original").copy(revision = 1)
        val remote = note("another client's edit").copy(revision = 2)
        val notices = mutableListOf<String>()
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath.substringAfter("/api/app/v1") to request.method) {
                "/session" to HttpMethod.Get -> respond(identity)
                "/notes/one" to HttpMethod.Patch -> {
                    entered.complete(Unit)
                    release.await()
                    if (rejected) respond("""{"error":{"code":"SOURCE_CHANGED","retryable":true}}""", HttpStatusCode.Conflict)
                    else respond(CoreJson.encodeToString(remote))
                }
                "/notes/one" to HttpMethod.Get -> respond(CoreJson.encodeToString(remote))
                else -> error("Unexpected request: ${request.method} ${request.url}")
            }
        })
        try {
            repo.recordLocalNote(account, original)
            val draft = repo.submit(repo.restore(account, original).draft.copy(content = "edited on this device", revision = 1)).frozen
            val queue = NoteWriteQueue({ repo }, Mutex(), { emptyList() }, { account }, onNotice = { notices += it })
            coroutineScope {
                val sending = async { queue.drain(account, core) }
                try {
                    withTimeout(10_000) { entered.await() }
                    val projected = requireNotNull(repo.effectiveNote(account, original.name))
                    if (delete) repo.queueDeletion(account, projected)
                    else repo.changeQueuedState(account, projected, "ARCHIVED", "archive")
                    assertEquals(if (delete) null else "ARCHIVED", repo.effectiveNote(account, original.name)?.state)
                } finally { release.complete(Unit) }
                val result = withTimeout(10_000) { sending.await() }
                assertEquals(!delete, result.hadNewConflict)
            }
            assertEquals(remote, repo.localNote(account, original.name))
            assertEquals(listOf(original.name), repo.localNotesPage(account, "NORMAL", 20, 0).first.map { it.name })
            assertNull(repo.action(account, original.name))
            if (delete) {
                assertNull(repo.storedDraftOrNull(account, draft.id))
                assertEquals(remote, repo.effectiveNote(account, original.name))
                assertEquals(listOf("NOTE_DELETE_CONFLICT"), notices)
                NoteDeleteActions({ repo }, { account }, { error(it) }, { _, _ -> }).reconcile(account, core)
            } else {
                db.close()
                db = testDatabase(path)
                repo = NoteRepository(db)
                assertEquals("NORMAL", repo.effectiveNote(account, original.name)?.state)
                assertTrue(repo.localNotesPage(account, "ARCHIVED", 20, 0).first.isEmpty())
                assertNotNull(repo.storedDraft(account, draft.id).draft.conflictJson)
            }
        } finally {
            core.close(); db.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun deletingThroughTheCreateAliasWithdrawsTheUnsentContinuationAndDeletesTheReceipt() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-create-then-delete").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val receipt = note("first save").copy(revision = 1)
        val requests = mutableListOf<HttpMethod>()
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) respond(identity) else {
                requests += request.method
                when (request.method) {
                    HttpMethod.Post -> respond(CoreJson.encodeToString(receipt))
                    HttpMethod.Delete -> {
                        assertEquals("/api/app/v1/notes/one", request.url.encodedPath)
                        assertEquals("""{"source_hash":"${receipt.sourceHash}"}""", request.body.toByteArray().decodeToString())
                        respond("", HttpStatusCode.NoContent)
                    }
                    else -> error("Unexpected request: ${request.method} ${request.url}")
                }
            }
        })
        try {
            val draft = repo.submit(repo.restore(account).draft.copy(content = receipt.content, revision = 1)).frozen
            val originalCard = requireNotNull(repo.effectiveNote(account, draft.noteName))
            repo.submit(draft.copy(content = "second save", revision = 2))
            val queue = NoteWriteQueue({ repo }, Mutex(), { emptyList() }, { account }, onCommitted = { _, next, write, remote ->
                assertEquals("POST", write.method)
                assertEquals(receipt, remote)
                assertEquals(receipt.name, next?.targetName)
                assertNotNull(next?.queuedRevisionJson)
                assertNull(repo.storedDraft(account, draft.id).pending)
                repo.queueDeletion(account, originalCard)
                assertNull(repo.effectiveNote(account, receipt.name))
            })
            assertTrue(queue.drain(account, core).drained)
            assertNull(repo.storedDraftOrNull(account, draft.id))
            NoteDeleteActions({ repo }, { account }, { error(it) }, { _, _ -> }).reconcile(account, core)
            assertEquals(listOf(HttpMethod.Post, HttpMethod.Delete), requests)
            assertNull(repo.localNote(account, receipt.name))
        } finally {
            core.close(); db.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun offlineSavesSurviveDatabaseReopenAndDrainWithoutUploadingUnfinishedInput() = runBlocking {
        val folder = Files.createTempDirectory("moerise-queue-").toFile()
        val path = folder.resolve("data.sqlite3").absolutePath
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var db = testDatabase(path)
        var repo = NoteRepository(db)
        val requests = mutableListOf<String>()
        val engine = MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) respond(identity)
            else {
                val content = CoreJson.parseToJsonElement(request.body.toByteArray().decodeToString())
                    .jsonObject.getValue("content").jsonPrimitive.content
                requests += content
                respond(CoreJson.encodeToString(note(content, "memos/n${requests.size}")))
            }
        }
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), engine)
        try {
            val first = EditorController({ repo }, { null }, scope)
            first.open(account)
            first.change("离线一")
            assertTrue(first.enqueue())
            first.change("离线二")
            assertTrue(first.enqueue())
            first.change("还没写完")
            first.flush()
            assertEquals(2, repo.queuedWrites(account).size)
            assertTrue(requests.isEmpty())
            db.close()
            db = testDatabase(path)
            repo = NoteRepository(db)
            val restored = DraftQueueFixture({ repo }, core, scope)
            val reopened = restored.composer
            reopened.open(account)
            assertEquals("还没写完", reopened.state.value.draft?.content)
            assertTrue(restored.queue.drain(account, core).drained)
            assertEquals(listOf("离线一", "离线二"), requests)
            assertEquals("还没写完", reopened.state.value.draft?.content)
            assertTrue(repo.queuedNotes(account).isEmpty())
            assertEquals(2, repo.localNotesPage(account, "NORMAL", 20, 0).first.size)
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun twoOfflineTaskTogglesSyncFromTheSameDraft() = runBlocking {
        val folder = Files.createTempDirectory("moerise-queue-tasks-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val original = "#阅读\n\n- [ ] 第一项\n- [ ] 第二项"
        val requests = mutableListOf<Pair<HttpMethod, String>>()
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) respond(identity)
            else {
                val content = CoreJson.parseToJsonElement(request.body.toByteArray().decodeToString())
                    .jsonObject.getValue("content").jsonPrimitive.content
                requests += request.method to content
                respond(CoreJson.encodeToString(note(content)))
            }
        })
        try {
            val fixture = DraftQueueFixture({ repo }, core, scope)
            fixture.composer.open(account)
            fixture.composer.change(original)
            assertTrue(fixture.composer.enqueue())
            val id = repo.queuedDrafts(account).single().id
            for (marker in listOf("[ ] 第一项", "[ ] 第二项")) {
                val draft = repo.storedDraft(account, id).draft
                assertEquals(id, repo.submitTaskToggle(draft, original.indexOf(marker) + 1)?.frozen?.id)
            }
            val updated = original.replace("[ ]", "[x]")
            assertEquals(updated, repo.queuedDrafts(account).single().content)
            assertTrue(requests.isEmpty())
            assertTrue(fixture.queue.drain(account, core).drained)
            assertEquals(listOf(HttpMethod.Post to original, HttpMethod.Patch to updated), requests)
            assertEquals(updated, repo.localNote(account, "memos/one")?.content)
            assertTrue(repo.queuedDrafts(account).isEmpty())
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun lostResponseReplaysSameKeyAndBodyAndKeepsQueueBoundToItsAccount() = runBlocking {
        val folder = Files.createTempDirectory("moerise-queue-replay-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val requests = mutableListOf<Pair<String?, String>>()
        val engine = MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) respond(identity)
            else {
                requests += request.headers["Idempotency-Key"] to request.body.toByteArray().decodeToString()
                if (requests.size == 1) throw IOException("response lost")
                respond(CoreJson.encodeToString(note("保留原文")))
            }
        }
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), engine)
        try {
            val fixture = DraftQueueFixture({ repo }, core, scope)
            val editor = fixture.composer
            editor.open(account)
            editor.change("保留原文")
            assertTrue(editor.enqueue())
            assertFailsWith<IOException> { fixture.queue.drain(account, core) }
            val original = repo.queuedWrites(account).single()
            assertEquals("unknown", original.status)
            editor.open("$origin\u0000one\u0000users/other")
            assertFalse(fixture.queue.drain(account, core).drained)
            assertEquals(1, requests.size)
            editor.open(account)
            assertTrue(fixture.queue.drain(account, core).drained)
            assertEquals(requests[0], requests[1])
            assertTrue(repo.queuedNotes(account).isEmpty())
            // 迟到的取消记账不能重新插入已经完成的队列项。
            repo.status(original, "unknown")
            assertTrue(repo.queuedWrites(account).isEmpty())
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun replayWithChangedRemoteContentKeepsOriginalAsConflict() = runBlocking {
        val folder = Files.createTempDirectory("moerise-queue-conflict-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) respond(identity)
            else respond(CoreJson.encodeToString(note("外部修改")))
        })
        try {
            val fixture = DraftQueueFixture({ repo }, core, scope)
            val editor = fixture.composer
            editor.open(account)
            editor.change("保留原文")
            assertTrue(editor.enqueue())
            val original = repo.queuedWrites(account).single()
            val firstDrain = fixture.queue.drain(account, core)
            assertTrue(firstDrain.drained)
            assertEquals(0, firstDrain.committedCount)
            assertTrue(firstDrain.hadNewConflict)
            val secondDrain = fixture.queue.drain(account, core)
            assertTrue(secondDrain.drained)
            assertEquals(0, secondDrain.committedCount)
            assertFalse(secondDrain.hadNewConflict)
            val conflict = repo.queuedNotes(account).single()
            assertEquals("保留原文", conflict.content)
            assertNotNull(conflict.conflictJson)
            repo.status(original, "unknown")
            assertTrue(repo.queuedWrites(account).isEmpty())
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun editingQueuedNoteDoesNotSubmitUnfinishedChangesOrLoseThemAfterConfirmation() = runBlocking {
        val folder = Files.createTempDirectory("moerise-queue-edit-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val enteredRequest = CompletableDeferred<Unit>()
        val response = CompletableDeferred<Unit>()
        val requests = mutableListOf<String>()
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) respond(identity)
            else {
                val content = CoreJson.parseToJsonElement(request.body.toByteArray().decodeToString())
                    .jsonObject.getValue("content").jsonPrimitive.content
                requests += content
                enteredRequest.complete(Unit)
                response.await()
                respond(CoreJson.encodeToString(note(content)))
            }
        })
        try {
            val fixture = DraftQueueFixture({ repo }, core, scope)
            val editor = fixture.composer
            editor.open(account)
            editor.change("点击保存的正文")
            assertTrue(editor.enqueue())
            val queued = repo.queuedNotes(account).single()
            assertTrue(queued.createdAt > 0)
            editor.openStored(account, queued.id)
            val sending = async { fixture.queue.drain(account, core) }
            enteredRequest.await()
            editor.change("仍在编辑，未点击保存")
            editor.flush()
            // Opening a note must not mark an active sender as recovered/unknown.
            assertEquals("sending", repo.storedDraft(account, queued.id).pending?.status)
            response.complete(Unit)
            assertTrue(sending.await().drained)
            assertEquals(listOf("点击保存的正文"), requests)
            assertEquals("仍在编辑，未点击保存", editor.state.value.draft?.content)
            assertTrue(repo.queuedWrites(account).isEmpty())
            val preserved = repo.queuedNotes(account).single()
            assertEquals("仍在编辑，未点击保存", preserved.content)
            assertEquals("memos/one", preserved.targetName)
            assertNull(preserved.queuedRevisionJson)
            assertTrue(fixture.queue.drain(account, core).drained)
            assertEquals(1, requests.size)
        } finally {
            response.complete(Unit)
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun oversizedContinuationReturnsToEditingAndDoesNotBlockTheNextNote() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-queue-oversized-revision-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val posted = mutableListOf<String>()
        val first = note("第一次保存")
        val next = note("后续笔记", "memos/next")
        val oversized = "长".repeat(16 * 1024 * 1024 / 3)
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath to request.method) {
                "/api/app/v1/session" to HttpMethod.Get -> respond(identity)
                "/api/app/v1/notes" to HttpMethod.Post -> {
                    val content = CoreJson.parseToJsonElement(request.body.toByteArray().decodeToString())
                        .jsonObject.getValue("content").jsonPrimitive.content
                    posted += content
                    if (content == first.content) {
                        entered.complete(Unit)
                        release.await()
                        respond(CoreJson.encodeToString(first))
                    } else {
                        assertTrue(content == next.content)
                        respond(CoreJson.encodeToString(next))
                    }
                }
                else -> error("Unexpected request: ${request.method} ${request.url}")
            }
        })
        try {
            val fixture = DraftQueueFixture({ repo }, core, scope)
            val composer = fixture.composer
            composer.open(account)
            assertTrue(composer.change(first.content))
            assertTrue(composer.enqueue())
            val id = repo.queuedNotes(account).single().id
            val sending = scope.async { fixture.queue.drain(account, core) }
            withTimeout(10_000) { entered.await() }

            val editor = fixture.newEditor()
            fixture.otherEditors.value = listOf(editor)
            editor.openStored(account, id)
            assertEquals("sending", editor.state.value.pending?.status)
            assertTrue(editor.change(oversized))
            assertTrue(editor.enqueue(returnHome = false))
            editor.openStored(account, id)
            assertNotNull(repo.storedDraft(account, id).draft.queuedRevisionJson)
            assertTrue(composer.change(next.content))
            assertTrue(composer.enqueue())
            release.complete(Unit)

            val result = withTimeout(30_000) { sending.await() }
            assertTrue(result.drained)
            assertEquals(2, result.committedCount)
            assertFalse(result.hadNewConflict)
            assertEquals(listOf(first.content, next.content), posted)
            assertEquals(first, repo.localNote(account, first.name))
            assertEquals(next, repo.localNote(account, next.name))
            val restored = repo.storedDraft(account, id)
            assertNull(restored.pending)
            assertEquals("saved:$id", restored.draft.slot)
            assertEquals(first.name, restored.draft.targetName)
            assertEquals(first.sourceHash, restored.draft.sourceHash)
            assertTrue(oversized == restored.draft.content)
            assertNull(restored.draft.queuedRevisionJson)
            assertNull(restored.draft.conflictJson)
            assertEquals("NOTE_REQUEST_TOO_LARGE", editor.state.value.error)
            assertNull(editor.state.value.pending)
            assertNull(editor.state.value.draft?.queuedRevisionJson)
            assertFalse(repo.automaticWritesPending(account))
            assertEquals(0, fixture.queue.drain(account, core).committedCount)
        } finally {
            release.complete(Unit)
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close(); db.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun savingAgainQueuesExactlyThatRevisionAndPreservesLaterUnfinishedInput() = runBlocking {
        val folder = Files.createTempDirectory("moerise-queue-revision-").toFile()
        val path = folder.resolve("data.sqlite3").absolutePath
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var db = testDatabase(path)
        var repo = NoteRepository(db)
        val requests = mutableListOf<Pair<HttpMethod, String>>()
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) respond(identity)
            else {
                val body = CoreJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                val content = body.getValue("content").jsonPrimitive.content
                requests += request.method to content
                if (request.method == HttpMethod.Patch)
                    assertEquals("hash-第一次保存", body.getValue("source_hash").jsonPrimitive.content)
                respond(CoreJson.encodeToString(note(content)))
            }
        })
        try {
            val fixture = DraftQueueFixture({ repo }, core, scope)
            val editor = fixture.composer
            editor.open(account)
            editor.change("第一次保存")
            assertTrue(editor.enqueue())
            val id = repo.queuedNotes(account).single().id
            editor.openStored(account, id)
            editor.change("第二次保存")
            assertTrue(editor.enqueue())
            editor.openStored(account, id)
            editor.change("第三次输入没有保存")
            editor.flush()
            scope.coroutineContext[Job]!!.children.toList().forEach { it.cancelAndJoin() }
            db.close()
            db = testDatabase(path)
            repo = NoteRepository(db)
            val restored = DraftQueueFixture({ repo }, core, scope)
            val reopened = restored.composer
            reopened.open(account)
            assertEquals(2, restored.queue.drain(account, core).committedCount)
            assertEquals(listOf(HttpMethod.Post to "第一次保存", HttpMethod.Patch to "第二次保存"), requests)
            assertTrue(repo.queuedWrites(account).isEmpty())
            assertEquals("第三次输入没有保存", repo.queuedNotes(account).single().content)
            assertNull(repo.queuedNotes(account).single().queuedRevisionJson)
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun openingAnotherEditorDuringSyncKeepsItsInputAndDoesNotReplayTheCreate() = runBlocking {
        val folder = Files.createTempDirectory("moerise-queue-registry-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val entered = CompletableDeferred<Unit>()
        val response = CompletableDeferred<Unit>()
        val requests = mutableListOf<String>()
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) respond(identity)
            else {
                val content = CoreJson.parseToJsonElement(request.body.toByteArray().decodeToString())
                    .jsonObject.getValue("content").jsonPrimitive.content
                requests += content
                entered.complete(Unit)
                response.await()
                respond(CoreJson.encodeToString(note(content)))
            }
        })
        try {
            val fixture = DraftQueueFixture({ repo }, core, scope)
            val composer = fixture.composer
            composer.open(account)
            composer.change("已点击保存")
            assertTrue(composer.enqueue())
            composer.change("顶部新建仍在写")
            val id = repo.queuedNotes(account).single().id
            val sending = async { fixture.queue.drain(account, core) }
            entered.await()
            val editing = fixture.newEditor()
            editing.openStored(account, id)
            fixture.otherEditors.value = listOf(editing)
            editing.change("卡片内未点击保存的续写")
            response.complete(Unit)
            assertTrue(sending.await().drained)
            assertEquals("卡片内未点击保存的续写", editing.state.value.draft?.content)
            assertEquals("memos/one", editing.state.value.draft?.targetName)
            assertEquals("顶部新建仍在写", composer.state.value.draft?.content)
            assertTrue(editing.close())
            assertTrue(fixture.queue.drain(account, core).drained)
            assertEquals(listOf("已点击保存"), requests)
            assertFalse(repo.automaticWritesPending(account))
            assertEquals("卡片内未点击保存的续写", repo.queuedNotes(account).single().content)
        } finally {
            response.complete(Unit)
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }
}
