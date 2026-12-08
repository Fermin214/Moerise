package io.github.fermin214.moerise.data

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

import io.github.fermin214.moerise.domain.AttachmentReceipt
import io.github.fermin214.moerise.domain.Note
import io.github.fermin214.moerise.presentation.expectedSubmittedResult
import io.github.fermin214.moerise.presentation.ProtectedImageCache
import io.github.fermin214.moerise.presentation.ProtectedImageResult
import io.github.fermin214.moerise.presentation.clearAttachmentCache
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class AttachmentRecoveryTest {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun imageCacheSharesRequestsAndClearDropsAnOlderDownload() = runBlocking<Unit> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val origin = "https://images.example"
        val key = "$origin\u0000instance\u0000users/owner"
        fun attachment(id: String) = buildJsonObject {
            put("name", "attachments/$id"); put("filename", "$id.png"); put("type", "image/png")
            put("content_url", "/api/app/v1/notes/one/attachments/$id/content")
        }
        val blocked = attachment("blocked")
        val ready = attachment("ready")
        val malformed = attachment("malformed")
        val large = JsonObject(attachment("large") + ("size" to JsonPrimitive(8 * 1024 * 1024 + 1)))
        val note = Note("instance", "memos/one", "image", "NORMAL", "hash", attachments = listOf(blocked, ready, malformed, large))
        val png = ByteArrayOutputStream().use { stream ->
            val bitmap = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888)
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
            bitmap.recycle()
            stream.toByteArray()
        }
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val requests = AtomicInteger()
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/session") ->
                    respond("""{"instance_id":"instance","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
                request.url.encodedPath.endsWith("/blocked/content") -> {
                    started.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    respond(png)
                }
                request.url.encodedPath.endsWith("/malformed/content") -> respond("invalid image")
                else -> { requests.incrementAndGet(); respond(png) }
            }
        }).also { it.bindAccount(key) }
        val root = context.cacheDir.resolve("image_cache")
        try {
            clearAttachmentCache(context)
            val previous = root.resolve("old-account/download-crashed.part").apply {
                parentFile!!.mkdirs()
                writeText("interrupted download from an earlier process")
            }
            val complete = previous.resolveSibling("cached-image").apply { writeBytes(png) }
            val stamp = ProtectedImageCache.epoch.value
            val pending = async { ProtectedImageCache.load(context, core, note, blocked, stamp) }
            withTimeout(10_000) { started.await() }
            assertFalse(previous.exists())
            assertTrue(complete.exists())
            assertEquals(1, root.walkTopDown().count { it.isFile && it.name.endsWith(".part") })
            clearAttachmentCache(context)
            release.complete(Unit)
            assertFailsWith<CancellationException> { withTimeout(10_000) { pending.await() } }
            assertFalse(root.exists())
            assertNull(ProtectedImageCache.peek(core, note, blocked, ProtectedImageCache.epoch.value))
            val active = ProtectedImageCache.epoch.value
            val first = async { ProtectedImageCache.load(context, core, note, ready, active) }
            val second = async { ProtectedImageCache.load(context, core, note, ready, active) }
            val loaded = assertIs<ProtectedImageResult.Loaded>(first.await())
            assertSame(loaded.bitmap, assertIs<ProtectedImageResult.Loaded>(second.await()).bitmap)
            assertEquals(1, requests.get())
            assertEquals(1, root.walkTopDown().count { it.isFile })
            assertIs<ProtectedImageResult.Loaded>(ProtectedImageCache.load(context, core, note, large, active))
            assertEquals(ProtectedImageResult.Failed(false, external = true), ProtectedImageCache.load(context, core, note, malformed, active))
            assertEquals(2, requests.get())
        } finally {
            release.complete(Unit)
            clearAttachmentCache(context)
            core.close()
        }
    }

    @Test
    fun partialUploadsAndLostCommitSurviveQueueReopen() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-attachment-queue-").toFile()
        val path = folder.resolve("data.sqlite3").absolutePath
        val key = "https://notes.example\u0000one\u0000users/owner"
        val files = AttachmentFiles(folder.resolve("files").absolutePath)
        val bytes = ByteArray(12 * 1024 * 1024) { (it % 251).toByte() }
        val first = files.stage("video.mp4", "video/mp4", bytes.inputStream())
        val second = files.stage("second.txt", "text/plain", "second".byteInputStream())
        var db = testDatabase(path)
        var repo = NoteRepository(db, files)
        var scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val uploadCounts = mutableMapOf<String, Int>()
        val requests = mutableListOf<Pair<String, String>>()
        var created = 0
        val text = "中文长正文".repeat(180_000)
        val remote = Note("one", "memos/video", text, "NORMAL", "hash", attachments = listOf(first, second).map { file ->
            buildJsonObject {
                put("name", "attachments/${file.filename.substringBefore('.')}"); put("filename", file.filename)
                put("type", file.type); put("size", file.size)
            }
        })
        val updated = remote.copy(content = "只修改正文", sourceHash = "updated-hash", attachments = remote.attachments.reversed())
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/session") -> respond("""{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2027-01-01T00:00:00Z","csrf_token":"token"}""")
                request.url.encodedPath.endsWith("/attachments") -> {
                    val data = request.body.toByteArray()
                    val header = data.copyOfRange(0, 300.coerceAtMost(data.size)).decodeToString().substringBefore("\r\n\r\n")
                    val file = if (header.contains(first.filename)) first else second
                    val count = (uploadCounts[file.filename] ?: 0) + 1
                    uploadCounts[file.filename] = count
                    val start = header.encodeToByteArray().size + 4
                    assertEquals(file.sha256, sha256(data.copyOfRange(start, start + file.size.toInt())))
                    if (file == second && count == 1) throw IOException("second upload lost")
                    respond(buildJsonObject {
                        put("token", "token-${file.id}-$count"); put("filename", file.filename); put("type", file.type)
                        put("size", file.size); put("sha256", file.sha256)
                    }.toString(), HttpStatusCode.Created)
                }
                request.method == HttpMethod.Post -> {
                    val idempotency = requireNotNull(request.headers["Idempotency-Key"])
                    val body = request.body.toByteArray().decodeToString()
                    requests += idempotency to body
                    if (requests.size == 1) {
                        respond("""{"error":{"code":"ATTACHMENT_UPLOAD_EXPIRED","retryable":true,"positions":[1]}}""", HttpStatusCode.Conflict)
                    } else if (requests.size == 2) {
                        created++
                        throw IOException("commit reply lost")
                    } else {
                        val receipts = listOf(first, second).mapIndexed { position, file ->
                            val name = remote.attachments[position].getValue("name").jsonPrimitive.content
                            val payload = "[${JsonPrimitive(idempotency)}, $position, ${JsonPrimitive(name)}, ${JsonPrimitive(file.sha256)}]"
                            AttachmentReceipt(name, position, file.sha256, sha256(payload.encodeToByteArray()))
                        }
                        respond(CoreJson.encodeToString(remote.copy(attachmentReceipts = receipts)))
                    }
                }
                request.method == HttpMethod.Patch -> {
                    val body = CoreJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    assertEquals(setOf("content", "source_hash"), body.keys)
                    assertEquals(updated.content, body.getValue("content").jsonPrimitive.content)
                    respond(CoreJson.encodeToString(updated))
                }
                else -> error("Unexpected request ${request.url}")
            }
        }
        val core = CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), engine)
        try {
            var fixture = DraftQueueFixture({ repo }, core, scope)
            val editor = fixture.composer
            editor.open(key)
            editor.change(text)
            val id = requireNotNull(editor.state.value.draft).id
            assertTrue(editor.attach(key, id, listOf(first, second)))
            assertTrue(editor.enqueue())
            editor.change("Unfinished input"); editor.flush()
            suspend fun reopen() {
                scope.coroutineContext[Job]!!.cancelAndJoin()
                db.close(); db = testDatabase(path); repo = NoteRepository(db, files)
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                fixture = DraftQueueFixture({ repo }, core, scope)
                fixture.composer.open(key)
            }
            assertFailsWith<IOException> { fixture.queue.drain(key, core) }
            assertEquals(1, repo.queuedNotes(key).size)
            val partial = CoreJson.parseToJsonElement(repo.queuedWrites(key).single().body).jsonObject
            assertTrue(partial.getValue("uploaded_attachments").jsonArray[0] is JsonObject)
            assertEquals(JsonNull, partial.getValue("uploaded_attachments").jsonArray[1])
            assertEquals(text, partial.getValue("content").jsonPrimitive.content)
            reopen()
            assertFailsWith<IOException> { fixture.queue.drain(key, core) }
            reopen()
            assertEquals(1, fixture.queue.drain(key, core).committedCount)
            assertEquals(mapOf(first.filename to 1, second.filename to 3), uploadCounts)
            assertEquals(3, requests.size)
            assertEquals(1, requests.map { it.first }.distinct().size)
            assertEquals(requests[1], requests[2])
            assertEquals(1, created)
            assertTrue(repo.queuedNotes(key).isEmpty())
            assertEquals("Unfinished input", fixture.composer.state.value.draft?.content)
            val saved = assertNotNull(repo.localNote(key, remote.name))
            assertEquals(text, saved.content)
            assertEquals(remote.attachments, saved.attachments)
            val edit = fixture.newEditor()
            edit.open(key, saved)
            edit.change(updated.content)
            assertTrue(edit.enqueue(returnHome = false))
            val drain = fixture.queue.drain(key, core)
            assertEquals(1, drain.committedCount)
            assertFalse(drain.hadNewConflict)
            assertEquals(updated.attachments, repo.localNote(key, remote.name)?.attachments)
            assertEquals(updated.content, repo.localNote(key, remote.name)?.content)
            assertTrue(repo.queuedNotes(key).isEmpty())
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close(); db.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun uploadedTokenThatExceedsNoteSizeLeavesAnEditableDraftAndContinuesTheQueue() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-oversize-write-").toFile()
        val origin = "https://notes.example"
        val key = "$origin\u0000one\u0000users/owner"
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val files = AttachmentFiles(folder.resolve("files").absolutePath)
        val repo = NoteRepository(db, files)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val file = files.stage("original.txt", "text/plain", "short file".encodeToByteArray())
        val oversized = "x".repeat(16 * 1024 * 1024 - 64)
        val posted = mutableListOf<String>()
        var uploads = 0
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/session") ->
                    respond("""{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
                request.url.encodedPath.endsWith("/attachments") -> {
                    uploads++
                    respond(buildJsonObject {
                        put("token", "a".repeat(128)); put("filename", file.filename); put("type", file.type)
                        put("size", file.size); put("sha256", file.sha256)
                    }.toString(), HttpStatusCode.Created)
                }
                request.url.encodedPath.endsWith("/notes") && request.method == HttpMethod.Post -> {
                    val text = CoreJson.parseToJsonElement(request.body.toByteArray().decodeToString())
                        .jsonObject.getValue("content").jsonPrimitive.content
                    posted += text
                    respond(CoreJson.encodeToString(Note("one", "memos/next-${posted.size}", text, "NORMAL", "hash-${posted.size}")))
                }
                else -> error("Unexpected request ${request.url}")
            }
        })
        try {
            val fixture = DraftQueueFixture({ repo }, core, scope)
            val editor = fixture.composer
            editor.open(key)
            val id = requireNotNull(editor.state.value.draft).id
            editor.change(oversized)
            assertTrue(editor.attach(key, id, listOf(file)))
            assertTrue(editor.enqueue())
            editor.change("下一条可以同步")
            assertTrue(editor.enqueue())

            val drain = fixture.queue.drain(key, core)
            assertTrue(drain.drained)
            assertEquals(1, drain.committedCount)
            assertFalse(drain.hadNewConflict)
            assertEquals(1, uploads)
            assertEquals(listOf("下一条可以同步"), posted)
            assertEquals("下一条可以同步", repo.localNote(key, "memos/next-1")?.content)
            assertEquals(id, repo.queuedNotes(key).single().id)
            assertFalse(repo.automaticWritesPending(key))
            val rejected = fixture.newEditor()
            rejected.openStored(key, id)
            val draft = assertNotNull(rejected.state.value.draft)
            assertEquals(oversized, draft.content)
            assertNull(draft.conflictJson)
            assertNull(rejected.state.value.pending)
            assertEquals(listOf(file), draft.attachmentEdits().staged)
            rejected.change("缩短后再提交")
            rejected.removeStaged(file.id)
            assertTrue(rejected.enqueue(returnHome = false))
            assertEquals(1, fixture.queue.drain(key, core).committedCount)
            assertEquals(listOf("下一条可以同步", "缩短后再提交"), posted)
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close(); db.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun privateFilesAndFrozenBodySurviveReopenAndConfirmAttachmentBytes() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-attachments-").toFile()
        val path = folder.resolve("data.sqlite3").absolutePath
        var db = testDatabase(path)
        val key = "https://notes.example\u0000one\u0000users/owner"
        val files = AttachmentFiles(folder.resolve("files").absolutePath)
        val bytes = "file bytes".encodeToByteArray()
        try {
            val staged = files.stage("file.txt", "text/plain", bytes)
            val draft = DraftEntity("draft", key, "A", 1, attachmentsJson = CoreJson.encodeToString(AttachmentEdits(listOf(staged))))
            val frozen = NoteRepository(db, files).prepare(draft)
            db.close()
            db = testDatabase(path)
            val restored = NoteRepository(db, AttachmentFiles(folder.resolve("files").absolutePath)).restore(key)
            assertEquals(frozen.body, restored.pending?.body)
            assertEquals(frozen.idempotencyKey, restored.pending?.idempotencyKey)
            assertEquals(staged, restored.draft.attachmentEdits().staged.single())
            val request = CoreJson.parseToJsonElement(frozen.body).jsonObject
            assertEquals(JsonNull, request.getValue("uploaded_attachments").jsonArray.single())
            assertNull(request["attachments"])
            val item = buildJsonObject {
                put("name", "attachments/file"); put("filename", "file.txt"); put("type", "text/plain")
                put("size", bytes.size)
                put("content_url", "/api/app/v1/notes/one/attachments/file/content")
            }
            val remote = Note("one", "memos/one", "A", "NORMAL", "hash", attachments = listOf(item))
            var downloadCount = 0
            var serverBytes = bytes
            val engine = MockEngine { request ->
                if (request.url.encodedPath.endsWith("/session")) respond("""{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2027-01-01T00:00:00Z","csrf_token":"token"}""")
                else {
                    assertEquals("/api/app/v1/notes/one/attachments/file/content", request.url.encodedPath)
                    downloadCount++
                    respond(serverBytes, headers = headersOf(HttpHeaders.ContentLength, serverBytes.size.toString()))
                }
            }
            CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), engine).use { core ->
                assertTrue(expectedSubmittedResult(draft, frozen, remote, core))
                serverBytes = "other byte".encodeToByteArray()
                assertFalse(expectedSubmittedResult(draft, frozen, remote, core))
                assertEquals(2, downloadCount)
            }
            assertFailsWith<IllegalArgumentException> { files.stage("../bad", "text/plain", bytes) }
            assertFailsWith<IllegalArgumentException> { files.stage("file.txt", "text/plain; charset=utf-8", bytes) }
            assertFailsWith<IllegalArgumentException> { files.stage("empty", "text/plain", byteArrayOf()) }
        } finally { db.close(); folder.deleteRecursively() }
    }

    @Test
    fun expectedSubmittedResultVerifiesReceiptsWithoutDownloadingAttachment() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-receipt-verify-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val key = "https://notes.example\u0000one\u0000users/owner"
        val files = AttachmentFiles(folder.resolve("files").absolutePath)
        val bytes = "receipt bytes".encodeToByteArray()
        var downloadCount = 0
        val engine = MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) {
                respond("""{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2027-01-01T00:00:00Z","csrf_token":"token"}""")
            } else {
                downloadCount++
                respond(bytes, headers = headersOf(HttpHeaders.ContentLength, bytes.size.toString()))
            }
        }
        try {
            val staged = files.stage("doc.txt", "text/plain", bytes)
            val draft = DraftEntity("draft-r", key, "A", 1, attachmentsJson = CoreJson.encodeToString(AttachmentEdits(listOf(staged))))
            val frozen = NoteRepository(db, files).prepare(draft)
            val item = buildJsonObject {
                put("name", "attachments/r1")
                put("filename", "doc.txt")
                put("type", "text/plain")
                put("size", bytes.size)
                put("content_url", "/api/app/v1/notes/one/attachments/r1/content")
            }
            val payload = "[${JsonPrimitive(frozen.idempotencyKey)}, 0, ${JsonPrimitive("attachments/r1")}, ${JsonPrimitive(staged.sha256)}]"
            val validDigest = sha256(payload.encodeToByteArray())
            val remote = Note(
                "one", "memos/r1", "A", "NORMAL", "hash",
                attachments = listOf(item),
                attachmentReceipts = listOf(AttachmentReceipt("attachments/r1", 0, staged.sha256, validDigest)),
            )
            CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), engine).use { core ->
                assertTrue(expectedSubmittedResult(draft, frozen, remote, core))
                assertEquals(0, downloadCount)
                val tampered = remote.copy(
                    attachmentReceipts = listOf(AttachmentReceipt("attachments/r1", 0, staged.sha256, "bad-digest")),
                )
                assertFalse(expectedSubmittedResult(draft, frozen, tampered, core))
                assertEquals(0, downloadCount)
            }
        } finally {
            db.close()
            folder.deleteRecursively()
        }
    }
}
