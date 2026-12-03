package io.github.fermin214.moerise.data

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import io.github.fermin214.moerise.domain.Note
import io.github.fermin214.moerise.presentation.*
import io.ktor.client.engine.mock.*
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class StarMapRecoveryTest {
    @Test
    fun drawerRefreshIsSharedAndTheStaleTreeReturnsOnlyAfterTheEntryWindow() = runBlocking {
        val folder = Files.createTempDirectory("bough-entry-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scheduler = TestCoroutineScheduler()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        val key = "https://notes.example\u0000one\u0000users/owner"
        val pending = Channel<CompletableDeferred<String>>(Channel.UNLIMITED)
        val reads = AtomicInteger()
        val original = boughContract("ready")
        val ready = decodeBough(original)
        var online = true
        val core = CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath.removePrefix("/api/app/v1")) {
                "/session" -> respond("""{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"test"}""")
                "/map" -> {
                    val response = CompletableDeferred<String>()
                    reads.incrementAndGet()
                    pending.send(response)
                    respond(response.await())
                }
                else -> error("unexpected ${request.url}")
            }
        })
        val controller = StarMapController({ repo }, { core }, { key }, scope, online = { online })
        suspend fun advanceUntil(done: () -> Boolean) = withTimeout(10_000) {
            while (!done()) {
                scheduler.runCurrent()
                delay(1)
            }
        }
        suspend fun request(number: Int): CompletableDeferred<String> {
            advanceUntil { reads.get() == number }
            return withTimeout(10_000) { pending.receive() }
        }
        fun version(digit: String) = ready.copy(layoutVersion = digit.repeat(64))
        try {
            repo.putCachedSnapshot(key, boughCacheKind, original)
            repo.recordLocalNote(key, Note("one", "memos/fixture", "已同步正文", "NORMAL", "new-hash"))
            controller.restoreCache(key)
            controller.prefetch(true)
            val cold = request(1)
            controller.visible(true)
            controller.prefetch(false)
            assertTrue(controller.state.value.waitingForFresh)
            val restored = version("e")
            cold.complete(CoreJson.encodeToString(restored))
            advanceUntil { !controller.state.value.loading }
            assertEquals(restored, controller.state.value.snapshot)
            assertFalse(controller.state.value.waitingForFresh)

            controller.visible(false)
            controller.projectionChanged(key)
            scheduler.runCurrent()
            assertEquals(1, reads.get())
            online = false
            controller.connectivityChanged()
            controller.visible(true)
            assertEquals(restored, controller.state.value.snapshot)
            assertFalse(controller.state.value.waitingForFresh)
            assertFalse(controller.state.value.loading)
            controller.visible(false)
            online = true
            controller.connectivityChanged()

            controller.prefetch(true)
            val fast = request(2)
            controller.visible(true)
            controller.prefetch(false)
            assertTrue(controller.state.value.waitingForFresh)
            scheduler.advanceTimeBy(179)
            scheduler.runCurrent()
            assertTrue(controller.state.value.waitingForFresh)
            val newer = version("a")
            coroutineScope {
                val writerHeld = CompletableDeferred<Unit>()
                val releaseWriter = CompletableDeferred<Unit>()
                val writer = launch {
                    db.useWriterConnection { it.immediateTransaction {
                        writerHeld.complete(Unit)
                        releaseWriter.await()
                    } }
                }
                try {
                    withTimeout(10_000) { writerHeld.await() }
                    fast.complete(CoreJson.encodeToString(newer))
                    advanceUntil { controller.state.value.snapshot == newer }
                    assertFalse(controller.state.value.waitingForFresh)
                    assertTrue(controller.state.value.loading)
                    assertEquals(restored, decodeBough(assertNotNull(repo.readCachedSnapshot(key, boughCacheKind)).body))
                } finally {
                    releaseWriter.complete(Unit)
                    writer.join()
                }
            }
            advanceUntil { !controller.state.value.loading }
            assertEquals(newer, decodeBough(assertNotNull(repo.readCachedSnapshot(key, boughCacheKind)).body))
            assertEquals(2, reads.get())
            controller.visible(false)
            controller.visible(true)
            assertEquals(newer, controller.state.value.snapshot)
            assertFalse(controller.state.value.waitingForFresh)
            val reentered = version("f")
            request(3).complete(CoreJson.encodeToString(reentered))
            advanceUntil { !controller.state.value.loading }
            assertEquals(reentered, controller.state.value.snapshot)

            controller.visible(false)
            controller.projectionChanged(key)
            controller.prefetch(true)
            request(4).complete(CoreJson.encodeToString(reentered))
            advanceUntil { !controller.state.value.loading }
            controller.visible(true)
            controller.prefetch(false)
            assertFalse(controller.state.value.loading)
            assertEquals(4, reads.get())
            controller.visible(false)
            controller.projectionChanged(key)
            controller.visible(true)
            val slow = request(5)
            assertTrue(controller.state.value.waitingForFresh)
            scheduler.advanceTimeBy(180)
            scheduler.runCurrent()
            assertFalse(controller.state.value.waitingForFresh)
            assertEquals(reentered, controller.state.value.snapshot)
            val latest = version("b")
            slow.complete(CoreJson.encodeToString(latest))
            advanceUntil { !controller.state.value.loading }
            assertEquals(latest, controller.state.value.snapshot)

            controller.visible(false)
            controller.projectionChanged(key)
            controller.prefetch(true)
            val canceled = request(6)
            controller.prefetch(false)
            canceled.complete(original)
            scheduler.runCurrent()
            assertEquals(latest, controller.state.value.snapshot)
            assertEquals(latest, decodeBough(assertNotNull(repo.readCachedSnapshot(key, boughCacheKind)).body))
        } finally {
            scope.cancel()
            scheduler.runCurrent()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun disablingDeletesTheRoomSnapshotBeforeTheControllerIsCleared() = runBlocking {
        val folder = Files.createTempDirectory("bough-disabled-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scheduler = TestCoroutineScheduler()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        val key = "https://notes.example\u0000one\u0000users/owner"
        val disabled = boughContract("disabled")
        val core = CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath.removePrefix("/api/app/v1")) {
                "/session" -> respond("""{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"test"}""")
                "/map" -> respond(disabled)
                else -> error("unexpected ${request.url}")
            }
        })
        val controller = StarMapController({ repo }, { core }, { key }, scope)
        suspend fun advanceUntil(done: () -> Boolean) = withTimeout(10_000) {
            while (!done()) {
                scheduler.runCurrent()
                delay(1)
            }
        }
        try {
            repo.putCachedSnapshot(key, boughCacheKind, boughContract("ready"))
            controller.restoreCache(key)
            val parsed = scope.async(start = CoroutineStart.UNDISPATCHED) { controller.metrics.first { it.kind == "parse_ms" } }
            val cleared = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                controller.state.first { it.disabledReason == "stargazing" }
                controller.clear()
            }
            coroutineScope {
                val writerHeld = CompletableDeferred<Unit>()
                val releaseWriter = CompletableDeferred<Unit>()
                val writer = launch {
                    db.useWriterConnection { it.immediateTransaction {
                        writerHeld.complete(Unit)
                        releaseWriter.await()
                    } }
                }
                try {
                    withTimeout(10_000) { writerHeld.await() }
                    controller.visible(true)
                    advanceUntil { parsed.isCompleted }
                    assertFalse(cleared.isCompleted)
                } finally {
                    releaseWriter.complete(Unit)
                    writer.join()
                }
            }
            advanceUntil { cleared.isCompleted }
            assertEquals(StarMapState(), controller.state.value)
            assertNull(repo.readCachedSnapshot(key, boughCacheKind))
        } finally {
            scope.cancel()
            scheduler.runCurrent()
            core.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun oldRoomSnapshotAndInvalidCachedBoughRecoverOnFirstEntry() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("bough-cache-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val key = "https://notes.example\u0000one\u0000users/owner"
        val reads = AtomicInteger()
        val body = boughContract("ready")
        val core = CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath.removePrefix("/api/app/v1")) {
                "/session" -> respond("""{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"test"}""")
                "/map" -> { reads.incrementAndGet(); respond(body) }
                else -> error("unexpected ${request.url}")
            }
        })
        try {
            repo.putCachedSnapshot(key, "map", """{"status":"ready","algorithm":"umap-balanced-v1","points":[]}""")
            repo.putCachedSnapshot(key, boughCacheKind, """{"algorithm":"bough-v1","points":false}""")
            repo.recordLocalNote(key, Note("one", "memos/fixture", "离线正文", "NORMAL", "latest-hash"))
            val controller = StarMapController({ repo }, { core }, { key }, scope)
            withContext(dispatcher) { controller.size(800.0, 600.0, 1.0); controller.visible(true) }
            withTimeout(10_000) { controller.state.first { !it.loading && it.snapshot != null } }
            assertEquals(1, reads.get())
            assertNull(repo.readCachedSnapshot(key, "map"))
            assertEquals(body, repo.readCachedSnapshot(key, boughCacheKind)?.body)
            assertNotNull(controller.state.value.view)
            withContext(dispatcher) { controller.select("memos/fixture") }
            val reader = withTimeout(10_000) { controller.state.first { !it.reading && it.reader != null } }
            assertEquals("离线正文", reader.reader?.content)
            withContext(dispatcher) { controller.clear() }
            assertNull(controller.state.value.snapshot)
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
            db.close()
            dispatcher.close()
            folder.deleteRecursively()
        }
    }
}
