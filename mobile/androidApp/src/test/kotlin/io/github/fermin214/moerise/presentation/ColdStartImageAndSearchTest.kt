package io.github.fermin214.moerise.presentation

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import io.github.fermin214.moerise.data.*
import io.github.fermin214.moerise.domain.Note
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], qualifiers = "w360dp-h640dp")
class ColdStartImageAndSearchTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun coldStartWithNullCoreRendersTwoImageGridFromLocalDiskCache() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val account = "https://notes.example\u0000inst-cold\u0000users/owner"
        val att1 = buildJsonObject {
            put("name", "attachments/a1")
            put("filename", "one.png")
            put("type", "image/png")
            put("content_url", "/api/app/v1/notes/n1/attachments/a1/content")
        }
        val att2 = buildJsonObject {
            put("name", "attachments/a2")
            put("filename", "two.png")
            put("type", "image/png")
            put("content_url", "/api/app/v1/notes/n1/attachments/a2/content")
        }
        val note = Note(
            instanceId = "inst-cold",
            name = "memos/n1",
            content = "带两张图",
            state = "NORMAL",
            sourceHash = "h1",
            createTime = "2027-01-02T10:00:00Z",
            attachments = listOf(att1, att2),
        )
        runBlocking {
            ProtectedImageCache.clear(context)
            val root = File(context.cacheDir, "image_cache")
            val dir = File(root, sha256(account.encodeToByteArray())).apply { mkdirs() }
            for (att in listOf(att1, att2)) {
                val id = "$account\u0000${note.name}\u0000${att["name"]?.jsonPrimitive?.content}\u0000${att["content_url"]?.jsonPrimitive?.content}"
                val file = File(dir, sha256(id.encodeToByteArray()))
                val bmp = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
                file.outputStream().use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
            }
            ProtectedImageCache.preheatCachedOnly(context, account, listOf(note), budgetMs = 2_000L)
        }
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            host.get().setContent {
                MoeriseTheme {
                    NoteAttachments(note = note, core = null, strings = Strings(UiLanguage.SYSTEM), accountKey = account)
                }
            }
            compose.waitForIdle()
            compose.onNodeWithTag("note_image_grid").assertIsDisplayed()
            assertEquals(2, compose.onAllNodesWithTag("decoded_attachment_image").fetchSemanticsNodes().size)
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test
    fun offlineOverlayKeepsTieredExactTitleFirstAndDirectSearchUsesZeroEmbeddings() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-search-tiered-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val origin = "https://notes.example"
        val key = "$origin\u0000inst\u0000users/owner"
        val searchCalls = AtomicInteger(0)
        val exactPrompt = Note("inst", "memos/exact", "提问\n不要默认我的问题是对的。", "NORMAL", "h1",
            createTime = "2026-01-01T08:00:00Z", tags = listOf("Prompt"))
        val socratic = Note("inst", "memos/socratic", "苏格拉底式提问\n用反问引导。", "NORMAL", "h2",
            createTime = "2027-01-02T12:00:00Z", tags = listOf("Prompt"))
        val unrelated = Note("inst", "memos/bus", "感觉我还是不会去硬挤公交车。", "NORMAL", "h3",
            createTime = "2027-01-02T11:00:00Z", tags = listOf("生活"))
        val imagination = Note("inst", "memos/imagination", "玩游戏想象力在丧失。", "NORMAL", "h4",
            createTime = "2027-01-01T09:00:00Z", tags = listOf("游戏"))
        val core = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath.substringAfter("/api/app/v1")) {
                "/session" -> respond("""{"instance_id":"inst","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
                "/search" -> {
                    searchCalls.incrementAndGet()
                    respond(CoreJson.encodeToString(SearchPage(listOf(imagination), "", "semantic", SearchSemantic(used = true))))
                }
                else -> error("Unexpected: ${request.url.encodedPath}")
            }
        })
        try {
            db.dao().putSyncState(SyncStateEntity(key, "cur", "gen", initialized = true, updatedAt = 1))
            for (n in listOf(exactPrompt, socratic, unrelated, imagination)) repo.recordLocalNote(key, n)
            // Create an offline edit overlay to prove overlay branch preserves A1 tiered ranking!
            val draft = repo.restore(key, socratic).draft
            repo.submit(draft.copy(content = "苏格拉底式提问\n离线修改正文", revision = 1))

            val search = SearchController({ core }, { key }, scope, repository = { repo })
            // 1. Direct match "提问" ranks exact title #1 even with offline overlay and makes 0 /search calls.
            search.change(SearchQuery(text = "提问"))
            search.search()
            val directState = withTimeout(5_000) { search.state.first { it.responseMode == "keyword" && it.notes.isNotEmpty() } }
            assertEquals(listOf("memos/exact", "memos/socratic"), directState.notes.map { it.name })
            delay(500)
            assertEquals(0, searchCalls.get())

            // 2. Natural language Chinese query has 0 direct hits and auto-triggers semantic related notes!
            search.change(SearchQuery(text = "我是不是越来越不会玩开放世界了"))
            search.search()
            val relatedState = withTimeout(5_000) { search.state.first { it.relatedDone && it.relatedNotes.isNotEmpty() } }
            assertTrue(relatedState.notes.isEmpty())
            assertEquals(listOf("memos/imagination"), relatedState.relatedNotes.map { it.name })
            assertEquals(1, searchCalls.get())
        } finally {
            scope.cancel()
            db.close()
            folder.deleteRecursively()
        }
    }
}
