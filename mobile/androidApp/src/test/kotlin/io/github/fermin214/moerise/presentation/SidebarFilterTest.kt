package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.*
import io.github.fermin214.moerise.domain.Note
import io.github.fermin214.moerise.domain.SyncNotesResponse
import io.ktor.client.engine.mock.*
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.sync.Mutex
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class SidebarFilterTest {
    @Test
    fun writingRanksRecentUsageAheadOfOldFrequencyAndBreaksTiesByTimeThenName() = runBlocking {
        val folder = Files.createTempDirectory("moerise-writing-rank-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        try {
            val repository = NoteRepository(db)
            val owner = "account"
            val now = java.time.Instant.parse("2026-12-03T12:00:00Z")
            suspend fun note(name: String, date: String, tags: List<String>, state: String = "NORMAL") {
                repository.recordLocalNote(owner, Note("instance", "memos/$name", name, state, name,
                    createTime = "2026-10-01T00:00:00Z", updateTime = date, tags = tags))
            }
            repeat(5) { note("old-$it", "2026-11-19T11:59:59Z", listOf("old")) }
            note("cutoff", "2026-11-19T12:00:00Z", listOf("recent"))
            note("today", "2026-12-03T09:00:00Z", listOf("recent", "beta", "alpha", "alpha"))
            note("yesterday", "2026-12-02T09:00:00Z", listOf("aardvark"))
            note("archive", "2026-12-03T11:00:00Z", listOf("hidden"), state = "ARCHIVED")
            assertEquals(listOf("recent", "old", "alpha", "beta", "aardvark"),
                repository.localWritingTags(owner, now).map { it.tag })
            assertEquals(listOf("old", "recent", "aardvark", "alpha", "beta"),
                repository.localTagPage(owner, "NORMAL").tags.map { it.tag })
        } finally {
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun coldWritingSuggestionsUseOnlyTheSelectedAccountsLocalTags() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-writing-tags-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val repository = NoteRepository(db)
        var owner = "https://notes.example\u0000instance\u0000users/owner"
        val first = owner
        val reads = FilterReads({ repository }, { owner }, { "UTC" }, scope)
        try {
            assertTrue(reads.writingTags(first).isEmpty())
            val note = Note("instance", "memos/tagged", "#work", "NORMAL", "hash", tags = listOf("work"))
            repository.recordLocalNote(first, note)
            repository.recordLocalNote(first, note.copy(name = "memos/archived", state = "ARCHIVED", tags = listOf("archived")))
            assertEquals(listOf(TagCount("work", 1)), reads.writingTags(first))
            owner = "https://notes.example\u0000instance\u0000users/other"
            assertTrue(reads.writingTags(first).isEmpty())
            assertTrue(reads.writingTags(owner).isEmpty())
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun calendarProjectsOnlyTheServiceMonthAcrossDaylightSavingChanges() = runBlocking {
        val folder = Files.createTempDirectory("moerise-calendar").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        try {
            suspend fun date(account: String, stamp: String, state: String = "NORMAL") {
                db.dao().putNotes(listOf(NoteEntity(account, "$stamp:$state", "instance", "", state, "hash",
                    sortableTime(stamp), sortableTime(stamp), "unused JSON")))
            }
            date("account", "2026-03-01T04:59:59.999999999Z")
            date("account", "2026-03-01T05:00:00Z")
            date("account", "2026-03-08T06:59:59.999999999Z")
            date("account", "2026-03-08T07:00:00Z")
            date("account", "2026-03-08T07:00:00Z", "ARCHIVED")
            date("account", "2026-04-01T03:59:59.999999999Z")
            date("account", "2026-04-01T04:00:00Z")
            date("other", "2026-03-08T07:00:00Z")
            date("account", "2026-11-01T05:30:00Z")
            date("account", "2026-11-01T06:30:00Z")
            date("historic", "1969-11-30T23:59:59.999999999Z")
            date("historic", "1969-12-01T00:00:00Z")
            date("historic", "1969-12-31T18:29:59.999999999Z")
            date("historic", "1969-12-31T18:30:00Z")
            date("historic", "1969-12-31T23:59:59.999999999Z")
            date("historic", "1970-01-01T00:00:00Z")

            val repository = NoteRepository(db)
            val zone = "America/New_York"
            val march = repository.localCalendarPage("account", "NORMAL", "2026-03", zone)
            assertEquals(listOf(DayCount("2026-03-01", 1), DayCount("2026-03-08", 2), DayCount("2026-03-31", 1)), march.days)
            assertEquals(3, repository.localCalendarPage("account", "ALL", "2026-03", zone).days[1].count)
            assertEquals(listOf(DayCount("2026-04-01", 1)), repository.localCalendarPage("account", "NORMAL", "2026-04", zone).days)
            assertEquals(listOf(DayCount("2026-11-01", 2)), repository.localCalendarPage("account", "NORMAL", "2026-11", zone).days)
            assertEquals(CalendarSummary(mapOf("2026-02" to 1, "2026-03" to 4, "2026-04" to 1, "2026-11" to 2), mapOf(2026 to 8)),
                repository.localCalendarSummary("account", "NORMAL", zone))
            assertEquals(listOf(DayCount("1969-12-01", 1), DayCount("1969-12-31", 3)),
                repository.localCalendarPage("historic", "NORMAL", "1969-12", "UTC").days)
            assertEquals(listOf(DayCount("1970-01-01", 3)),
                repository.localCalendarPage("historic", "ALL", "1970-01", "Asia/Kolkata").days)
            assertEquals(listOf(DayCount("1970-01-01", 1)),
                repository.localCalendarPage("historic", "NORMAL", "1970-01", "UTC").days)
        } finally { db.close(); folder.deleteRecursively() }
    }

    @Test
    fun sidebarConsumesPrewarmedResultsAndInvalidatesOnLocalChangesAndIdentity() = runBlocking {
        val folder = Files.createTempDirectory("moerise-filter-cache").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val repository = NoteRepository(db)
            val original = Note("instance", "memos/one", "hello", "NORMAL", "hash",
                createTime = "2026-03-01T02:00:00Z", tags = listOf("old"))
            db.dao().putSyncState(SyncStateEntity("account", "cursor", "generation", true, 1))
            db.dao().putSyncState(SyncStateEntity("other", "cursor", "generation", true, 1))
            repository.recordLocalNote("account", original)
            repository.recordLocalNote("other", original.copy(tags = listOf("other")))
            var account = "account"
            var zone = "UTC"
            var readsFromRepository = 0
            val reads = FilterReads({ readsFromRepository++; repository }, { account }, { zone }, scope)
            val sidebar = SearchController({ null }, { account }, scope, reads)
            val month = "2026-03"
            val prewarmed = reads.filters("NORMAL", month)
            assertEquals(listOf(TagCount("old", 1)), prewarmed.tags.tags)
            sidebar.filters(month)
            assertFalse(sidebar.state.value.filtersLoading)
            assertEquals(prewarmed.calendar, sidebar.state.value.calendar)
            assertEquals(prewarmed.summary, sidebar.state.value.calendarSummary)
            assertEquals(1, readsFromRepository)
            assertEquals(prewarmed, reads.filters("NORMAL", month))
            assertEquals(1, readsFromRepository)

            val retagged = original.copy(tags = listOf("new"))
            val revision = reads.revision.value
            repository.recordLocalNote(account, retagged)
            withTimeout(5_000) { reads.revision.first { it > revision } }
            assertNull(reads.cached("NORMAL", month))
            sidebar.filters(month)
            withTimeout(5_000) { sidebar.state.first { !it.filtersLoading && it.tags == listOf(TagCount("new", 1)) } }

            val archived = retagged.copy(state = "ARCHIVED")
            repository.recordLocalNote(account, archived)
            assertTrue(reads.filters("NORMAL", month).calendar.days.isEmpty())
            val archivePage = reads.filters("ARCHIVED", month)
            assertEquals(listOf(TagCount("new", 1)), archivePage.tags.tags)
            assertTrue(archivePage.calendar.days.isEmpty())
            assertEquals(CalendarSummary(), archivePage.summary)
            assertSame(archivePage.calendar, reads.filters("NORMAL", month).calendar)
            zone = "America/New_York"
            assertNull(reads.cached("ARCHIVED", month))
            assertTrue(reads.filters("ARCHIVED", month).calendar.days.isEmpty())

            account = "other"
            assertNull(reads.cached("NORMAL", month))
            assertEquals(listOf(TagCount("other", 1)), reads.filters("NORMAL", month).tags.tags)
            reads.clear()
            assertNull(reads.cached("NORMAL", month))
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun offlineCalendarSharesNormalNotesAcrossTagScopesBeforeTheFirstSync() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-calendar-replica").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val owner = "https://notes.example\u0000instance\u0000users/owner"
        val month = "2026-03"
        val expected = CalendarPage(month, listOf(DayCount("$month-01", 2)))
        val archiveTags = TagPage(listOf(TagCount("archived", 1)))
        try {
            for (name in listOf("first", "second")) repository.recordLocalNote(owner,
                Note("instance", "memos/$name", name, "NORMAL", "hash", "$month-01T02:00:00Z", tags = listOf("normal")))
            repository.recordLocalNote(owner,
                Note("instance", "memos/archived", "archived", "ARCHIVED", "hash", "$month-02T02:00:00Z", tags = listOf("archived")))
            val reads = FilterReads({ repository }, { owner }, { "UTC" }, scope)
            val archived = reads.filters("ARCHIVED", month)
            assertEquals(FilterPage(archiveTags, expected, CalendarSummary(mapOf(month to 2), mapOf(2026 to 2))), archived)
            assertSame(archived.calendar, reads.filters("NORMAL", month).calendar)
            assertEquals(listOf(TagCount("normal", 2)), reads.filters("NORMAL", month).tags.tags)
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun archivedSidebarPublishesTheOfflineNormalCalendarWithNoArchivedNotes() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-calendar-only").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val month = "2026-03"
        val normal = CalendarPage(month, listOf(DayCount("$month-01", 2)))
        try {
            for (name in listOf("first", "second")) repo.recordLocalNote("owner",
                Note("instance", "memos/$name", name, "NORMAL", "hash", "$month-01T02:00:00Z"))
            val reads = FilterReads({ repo }, { "owner" }, { "UTC" }, scope)
            val sidebar = SearchController({ null }, { "owner" }, scope, reads)
            sidebar.change(SearchQuery(state = "ARCHIVED"))
            sidebar.filters(month)
            val visible = withTimeout(5_000) { sidebar.state.first { !it.filtersLoading && it.calendar != null } }
            assertEquals(normal, visible.calendar)
            assertTrue(visible.tags.isEmpty())
            assertEquals(normal, reads.cachedCalendar(month))
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun committedIncrementAndQueuedSaveInvalidatePrewarmedCountsEvenIfTheirCallersAreCancelled() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-filter-cancel").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val origin = "https://notes.example"
        val account = "$origin\u0000instance\u0000users/owner"
        val original = Note("instance", "memos/original", "old", "NORMAL", "hash",
            createTime = "2026-03-01T02:00:00Z", tags = listOf("old"))
        val saved = original.copy(name = "memos/saved", content = "entry", tags = listOf("saved"))
        val engine = MockEngine { request ->
            respond(when (request.url.encodedPath) {
                "/api/app/v1/session" -> """{"instance_id":"instance","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2027-01-01T00:00:00Z","csrf_token":"token"}"""
                "/api/app/v1/sync/notes" -> CoreJson.encodeToString(SyncNotesResponse("delta",
                    items = listOf(original.copy(tags = listOf("new"))), nextCursor = "second", syncGeneration = "generation"))
                "/api/app/v1/notes" -> CoreJson.encodeToString(saved)
                else -> error(request.url.encodedPath)
            })
        }
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), engine)
        try {
            db.dao().putSyncState(SyncStateEntity(account, "first", "generation", true, 1))
            repository.recordLocalNote(account, original)
            val reads = FilterReads({ repository }, { account }, { "UTC" }, scope)
            val sidebar = SearchController({ null }, { account }, scope, reads)
            val month = "2026-03"
            suspend fun refreshSidebar(expected: Set<String>) {
                sidebar.filters(month)
                withTimeout(5_000) {
                    sidebar.state.first { !it.filtersLoading && it.tags.map { tag -> tag.tag }.toSet() == expected }
                }
            }
            suspend fun cancelAfterCommit(work: suspend () -> Unit) = coroutineScope {
                val operation = launch(start = CoroutineStart.LAZY) { work() }
                val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    repository.projection.drop(1).first()
                    operation.cancel()
                }
                operation.start()
                withTimeout(5_000) { operation.join(); observer.join() }
                assertTrue(operation.isCancelled)
            }
            refreshSidebar(setOf("old"))
            cancelAfterCommit { repository.syncNotes(account, core) }
            assertEquals("second", db.dao().syncState(account)?.cursor)
            assertNull(reads.cached("NORMAL", month))
            refreshSidebar(setOf("new"))

            val draft = repository.restore(account).draft.copy(content = "entry", revision = 1)
            repository.persist(draft)
            repository.enqueue(draft, repository.prepare(draft))
            val queue = NoteWriteQueue({ repository }, Mutex(), { emptyList() }, { account })
            cancelAfterCommit { queue.drain(account, core) }
            assertTrue(repository.queuedWrites(account).isEmpty())
            assertNull(reads.cached("NORMAL", month))
            refreshSidebar(setOf("new", "saved"))
            assertEquals(listOf(DayCount("2026-03-01", 2)), sidebar.state.value.calendar?.days)
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close(); db.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun cancelledArchiveStillUpdatesLocalFiltersBeforeTheFirstSync() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-filter-archive").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val origin = "https://notes.example"
        val account = "$origin\u0000instance\u0000users/owner"
        val otherAccount = "$origin\u0000instance\u0000users/other"
        val month = "2026-03"
        val original = Note("instance", "memos/original", "entry", "NORMAL", "hash",
            createTime = "$month-01T02:00:00Z", tags = listOf("old"))
        val sending = CompletableDeferred<Unit>()
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/app/v1/session" -> respond("""{"instance_id":"instance","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2027-01-01T00:00:00Z","csrf_token":"token"}""")
                "/api/app/v1/notes/original" -> {
                    assertEquals(HttpMethod.Patch, request.method)
                    sending.complete(Unit)
                    awaitCancellation()
                }
                else -> error(request.url.encodedPath)
            }
        })
        try {
            repository.recordLocalNote(account, original)
            repository.recordLocalNote(otherAccount, original)
            assertFalse(repository.isNotesSynced(account))
            val reads = FilterReads({ repository }, { account }, { "UTC" }, scope)
            val sidebar = SearchController({ null }, { account }, scope, reads)
            sidebar.filters(month)
            withTimeout(5_000) { sidebar.state.first { !it.filtersLoading && it.tags == listOf(TagCount("old", 1)) } }
            var changed = false
            val controller = NoteStateActions({ repository }, { account }, { core }, scope, { _, _, _ -> changed = true },
                { _, _ -> }, {})
            controller.change(original)
            withTimeout(5_000) {
                sending.await()
                controller.stop()
            }
            assertEquals("unknown", repository.action(account, original.name)?.status)
            assertEquals("ARCHIVED", repository.effectiveNote(account, original.name)?.state)
            assertFalse(changed)
            assertNull(reads.cached("NORMAL", month))
            assertEquals(listOf(TagCount("old", 1)), repository.localTagPage(otherAccount, "NORMAL").tags)
            sidebar.filters(month)
            val updated = withTimeout(5_000) { sidebar.state.first { !it.filtersLoading && it.calendar != null } }
            assertTrue(updated.tags.isEmpty())
            assertEquals(CalendarPage(month, emptyList()), updated.calendar)
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close(); db.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun simultaneousNoteActionsKeepTheirOwnHashesAndRefreshARejectedRestore() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-queued-undo").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val origin = "https://notes.example"
        val account = "$origin\u0000instance\u0000users/owner"
        val archived = Note("instance", "memos/archived", "entry", "ARCHIVED", "archive-response-hash")
        val other = Note("instance", "memos/other", "other", "NORMAL", "other-hash")
        val stale = archived.copy(name = "memos/stale", sourceHash = "stale-archive-response-hash")
        val otherStarted = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val restoreBody = CompletableDeferred<String>()
        val staleBody = CompletableDeferred<String>()
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/app/v1/session" -> respond("""{"instance_id":"instance","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2027-01-01T00:00:00Z","csrf_token":"token"}""")
                "/api/app/v1/notes/other" -> {
                    otherStarted.complete(Unit)
                    resume.await()
                    respond(CoreJson.encodeToString(other.copy(state = "ARCHIVED", sourceHash = "other-archived")))
                }
                "/api/app/v1/notes/archived" -> {
                    restoreBody.complete((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())
                    respond(CoreJson.encodeToString(archived.copy(state = "NORMAL", sourceHash = "restored")))
                }
                "/api/app/v1/notes/stale" -> {
                    if (request.method == HttpMethod.Get) respond(CoreJson.encodeToString(stale.copy(sourceHash = "current")))
                    else {
                        staleBody.complete((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())
                        respond("""{"error":{"code":"SOURCE_CHANGED","message":"Note changed"}}""", HttpStatusCode.Conflict)
                    }
                }
                else -> error(request.url.encodedPath)
            }
        })
        try {
            val restored = CompletableDeferred<Note>()
            val refreshed = CompletableDeferred<Note>()
            val failure = CompletableDeferred<String>()
            val controller = NoteStateActions({ repository }, { account }, { core }, scope, { name, _, note ->
                if (name == archived.name && note != null) restored.complete(note)
                if (name == stale.name && note != null) refreshed.complete(note)
            }, { code, _ -> if (code != "NOTE_ARCHIVED") failure.complete(code) }, {})
            controller.change(other)
            withTimeout(5_000) { otherStarted.await() }
            controller.change(archived)
            controller.change(stale)
            assertEquals("NORMAL", withTimeout(5_000) { restored.await() }.state)
            assertEquals("""{"source_hash":"archive-response-hash","state":"NORMAL"}""", restoreBody.await())
            assertEquals("NOTE_STATE_CONFLICT", withTimeout(5_000) { failure.await() })
            assertEquals("""{"source_hash":"stale-archive-response-hash","state":"NORMAL"}""", staleBody.await())
            assertEquals("restored", repository.localNote(account, archived.name)?.sourceHash)
            assertEquals("current", withTimeout(5_000) { refreshed.await() }.sourceHash)
            assertNull(repository.action(account, stale.name))
            assertNotNull(repository.action(account, other.name))
            resume.complete(Unit)
        } finally {
            resume.complete(Unit)
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close(); db.close(); folder.deleteRecursively()
        }
    }
}
