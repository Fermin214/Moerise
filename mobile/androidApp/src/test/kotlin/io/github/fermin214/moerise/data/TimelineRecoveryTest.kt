package io.github.fermin214.moerise.data

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import io.github.fermin214.moerise.domain.*
import io.github.fermin214.moerise.presentation.TimelineController
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class TimelineRecoveryTest {
    @Test
    fun projectionCommittedDuringReadIsDeliveredAndHiddenAccountCannotReload() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-timeline-projection-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val account = "https://notes.example\u0000one\u0000users/owner"
        val first = Note("one", "memos/a", "A", "NORMAL", "hash-a")
        val latest = first.copy(content = "B", sourceHash = "hash-b")
        var canRead = true
        var updateDuringRead = true
        val timeline = TimelineController({ repo }, { null }, scope, visible = { canRead }, localPage = { repository, owner, state, size ->
            val page = repository.localNotesPage(owner, state, size, 0)
            if (updateDuringRead) {
                updateDuringRead = false
                repository.recordLocalNote(owner, latest)
            }
            page
        })
        try {
            db.dao().putSyncState(SyncStateEntity(account, "cursor", "generation", true, 1))
            repo.recordLocalNote(account, first)
            timeline.reset(account)
            timeline.refreshProjection()
            assertEquals(listOf(latest), timeline.state.value.notes)

            canRead = false
            timeline.reset(null)
            timeline.refreshProjection()
            timeline.more()
            assertTrue(timeline.state.value.notes.isEmpty())
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun firstLocalPageDistinguishesUnknownFromAnEmptySyncedReplica() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-timeline-startup-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val account = "https://notes.example\u0000one\u0000users/owner"
        val timeline = TimelineController({ repo }, { null }, scope)
        try {
            timeline.reset(account)
            timeline.refreshProjection()
            assertFalse(timeline.state.value.fresh)
            assertTrue(timeline.state.value.notes.isEmpty())

            timeline.reset(account)
            db.dao().putSyncState(SyncStateEntity(account, "cursor", "generation", true, 1))
            timeline.refreshProjection()
            assertTrue(timeline.state.value.fresh)
            assertTrue(timeline.state.value.notes.isEmpty())
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun archiveAndDeleteAcksSurviveRestartBeforeTheFirstSync() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-timeline-write-startup-").toFile()
        val path = folder.resolve("data.sqlite3").absolutePath
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val account = "https://notes.example\u0000one\u0000users/owner"
        val note = Note("one", "memos/a", "A", "NORMAL", "hash")
        suspend fun withRepository(test: suspend (NoteRepository) -> Unit) {
            val db = testDatabase(path)
            try { test(NoteRepository(db)) }
            finally { db.close() }
        }
        try {
            for (archive in listOf(true, false)) {
                withRepository { repo ->
                    repo.recordLocalNote(account, note)
                    if (archive) {
                        val action = repo.prepareStateAction(account, note, "ARCHIVED")
                        repo.settleStateAction(action, note.copy(state = "ARCHIVED", sourceHash = "archived"))
                    } else {
                        val action = repo.prepareDeletion(account, note.name, "{}")
                        repo.finishAction(action, null, note.name)
                    }
                }
                withRepository { repo ->
                    assertEquals(if (archive) "ARCHIVED" else null, repo.localNote(account, note.name)?.state)
                    assertFalse(repo.isNotesSynced(account))
                    val timeline = TimelineController({ repo }, { null }, scope)
                    timeline.reset(account)
                    timeline.refreshProjection()
                    assertTrue(timeline.state.value.notes.isEmpty())
                    assertFalse(timeline.state.value.fresh)
                }
            }
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            folder.deleteRecursively()
        }
    }

    @Test
    fun passiveRefreshKeepsCardsStableAndCancellationClearsUserRefresh() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-timeline-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val account = "https://notes.example\u0000one\u0000users/owner"
        val note = Note("one", "memos/a", "A", "NORMAL", "hash")
        var release: CompletableDeferred<Unit>? = null
        val engine = MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) respond("""{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2027-01-01T00:00:00Z","csrf_token":"token"}""")
            else {
                release?.await()
                respond(CoreJson.encodeToString(SyncNotesResponse("full", listOf(note), nextCursor = "cursor", syncGeneration = "generation")))
            }
        }
        val core = CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), engine)
        try {
            val timeline = TimelineController({ repo }, { core }, scope)
            withContext(dispatcher) { timeline.reset(account); timeline.refresh() }
            val first = withTimeout(10_000) { timeline.state.first { it.fresh && !it.loading } }
            withContext(dispatcher) {
                release = CompletableDeferred()
                timeline.refresh()
                assertTrue(timeline.state.value.loading)
                assertFalse(timeline.state.value.refreshing)
            }
            release!!.complete(Unit)
            val same = withTimeout(10_000) { timeline.state.first { !it.loading } }
            assertSame(first.notes, same.notes)
            assertEquals(first.snapshotAt, same.snapshotAt)
            withContext(dispatcher) {
                release = CompletableDeferred()
                timeline.refresh(userInitiated = true)
                assertTrue(timeline.state.value.refreshing)
                timeline.reset(null)
            }
            assertFalse(timeline.state.value.refreshing)
            assertTrue(timeline.state.value.notes.isEmpty())
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close(); db.close(); dispatcher.close(); folder.deleteRecursively()
        }
    }
}
