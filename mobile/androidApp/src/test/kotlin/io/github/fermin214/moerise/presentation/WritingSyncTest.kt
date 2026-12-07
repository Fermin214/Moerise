package io.github.fermin214.moerise.presentation

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import androidx.compose.material3.SnackbarHostState
import io.github.fermin214.moerise.NetworkAvailability
import io.github.fermin214.moerise.data.AttachmentEdits
import io.github.fermin214.moerise.data.ACTIVE_NOTE_EDITOR
import io.github.fermin214.moerise.data.CORE_REQUEST_TIMEOUT_MILLIS
import io.github.fermin214.moerise.data.ConnectionProfile
import io.github.fermin214.moerise.data.CoreClient
import io.github.fermin214.moerise.data.CoreJson
import io.github.fermin214.moerise.data.DraftEntity
import io.github.fermin214.moerise.data.MemorySecrets
import io.github.fermin214.moerise.data.NoteRepository
import io.github.fermin214.moerise.data.SessionCookies
import io.github.fermin214.moerise.data.SyncNotesOutcome
import io.github.fermin214.moerise.data.SyncStateEntity
import io.github.fermin214.moerise.data.attachmentEdits
import io.github.fermin214.moerise.data.testDatabase
import io.github.fermin214.moerise.domain.Note
import io.github.fermin214.moerise.domain.NotePage
import io.github.fermin214.moerise.domain.SyncNotesResponse
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class WritingSyncTest {
    private val origin = "http://127.0.0.1:1"
    private val account = "$origin\u0000instance\u0000users/owner"
    private val identity = """{"instance_id":"instance","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}"""

    private suspend fun selectedSecrets(serverOrigin: String = origin) = MemorySecrets().apply {
        val key = "$serverOrigin\u0000instance\u0000users/owner"
        write("selected-profile", CoreJson.encodeToString(ConnectionProfile(serverOrigin, key, "instance", "users/owner", "Owner", "UTC")))
    }

    @Test
    fun dismissFreezesInputWhileClearingTheActiveMarkerAndRetainsTheDraftOnFailure() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-editor-dismiss").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val editor = EditorController({ repo }, { null }, scope)
        try {
            editor.open(account)
            val id = assertNotNull(editor.state.value.draft).id
            val marker = """{"kind":"new","draft_id":"$id"}"""
            repo.putFeature(account, ACTIVE_NOTE_EDITOR, marker)
            assertTrue(editor.change("accepted before close"))
            assertFalse(editor.dismiss({ error("marker unavailable") }, { error("closed before clearing") }))
            assertFalse(editor.state.value.busy)
            assertEquals(marker, repo.feature(account, ACTIVE_NOTE_EDITOR))
            assertTrue(editor.change("latest accepted text"))
            val clearing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val dismiss = async {
                editor.dismiss({ draft ->
                    clearing.complete(Unit)
                    release.await()
                    repo.clearActiveEditor(draft.accountKey, draft.id)
                }, { assertTrue(editor.state.value.busy) })
            }
            withTimeout(10_000) { clearing.await() }
            assertTrue(editor.state.value.busy)
            assertFalse(editor.change("late IME input"))
            assertFalse(editor.importing(id, true))
            assertEquals("latest accepted text", db.dao().draft(id)?.content)
            release.complete(Unit)
            assertTrue(withTimeout(10_000) { dismiss.await() })
            assertEquals("latest accepted text", editor.state.value.draft?.content)
            assertEquals("latest accepted text", db.dao().draft(id)?.content)
            assertEquals("{}", repo.feature(account, ACTIVE_NOTE_EDITOR))
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
            folder.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun archiveNoticesKeepTheirWindowWhenAnotherArchiveAndCopyArrive() = runTest {
        val host = SnackbarHostState()
        val messages = MobileNotices()
        val undone = mutableListOf<String>()
        backgroundScope.launch {
            messages.collect(account) { host.showMobileNotice(it.code, "Undo", it.undo) }
        }
        messages.offer(MobileNotice(account, "Archived first", ArchiveUndo { undone += "first" }))
        runCurrent()
        advanceTimeBy(1000)
        val second = ArchiveUndo { undone += "second" }
        messages.offer(MobileNotice(account, "Archived second", second))
        messages.offer(MobileNotice(account, "Copied"))
        runCurrent()
        advanceTimeBy(1999)
        runCurrent()
        assertEquals("Archived first", host.currentSnackbarData?.visuals?.message)
        advanceTimeBy(1)
        runCurrent()
        assertEquals("Archived second", host.currentSnackbarData?.visuals?.message)
        advanceTimeBy(2999)
        runCurrent()
        assertEquals("Archived second", host.currentSnackbarData?.visuals?.message)
        host.currentSnackbarData?.performAction()
        runCurrent()
        assertEquals(listOf("second"), undone)
        assertEquals("Copied", host.currentSnackbarData?.visuals?.message)

        val rejected = ArchiveUndo { error("Rejected undo was invoked") }
        messages.offer(MobileNotice(account, "Rejected archive", rejected))
        messages.offer(MobileNotice(account, "Operation failed"))
        runCurrent()
        assertEquals("Rejected archive", host.currentSnackbarData?.visuals?.message)
        rejected.reject()
        runCurrent()
        assertEquals("Operation failed", host.currentSnackbarData?.visuals?.message)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun archiveUndoPreemptsTheVisibleCopyAndQueuedOrdinaryNotices() = runTest {
        val host = SnackbarHostState()
        val messages = MobileNotices()
        backgroundScope.launch {
            messages.collect(account) { host.showMobileNotice(it.code, "Undo", it.undo) }
        }
        messages.offer(MobileNotice(account, "Copied"))
        runCurrent()
        assertEquals("Copied", host.currentSnackbarData?.visuals?.message)
        advanceTimeBy(100)
        messages.offer(MobileNotice(account, "Saved"))
        messages.offer(MobileNotice(account, "Archived", ArchiveUndo { }))
        runCurrent()
        assertEquals("Archived", host.currentSnackbarData?.visuals?.message)
        assertEquals("Undo", host.currentSnackbarData?.visuals?.actionLabel)
        advanceTimeBy(2999)
        runCurrent()
        assertEquals("Archived", host.currentSnackbarData?.visuals?.message)
        advanceTimeBy(1)
        runCurrent()
        assertEquals("Saved", host.currentSnackbarData?.visuals?.message)
    }

    @Test
    fun availableAndValidatedNetworksWakeSyncWhileOnlyCurrentNetworkCanReportLoss() {
        val edges = mutableListOf<Boolean>()
        val network = NetworkAvailability<String> { edges += it }
        network.available("wifi")
        network.validation("wifi", false)
        network.available("wifi")
        network.validation("wifi", true)
        network.available("mobile")
        network.lost("wifi")
        network.validation("mobile", true)
        network.validation("mobile", false)
        network.lost("mobile")
        network.validation("mobile", true)
        network.available("wifi")
        assertEquals(listOf(true, true, true, true, false, true), edges)
    }

    @Test
    fun syncTelemetryOmitsEmptyHeartbeatsAndKeepsMaterialResults() {
        val fallback = SyncTrigger.PERIODIC_FALLBACK
        val empty = DrainResult(drained = true, committedCount = 0, hadNewConflict = false)
        assertNull(syncTelemetryResult(fallback, empty, SyncNotesOutcome.NO_CHANGES, true))
        assertEquals("success", syncTelemetryResult(SyncTrigger.MANUAL, empty, SyncNotesOutcome.NO_CHANGES, true))
        assertEquals("success", syncTelemetryResult(fallback, empty, SyncNotesOutcome.UPDATED, true))
        assertEquals("success", syncTelemetryResult(fallback, empty.copy(committedCount = 1), SyncNotesOutcome.NO_CHANGES, true))
        assertEquals("conflict", syncTelemetryResult(fallback, empty.copy(hadNewConflict = true), SyncNotesOutcome.NO_CHANGES, true))
        assertEquals("unknown", syncTelemetryResult(fallback, empty.copy(drained = false), null, false))
    }

    @Test
    fun filteredTimeLineReplacesOnlyMatchingNotesAndKeepsTheirKeysAndOrder() {
        val first = Note("instance", "memos/first", "old", "NORMAL", "hash")
        val second = first.copy(name = "memos/second")
        val pending = DraftEntity("edit", account, "new", 1, targetName = second.name)
        val unrelated = pending.copy(id = "create", targetName = null)
        val entries = filteredTimelineEntries(listOf(first, second), listOf(unrelated, pending), mapOf(second.name to "stable"))
        assertEquals(listOf(TimelineEntry.Remote(first), TimelineEntry.Local(pending, "stable", second)), entries)
        val oldQueue = SyncUiState(notes = listOf(unrelated, pending))
        val visible = oldQueue.notesFor("$origin\u0000instance\u0000users/other")
        assertEquals(listOf(TimelineEntry.Remote(second)), filteredTimelineEntries(listOf(second), visible, emptyMap()))
        assertEquals(listOf(TimelineEntry.Remote(second)), timelineEntries(listOf(second), visible, emptyMap()))
    }

    @Test
    fun committedDraftIsNotRetriedIfTheUiReceiptThrows() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-writing-receipt-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val lock = Mutex()
        val editor = EditorController({ repo }, { null }, scope, lock)
        val posts = AtomicInteger()
        val client = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) respond(identity)
            else {
                assertEquals(HttpMethod.Post, request.method)
                posts.incrementAndGet()
                respond(CoreJson.encodeToString(Note("instance", "memos/one", "exact", "NORMAL", "hash")))
            }
        })
        try {
            editor.open(account)
            editor.change("exact")
            val id = assertNotNull(editor.state.value.draft).id
            var receiptBeforeClear = false
            assertTrue(editor.enqueue { frozen ->
                receiptBeforeClear = frozen.id == id && editor.state.value.draft?.id == id && frozen.content == "exact"
                error("receipt unavailable")
            })
            assertTrue(receiptBeforeClear)
            assertNotEquals(id, editor.state.value.draft?.id)
            assertFalse(editor.enqueue())
            val queue = NoteWriteQueue({ repo }, lock, { listOf(editor) }, { account })
            assertEquals(1, queue.drain(account, client).committedCount)
            assertEquals(0, queue.drain(account, client).committedCount)
            assertEquals(1, posts.get())
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            client.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun composerCommitAndLifecycleFailuresPreserveBothDraftSlots() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-writing-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val session = SessionController(selectedSecrets(), true, scope)
        val mobile = MobileController(session, { repo }, scope, initialForeground = false)
        val note = Note("instance", "memos/one", "Old body", "NORMAL", "hash")
        suspend fun sql(statement: String): Unit = db.useWriterConnection { writer ->
            writer.immediateTransaction { writer.usePrepared(statement) { it.step() }; Unit }
        }
        suspend fun save(): SaveOutcome {
            val result = CompletableDeferred<SaveOutcome>()
            mobile.saveComposer { result.complete(it) }
            return withTimeout(10_000) { result.await() }
        }
        try {
            withTimeout(10_000) { mobile.editor.state.first { it.draft != null } }
            mobile.editor.change("Top draft")
            val id = assertNotNull(mobile.editor.state.value.draft).id
            mobile.editNote(note)
            val editors = withTimeout(10_000) { mobile.noteEditors.first { it.containsKey(note.name) } }
            val inline = editors.getValue(note.name)
            inline.change("Inline revision")

            sql("CREATE TRIGGER fail_queue BEFORE INSERT ON pending_writes BEGIN SELECT RAISE(FAIL, 'offline disk'); END")
            assertEquals(SaveOutcome.NOT_COMMITTED, save())
            assertTrue(repo.queuedWrites(account).isEmpty())
            assertEquals(id, mobile.editor.state.value.draft?.id)
            assertEquals("Top draft", mobile.editor.state.value.draft?.content)
            sql("DROP TRIGGER fail_queue")

            sql("CREATE TRIGGER fail_lifecycle BEFORE UPDATE ON drafts BEGIN SELECT RAISE(FAIL, 'offline disk'); END")
            mobile.editor.change("Temporary change")
            assertFalse(mobile.editor.flushForLifecycle())
            assertEquals("LOCAL_WRITE_FAILED", mobile.editor.state.value.error)
            sql("DROP TRIGGER fail_lifecycle")
            mobile.editor.change("Top draft")
            assertTrue(mobile.editor.flushForLifecycle())

            assertEquals(SaveOutcome.COMMITTED, save())
            assertEquals("Top draft", mobile.sync.state.value.notes.single().content)
            assertEquals(id, repo.queuedWrites(account).single().draftId)
            assertNotEquals(id, mobile.editor.state.value.draft?.id)
            assertEquals("", mobile.editor.state.value.draft?.content)
            assertEquals("Inline revision", inline.state.value.draft?.content)
            assertEquals(AttachmentEdits(), inline.state.value.draft?.attachmentEdits())
            assertEquals(SaveOutcome.NOT_COMMITTED, save())
            assertEquals(1, repo.queuedWrites(account).size)
        } finally {
            session.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun legacyPreparedHomeDraftKeepsItsComposerAndRebasesNewInputOntoOneCreatedNote() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-legacy-home-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val server = MockWebServer()
        val postStarted = CompletableDeferred<Unit>()
        val allowPost = CountDownLatch(1)
        val posts = AtomicInteger()
        val patches = AtomicInteger()
        val original = Note("instance", "memos/one", "Original", "NORMAL", "hash")
        val updated = original.copy(content = "Still writing", sourceHash = "edited")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/api/app/v1/session" -> MockResponse().setBody(identity)
                request.path == "/api/app/v1/notes" && request.method == "POST" -> {
                    posts.incrementAndGet()
                    postStarted.complete(Unit)
                    check(allowPost.await(10, TimeUnit.SECONDS))
                    MockResponse().setBody(CoreJson.encodeToString(original))
                }
                request.path == "/api/app/v1/notes/one" && request.method == "PATCH" -> {
                    patches.incrementAndGet()
                    MockResponse().setBody(CoreJson.encodeToString(updated))
                }
                request.requestUrl?.encodedPath == "/api/app/v1/sync/notes" -> MockResponse().setBody(CoreJson.encodeToString(
                    SyncNotesResponse("delta", nextCursor = "cursor", syncGeneration = "generation")))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val serverOrigin = server.url("/").toString().removeSuffix("/")
        val key = "$serverOrigin\u0000instance\u0000users/owner"
        db.dao().putSyncState(SyncStateEntity(key, "cursor", "generation", true, 1))
        val draft = repo.restore(key).draft.copy(content = original.content, revision = 1)
        repo.persist(draft)
        repo.prepare(draft)
        repo.putFeature(key, ACTIVE_NOTE_EDITOR, """{"key":"${draft.id}","draft_id":"${draft.id}"}""")
        val session = SessionController(selectedSecrets(serverOrigin), true, scope)
        val mobile = MobileController(session, { repo }, scope, initialForeground = false)
        try {
            val composer = withTimeout(10_000) { mobile.awaitAttachmentTarget(key, draft.id) }
            assertEquals(mobile.editor, composer)
            val opened = CompletableDeferred<EditorController?>()
            mobile.openDraft(draft.id, onComposer = { opened.complete(mobile.editor) }) {
                opened.complete(mobile.getNoteEditor(draft.id))
            }
            assertEquals(composer, withTimeout(10_000) { opened.await() })
            assertTrue(mobile.noteEditors.value.isEmpty())
            assertTrue(mobile.editor.flushForLifecycle())
            assertEquals("""{"kind":"new","draft_id":"${draft.id}"}""", repo.feature(key, ACTIVE_NOTE_EDITOR))
            val delivery = scope.async { mobile.sync.synchronizeOnce() }
            withTimeout(10_000) { postStarted.await() }
            mobile.editor.change(updated.content)
            assertTrue(mobile.editor.flushForLifecycle())
            allowPost.countDown()
            assertTrue(withTimeout(10_000) { delivery.await() })
            assertEquals(updated.content, mobile.editor.state.value.draft?.content)
            assertEquals(original.name, mobile.editor.state.value.draft?.targetName)
            assertNull(mobile.getNoteEditor(draft.id))

            val saved = CompletableDeferred<SaveOutcome>()
            mobile.saveComposer { saved.complete(it) }
            assertEquals(SaveOutcome.COMMITTED, withTimeout(10_000) { saved.await() })
            assertTrue(mobile.sync.synchronizeOnce())
            assertEquals(updated, repo.localNote(key, original.name))
            assertEquals(1, posts.get())
            assertEquals(1, patches.get())
        } finally {
            allowPost.countDown()
            session.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
            server.shutdown()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun savingInlineRefreshesTheLocalFilterAndRemovesAnUnmatchedNoteOnConfirmation() =
        checkInlineSearchHandoff(background = false)

    @Test
    fun backgroundConfirmationRefreshesTheOriginalFilterAndRestoresPaginationOnResume() =
        checkInlineSearchHandoff(background = true)

    @Test
    fun confirmingAnEditOnTheSecondSearchPageKeepsTheLoadedRangeAndCardKey() =
        checkInlineSearchHandoff(background = false, removeMatch = false)

    private fun checkInlineSearchHandoff(background: Boolean, removeMatch: Boolean = true) = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-search-handoff-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val server = MockWebServer()
        val original = Note("instance", "memos/one", "Original #writing", "NORMAL", "hash",
            if (removeMatch) "2026-01-01T12:00:59Z" else "2026-01-01T12:00:00Z", tags = listOf("writing"))
        val updated = original.copy(content = if (removeMatch) "New text" else "New text #writing",
            sourceHash = "edited", tags = if (removeMatch) emptyList() else original.tags)
        val matching = (if (removeMatch) 21 downTo 1 else 20 downTo 1).map { index ->
            original.copy(name = "memos/match-$index", content = "Match $index #writing",
                createTime = "2026-01-01T12:00:${index.toString().padStart(2, '0')}Z")
        }
        val initial = if (removeMatch) listOf(original) + matching else matching + original
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/api/app/v1/session" -> MockResponse().setBody(identity)
                request.path == "/api/app/v1/notes/one" && request.method == "PATCH" ->
                    MockResponse().setBody(CoreJson.encodeToString(updated))
                request.requestUrl?.encodedPath == "/api/app/v1/sync/notes" -> MockResponse().setBody(CoreJson.encodeToString(
                    SyncNotesResponse("delta", nextCursor = "after", syncGeneration = "generation")))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val serverOrigin = server.url("/").toString().removeSuffix("/")
        val key = "$serverOrigin\u0000instance\u0000users/owner"
        db.dao().putSyncState(SyncStateEntity(key, "before", "generation", true, 1))
        for (note in initial) repo.recordLocalNote(key, note)
        val session = SessionController(selectedSecrets(serverOrigin), true, scope)
        val mobile = MobileController(session, { repo }, scope, initialForeground = false)
        try {
            withTimeout(10_000) { session.state.first { it.connected } }
            withTimeout(10_000) { mobile.editor.state.first { it.draft != null } }
            mobile.page("home")
            mobile.foreground(true)
            mobile.sync.foreground(false)
            mobile.search.change(SearchQuery(tags = setOf("writing")))
            mobile.search.search()
            withTimeout(10_000) { mobile.search.state.first { it.notes == initial.take(20) && it.next == "local:20" } }
            if (!removeMatch) {
                mobile.search.search(append = true)
                withTimeout(10_000) { mobile.search.state.first { it.notes == initial } }
            }

            mobile.editNote(original)
            val inline = withTimeout(10_000) { mobile.noteEditors.first { original.name in it } }.getValue(original.name)
            inline.change(updated.content)
            mobile.saveNote(original.name)
            val queued = withTimeout(10_000) { mobile.sync.state.first { it.notes.any { note -> note.content == updated.content } } }
            assertEquals(updated.content, queued.notes.single().content)
            if (background) mobile.foreground(false)
            assertTrue(mobile.sync.synchronizeOnce(SyncTrigger.BACKGROUND_JOB))
            assertTrue(mobile.sync.state.value.notes.isEmpty())
            if (background) mobile.foreground(true)
            if (removeMatch) {
                withTimeout(10_000) { mobile.search.state.first { it.notes == matching.take(20) && it.next == "local:20" } }
                mobile.search.search(append = true)
                withTimeout(10_000) { mobile.search.state.first { !it.loading && it.notes == matching } }
            } else {
                val refreshed = withTimeout(10_000) { mobile.search.state.first { it.notes.lastOrNull() == updated } }
                assertEquals(matching + updated, refreshed.notes)
                assertEquals(initial.map { it.name }, filteredTimelineEntries(refreshed.notes, emptyList(), emptyMap()).map { it.key })
            }
        } finally {
            session.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
            server.shutdown()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun rankedRefreshKeepsTheVisibleEditedCardUntilItArrivesOnTheThirdPage() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-search-anchor").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val server = MockWebServer()
        val original = Note("instance", "memos/second", "Original #writing", "NORMAL", "original",
            tags = listOf("writing"), updateTime = "2026-11-14T00:00:00.000001+00:00")
        val updated = original.copy(content = "Edited #writing", sourceHash = "edited",
            updateTime = "2026-11-14T00:00:00.000002Z")
        val first = original.copy(name = "memos/first")
        val displaced = original.copy(name = "memos/displaced")
        val confirmed = AtomicInteger()
        val releaseRefresh = CountDownLatch(1)
        val refreshStarted = CompletableDeferred<Unit>()
        val query = SearchQuery(text = "writing", mode = "hybrid")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/api/app/v1/session" -> MockResponse().setBody(identity)
                request.path == "/api/app/v1/notes/second" && request.method == "PATCH" -> {
                    confirmed.incrementAndGet()
                    MockResponse().setBody(CoreJson.encodeToString(updated))
                }
                request.path == "/api/app/v1/search" -> {
                    val token = CoreJson.parseToJsonElement(request.body.readUtf8()).jsonObject["page_token"]?.jsonPrimitive?.content
                    val saved = confirmed.get() > 0
                    val results = when (token) {
                        "page-two" -> NotePage(listOf(original), "page-three")
                        "updated-page-three" -> {
                            refreshStarted.complete(Unit)
                            check(releaseRefresh.await(10, TimeUnit.SECONDS))
                            NotePage(listOf(updated), "updated-page-four")
                        }
                        "updated-page-two" -> NotePage(listOf(displaced), "updated-page-three")
                        else -> NotePage(listOf(first), if (saved) "updated-page-two" else "page-two")
                    }
                    val body = CoreJson.encodeToString(SearchPage(results.notes, results.nextPageToken, "hybrid", SearchSemantic(used = true)))
                    MockResponse().setBody(body)
                }
                request.requestUrl?.encodedPath == "/api/app/v1/sync/notes" -> MockResponse().setBody(CoreJson.encodeToString(
                    SyncNotesResponse("delta", nextCursor = "after", syncGeneration = "generation")))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val serverOrigin = server.url("/").toString().removeSuffix("/")
        val key = "$serverOrigin\u0000instance\u0000users/owner"
        db.dao().putSyncState(SyncStateEntity(key, "before", "generation", true, 1))
        for (note in listOf(first, original, displaced)) repo.recordLocalNote(key, note)
        val session = SessionController(selectedSecrets(serverOrigin), true, scope)
        val mobile = MobileController(session, { repo }, scope, initialForeground = false)
        try {
            withTimeout(10_000) { session.state.first { it.connected } }
            withTimeout(10_000) { mobile.editor.state.first { it.draft != null } }
            mobile.page("home")
            mobile.foreground(true)
            mobile.sync.foreground(false)
            mobile.search.change(query)
            mobile.search.search()
            withTimeout(10_000) { mobile.search.state.first { it.next == "page-two" } }
            mobile.search.search(append = true)
            val loaded = withTimeout(10_000) { mobile.search.state.first { it.next == "page-three" } }
            val keys = filteredTimelineEntries(loaded.notes, emptyList(), emptyMap()).map { it.key }
            mobile.search.visibleCards(query, listOf(original.name))
            mobile.editNote(original)
            val editor = withTimeout(10_000) { mobile.noteEditors.first { original.name in it } }.getValue(original.name)
            assertTrue(editor.change(updated.content))
            mobile.saveNote(original.name)
            withTimeout(10_000) { mobile.sync.state.first { it.notes.any { note -> note.content == updated.content } } }
            assertTrue(mobile.sync.synchronizeOnce(SyncTrigger.BACKGROUND_JOB))
            withTimeout(10_000) { refreshStarted.await() }
            assertEquals(listOf(first, updated), mobile.search.state.value.notes)
            releaseRefresh.countDown()
            val refreshed = withTimeout(10_000) { mobile.search.state.first { it.next == "updated-page-four" } }
            assertEquals(listOf(first, displaced, updated), refreshed.notes)
            val refreshedKeys = filteredTimelineEntries(refreshed.notes, emptyList(), emptyMap()).map { it.key }
            assertEquals(keys, refreshedKeys.filter { it != displaced.name })
        } finally {
            releaseRefresh.countDown()
            session.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
            server.shutdown()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun signingOutHidesQueuedBodiesBeforeAnOldCycleCanFinishCancelling() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-queue-visibility-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        db.dao().putSyncState(SyncStateEntity(account, "cursor", "generation", true, 100L))
        val session = SessionController(selectedSecrets(), true, scope)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val lock = Mutex()
        val writes = NoteWriteQueue({ repo }, lock, { emptyList() }, { session.state.value.profile?.accountKey })
        val sync = SyncController(session, { repo }, writes, scope, {}, initialForeground = false, draftLock = lock,
            checkConnection = {
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                false
            })
        try {
            val draft = repo.restore(account).draft.copy(content = "Only for this account", revision = 1)
            repo.persist(draft)
            repo.submit(draft)
            withTimeout(10_000) { sync.state.first { it.lastSyncAt == 100L } }
            val delivery = scope.async { sync.synchronizeOnce() }
            withTimeout(10_000) { entered.await() }
            assertEquals(draft.content, sync.state.value.notes.single().content)
            session.logout()
            withTimeout(10_000) { sync.state.first { it.notes.isEmpty() } }
            assertFalse(delivery.isCompleted)
            release.complete(Unit)
            withTimeout(10_000) { delivery.join() }
            assertTrue(sync.state.value.notes.isEmpty())
        } finally {
            release.complete(Unit)
            session.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
            folder.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun foregroundSkipsTheSaveTriggerWhenTheBackgroundJobAlreadyDeliveredIt() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-save-wake-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scheduler = TestCoroutineScheduler()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        val server = MockWebServer()
        val postStarted = CompletableDeferred<Unit>()
        val allowPost = CountDownLatch(1)
        val cycles = AtomicInteger()
        val created = Note("instance", "memos/created", "Saved from composer", "NORMAL", "hash")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                "/api/app/v1/session" -> MockResponse().setBody(identity)
                "/api/app/v1/notes" -> if (request.method == "POST") {
                    postStarted.complete(Unit)
                    check(allowPost.await(10, TimeUnit.SECONDS))
                    MockResponse().setBody(CoreJson.encodeToString(created))
                } else MockResponse().setResponseCode(404)
                "/api/app/v1/sync/notes" -> {
                    cycles.incrementAndGet()
                    MockResponse().setBody(CoreJson.encodeToString(
                        SyncNotesResponse("full", listOf(created), nextCursor = "cursor", syncGeneration = "generation")))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val session = SessionController(selectedSecrets(server.url("/").toString().removeSuffix("/")), true, scope)
        val mobile = MobileController(session, { repo }, scope, initialForeground = false)
        suspend fun pumpUntil(ready: () -> Boolean) = withTimeout(10_000) {
            do {
                scheduler.runCurrent()
                if (!ready()) kotlinx.coroutines.delay(5)
            } while (!ready())
        }
        try {
            pumpUntil { session.state.value.connected && mobile.editor.state.value.draft != null }
            mobile.editor.change(created.content)
            val saved = CompletableDeferred<SaveOutcome>()
            mobile.saveComposer { saved.complete(it) }
            pumpUntil { saved.isCompleted }
            assertEquals(SaveOutcome.COMMITTED, saved.await())
            val background = scope.async { mobile.sync.synchronizeOnce(SyncTrigger.BACKGROUND_JOB) }
            pumpUntil { postStarted.isCompleted }
            mobile.foreground(true)
            scheduler.runCurrent()
            val behindForeground = scope.async { mobile.sync.synchronizeOnce(SyncTrigger.FOREGROUND_RESUME) }
            scheduler.runCurrent()
            assertFalse(behindForeground.isCompleted)
            allowPost.countDown()
            pumpUntil { background.isCompleted && behindForeground.isCompleted }
            assertTrue(background.await())
            assertTrue(behindForeground.await())
            assertTrue(mobile.sync.state.value.notes.isEmpty())
            assertEquals(1, cycles.get())
        } finally {
            allowPost.countDown()
            session.close()
            val job = scope.coroutineContext[Job]!!
            job.cancel()
            pumpUntil { job.isCompleted }
            server.shutdown()
            db.close()
            folder.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun foregroundUsesOneMonotonicWakeAndIdleFallbackWithLocalPendingOverride() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-sync-clock-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val server = MockWebServer().apply {
            this.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.requestUrl?.encodedPath == "/api/app/v1/session") MockResponse().setBody(identity)
                    else MockResponse().setResponseCode(404)
            }
            start()
        }
        val serverOrigin = server.url("/").toString().removeSuffix("/")
        val owner = "$serverOrigin\u0000instance\u0000users/owner"
        val session = SessionController(selectedSecrets(serverOrigin), true, scope)
        val checks = AtomicInteger()
        val remoteWrites = AtomicInteger()
        val core = CoreClient(serverOrigin, SessionCookies(serverOrigin, MemorySecrets()), MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/session") -> respond(identity)
                request.method == HttpMethod.Post -> {
                    remoteWrites.incrementAndGet()
                    respond(CoreJson.encodeToString(Note("instance", "memos/one", "pending", "NORMAL", "hash")))
                }
                else -> respond(CoreJson.encodeToString(SyncNotesResponse("delta", nextCursor = "next", syncGeneration = "generation")))
            }
        })
        val lock = Mutex()
        val writes = NoteWriteQueue({ repo }, lock, { emptyList() }, { owner })
        val cycles = MutableStateFlow(0)
        var blockedCheck: CompletableDeferred<Unit>? = null
        suspend fun pumpUntil(ready: () -> Boolean) {
            withTimeout(10_000) {
                do {
                    scheduler.runCurrent()
                    if (!ready()) kotlinx.coroutines.delay(5)
                } while (!ready())
            }
        }
        val sync = SyncController(session, { repo }, writes, scope, { cycles.value++ },
            initialForeground = false, clockMillis = { scheduler.currentTime }, draftLock = lock,
            checkConnection = { checks.incrementAndGet(); blockedCheck?.await(); session.checkConnection() }, core = { core })
        try {
            db.dao().putSyncState(SyncStateEntity(owner, "initial", "generation", true, 9_000_000L))
            pumpUntil { session.state.value.connected }
            sync.foreground(true)
            pumpUntil { cycles.value == 1 }
            sync.foreground(false)
            scheduler.runCurrent()
            scheduler.advanceTimeBy(1_999)
            sync.foreground(true)
            scheduler.runCurrent()
            assertEquals(1, checks.get())
            sync.foreground(false)
            scheduler.runCurrent()
            scheduler.advanceTimeBy(1)
            sync.foreground(true)
            pumpUntil { cycles.value == 2 }
            scheduler.advanceTimeBy(1)
            assertEquals(2, checks.get())

            sync.networkUnavailable()
            scheduler.runCurrent()
            assertEquals(2, checks.get())
            scheduler.advanceTimeBy(4_999)
            scheduler.runCurrent()
            assertEquals(2, checks.get())
            scheduler.advanceTimeBy(1)
            pumpUntil { cycles.value == 3 }
            assertEquals(3, checks.get())

            sync.foreground(false)
            scheduler.runCurrent()
            for (backgroundFirst in listOf(true, false)) {
                val draft = repo.restore(owner).draft.copy(content = "pending", revision = 1)
                repo.persist(draft)
                repo.submit(draft)
                val before = checks.get()
                val allowCycle = CompletableDeferred<Unit>()
                blockedCheck = allowCycle
                fun background() = scope.async { sync.synchronizeOnce(SyncTrigger.BACKGROUND_JOB) }
                val task = if (backgroundFirst) {
                    background().also {
                        pumpUntil { checks.get() == before + 1 }
                        sync.foreground(true)
                    }
                } else {
                    sync.foreground(true)
                    pumpUntil { checks.get() == before + 1 }
                    background()
                }
                scheduler.runCurrent()
                allowCycle.complete(Unit)
                pumpUntil { task.isCompleted && cycles.value == before + 1 }
                assertTrue(task.await())
                scheduler.runCurrent()
                assertEquals(before + 1, checks.get())
                if (backgroundFirst) {
                    sync.foreground(false)
                    scheduler.runCurrent()
                }
            }
            assertEquals(2, remoteWrites.get())
            assertEquals(5, checks.get())
            scheduler.runCurrent()
            scheduler.advanceTimeBy(179_999)
            assertEquals(5, checks.get())
            scheduler.advanceTimeBy(1)
            pumpUntil { cycles.value == 6 }
            assertEquals(6, checks.get())

            sync.foreground(false)
            scheduler.runCurrent()
            sync.networkUnavailable()
            assertFalse(session.state.value.connected)
            sync.foreground(true)
            pumpUntil { cycles.value == 7 }
            assertTrue(session.state.value.connected)
            assertEquals(7, checks.get())

            val network = NetworkAvailability<String> { available ->
                if (available) sync.request(SyncTrigger.NETWORK_RECOVERED) else sync.networkUnavailable()
            }
            network.available("wifi")
            pumpUntil { cycles.value == 8 }
            network.lost("wifi")
            val draft = repo.restore(owner).draft.copy(content = "queued offline", revision = 1)
            repo.persist(draft)
            repo.submit(draft)
            network.available("lan")
            pumpUntil { cycles.value == 9 }
            assertTrue(session.state.value.connected)
            assertEquals(9, checks.get())
            assertEquals(3, remoteWrites.get())
        } finally {
            session.close()
            val job = scope.coroutineContext[Job]!!
            job.cancel()
            pumpUntil { job.isCompleted }
            core.close()
            server.shutdown()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun initialSyncWaitsForFirstFrameWithoutOfflineStatusOrFailureTelemetry() = checkStartupSync(false)

    @Test
    fun initialSyncConsumesTheStartupProbeAfterItsRoomReadFinishes() = checkStartupSync(true)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun checkStartupSync(delayRoom: Boolean) = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-sync-first-frame-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scheduler = TestCoroutineScheduler()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        val firstFrame = CompletableDeferred<Unit>()
        val checking = CompletableDeferred<Unit>()
        val readingRoom = CompletableDeferred<Unit>()
        val releaseRoom = CompletableDeferred<Unit>()
        val allowNotes = CountDownLatch(1)
        val probes = AtomicInteger()
        val note = Note("instance", "memos/first", "First sync", "NORMAL", "hash")
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                    "/api/app/v1/session" -> {
                        probes.incrementAndGet()
                        MockResponse().setBody(identity)
                    }
                    "/api/app/v1/capabilities" -> MockResponse().setBody(
                        """{"login_methods":[],"notes":"ready","version":"0.5.1","telemetry":{"schema":1,"allowed":true}}""")
                    "/api/app/v1/sync/notes" -> {
                        check(allowNotes.await(10, TimeUnit.SECONDS))
                        MockResponse().setBody(CoreJson.encodeToString(
                            SyncNotesResponse("full", listOf(note), nextCursor = "cursor", syncGeneration = "generation")))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        val origin = server.url("/").toString().removeSuffix("/")
        val owner = "$origin\u0000instance\u0000users/owner"
        val session = SessionController(selectedSecrets(origin), true, scope, beforeStartupConnection = { firstFrame.await() })
        val preferences = MemoryInstallPreferences().apply {
            write("choice-v1", "on")
            write("consent-at", "1")
            write("owner", owner)
        }
        val privacy = PrivacyController(preferences, session, scope)
        val lock = Mutex()
        val writes = NoteWriteQueue({ repo }, lock, { emptyList() }, { owner })
        val sync = SyncController(session, {
            readingRoom.complete(Unit)
            if (delayRoom) releaseRoom.await()
            repo
        }, writes, scope, {}, privacy = privacy, draftLock = lock,
            clockMillis = { scheduler.currentTime }, checkConnection = {
                checking.complete(Unit)
                session.checkConnection(reuseStartupResult = true)
            })
        val statuses = mutableListOf<SyncStatus>()
        scope.launch { sync.state.collect { statuses += it.status } }
        suspend fun pumpUntil(ready: () -> Boolean) = withTimeout(10_000) {
            do {
                scheduler.runCurrent()
                if (!ready()) kotlinx.coroutines.delay(5)
            } while (!ready())
        }
        try {
            privacy.editorDisplayed(null)
            pumpUntil { if (delayRoom) readingRoom.isCompleted else checking.isCompleted }
            assertEquals(SyncStatus.SYNCING, sync.state.value.status)
            scheduler.advanceTimeBy(4_999)
            scheduler.runCurrent()
            assertEquals(SyncStatus.SYNCING, sync.state.value.status)
            assertEquals(0, server.requestCount)
            assertFalse(SyncStatus.OFFLINE in statuses)

            firstFrame.complete(Unit)
            pumpUntil { privacy.state.value.allowed == true }
            if (delayRoom) {
                assertFalse(checking.isCompleted)
                assertEquals(1, probes.get())
                releaseRoom.complete(Unit)
            }
            allowNotes.countDown()
            pumpUntil { sync.state.value.status == SyncStatus.CONNECTED }
            assertEquals(4_999L, scheduler.currentTime)
            assertEquals(1, probes.get())
            assertFalse(SyncStatus.OFFLINE in statuses)
            val aggregate = CoreJson.decodeFromString<UsageWindow>(assertNotNull(preferences.read("aggregate")))
            assertEquals(listOf("success"), aggregate.batch.rows.filter { it.operation == "sync" }.map { it.result })
        } finally {
            firstFrame.complete(Unit)
            releaseRoom.complete(Unit)
            allowNotes.countDown()
            session.close()
            val job = scope.coroutineContext[Job]!!
            job.cancel()
            pumpUntil { job.isCompleted }
            server.shutdown()
            db.close()
            folder.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aSingleStartupProbeTimeoutShowsOfflineAndKeepsTheFiveSecondRetry() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-startup-timeout-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scheduler = TestCoroutineScheduler()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        val firstFrame = CompletableDeferred<Unit>()
        val checking = CompletableDeferred<Unit>()
        val probes = AtomicInteger()
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                    "/api/app/v1/session" -> if (probes.incrementAndGet() == 1)
                        MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) else MockResponse().setBody(identity)
                    "/api/app/v1/sync/notes" -> MockResponse().setBody(CoreJson.encodeToString(
                        SyncNotesResponse("full", emptyList(), nextCursor = "cursor", syncGeneration = "generation")))
                    else -> MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        val origin = server.url("/").toString().removeSuffix("/")
        val owner = "$origin\u0000instance\u0000users/owner"
        val session = SessionController(selectedSecrets(origin), true, scope, beforeStartupConnection = { firstFrame.await() })
        val lock = Mutex()
        val writes = NoteWriteQueue({ repo }, lock, { emptyList() }, { owner })
        val sync = SyncController(session, { repo }, writes, scope, {}, draftLock = lock,
            clockMillis = { scheduler.currentTime }, checkConnection = {
                checking.complete(Unit)
                session.checkConnection(reuseStartupResult = true)
            })
        suspend fun pumpUntil(ready: () -> Boolean) = withTimeout(10_000) {
            do {
                scheduler.runCurrent()
                if (!ready()) kotlinx.coroutines.delay(5)
            } while (!ready())
        }
        try {
            pumpUntil { checking.isCompleted }
            firstFrame.complete(Unit)
            pumpUntil { probes.get() == 1 }
            scheduler.advanceTimeBy(CORE_REQUEST_TIMEOUT_MILLIS)
            pumpUntil { sync.state.value.status == SyncStatus.OFFLINE }
            assertEquals(1, probes.get())
            scheduler.advanceTimeBy(4_999)
            scheduler.runCurrent()
            assertEquals(1, probes.get())
            assertEquals(SyncStatus.OFFLINE, sync.state.value.status)
            scheduler.advanceTimeBy(1)
            pumpUntil { sync.state.value.status == SyncStatus.CONNECTED }
            assertEquals(2, probes.get())
        } finally {
            firstFrame.complete(Unit)
            session.close()
            val job = scope.coroutineContext[Job]!!
            job.cancel()
            pumpUntil { job.isCompleted }
            server.shutdown()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun missingSyncEndpointFailsWithoutInitializingTheReplica() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-sync-outcomes-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        var legacy = true
        val client = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/session") -> respond(identity)
                legacy -> respond("{}", HttpStatusCode.NotFound)
                else -> respond(CoreJson.encodeToString(SyncNotesResponse("delta", nextCursor = "next", syncGeneration = "generation")))
            }
        })
        try {
            assertEquals(404, assertFailsWith<io.github.fermin214.moerise.domain.CoreException> { repo.syncNotes(account, client) }.status)
            assertFalse(repo.isNotesSynced(account))
            legacy = false
            db.dao().putSyncState(SyncStateEntity(account, "old", "generation", true, 1))
            val projection = repo.projection.value
            assertEquals(SyncNotesOutcome.NO_CHANGES, repo.syncNotes(account, client))
            assertEquals(projection, repo.projection.value)
            assertEquals("next", db.dao().syncState(account)?.cursor)
            assertTrue(requireNotNull(repo.lastNoteSync(account)) > 1L)
        } finally {
            client.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun connectedSaveStartsWithTheWriteAndOfflineActionsResumeFromRoom() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-sync-offline-actions").toFile()
        val path = folder.resolve("data.sqlite3").absolutePath
        var db = testDatabase(path)
        var repo = NoteRepository(db)
        val dispatcher = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val requests = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val note = Note("instance", "memos/created", "saved #instant", "NORMAL", "hash", tags = listOf("instant"))
        val toDelete = note.copy(name = "memos/delete", sourceHash = "delete-hash")
        val archived = note.copy(state = "ARCHIVED", sourceHash = "archive-hash")
        val server = MockWebServer().apply {
            this.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val endpoint = request.requestUrl!!.encodedPath.substringAfter("/api/app/v1")
                    requests += "${request.method} $endpoint"
                    return when (endpoint) {
                        "/session" -> MockResponse().setBody(identity)
                        "/notes" -> MockResponse().setBody(CoreJson.encodeToString(note))
                        "/notes/created" -> MockResponse().setBody(CoreJson.encodeToString(archived))
                        "/notes/delete" -> MockResponse().setResponseCode(404).setBody("""{"error":{"code":"SOURCE_NOT_FOUND"}}""")
                        "/sync/notes" -> MockResponse().setBody(CoreJson.encodeToString(
                            SyncNotesResponse("delta", nextCursor = "cursor", syncGeneration = "generation")))
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            start()
        }
        val serverOrigin = server.url("/").toString().removeSuffix("/")
        val key = "$serverOrigin\u0000instance\u0000users/owner"
        val session = withContext(dispatcher) { SessionController(selectedSecrets(serverOrigin), true, scope) }
        try {
            db.dao().putSyncState(SyncStateEntity(key, "cursor", "generation", true, 1))
            val lock = Mutex()
            val queue = NoteWriteQueue({ repo }, lock, { emptyList() }, { key })
            val state = NoteStateActions({ repo }, { key }, { session.core }, scope, onNotice = { code, _ -> error(code) }, onRefresh = {})
            val deletes = NoteDeleteActions({ repo }, { key }, { error(it) }, { _, _ -> })
            val sync = SyncController(session, { repo }, queue, scope, {}, initialForeground = false, draftLock = lock,
                checkConnection = { session.checkConnection() }, reconcileActions = { owner, client -> state.reconcile(owner); deletes.reconcile(owner, client) })
            withTimeout(10_000) { session.state.first { it.connected } }
            val first = repo.restore(key).draft
            repo.submit(first.copy(content = note.content, revision = 1))
            requests.clear()
            assertTrue(withContext(dispatcher) { sync.synchronizeOnce(SyncTrigger.ENQUEUED) })
            assertEquals(listOf("POST /notes", "GET /sync/notes"), requests.toList())
            requests.clear()
            repo.changeQueuedState(key, note, "ARCHIVED", "undo")
            repo.undoQueuedState(key, note.name, "undo")
            assertFalse(repo.hasUnsettledActions(key))
            assertEquals(note, repo.effectiveNote(key, note.name))
            assertTrue(requests.isEmpty())
            repo.changeQueuedState(key, note, "ARCHIVED", "archive")
            repo.recordLocalNote(key, toDelete)
            repo.queueDeletion(key, toDelete)
            assertEquals(2, repo.localRemovalCounts(key).queued)
            db.close()
            db = testDatabase(path)
            repo = NoteRepository(db)
            assertTrue(repo.hasUnsettledActions(key))
            assertTrue(repo.localNotesPage(key, "NORMAL", 20, 0).first.isEmpty())
            assertTrue(withContext(dispatcher) { sync.synchronizeOnce(SyncTrigger.NETWORK_RECOVERED) })
            assertEquals(listOf("GET /session", "PATCH /notes/created", "DELETE /notes/delete", "GET /sync/notes"), requests.toList())
            assertEquals(archived, repo.localNote(key, note.name))
            assertNull(repo.localNote(key, toDelete.name))
            assertFalse(repo.hasUnsettledActions(key))
        } finally {
            withContext(dispatcher) { session.close() }
            scope.coroutineContext[Job]!!.cancelAndJoin()
            server.shutdown(); db.close(); dispatcher.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun totalSyncReconcilesUnknownArchiveRestoreAndDeletion() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-sync-state-actions-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val dispatcher = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val normal = Note("instance", "memos/normal", "archive me", "NORMAL", "archive-base", revision = 1)
        val archived = normal.copy(name = "memos/archived", content = "restore me", state = "ARCHIVED", sourceHash = "restore-base")
        val deleted = normal.copy(name = "memos/deleted", content = "deleted", sourceHash = "delete-base")
        val archivedAck = normal.copy(state = "ARCHIVED", revision = 2, sourceHash = "archive-ack")
        val restoredAck = archived.copy(state = "NORMAL", revision = 2, sourceHash = "restore-ack")
        val receipts = java.util.concurrent.ConcurrentHashMap<String, String>()
        val server = MockWebServer().apply {
            this.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                    "/api/app/v1/session" -> MockResponse().setBody(identity)
                    "/api/app/v1/notes/normal", "/api/app/v1/notes/archived" -> {
                        receipts[request.requestUrl!!.encodedPath] = request.getHeader("Idempotency-Key").orEmpty()
                        MockResponse().setBody(CoreJson.encodeToString(if (request.path!!.endsWith("normal")) archivedAck else restoredAck))
                    }
                    "/api/app/v1/notes/deleted" -> if (request.method == "GET")
                        MockResponse().setResponseCode(404).setBody("""{"error":{"code":"SOURCE_NOT_FOUND"}}""")
                    else MockResponse().setResponseCode(500)
                    "/api/app/v1/sync/notes" -> MockResponse().setBody(CoreJson.encodeToString(
                        SyncNotesResponse("delta", nextCursor = "confirmed", syncGeneration = "generation")))
                    else -> MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        val serverOrigin = server.url("/").toString().removeSuffix("/")
        val owner = "$serverOrigin\u0000instance\u0000users/owner"
        db.dao().putSyncState(SyncStateEntity(owner, "old", "generation", true, 1))
        for (note in listOf(normal, archived, deleted)) repo.recordLocalNote(owner, note)
        val archiveWrite = repo.prepareStateAction(owner, normal, "ARCHIVED").write
        val restoreWrite = repo.prepareStateAction(owner, archived, "NORMAL").write
        val deleteWrite = repo.prepareDeletion(owner, deleted)
        for (write in listOf(archiveWrite, restoreWrite, deleteWrite)) repo.status(write, "unknown")
        val session = withContext(dispatcher) { SessionController(selectedSecrets(serverOrigin), true, scope) }
        try {
            val mobile = withContext(dispatcher) { MobileController(session, { repo }, scope, initialForeground = false) }
            withTimeout(10_000) { session.state.first { it.connected } }
            withTimeout(10_000) {
                withContext(dispatcher) {
                    assertTrue(mobile.sync.synchronizeOnce(SyncTrigger.MANUAL))
                }
            }
            assertTrue(db.dao().accountWrites(owner).isEmpty())
            assertEquals(archiveWrite.idempotencyKey, receipts["/api/app/v1/notes/normal"])
            assertEquals(restoreWrite.idempotencyKey, receipts["/api/app/v1/notes/archived"])
            assertEquals(archivedAck, repo.localNote(owner, normal.name))
            assertEquals(restoredAck, repo.localNote(owner, archived.name))
            assertNull(repo.localNote(owner, deleted.name))
            assertEquals("confirmed", db.dao().syncState(owner)?.cursor)
        } finally {
            withContext(dispatcher) { session.close() }
            scope.coroutineContext[Job]!!.cancelAndJoin()
            server.shutdown()
            db.close()
            dispatcher.close()
            folder.deleteRecursively()
        }
    }
}
