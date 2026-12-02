package io.github.fermin214.moerise.data

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import io.github.fermin214.moerise.presentation.*
import io.github.fermin214.moerise.domain.Note
import io.github.fermin214.moerise.domain.SyncNotesResponse
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class DiscoveryRecoveryTest {
    private val identity = """{"instance_id":"one","user":{"name":"users/owner"},"timezone":"Pacific/Kiritimati","expires_at":"2027-01-01T00:00:00Z","csrf_token":"token"}"""
    private val key = "https://notes.example\u0000one\u0000users/owner"
    private fun note(name: String) = """{"instance_id":"one","name":"memos/$name","content":"$name","state":"NORMAL","source_hash":"hash-$name"}"""

    @Test
    fun offlineColdWalkVisitsEachLocalNoteAndReplaysHistory() = runBlocking<Unit> {
        val folder = java.nio.file.Files.createTempDirectory("offline-walk-").toFile()
        val path = folder.resolve("data.sqlite3").absolutePath
        var db = testDatabase(path)
        var repo = NoteRepository(db)
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            for (index in 1..8) repo.recordLocalNote(key, CoreJson.decodeFromString(note("note$index")))
            repo.recordLocalNote("other-account", CoreJson.decodeFromString(note("foreign")))
            db.close()
            db = testDatabase(path)
            repo = NoteRepository(db)
            val walk = WalkController({ null }, { key }, scope, repository = { repo }, online = { false })
            withContext(dispatcher) { walk.visible(true) }
            withTimeout(10_000) { walk.state.first { it.result?.path?.size == 1 } }
            assertTrue(walk.state.value.offline)
            for (count in 2..8) {
                withContext(dispatcher) { walk.next() }
                withTimeout(10_000) { walk.state.first { it.result?.path?.size == count } }
            }
            withContext(dispatcher) { walk.next() }
            withTimeout(10_000) { walk.state.first { it.result?.exhausted == true } }
            assertEquals(8, walk.state.value.result!!.path.distinct().size)
            assertFalse("memos/foreign" in walk.state.value.result!!.path)
            withContext(dispatcher) { walk.previous() }
            assertEquals(6, walk.state.value.cursor)
            withContext(dispatcher) { walk.next() }
            assertEquals(7, walk.state.value.cursor)
            assertTrue(walk.state.value.result!!.exhausted)
            withContext(dispatcher) { walk.start() }
            withTimeout(10_000) { walk.state.first { it.result?.path?.size == 1 } }
            assertEquals(1, walk.state.value.history.size)
            withContext(dispatcher) { walk.clear() }
            assertTrue(walk.state.value.history.isEmpty())
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin(); db.close(); dispatcher.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun restoredOfflineAccountActivatesWalkAndBoughFromMobileNavigation() = runBlocking<Unit> {
        val folder = java.nio.file.Files.createTempDirectory("offline-discovery-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val secrets = MemorySecrets()
        val profile = ConnectionProfile("http://127.0.0.1:1", "http://127.0.0.1:1\u0000one\u0000users/owner", "one", "users/owner", "Owner", "UTC")
        secrets.write("selected-profile", CoreJson.encodeToString(profile))
        val body = javaClass.getResourceAsStream("/contracts/map/ready.json")!!.bufferedReader().use { it.readText() }
        for (index in 1..6) repo.recordLocalNote(profile.accountKey, CoreJson.decodeFromString(note("note$index")))
        repo.putCachedSnapshot(profile.accountKey, boughCacheKind, body)
        val session = SessionController(secrets, true, scope)
        try {
            val mobile = MobileController(session, { repo }, scope)
            withTimeout(10_000) { session.state.first { !it.loading && it.profile != null } }
            assertFalse(session.state.value.connected)
            withContext(dispatcher) { mobile.page("walk") }
            withTimeout(10_000) { mobile.walk.state.first { it.result?.path?.size == 1 } }
            withContext(dispatcher) { mobile.page("map"); mobile.stars.size(800.0, 600.0, 1.0) }
            withTimeout(10_000) { mobile.stars.state.first { it.snapshot != null } }
            assertEquals(1, mobile.stars.state.value.snapshot!!.points.size)
            withContext(dispatcher) { mobile.page("home") }
        } finally {
            withContext(dispatcher) { session.close() }
            scope.coroutineContext[Job]!!.cancelAndJoin(); db.close(); dispatcher.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun noteTimestampUsesTheServiceTimeZone() {
        val instant = "2026-11-14T20:00:00Z"
        for (english in listOf(true, false)) {
            assertEquals("2026-11-15 10:00", displayNoteDate(instant, "Pacific/Kiritimati", english))
            assertEquals("2026-11-14 20:00", displayNoteDate(instant, "UTC", english))
        }
    }

    @Test
    fun reviewKeepsItsSelectionAndUsesTheLatestReplicaBody() = reviewUsesLatestReplicaBody(versioned = true)

    @Test
    fun unversionedReviewUpdatesItsBodyByUpdateTime() = reviewUsesLatestReplicaBody(versioned = false)

    private fun reviewUsesLatestReplicaBody(versioned: Boolean) = runBlocking<Unit> {
        val folder = java.nio.file.Files.createTempDirectory("moerise-review-replica-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val original = CoreJson.decodeFromString<Note>(note("a")).copy(
            revision = if (versioned) 1 else 0, updateTime = "2026-11-14T20:00:00.000001+00:00")
        val item = ReviewItem(original.name, original.sourceHash, "2026-11-14T20:00:00Z", false, original)
        val batch = ReviewBatch("batch", "2026-11-15", "UTC", listOf(item))
        val updated = original.copy(content = "更新后的正文", revision = if (versioned) 2 else 0,
            updateTime = "2026-11-14T20:00:00.000002Z")
        try {
            repo.putCachedSnapshot(key, "review", CoreJson.encodeToString(batch))
            repo.recordLocalNote(key, updated)
            val review = ReviewController({ null }, { key }, scope, repository = { repo })
            review.visible(true)
            val loaded = withTimeout(10_000) { review.state.first { it.batch != null } }
            assertEquals(listOf(item.copy(note = updated)), loaded.batch?.items)
            val newer = updated.copy(content = "再次更新", revision = if (versioned) 3 else 0,
                updateTime = "2026-11-14T20:00:00.000003Z")
            repo.recordLocalNote(key, newer)
            review.projectionChanged(key)
            assertEquals(listOf(item.copy(note = newer)), review.state.value.batch?.items)
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun reviewAfterResetKeepsItsSelectionAndShowsTheRestoredBody() = runBlocking<Unit> {
        val folder = java.nio.file.Files.createTempDirectory("moerise-review-reset-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val current = CoreJson.decodeFromString<Note>(note("a")).copy(content = "恢复前", revision = 8)
        val restored = current.copy(content = "备份正文", sourceHash = "backup", revision = 1)
        val missing = current.copy(name = "memos/only-before-reset")
        fun item(note: Note) = ReviewItem(note.name, note.sourceHash, "2026-11-14T20:00:00Z", false, note)
        val batch = ReviewBatch("batch", "2026-11-15", "UTC", listOf(item(missing), item(current)))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val origin = "https://notes.example"
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath.substringAfter("/api/app/v1")) {
                "/session" -> respond(identity)
                "/reviews/daily" -> {
                    started.complete(Unit)
                    release.await()
                    respond(CoreJson.encodeToString(batch))
                }
                "/sync/notes" -> respond(CoreJson.encodeToString(SyncNotesResponse("reset", listOf(restored),
                    nextCursor = "after", syncGeneration = "backup")))
                else -> error("Unexpected request: ${request.url.encodedPath}")
            }
        })
        try {
            db.dao().putSyncState(SyncStateEntity(key, "before", "original", true, 1))
            repo.recordLocalNote(key, current)
            repo.recordLocalNote(key, missing)
            repo.putCachedSnapshot(key, "review", CoreJson.encodeToString(batch))
            val review = ReviewController({ core }, { key }, scope, repository = { repo })
            review.visible(true)
            withTimeout(10_000) { started.await() }
            assertEquals(batch, review.state.value.batch)
            review.select(1)
            assertEquals(SyncNotesOutcome.UPDATED, repo.syncNotes(key, core))
            review.projectionChanged(key)
            val expected = batch.copy(items = listOf(item(missing).copy(unavailable = true, note = null),
                item(current).copy(note = restored)))
            assertEquals(expected, review.state.value.batch)
            assertEquals(1, review.state.value.position)
            assertNull(repo.readCachedSnapshot(key, "review"))
            release.complete(Unit)
            withTimeout(10_000) { review.state.first { !it.loading } }
            assertEquals(expected, review.state.value.batch)
            assertNull(repo.readCachedSnapshot(key, "review"))
        } finally {
            release.complete(Unit)
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun freshReviewBodyStaysVisibleWhileTheReplicaLags() = runBlocking<Unit> {
        val folder = java.nio.file.Files.createTempDirectory("moerise-review-fresh-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val original = CoreJson.decodeFromString<Note>(note("a")).copy(revision = 1)
        val fresh = original.copy(content = "Core 上的新正文", sourceHash = "edited", revision = 2)
        val item = ReviewItem(original.name, original.sourceHash, "2026-11-14T20:00:00Z", false, fresh)
        val batch = ReviewBatch("batch", "2026-11-15", "UTC", listOf(item))
        val origin = "https://notes.example"
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath.substringAfter("/api/app/v1")) {
                "/session" -> respond(identity)
                "/reviews/daily" -> respond(CoreJson.encodeToString(batch))
                else -> error("Unexpected request: ${request.url.encodedPath}")
            }
        })
        try {
            db.dao().putSyncState(SyncStateEntity(key, "cursor", "generation", true, 1))
            repo.recordLocalNote(key, original)
            val review = ReviewController({ core }, { key }, scope, repository = { repo })
            review.visible(true)
            val loaded = withTimeout(10_000) { review.state.first { !it.loading && it.batch != null } }
            assertEquals(batch, loaded.batch)
            review.projectionChanged(key)
            assertEquals(batch, review.state.value.batch)
            assertEquals(original, repo.localNote(key, original.name))
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun reviewUsesServiceDatePreservesPositionAndDiscardsAccountResponse() = runBlocking<Unit> {
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        val warmed = CompletableDeferred<List<String>>()
        val calls = AtomicInteger()
        val engine = MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) respond(identity)
            else {
                assertEquals("/api/app/v1/reviews/daily", request.url.encodedPath)
                if (calls.incrementAndGet() == 3) {
                    arrived.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    ended.complete(Unit)
                }
                respond("""{"id":"batch","date":"2026-11-15","timezone":"Pacific/Kiritimati","items":[{"name":"memos/a","selected_source_hash":"old","selected_at":"2026-11-14T20:00:00Z","unavailable":false,"note":${note("a")}},{"name":"memos/deleted","selected_source_hash":"old","selected_at":"2026-11-14T20:00:00Z","unavailable":true}]}""")
            }
        }
        val core = CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), engine)
        try {
            val review = ReviewController({ core }, { key }, scope, preheatImages = { _, notes -> warmed.complete(notes.map { it.name }) })
            withContext(dispatcher) { review.visible(true) }
            withTimeout(10_000) { review.state.first { !it.loading && it.batch != null } }
            assertEquals(listOf("memos/a"), withTimeout(10_000) { warmed.await() })
            assertEquals("2026-11-15", review.state.value.batch?.date)
            assertEquals("Pacific/Kiritimati", review.state.value.batch?.timezone)
            assertTrue(review.state.value.batch!!.items[1].unavailable)
            withContext(dispatcher) { review.select(1); review.visible(false); review.visible(true) }
            withTimeout(10_000) { review.state.first { !it.loading } }
            assertEquals(1, review.state.value.position)
            withContext(dispatcher) { review.refresh() }
            withTimeout(10_000) { arrived.await() }
            withContext(dispatcher) { review.clear() }
            release.complete(Unit)
            withTimeout(10_000) { ended.await() }
            assertNull(review.state.value.batch)
            assertFalse(review.state.value.loading)
        } finally { release.complete(Unit); scope.cancel(); core.close(); dispatcher.close() }
    }

    @Test
    fun walkUsesExactPathSerializesRequestsAndNeverRetriesOnReturn() = runBlocking<Unit> {
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val requests = CopyOnWriteArrayList<JsonObject>()
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val endArrived = CompletableDeferred<Unit>()
        val endRelease = CompletableDeferred<Unit>()
        val endEnded = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val engine = MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) respond(identity)
            else if (request.url.encodedPath.endsWith("/notes")) {
                assertEquals(HttpMethod.Get, request.method)
                assertEquals("NORMAL", request.url.parameters["state"])
                respond("""{"notes":[],"next_page_token":""}""")
            }
            else {
                assertTrue(request.url.encodedPath.endsWith("/walks/start") || request.url.encodedPath.endsWith("/walks/next"))
                assertEquals("https://notes.example", request.headers[HttpHeaders.Origin])
                assertEquals("token", request.headers["X-CSRF-Token"])
                val body = CoreJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                requests += body
                when (calls.incrementAndGet()) {
                    1 -> {
                        arrived.complete(Unit); release.await()
                        assertEquals(setOf("name"), body.keys)
                        respond("""{"mode":"continue","item":{"note":${note("a")}},"path":["memos/a"],"exhausted":false,"warnings":[]}""")
                    }
                    2 -> respond("""{"mode":"continue","item":{"note":${note("b")}},"path":["memos/a","memos/b"],"exhausted":false,"warnings":[]}""")
                    3 -> respond("""{"error":{"code":"INDEX_NOT_READY"}}""", HttpStatusCode.ServiceUnavailable)
                    4 -> respond("""{"mode":"continue","item":{"note":${note("b")}},"path":["memos/a","memos/b","memos/b"],"exhausted":false,"warnings":[]}""")
                    5 -> respond("""{"mode":"continue","item":null,"path":["memos/a","memos/b"],"exhausted":true,"warnings":[]}""")
                    else -> {
                        endArrived.complete(Unit)
                        withContext(NonCancellable) { endRelease.await() }
                        endEnded.complete(Unit)
                        respond("""{"mode":"random","item":{"note":${note("a")}},"path":["memos/a"],"exhausted":false,"warnings":[]}""")
                    }
                }
            }
        }
        val core = CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), engine)
        try {
            val walk = WalkController({ core }, { key }, scope)
            withContext(dispatcher) { walk.start("memos/a"); walk.visible(true) }
            withTimeout(10_000) { arrived.await() }
            assertEquals(1, calls.get())
            release.complete(Unit)
            withTimeout(10_000) { walk.state.first { !it.loading && it.result != null } }
            withContext(dispatcher) { walk.next() }
            withTimeout(10_000) { walk.state.first { !it.loading && it.result?.item?.note?.name == "memos/b" } }
            withContext(dispatcher) { walk.previous(); walk.next() }
            assertEquals(2, calls.get())
            assertEquals("memos/a", walk.state.value.history.first().item?.note?.name)
            assertEquals(listOf("memos/a"), requests[1].getValue("path").jsonArray.map { it.jsonPrimitive.content })
            withContext(dispatcher) { walk.next() }
            withTimeout(10_000) { walk.state.first { !it.loading && it.error == "INDEX_NOT_READY" } }
            assertEquals(listOf("memos/a", "memos/b"), walk.state.value.result?.path)
            withContext(dispatcher) { walk.visible(false); walk.visible(true) }
            assertEquals(3, calls.get())
            withContext(dispatcher) { walk.retry() }
            withTimeout(10_000) { walk.state.first { !it.loading && it.error == "WALK_RESPONSE_INVALID" } }
            assertEquals(requests[2], requests[3])
            withContext(dispatcher) { walk.retry() }
            withTimeout(10_000) { walk.state.first { !it.loading && it.result?.exhausted == true } }
            assertEquals(requests[3], requests[4])
            assertNull(walk.state.value.retry)
            withContext(dispatcher) { walk.start() }
            withTimeout(10_000) { endArrived.await() }
            withContext(dispatcher) { walk.clear() }
            endRelease.complete(Unit)
            withTimeout(10_000) { endEnded.await() }
            assertNull(walk.state.value.result)
            assertNull(walk.state.value.retry)
            assertFalse(walk.state.value.loading)
        } finally {
            release.complete(Unit); endRelease.complete(Unit)
            scope.cancel(); core.close(); dispatcher.close()
        }
    }

    @Test
    fun walkPrefetchCachesNextAndCancelsOnEnd() = runBlocking<Unit> {
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val calls = AtomicInteger()
        val prefetchBStarted = CompletableDeferred<Unit>()
        val prefetchBReleased = CompletableDeferred<Unit>()
        val prefetchCStarted = CompletableDeferred<Unit>()
        val prefetchCReleased = CompletableDeferred<Unit>()
        val warmedNext = CompletableDeferred<Unit>()
        val releaseImage = CompletableDeferred<Unit>()
        val imageFinished = CompletableDeferred<Unit>()
        val warmCalls = AtomicInteger()
        val engine = MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) {
                respond(identity)
            } else if (request.url.encodedPath.endsWith("/notes")) {
                respond("""{"notes":[],"next_page_token":""}""")
            } else {
                assertTrue(request.url.encodedPath.endsWith("/walks/start") || request.url.encodedPath.endsWith("/walks/next"))
                when (calls.incrementAndGet()) {
                    1 -> respond("""{"mode":"continue","item":{"note":${note("a")}},"path":["memos/a"],"exhausted":false,"warnings":[]}""")
                    2 -> {
                        prefetchBStarted.complete(Unit)
                        prefetchBReleased.await()
                        respond("""{"mode":"continue","item":{"note":${note("b")}},"path":["memos/a","memos/b"],"exhausted":false,"warnings":[]}""")
                    }
                    else -> {
                        prefetchCStarted.complete(Unit)
                        prefetchCReleased.await()
                        respond("""{"mode":"continue","item":{"note":${note("c")}},"path":["memos/a","memos/b","memos/c"],"exhausted":false,"warnings":[]}""")
                    }
                }
            }
        }
        val core = CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), engine)
        try {
            val walk = WalkController({ core }, { key }, scope, enablePrefetch = true, preheatImages = { _, notes ->
                if (notes.any { it.name == "memos/b" }) {
                    warmCalls.incrementAndGet()
                    warmedNext.complete(Unit)
                    releaseImage.await()
                    imageFinished.complete(Unit)
                }
            })
            withContext(dispatcher) {
                val seed = CoreJson.decodeFromString<io.github.fermin214.moerise.domain.Note>(note("a")).copy(content = "Cached body")
                walk.start(seed)
                assertEquals("Cached body", walk.state.value.result?.item?.note?.content)
                assertEquals(0, walk.state.value.cursor)
                assertEquals(0, calls.get())
                walk.visible(true)
            }
            withTimeout(10_000) { walk.state.first { !it.loading && it.result?.item?.note?.name == "memos/a" } }
            withTimeout(10_000) { prefetchBStarted.await() }
            prefetchBReleased.complete(Unit)
            withTimeout(10_000) { warmedNext.await() }
            withContext(dispatcher) { walk.next() }
            withTimeout(10_000) { walk.state.first { !it.loading && it.result?.item?.note?.name == "memos/b" } }
            withTimeout(10_000) { prefetchCStarted.await() }
            assertEquals(3, calls.get())
            assertEquals(1, warmCalls.get())
            releaseImage.complete(Unit)
            withTimeout(5_000) { imageFinished.await() }
            withContext(dispatcher) { walk.clear() }
            prefetchCReleased.complete(Unit)
            delay(50)
            assertNull(walk.state.value.result)
            assertEquals(3, calls.get())
        } finally {
            prefetchBReleased.complete(Unit)
            prefetchCReleased.complete(Unit)
            releaseImage.complete(Unit)
            scope.cancel()
            core.close()
            dispatcher.close()
        }
    }

    @Test
    fun initialWalkUsesOnlyTheOwnedPrefetchAndDoesNotPublishUntilNavigation() = runBlocking<Unit> {
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val calls = AtomicInteger()
        val started = kotlinx.coroutines.channels.Channel<Int>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val release = CompletableDeferred<Unit>()
        val engine = MockEngine { request ->
            when (request.url.encodedPath.substringAfter("/api/app/v1")) {
                "/session" -> respond(identity)
                "/walks/start" -> {
                    val call = calls.incrementAndGet()
                    started.send(call)
                    if (call == 1) withContext(NonCancellable) { release.await() }
                    respond("""{"mode":"random","item":{"note":${note("start-$call")}},"path":["memos/start-$call"],"exhausted":true,"warnings":[]}""")
                }
                else -> error("Unexpected request: ${request.url.encodedPath}")
            }
        }
        val core = CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), engine)
        try {
            val walk = WalkController({ core }, { key }, scope, enablePrefetch = true)
            withContext(dispatcher) { walk.prefetchInitial(); walk.prefetchInitial() }
            assertEquals(1, withTimeout(10_000) { started.receive() })
            assertNull(walk.state.value.result)
            assertFalse(walk.state.value.loading)
            withContext(dispatcher) { walk.invalidatePrefetch(); walk.prefetchInitial() }
            release.complete(Unit)
            assertEquals(2, withTimeout(10_000) { started.receive() })
            withContext(dispatcher) { walk.visible(true) }
            withTimeout(10_000) { walk.state.first { it.result != null } }
            assertEquals("memos/start-2", walk.state.value.result?.item?.note?.name)
            assertEquals(2, calls.get())
        } finally {
            release.complete(Unit)
            scope.cancel(); core.close(); dispatcher.close()
        }
    }

    @Test
    fun reenteringAndReconnectingCheckOnlyAKnownDisabledEmbedding() = runBlocking<Unit> {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val requests = mutableListOf<String>()
        val enabled = java.util.concurrent.atomic.AtomicBoolean()
        var online = true
        val origin = "https://notes.example"
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            val path = request.url.encodedPath.substringAfter("/api/app/v1")
            synchronized(requests) { requests += path }
            when (path) {
                "/session" -> respond(identity)
                "/models" -> respond("""{"embedding":{"enabled":${enabled.get()}}}""")
                "/walks/start" -> if (enabled.get()) respond(walkResult("opened"))
                    else respond("""{"error":{"code":"EMBEDDING_DISABLED"}}""", HttpStatusCode.ServiceUnavailable)
                else -> error(path)
            }
        })
        try {
            val walk = WalkController({ core }, { key }, scope, online = { online })
            fun walkRequests() = synchronized(requests) { requests.filter { it != "/session" } }
            walk.visible(true)
            withTimeout(10_000) { walk.state.first { it.embeddingEnabled == false } }
            assertEquals(listOf("/walks/start"), walkRequests())
            walk.visible(false)
            walk.visible(true)
            withTimeout(10_000) { while (walkRequests().size < 2) yield() }
            assertEquals(listOf("/walks/start", "/models"), walkRequests())
            walk.visible(false)
            enabled.set(true)
            walk.visible(true)
            withTimeout(10_000) { walk.state.first { it.result?.item?.note?.name == "memos/opened" } }
            assertEquals(listOf("/walks/start", "/models", "/models", "/walks/start"), walkRequests())

            enabled.set(false)
            walk.start()
            withTimeout(10_000) { walk.state.first { it.embeddingEnabled == false } }
            online = false
            walk.connectivityChanged()
            withTimeout(10_000) { walk.state.first { it.error == "NOTE_NOT_FOUND" } }
            enabled.set(true)
            online = true
            walk.connectivityChanged()
            withTimeout(10_000) { walk.state.first { it.result?.item?.note?.name == "memos/opened" } }
            assertEquals(listOf("/walks/start", "/models", "/walks/start"), walkRequests().takeLast(3))
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin(); core.close()
        }
    }

    @Test
    fun adoptingAnInFlightWalkFailureWaitsForAnExplicitRetry() = runBlocking<Unit> {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val origin = "https://notes.example"
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath.substringAfter("/api/app/v1")) {
                "/session" -> respond(identity)
                "/walks/start" -> if (calls.incrementAndGet() == 1) {
                    arrived.complete(Unit); release.await()
                    respond("""{"error":{"code":"REQUEST_TIMEOUT"}}""", HttpStatusCode.GatewayTimeout)
                } else respond(walkResult("retried"))
                else -> error(request.url.encodedPath)
            }
        })
        try {
            val walk = WalkController({ core }, { key }, scope, enablePrefetch = true)
            walk.prefetchInitial()
            withTimeout(10_000) { arrived.await() }
            walk.visible(true)
            assertTrue(walk.state.value.loading)
            release.complete(Unit)
            withTimeout(10_000) { walk.state.first { it.error == "REQUEST_TIMEOUT" && !it.loading } }
            assertEquals(1, calls.get())
            walk.retry()
            withTimeout(10_000) { walk.state.first { it.result?.item?.note?.name == "memos/retried" } }
            assertEquals(2, calls.get())
        } finally {
            release.complete(Unit)
            scope.coroutineContext[Job]!!.cancelAndJoin(); core.close()
        }
    }

    @Test
    fun replayingWalkHistoryDoesNotCancelEmbeddingRecoveryAndAFailedCheckCanRetry() = runBlocking<Unit> {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val checkArrived = CompletableDeferred<Unit>()
        val failCheck = CompletableDeferred<Unit>()
        val checks = AtomicInteger()
        val turns = AtomicInteger()
        val origin = "https://notes.example"
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath.substringAfter("/api/app/v1")) {
                "/session" -> respond(identity)
                "/walks/start" -> respond(walkResult("first", exhausted = false))
                "/walks/next" -> when (turns.incrementAndGet()) {
                    1 -> respond(walkResult("second", exhausted = false, prior = listOf("memos/first")))
                    2 -> respond("""{"error":{"code":"EMBEDDING_DISABLED"}}""", HttpStatusCode.ServiceUnavailable)
                    else -> respond(walkResult("third", prior = listOf("memos/first", "memos/second")))
                }
                "/models" -> if (checks.incrementAndGet() == 1) {
                    checkArrived.complete(Unit); failCheck.await()
                    respond("""{"error":{"code":"REQUEST_TIMEOUT"}}""", HttpStatusCode.GatewayTimeout)
                } else respond("""{"embedding":{"enabled":true}}""")
                else -> error(request.url.encodedPath)
            }
        })
        try {
            val walk = WalkController({ core }, { key }, scope)
            walk.visible(true)
            withTimeout(10_000) { walk.state.first { it.cursor == 0 } }
            walk.next()
            withTimeout(10_000) { walk.state.first { it.cursor == 1 } }
            walk.next()
            withTimeout(10_000) { walk.state.first { it.embeddingEnabled == false } }
            walk.visible(false)
            walk.visible(true)
            withTimeout(10_000) { checkArrived.await() }
            walk.previous()
            assertEquals(0, walk.state.value.cursor)
            failCheck.complete(Unit)
            withTimeout(10_000) { walk.state.first { it.embeddingCheckError == "REQUEST_TIMEOUT" } }
            assertEquals(1, checks.get())
            walk.checkEmbedding()
            withTimeout(10_000) { walk.state.first { it.embeddingEnabled == true } }
            assertNull(walk.state.value.embeddingCheckError)
            assertEquals(0, walk.state.value.cursor)
            walk.next()
            assertEquals(1, walk.state.value.cursor)
            walk.next()
            withTimeout(10_000) { walk.state.first { it.cursor == 2 } }
            assertEquals(2, checks.get())
            assertEquals(3, turns.get())
        } finally {
            failCheck.complete(Unit)
            scope.coroutineContext[Job]!!.cancelAndJoin(); core.close()
        }
    }

    @Test
    fun publishingASyncedDeletionInvalidatesInFlightWalkPrefetch() = verifySyncedDeletion(false)

    @Test
    fun publishingASyncedDeletionInvalidatesCompletedWalkPrefetch() = verifySyncedDeletion(true)

    private fun verifySyncedDeletion(prefetchCompleted: Boolean) = runBlocking<Unit> {
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val folder = java.nio.file.Files.createTempDirectory("walk-sync-deletion").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(database)
        val requests = AtomicInteger()
        val prefetchArrived = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val server = MockWebServer().apply {
            this.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                    "/api/app/v1/capabilities" -> MockResponse().setBody("""{"login_methods":["password"],"notes":"ready"}""")
                    "/api/app/v1/session" -> MockResponse().setBody(identity)
                    "/api/app/v1/sync/notes" -> MockResponse().setBody(CoreJson.encodeToString(
                        SyncNotesResponse("delta", deleted = listOf("memos/deleted"), nextCursor = "next", syncGeneration = "generation")))
                    "/api/app/v1/walks/start" -> if (requests.incrementAndGet() == 1) {
                        prefetchArrived.complete(Unit)
                        if (!prefetchCompleted) check(release.await(10, TimeUnit.SECONDS))
                        MockResponse().setBody(walkResult("deleted"))
                    } else MockResponse().setBody(walkResult("current"))
                    else -> MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        val origin = server.url("/").toString().removeSuffix("/")
        val account = "$origin\u0000one\u0000users/owner"
        val session = SessionController(MemorySecrets(), true, scope)
        try {
            database.dao().putSyncState(SyncStateEntity(account, "cursor", "generation", true, 1L))
            repository.recordLocalNote(account, CoreJson.decodeFromString<Note>(note("deleted")))
            val mobile = withContext(dispatcher) {
                MobileController(session, { repository }, scope, initialForeground = false).also {
                    session.login(origin, "owner", "password")
                }
            }
            withTimeout(10_000) { mobile.sync.state.first { it.lastSyncAt == 1L } }
            withTimeout(10_000) {
                mobile.timeline.state.first { it.fresh && it.notes.singleOrNull()?.name == "memos/deleted" }
            }
            val prefetch = withContext(dispatcher) { assertNotNull(mobile.walk.prefetchInitial()) }
            withTimeout(10_000) { prefetchArrived.await() }
            if (prefetchCompleted) {
                withTimeout(10_000) { prefetch.join() }
                assertFalse(prefetch.isCancelled)
            } else assertTrue(prefetch.isActive)
            assertNull(mobile.walk.state.value.result)
            assertTrue(withContext(dispatcher) { mobile.sync.synchronizeOnce(SyncTrigger.MANUAL) })
            assertNull(repository.localNote(account, "memos/deleted"))
            withTimeout(10_000) { mobile.timeline.state.first { it.fresh && it.notes.isEmpty() } }
            withContext(dispatcher) { mobile.walk.visible(true) }
            withTimeout(10_000) { mobile.walk.state.first { it.result?.item?.note?.name == "memos/current" } }
            assertEquals(listOf("memos/current"), mobile.walk.state.value.result?.path)
            assertEquals(2, requests.get())
        } finally {
            release.countDown()
            withContext(dispatcher) { session.close(); scope.coroutineContext[Job]!!.cancelAndJoin() }
            server.shutdown(); database.close(); folder.deleteRecursively(); dispatcher.close()
        }
    }

    private fun walkResult(name: String, exhausted: Boolean = true, prior: List<String> = emptyList()) =
        CoreJson.encodeToString(WalkResult(if (prior.isEmpty()) "random" else "continue",
            WalkHit(CoreJson.decodeFromString<Note>(note(name))), prior + "memos/$name", exhausted, emptyList()))
}
