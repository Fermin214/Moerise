package io.github.fermin214.moerise.data

import io.github.fermin214.moerise.domain.Note
import io.github.fermin214.moerise.presentation.*
import io.ktor.client.engine.mock.*
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class StarMapRecoveryTest {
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
