package io.github.fermin214.moerise.data

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import io.github.fermin214.moerise.domain.Note
import io.github.fermin214.moerise.presentation.NoteDetailController
import io.github.fermin214.moerise.presentation.NoteStateActions
import io.github.fermin214.moerise.presentation.SearchController
import io.github.fermin214.moerise.presentation.SearchPage
import io.github.fermin214.moerise.presentation.SearchQuery
import io.github.fermin214.moerise.presentation.SearchSemantic
import io.github.fermin214.moerise.presentation.timelineEntries
import io.github.fermin214.moerise.presentation.withoutDeleting
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class SearchRecoveryTest {
    @Test
    fun queuedCreatesAndEditsShareOneEffectiveViewAcrossFilters() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-search-local-writes").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val key = "https://notes.example\u0000instance\u0000users/owner"
        val original = Note("instance", "memos/edit", "old #removed", "NORMAL", "hash",
            createTime = "2026-11-14T10:00:00Z", tags = listOf("removed"))
        try {
            repo.recordLocalNote(key, original)
            val edit = repo.restore(key, original).draft
            repo.submit(edit.copy(content = "new keyword #added", revision = 1))
            val home = repo.restore(key).draft
            val draft = repo.submit(home.copy(content = "new keyword #added\n\n#created", revision = 1)).frozen
            val day = java.time.Instant.ofEpochMilli(draft.createdAt).atZone(java.time.ZoneOffset.UTC).toLocalDate().toString()
            val month = day.take(7)
            val newNames = listOf(draft.noteName, original.name)
            suspend fun find(query: SearchQuery) = repo.localSearch(key, query, "UTC", 20, 0).first.map { it.name }
            assertEquals(newNames, find(SearchQuery(text = "keyword", tags = setOf("added"))))
            assertEquals(listOf(draft.noteName), find(SearchQuery(date = day, tags = setOf("created"))))
            assertTrue(find(SearchQuery(tags = setOf("removed"))).isEmpty())
            assertEquals(listOf("added" to 2, "created" to 1), repo.localTagPage(key, "NORMAL").tags.map { it.tag to it.count })
            assertEquals(listOf("added", "created"), repo.localWritingTags(key).map { it.tag })
            assertTrue(repo.localCalendarPage(key, "NORMAL", month, "UTC").days.any { it.date == day && it.count == 1 })
            val projected = requireNotNull(repo.effectiveNote(key, draft.noteName))
            repo.changeQueuedState(key, projected, "ARCHIVED", "later")
            assertEquals(listOf(draft.noteName), find(SearchQuery(state = "ARCHIVED", tags = setOf("added"))))
            assertEquals(original.name, repo.localWalkNote(key, emptyList())?.name)
            repo.queueDeletion(key, requireNotNull(repo.effectiveNote(key, original.name)))
            assertNull(repo.localWalkNote(key, emptyList()))
            assertTrue(repo.localTagPage(key, "NORMAL").tags.isEmpty())
        } finally { db.close(); folder.deleteRecursively() }
    }

    @Test
    fun rankedSearchRemovesDeletedReplicaHitsAndRetainsCoreOnlyHits() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-search-delete-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val origin = "https://notes.example"
        val key = "$origin\u0000one\u0000users/owner"
        val deleted = Note("one", "memos/deleted", "待删除", "NORMAL", "before", revision = 1)
        val coreOnly = deleted.copy(name = "memos/core-only", content = "尚未同步")
        val removed = AtomicBoolean()
        val refreshing = Channel<Unit>(Channel.CONFLATED)
        val release = Channel<Unit>(Channel.CONFLATED)
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath.substringAfter("/api/app/v1")) {
                "/session" -> respond("""{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
                "/search" -> {
                    val mode = CoreJson.parseToJsonElement(request.body.toByteArray().decodeToString())
                        .jsonObject.getValue("mode").jsonPrimitive.content
                    val notes = if (removed.get()) {
                        refreshing.send(Unit)
                        release.receive()
                        listOf(coreOnly)
                    } else listOf(deleted, coreOnly)
                    respond(CoreJson.encodeToString(SearchPage(notes, "cursor", mode, SearchSemantic(used = true))))
                }
                "/notes/deleted" -> {
                    assertEquals(HttpMethod.Delete, request.method)
                    removed.set(true)
                    respond("", HttpStatusCode.NoContent)
                }
                else -> error("Unexpected request: ${request.url.encodedPath}")
            }
        })
        try {
            db.dao().putSyncState(SyncStateEntity(key, "cursor", "generation", true, 1))
            val search = SearchController({ core }, { key }, scope, repository = { repo })
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                repo.projection.drop(1).collect {
                    search.projectionChanged(key, refreshRanked = true)
                }
            }
            for (mode in listOf("semantic", "hybrid")) {
                removed.set(false)
                search.change(SearchQuery(text = "相关内容", mode = mode))
                search.search()
                assertEquals(listOf(deleted, coreOnly), withTimeout(10_000) { search.state.first { !it.loading } }.notes)
                assertTrue(search.state.value.replicaHashes.isEmpty())
                repo.recordLocalNote(key, deleted)
                val aligned = withTimeout(10_000) { search.state.first { it.hasReplicaVersion(deleted) } }
                assertEquals(listOf(deleted, coreOnly), aligned.notes)
                assertFalse(aligned.hasReplicaVersion(coreOnly))
                val detail = NoteDetailController({ repo }, { key }, { core }, scope)
                detail.delete(deleted)
                withTimeout(10_000) { detail.state.first { !it.busy } }
                assertNull(repo.localNote(key, deleted.name))
                withTimeout(10_000) { refreshing.receive() }
                assertEquals(listOf(coreOnly), search.state.value.notes)
                assertTrue(search.state.value.replicaHashes.isEmpty())
                release.send(Unit)
                assertEquals(listOf(coreOnly), withTimeout(10_000) { search.state.first { !it.loading } }.notes)
            }
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun rankedSearchOffersKeepWhenTheReplicaMatchesAndReportsAStaleClick() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-ranked-keep-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val origin = "https://notes.example"
        val key = "$origin\u0000one\u0000users/owner"
        val modes = listOf("semantic", "hybrid")
        val hits = modes.associateWith { mode -> Note("one", "memos/$mode", "已珍藏", "NORMAL", "kept", revision = 2, pinned = true) }
        val notices = Channel<String>(Channel.UNLIMITED)
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath.substringAfter("/api/app/v1")) {
                "/session" -> respond("""{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
                "/search" -> {
                    val mode = CoreJson.parseToJsonElement(request.body.toByteArray().decodeToString())
                        .jsonObject.getValue("mode").jsonPrimitive.content
                    respond(CoreJson.encodeToString(SearchPage(listOf(hits.getValue(mode)), mode = mode, semantic = SearchSemantic(used = true))))
                }
                else -> error("Unexpected request: ${request.url.encodedPath}")
            }
        })
        try {
            val search = SearchController({ core }, { key }, scope, repository = { repo })
            val actions = NoteStateActions({ repo }, { key }, { null }, scope,
                onNotice = { code, _ -> notices.trySend(code) }, onRefresh = {})
            for (mode in modes) {
                val hit = hits.getValue(mode)
                repo.recordLocalNote(key, hit.copy(pinned = false, sourceHash = "before", revision = 1))
                search.change(SearchQuery(text = "相关内容", mode = mode))
                search.search()
                val loaded = withTimeout(10_000) { search.state.first { !it.loading } }
                assertEquals(listOf(hit), loaded.notes)
                assertFalse(loaded.hasReplicaVersion(hit))

                repo.recordLocalNote(key, hit)
                search.projectionChanged(key, refreshRanked = false)
                val aligned = search.state.value
                val clicked = aligned.notes.single()
                assertTrue(aligned.hasReplicaVersion(clicked))

                val newer = hit.copy(sourceHash = "after", revision = 3)
                repo.recordLocalNote(key, newer)
                actions.togglePinned(clicked)
                assertEquals("NOTE_STATE_CONFLICT", withTimeout(10_000) { notices.receive() })
                assertNull(repo.action(key, clicked.name))
                assertEquals(newer, repo.effectiveNote(key, clicked.name))
            }
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            notices.close()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun confirmedDeletionRemovesRankedHitsWithoutAReplicaRowOrSearchRefresh() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-core-hit-delete-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val origin = "https://notes.example"
        val key = "$origin\u0000one\u0000users/owner"
        val target = Note("one", "memos/core-only", "仅服务端命中", "NORMAL", "target", revision = 1)
        val sibling = target.copy(name = "memos/sibling", content = "保留的命中", sourceHash = "sibling")
        val sent = Channel<Unit>(Channel.CONFLATED)
        val acknowledge = Channel<Unit>(Channel.CONFLATED)
        var searches = 0
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath.substringAfter("/api/app/v1")) {
                "/session" -> respond("""{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
                "/search" -> {
                    searches++
                    val mode = CoreJson.parseToJsonElement(request.body.toByteArray().decodeToString())
                        .jsonObject.getValue("mode").jsonPrimitive.content
                    respond(CoreJson.encodeToString(SearchPage(listOf(target, sibling), "cursor", mode, SearchSemantic(used = true))))
                }
                "/notes/core-only" -> {
                    assertEquals(HttpMethod.Delete, request.method)
                    sent.send(Unit)
                    acknowledge.receive()
                    respond("", HttpStatusCode.NoContent)
                }
                else -> error("Unexpected request: ${request.url.encodedPath}")
            }
        })
        try {
            db.dao().putSyncState(SyncStateEntity(key, "cursor", "generation", true, 1))
            val search = SearchController({ core }, { key }, scope, repository = { repo })
            val detail = NoteDetailController({ repo }, { key }, { core }, scope, awaitDeletionProjection = { owner, name ->
                search.projectionChanged(owner, refreshRanked = false, deletedName = name)
            })
            for (mode in listOf("semantic", "hybrid")) {
                search.change(SearchQuery(text = "相关内容", mode = mode))
                search.search()
                assertEquals(listOf(target, sibling), withTimeout(10_000) { search.state.first { !it.loading } }.notes)
                assertNull(repo.localNote(key, target.name))
                detail.delete(target)
                withTimeout(10_000) { sent.receive() }
                assertEquals(listOf(sibling.name),
                    timelineEntries(search.state.value.notes, emptyList()).withoutDeleting(detail.state.value).map { it.key })
                acknowledge.send(Unit)
                withTimeout(10_000) { detail.state.first { !it.busy } }
                assertEquals(listOf(sibling), search.state.value.notes)
                assertEquals("", search.state.value.next)
            }
            assertEquals(2, searches)
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun deletionReceiptRestartsTheNewRankedQueryWhileItsOldResponseIsPending() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-search-restart-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val origin = "https://notes.example"
        val key = "$origin\u0000one\u0000users/owner"
        val target = Note("one", "memos/deleted", "旧搜索命中", "NORMAL", "target", revision = 1)
        val current = target.copy(name = "memos/current", content = "新搜索命中", sourceHash = "current")
        val deleteSent = CompletableDeferred<Unit>()
        val acknowledge = CompletableDeferred<Unit>()
        val searchSent = List(2) { CompletableDeferred<Unit>() }
        val responses = List(2) { CompletableDeferred<Unit>() }
        val staleResponseSent = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath.substringAfter("/api/app/v1")) {
                "/session" -> respond("""{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
                "/search" -> {
                    val body = CoreJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    val result = if (body.getValue("query").jsonPrimitive.content == "old") target else {
                        assertEquals("new", body.getValue("query").jsonPrimitive.content)
                        assertEquals("", body.getValue("page_token").jsonPrimitive.content)
                        val attempt = attempts.getAndIncrement()
                        searchSent[attempt].complete(Unit)
                        if (attempt == 0) {
                            withContext(NonCancellable) { responses[attempt].await() }
                            staleResponseSent.complete(Unit)
                            target
                        } else {
                            responses[attempt].await()
                            current
                        }
                    }
                    respond(CoreJson.encodeToString(SearchPage(listOf(result), "", "hybrid", SearchSemantic(used = true))))
                }
                "/notes/deleted" -> {
                    assertEquals(HttpMethod.Delete, request.method)
                    deleteSent.complete(Unit)
                    acknowledge.await()
                    respond("", HttpStatusCode.NoContent)
                }
                else -> error("Unexpected request: ${request.url.encodedPath}")
            }
        })
        try {
            val search = SearchController({ core }, { key }, scope, repository = { repo })
            val detail = NoteDetailController({ repo }, { key }, { core }, scope, awaitDeletionProjection = { owner, name ->
                search.projectionChanged(owner, refreshRanked = false, deletedName = name)
            })
            search.change(SearchQuery(text = "old", mode = "hybrid"))
            search.search()
            assertEquals(listOf(target), withTimeout(10_000) { search.state.first { !it.loading } }.notes)
            detail.delete(target)
            withTimeout(10_000) { deleteSent.await() }
            val query = SearchQuery(text = "new", mode = "hybrid")
            search.change(query)
            search.search()
            withTimeout(10_000) { searchSent[0].await() }
            acknowledge.complete(Unit)
            withTimeout(10_000) { searchSent[1].await() }
            assertFalse(staleResponseSent.isCompleted)
            assertTrue(search.state.value.loading)
            responses[1].complete(Unit)
            assertEquals(listOf(current), withTimeout(10_000) { search.state.first { !it.loading } }.notes)
            responses[0].complete(Unit)
            withTimeout(10_000) { staleResponseSent.await() }
            assertEquals(query, search.state.value.query)
            assertEquals(listOf(current), search.state.value.notes)
        } finally {
            responses.forEach { it.complete(Unit) }
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun rankedSearchKeepsCoreHitsAndUsesOnlyNewerLocalNotes() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-search-replica-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val origin = "https://notes.example"
        val key = "$origin\u0000one\u0000users/owner"
        val coreOnly = Note("one", "memos/core-only", "新笔记", "NORMAL", "new",
            tags = listOf("新标签"), revision = 1)
        val coreNewer = coreOnly.copy(name = "memos/core-newer", content = "刚更新", revision = 2)
        val localNewerHit = coreOnly.copy(name = "memos/local-newer")
        val localNewer = localNewerHit.copy(content = "本地刚确认", sourceHash = "edited", revision = 2)
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) {
                respond("""{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
            } else {
                val parameters = CoreJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                val mode = parameters.getValue("mode").jsonPrimitive.content
                respond(CoreJson.encodeToString(SearchPage(listOf(coreOnly, coreNewer, localNewerHit),
                    "next-$mode", mode, SearchSemantic(used = true))))
            }
        })
        try {
            db.dao().putSyncState(SyncStateEntity(key, "cursor", "generation", true, 1))
            repo.recordLocalNote(key, coreNewer.copy(content = "旧正文", sourceHash = "old", tags = listOf("旧标签"), revision = 1))
            repo.recordLocalNote(key, localNewer)
            val search = SearchController({ core }, { key }, scope, repository = { repo })
            for (mode in listOf("semantic", "hybrid")) {
                search.change(SearchQuery(text = "相关内容", mode = mode, tags = setOf("新标签")))
                search.search()
                val loaded = withTimeout(10_000) { search.state.first { !it.loading } }
                assertNull(loaded.error)
                assertEquals(listOf(coreOnly, coreNewer, localNewer), loaded.notes)
                assertEquals("next-$mode", loaded.next)
            }
            assertNull(repo.localNote(key, coreOnly.name))
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun changedQueryDoesNotReuseCursorAndExpiredCursorKeepsResultsForRefresh() = runBlocking<Unit> {
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val key = "https://notes.example\u0000one\u0000users/owner"
        val requests = CopyOnWriteArrayList<JsonObject>()
        val oldArrived = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val oldEnded = CompletableDeferred<Unit>()
        val engine = MockEngine { request ->
            when (request.url.encodedPath.substringAfter("/api/app/v1")) {
                "/session" -> respond("""{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2027-01-01T00:00:00Z","csrf_token":"token"}""")
                "/search" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    val parameters = CoreJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    requests += parameters
                    val query = parameters.getValue("query").jsonPrimitive.content
                    if (query == "old") {
                        oldArrived.complete(Unit)
                        withContext(NonCancellable) { releaseOld.await() }
                        oldEnded.complete(Unit)
                    }
                    if (parameters["page_token"]?.jsonPrimitive?.content == "cursor") {
                        respond("""{"error":{"code":"INVALID_PAGE_TOKEN"}}""", HttpStatusCode.UnprocessableEntity)
                    } else respond("""{"mode":"hybrid","semantic":{"used":true},"notes":[{"instance_id":"one","name":"memos/$query","content":"$query","state":"NORMAL","source_hash":"hash"}],"next_page_token":"cursor"}""")
                }
                else -> error("Unexpected request: ${request.url.encodedPath}")
            }
        }
        val core = CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), engine)
        try {
            val controller = SearchController({ core }, { key }, scope)
            withContext(dispatcher) { controller.change(SearchQuery(text = "old", mode = "hybrid")); controller.search() }
            withTimeout(10_000) { oldArrived.await() }
            withContext(dispatcher) {
                controller.change(SearchQuery(text = "new", mode = "hybrid", tags = setOf("C++"), date = "2026-11-14"))
                controller.search()
            }
            withTimeout(10_000) { controller.state.first { !it.loading && it.notes.firstOrNull()?.name == "memos/new" } }
            releaseOld.complete(Unit)
            withTimeout(10_000) { oldEnded.await() }
            assertEquals("memos/new", controller.state.value.notes.single().name)
            withContext(dispatcher) { controller.search(true) }
            withTimeout(10_000) { controller.state.first { !it.loading && it.error != null } }
            assertEquals("INVALID_PAGE_TOKEN", controller.state.value.error)
            assertEquals("memos/new", controller.state.value.notes.single().name)
            withContext(dispatcher) { controller.search() }
            withTimeout(10_000) { controller.state.first { !it.loading && it.error == null } }
            assertEquals("", requests.last().getValue("page_token").jsonPrimitive.content)
            assertEquals(listOf("C++"), requests.last().getValue("tags").jsonArray.map { it.jsonPrimitive.content })
            assertEquals("2026-11-14", requests.last().getValue("date").jsonPrimitive.content)
        } finally {
            releaseOld.complete(Unit)
            scope.cancel(); core.close(); dispatcher.close()
        }
    }
}
