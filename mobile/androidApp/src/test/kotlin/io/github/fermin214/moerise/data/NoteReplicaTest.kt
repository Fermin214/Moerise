package io.github.fermin214.moerise.data

import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.sqlite.execSQL
import io.github.fermin214.moerise.domain.Note
import io.github.fermin214.moerise.domain.SyncNotesResponse
import io.github.fermin214.moerise.presentation.SearchQuery
import io.github.fermin214.moerise.presentation.TimelineEntry
import io.github.fermin214.moerise.presentation.timelineEntries
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import java.nio.file.Files
import java.io.File
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class NoteReplicaTest {
    private val origin = "https://notes.example"
    private val account = "$origin\u0000instance\u0000users/owner"
    private val identity = """{"instance_id":"instance","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}"""
    private val note = Note("instance", "memos/one", "旧版笔记", "NORMAL", "hash",
        createTime = "1969-12-31T23:59:59.123456789Z", tags = listOf("工作"), revision = 8)

    @Test
    fun versionTwoMigrationPreservesReplicaDraftsAndQueue() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-replica-migration-").toFile()
        val path = folder.resolve("version-two.sqlite3").absolutePath
        val old = note.copy(revision = 0)
        val queue = PendingWriteEntity("write", "queued", account, "original-key", "POST", "/notes", """{"content":"待发"}""", 1, "unknown")
        try {
            val schema = CoreJson.parseToJsonElement(File(
                "schemas/io.github.fermin214.moerise.data.LocalDatabase/2.json").readText()).jsonObject.getValue("database").jsonObject
            AndroidSQLiteDriver().open(path).use { connection ->
                for (entity in schema.getValue("entities").jsonArray) {
                    val table = entity.jsonObject
                    val name = table.getValue("tableName").jsonPrimitive.content
                    connection.execSQL(table.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", name))
                    for (index in table["indices"]?.jsonArray.orEmpty()) {
                        connection.execSQL(index.jsonObject.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", name))
                    }
                }
                for (query in schema.getValue("setupQueries").jsonArray) connection.execSQL(query.jsonPrimitive.content)
                connection.prepare("""INSERT INTO notes VALUES (?, 'memos/one', 'instance', '旧版笔记', 'NORMAL', 'hash',
                    '000000000000000000-1.123456789', '', ?)""").use {
                    it.bindText(1, account)
                    it.bindText(2, CoreJson.encodeToString(old))
                    it.step()
                }
                connection.prepare("INSERT INTO note_tags VALUES (?, 'memos/one', '工作')").use { it.bindText(1, account); it.step() }
                connection.prepare("""INSERT INTO drafts VALUES
                    ('home', ?, '草稿', 1, NULL, NULL, '[]', NULL, NULL, 'home', 1, NULL),
                    ('queued', ?, '待发', 1, NULL, NULL, '[]', NULL, NULL, 'queued:queued', 2, NULL)""").use {
                    it.bindText(1, account)
                    it.bindText(2, account)
                    it.step()
                }
                connection.prepare("""INSERT INTO pending_writes VALUES
                    ('write', 'queued', ?, 'original-key', 'POST', '/notes', ?, 1, 'unknown', NULL)""").use {
                    it.bindText(1, account)
                    it.bindText(2, queue.body)
                    it.step()
                }
                connection.execSQL("INSERT INTO snapshots VALUES ('former', 'home', '[]', 1), ('former', 'map', '{}', 2)")
                connection.execSQL("PRAGMA user_version = 2")
            }
            val db = testDatabase(path)
            try {
                val repo = NoteRepository(db)
                assertEquals(old, repo.localNote(account, old.name))
                assertEquals(0L, db.dao().note(account, old.name)?.revision)
                assertEquals(listOf(old), repo.localSearch(account, SearchQuery(tags = setOf("工作"), date = "1969-12-31"),
                    "UTC", 20, 0).first)
                assertEquals("草稿", repo.restore(account).draft.content)
                assertEquals("待发", repo.storedDraft(account, queue.draftId).draft.content)
                assertEquals(listOf(queue), repo.queuedWrites(account))
                assertEquals(2L, repo.readCachedSnapshot("former", "map")?.fetchedAt)
            } finally { db.close() }
            AndroidSQLiteDriver().open(path).use { connection ->
                connection.prepare("SELECT 1 FROM sqlite_master WHERE name = 'snapshots'").use { assertFalse(it.step()) }
            }
        } finally { folder.deleteRecursively() }
    }

    @Test
    fun versionThreeRetainsReplicaAndRehydratesKeptNotesThroughFullSync() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-kept-migration").toFile()
        val path = folder.resolve("version-three.sqlite3").absolutePath
        val kept = note.copy(pinned = true, revision = 9, sourceHash = "kept")
        val archived = kept.copy(name = "memos/archived", state = "ARCHIVED")
        val client = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) respond(identity)
            else {
                assertEquals("", request.url.parameters["cursor"].orEmpty())
                val page = SyncNotesResponse("full", items = listOf(kept, archived), nextCursor = "fresh", syncGeneration = "generation")
                respond(CoreJson.encodeToString(page))
            }
        })
        try {
            val schema = CoreJson.parseToJsonElement(File(
                "schemas/io.github.fermin214.moerise.data.LocalDatabase/3.json").readText()).jsonObject.getValue("database").jsonObject
            AndroidSQLiteDriver().open(path).use { connection ->
                for (entity in schema.getValue("entities").jsonArray) {
                    val table = entity.jsonObject
                    val name = table.getValue("tableName").jsonPrimitive.content
                    connection.execSQL(table.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", name))
                    for (index in table["indices"]?.jsonArray.orEmpty()) {
                        connection.execSQL(index.jsonObject.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", name))
                    }
                }
                for (query in schema.getValue("setupQueries").jsonArray) connection.execSQL(query.jsonPrimitive.content)
                connection.prepare("""INSERT INTO notes VALUES (?, 'memos/one', 'instance', '旧版笔记', 'NORMAL', 'hash',
                    '000000000000000000-1.123456789', '', ?, 8)""").use {
                    it.bindText(1, account)
                    it.bindText(2, CoreJson.encodeToString(note))
                    it.step()
                }
                connection.prepare("INSERT INTO sync_state VALUES (?, 'old', 'generation', 1, 1)").use {
                    it.bindText(1, account)
                    it.step()
                }
                connection.prepare("""INSERT INTO drafts VALUES ('home', ?, '离线草稿', 1, NULL, NULL, '[]', NULL, NULL,
                    'home', 1, NULL)""").use { it.bindText(1, account); it.step() }
                connection.execSQL("PRAGMA user_version = 3")
            }
            val db = testDatabase(path)
            try {
                val repo = NoteRepository(db)
                assertEquals(note, repo.localNote(account, note.name))
                assertEquals("离线草稿", repo.restore(account).draft.content)
                assertEquals(SyncStateEntity(account, "", "generation", false, 1), db.dao().syncState(account))
                assertEquals(SyncNotesOutcome.UPDATED, repo.syncNotes(account, client))
                assertEquals(listOf(kept), repo.localNotesPage(account, "NORMAL", 20, 0, pinnedOnly = true).first)
                assertEquals(1, repo.activePinnedCount(account))
                assertTrue(db.dao().note(account, kept.name)?.pinned == true)
                assertEquals("离线草稿", repo.restore(account).draft.content)
                val action = assertNotNull(repo.changePinned(account, kept))
                assertEquals(false, action.pinned)
                assertEquals(null, action.target)
                assertEquals(buildJsonObject { put("pinned", false); put("source_hash", kept.sourceHash) },
                    CoreJson.parseToJsonElement(action.write.body))
                assertTrue(repo.localNotesPage(account, "NORMAL", 20, 0, pinnedOnly = true).first.isEmpty())
                assertEquals(0, repo.activePinnedCount(account))
                repo.settleStateAction(action, kept.copy(pinned = false, sourceHash = "unkept", revision = 10))
                assertFalse(requireNotNull(db.dao().note(account, kept.name)).pinned)
                assertTrue(requireNotNull(db.dao().note(account, archived.name)).pinned)
            } finally { db.close() }
        } finally {
            client.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun archiveAckCommitsDuringSyncAndDiscardsTheOldTerminalDeletionPage() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-replica-ack-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val terminal = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val archived = note.copy(state = "ARCHIVED", revision = 9)
        val cursors = mutableListOf<String>()
        val engine = MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) respond(identity)
            else {
                val cursor = request.url.parameters["cursor"].orEmpty()
                cursors += cursor
                val page = when (cursors.size) {
                    1 -> SyncNotesResponse("delta", nextCursor = "terminal", hasMore = true, syncGeneration = "generation")
                    2 -> {
                        terminal.complete(Unit)
                        release.await()
                        SyncNotesResponse("delta", deleted = listOf(note.name), nextCursor = "abandoned", syncGeneration = "generation")
                    }
                    else -> SyncNotesResponse("delta", items = listOf(archived), nextCursor = "verified", syncGeneration = "generation")
                }
                respond(CoreJson.encodeToString(page))
            }
        }
        val client = CoreClient(origin, SessionCookies(origin, MemorySecrets()), engine)
        try {
            withTimeout(10_000) {
                db.dao().putSyncState(SyncStateEntity(account, "old", "generation", true, 1))
                repo.recordLocalNote(account, note)
                coroutineScope {
                    val sync = async { repo.syncNotes(account, client) }
                    terminal.await()
                    try {
                        val action = repo.prepareStateAction(account, note, "ARCHIVED")
                        repo.settleStateAction(action, archived)
                        assertTrue(repo.localNotesPage(account, "NORMAL", 20, 0).first.isEmpty())
                        assertEquals(listOf(archived), repo.localNotesPage(account, "ARCHIVED", 20, 0).first)
                        assertEquals("old", db.dao().syncState(account)?.cursor)
                        assertFalse(sync.isCompleted)
                    } finally { release.complete(Unit) }
                    assertEquals(SyncNotesOutcome.UPDATED, sync.await())
                }
                assertEquals(listOf("old", "terminal", "old"), cursors)
                assertEquals("verified", db.dao().syncState(account)?.cursor)
                assertEquals(archived, repo.localNote(account, note.name))
            }
        } finally {
            release.complete(Unit)
            client.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun sameGenerationRejectsAStaleRevisionAndResetAcceptsARestoredBackup() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-replica-reset-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val backup = note.copy(content = "备份", tags = listOf("旧标签"), revision = 1)
        val client = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) respond(identity)
            else {
                val page = if (request.url.parameters["cursor"] == "initial")
                    SyncNotesResponse("delta", listOf(backup), nextCursor = "stale", syncGeneration = "same")
                else SyncNotesResponse("reset", listOf(backup), nextCursor = "restored", syncGeneration = "backup")
                respond(CoreJson.encodeToString(page))
            }
        })
        try {
            db.dao().putSyncState(SyncStateEntity(account, "initial", "same", true, 1))
            repo.recordLocalNote(account, note)
            repo.recordLocalNote(account, note.copy(name = "memos/removed"))
            val draft = repo.restore(account).draft.copy(content = "待发草稿", revision = 1)
            val queued = repo.submit(draft).frozen
            val pending = repo.queuedWrites(account)
            assertEquals(SyncNotesOutcome.NO_CHANGES, repo.syncNotes(account, client))
            assertEquals(note, repo.localNote(account, note.name))
            assertEquals("stale", db.dao().syncState(account)?.cursor)
            assertEquals(SyncNotesOutcome.UPDATED, repo.syncNotes(account, client))
            assertEquals(backup, repo.localNote(account, note.name))
            assertEquals(listOf("旧标签"), repo.localTagPage(account, "NORMAL").tags.map { it.tag })
            assertNull(repo.localNote(account, "memos/removed"))
            assertEquals(queued, repo.queuedNotes(account).single())
            assertEquals(pending, repo.queuedWrites(account))
        } finally {
            client.close()
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun sameSecondImportsShareOneOrderAcrossSqlPagesAndTimelineEntries() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-replica-order-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val imported = (1..40).map { index ->
            val time = if (index % 3 == 0) "2026-01-01T01:00:00.123456789+01:00" else "2026-01-01T00:00:00.123456788Z"
            note.copy(name = "memos/n${index.toString().padStart(2, '0')}", createTime = time)
        }
        try {
            for (entry in imported) repo.recordLocalNote(account, entry)
            val names = imported.sortedWith(compareByDescending<Note> { java.time.Instant.parse(it.createTime) }.thenByDescending { it.name })
            val first = repo.localNotesPage(account, "NORMAL", 20, 0)
            val second = repo.localNotesPage(account, "NORMAL", 20, 20)
            assertTrue(first.second)
            assertFalse(second.second)
            assertEquals(names, first.first + second.first)
            assertEquals(names, orderedNotes(imported))
            assertEquals(names, timelineEntries(imported, emptyList()).map { (it as TimelineEntry.Remote).note })
        } finally { db.close(); folder.deleteRecursively() }
    }
}
