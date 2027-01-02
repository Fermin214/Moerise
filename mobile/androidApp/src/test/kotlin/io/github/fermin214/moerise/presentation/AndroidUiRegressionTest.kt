package io.github.fermin214.moerise.presentation

import android.app.Application
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager.LayoutParams
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inspector.WindowInspector
import android.widget.Magnifier
import androidx.core.view.WindowCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.test.platform.app.InstrumentationRegistry
import io.github.fermin214.moerise.MainActivity
import io.github.fermin214.moerise.data.ACTIVE_NOTE_EDITOR
import io.github.fermin214.moerise.data.AttachmentEdits
import io.github.fermin214.moerise.data.AndroidConnectionProfileStore
import io.github.fermin214.moerise.data.ConnectionProfile
import io.github.fermin214.moerise.data.CoreClient
import io.github.fermin214.moerise.data.CoreJson
import io.github.fermin214.moerise.data.DraftEntity
import io.github.fermin214.moerise.data.MemorySecrets
import io.github.fermin214.moerise.data.LocalRemovalCounts
import io.github.fermin214.moerise.data.NoteRepository
import io.github.fermin214.moerise.data.LanPairingLink
import io.github.fermin214.moerise.data.lanLoopbackTLS
import io.github.fermin214.moerise.data.sessionCookieKey
import io.github.fermin214.moerise.data.SessionCookies
import io.github.fermin214.moerise.data.SecretStore
import io.github.fermin214.moerise.data.StagedAttachment
import io.github.fermin214.moerise.data.SyncStateEntity
import io.github.fermin214.moerise.data.attachmentEdits
import io.github.fermin214.moerise.data.epochMillis
import io.github.fermin214.moerise.data.testDatabase
import io.github.fermin214.moerise.domain.Note
import io.github.fermin214.moerise.domain.SyncNotesResponse
import io.github.fermin214.moerise.domain.BoughView
import io.github.fermin214.moerise.domain.fitBough
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.time.Instant
import java.time.Clock
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowDialog

@Implements(Magnifier::class)
class ReadingMagnifierShadow {
    companion object {
        var shown = false
    }

    @Implementation
    fun show(x: Float, y: Float) { shown = true }

    @Implementation
    fun dismiss() = Unit
}

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], qualifiers = "w360dp-h640dp")
class AndroidUiRegressionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var host: ActivityController<ComponentActivity>
    private val strings = Strings(UiLanguage.ENGLISH)

    private fun settingsPayload(timezone: String) = """{"version":1,"settings":{"timezone":"$timezone",
        "review":{"count":5,"min_age_hours":72,"recent_days":7,"include_archived":false},
        "notifications":{"enabled":false,"times":["09:00"]},"stargazing":{"enabled":true},
        "embedding":{"enabled":true,"provider":"openai-compatible","protocol":"openai-compatible","base_url":"",
        "model":"qwen3.7-text-embedding","dimensions":1024,"send_dimensions":false,"batch_size":20,"timeout_seconds":30,
        "max_concurrency":2,"max_retries":2,"query_instruction":""},
        "channel":{"kind":"none","app_id":"","user_open_id":"","destination":"","qq_app_id":"",
        "feishu_mode":"websocket","webhook_images":false,"webhook_app_id":""}},
        "secrets":{"embedding_api_key":{"configured":true},"webhook_app_secret":{"configured":true}}}"""

    private fun createHost(inTouchMode: Boolean = true) {
        compose.runOnUiThread {
            InstrumentationRegistry.getInstrumentation().setInTouchMode(inTouchMode)
            host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        }
    }

    private fun waitForMainCondition(description: String, condition: () -> Boolean) {
        compose.waitUntil(conditionDescription = description, timeoutMillis = 10_000) {
            compose.runOnUiThread {
                shadowOf(Looper.getMainLooper()).idle()
                condition()
            }
        }
    }

    @AfterTest
    fun closeHost() {
        if (::host.isInitialized) compose.runOnUiThread { host.pause().stop().destroy() }
    }

    @Test
    fun openingTheSidebarPlacesCalendarDaysAtTheirSettledPositionOnTheFirstFrame() {
        createHost()
        val open = mutableStateOf(false)
        compose.runOnUiThread {
            host.get().setContent {
                MoeriseTheme {
                    Box(Modifier.fillMaxSize()) {
                        if (open.value) {
                            WebSidebar("home", strings, "Owner", SearchState(), "2026-11",
                                {}, {}, {}, {}, {})
                        }
                    }
                }
            }
        }
        val day = compose.onNodeWithContentDescription("2026-11-01, 0 notes")
        fun dayMounted() = compose.onAllNodesWithContentDescription("2026-11-01, 0 notes").fetchSemanticsNodes().isNotEmpty()
        val weekday = compose.onNodeWithText("W")
        fun gap() = day.getUnclippedBoundsInRoot().top - weekday.getUnclippedBoundsInRoot().bottom
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        try {
            repeat(2) {
                compose.runOnUiThread { open.value = true }
                compose.mainClock.advanceTimeUntil(128) { dayMounted() }
                val first = gap()
                compose.mainClock.advanceTimeBy(500)
                assertEquals(gap(), first)
                compose.runOnUiThread { open.value = false }
                compose.mainClock.advanceTimeUntil(128) { !dayMounted() }
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun threeTierButtonsKeepFullTouchTargets() {
        createHost()
        compose.runOnUiThread {
            host.get().setContent {
                MoeriseTheme {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PaperSecondaryButton("Cancel", {}, Modifier.testTag("btn_secondary"))
                        WebAction("Save", {}, Modifier.testTag("btn_primary"))
                        PaperDangerButton("Delete", {}, Modifier.testTag("btn_danger"))
                    }
                }
            }
        }
        for (tag in listOf("btn_secondary", "btn_primary", "btn_danger")) {
            val bounds = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()
            assertTrue(bounds.height >= 44.dp, "$tag touch target height should be >= 44dp, got ${bounds.height}")
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun boughCanvasExposesOnlyVisibleFlowersAsReadingActions() {
        createHost()
        val snapshot = decodeBough(io.github.fermin214.moerise.data.boughContract("ready"))
        val ordinary = snapshot.points.single()
        val nearOnly = ordinary.copy(name = "memos/near-only", x = ordinary.x - 70, y = ordinary.y + 38, lod = 2)
        val layout = snapshot.copy(points = listOf(ordinary, nearOnly))
        val view = mutableStateOf<BoughView?>(null)
        var overview = BoughView()
        var selected: String? = null
        val baked = java.util.concurrent.atomic.AtomicBoolean()
        compose.runOnUiThread {
            host.get().setContent {
                val focus = remember { androidx.compose.ui.focus.FocusRequester() }
                Column {
                    Box(Modifier.size(280.dp)) {
                        BoughCanvas(StarMapState(snapshot = layout, view = view.value, fitScale = overview.scale),
                            strings, false, { 1.0 }, focus,
                            onSize = { width, height, density ->
                                overview = fitBough(layout.bounds, width, height, density)
                                if (view.value == null) view.value = overview
                            },
                            onTransform = { factor, x, y, panX, panY ->
                                view.value = view.value?.transform(factor, x, y, panX, panY, overview.scale)
                            }, onGroup = {}, onPick = { selected = it }, onFit = { view.value = overview },
                            onRefresh = {}, onDrawn = { baked.set(true) })
                    }
                }
            }
        }
        val field = compose.onNodeWithTag("bough_canvas").assertIsDisplayed()
        compose.waitUntil(10_000) { baked.get() }
        field.performTouchInput {
            swipe(Offset(width * .25f, height * .75f), Offset(width * .67f, height * .75f), durationMillis = 240)
        }
        compose.runOnIdle {
            assertNotEquals(overview, view.value)
            view.value = overview
        }
        compose.onNodeWithTag("map_point_memos/near-only").assertDoesNotExist()
        compose.onNodeWithTag("map_point_memos/fixture").performClick()
        compose.runOnIdle {
            assertEquals("memos/fixture", selected)
            view.value = overview.copy(x = nearOnly.x, y = nearOnly.y, scale = overview.scale * 1.7)
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("map_point_memos/near-only").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("map_point_memos/near-only").performClick()
        compose.runOnIdle { assertEquals(nearOnly.name, selected) }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun boughWaitsForTheYearAndLodBitmapBeforeEnablingPicks() {
        createHost()
        val snapshot = decodeBough(io.github.fermin214.moerise.data.boughContract("ready"))
        val previous = snapshot.points.single()
        val next = previous.copy(name = "memos/next-year", x = previous.x - 50, year = previous.year + 1, lod = 2)
        val layout = snapshot.copy(points = listOf(previous, next), years = listOf(previous.year, next.year))
        val year = mutableStateOf<Int?>(previous.year)
        val zoom = mutableStateOf(1.0)
        val pending = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        val dispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { pending.add(block) }
        }
        val baked = java.util.concurrent.atomic.AtomicInteger()
        val picks = mutableListOf<String>()
        compose.runOnUiThread {
            host.get().setContent {
                Box(Modifier.size(280.dp)) {
                    BoughCanvas(StarMapState(snapshot = layout, view = BoughView(x = next.x, y = next.y, scale = zoom.value),
                        fitScale = 1.0, focusYear = year.value), strings, false, { 1.0 }, remember { androidx.compose.ui.focus.FocusRequester() },
                        onSize = { _, _, _ -> }, onTransform = { _, _, _, _, _ -> }, onGroup = {}, onPick = { picks += it },
                        onFit = {}, onRefresh = {}, onDrawn = { baked.incrementAndGet() }, bakeDispatcher = dispatcher)
                }
            }
        }
        val field = compose.onNodeWithTag("bough_canvas").assertIsDisplayed()
        fun changeView(change: () -> Unit) {
            compose.runOnUiThread {
                change()
                Snapshot.sendApplyNotifications()
            }
            compose.waitForIdle()
        }
        fun publish(count: Int) {
            waitForMainCondition("raster $count is queued") { pending.isNotEmpty() }
            while (true) (pending.poll() ?: break).run()
            waitForMainCondition("raster $count is published") { baked.get() == count }
        }
        fun assertPicksUnavailable(nextName: String) {
            waitForMainCondition("replacement raster is queued") { pending.isNotEmpty() }
            compose.onNodeWithTag("map_point_${previous.name}").assertDoesNotExist()
            compose.onNodeWithTag("map_point_$nextName").assertDoesNotExist()
            field.performTouchInput { click(center) }
            compose.runOnIdle { assertTrue(picks.isEmpty()) }
        }
        try {
            publish(1)
            compose.onNodeWithTag("map_point_${previous.name}").assertIsDisplayed()
            changeView { year.value = next.year }
            assertPicksUnavailable(next.name)
            publish(2)
            compose.onNodeWithTag("map_point_${next.name}").assertIsDisplayed()
            changeView { year.value = null }
            publish(3)
            compose.onNodeWithTag("map_point_${next.name}").assertDoesNotExist()
            changeView { zoom.value = 1.7 }
            assertPicksUnavailable(next.name)
            publish(4)
            field.performTouchInput { click(center) }
            compose.runOnIdle { assertEquals(listOf(next.name), picks) }
        } finally {
            while (true) (pending.poll() ?: break).run()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun boughReplayDiscardsPendingInkAfterTapUntilTheCompleteFrameIsReady() {
        createHost()
        val layout = decodeBough(io.github.fermin214.moerise.data.boughContract("ready"))
        val growth = mutableStateOf(1.0)
        val view = mutableStateOf(BoughView())
        val pending = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        val dispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { pending.add(block) }
        }
        var completeDraws = 0
        compose.runOnUiThread {
            host.get().setContent {
                Box(Modifier.size(280.dp)) {
                    BoughCanvas(StarMapState(snapshot = layout, view = view.value, fitScale = view.value.scale),
                        strings, false, { growth.value }, remember { androidx.compose.ui.focus.FocusRequester() },
                        onSize = { width, height, density -> view.value = fitBough(layout.bounds, width, height, density) },
                        onTransform = { _, _, _, _, _ -> }, onGroup = {}, onPick = {}, onFit = {}, onRefresh = {},
                        onDrawn = { completeDraws++ }, onTouchStart = { growth.value = 1.0 }, bakeDispatcher = dispatcher)
                }
            }
        }
        val field = compose.onNodeWithTag("bough_canvas").assertIsDisplayed()
        val flower = compose.onNodeWithTag("map_point_${layout.points.single().name}")
        fun pixels() = withNodeBitmap(field) { bitmap ->
            assertEquals(LightMoerisePalette.Paper.toArgb(), bitmap.getPixel(0, 0))
            assertEquals(LightMoerisePalette.Paper.toArgb(), bitmap.getPixel(bitmap.width - 1, bitmap.height - 1))
            IntArray(bitmap.width * bitmap.height).also {
                bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }.contentHashCode()
        }
        fun advance(progress: Double) {
            compose.runOnUiThread {
                growth.value = progress
                Snapshot.sendApplyNotifications()
            }
            compose.waitForIdle()
        }
        try {
            waitForMainCondition("initial ink is queued") { pending.isNotEmpty() }
            pending.remove().run()
            waitForMainCondition("initial ink is published") { completeDraws == 1 }
            flower.assertExists()
            val complete = pixels()

            advance(.5)
            waitForMainCondition("replay ink is queued") { pending.isNotEmpty() }
            assertEquals(complete, pixels())
            flower.assertDoesNotExist()
            pending.remove().run()
            compose.waitUntil(10_000) { pixels() != complete }
            val partial = pixels()
            advance(.75)
            waitForMainCondition("next replay ink is queued") { pending.isNotEmpty() }
            field.performTouchInput { click(center) }
            compose.runOnIdle { assertEquals(1.0, growth.value) }
            assertEquals(partial, pixels())

            pending.remove().run()
            waitForMainCondition("complete replay frame is queued") { pending.isNotEmpty() }
            assertEquals(partial, pixels())
            flower.assertDoesNotExist()
            pending.remove().run()
            waitForMainCondition("complete replay frame is published") { completeDraws == 2 }
            flower.assertExists()
            assertEquals(complete, pixels())
        } finally {
            while (true) (pending.poll() ?: break).run()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun boughDoubleTapOnAZoomedPetalDoesNotResetTheView() {
        createHost()
        val layout = decodeBough(io.github.fermin214.moerise.data.boughContract("ready"))
        val blossom = layout.points.single()
        var resets = 0
        val baked = java.util.concurrent.atomic.AtomicBoolean()
        compose.runOnUiThread {
            host.get().setContent {
                Box(Modifier.size(280.dp)) {
                    BoughCanvas(StarMapState(snapshot = layout, view = BoughView(blossom.x, blossom.y, 3.0)),
                        strings, false, { 1.0 }, remember { androidx.compose.ui.focus.FocusRequester() },
                        onSize = { _, _, _ -> }, onTransform = { _, _, _, _, _ -> }, onGroup = {},
                        onPick = { error("The petal lies outside the note hit radius") }, onFit = { resets++ }, onRefresh = {},
                        onDrawn = { baked.set(true) })
                }
            }
        }
        val canvas = compose.onNodeWithTag("bough_canvas").assertIsDisplayed()
        compose.waitUntil(10_000) { baked.get() }
        withNodeBitmap(canvas) { bitmap ->
            val pixel = bitmap.getPixel(bitmap.width / 2 + 27, bitmap.height / 2 + 5)
            assertTrue(android.graphics.Color.red(pixel) - android.graphics.Color.green(pixel) > 20)
        }
        canvas.performTouchInput { doubleClick(center + Offset(27f, 5f)) }
        compose.runOnIdle { assertEquals(0, resets) }
        canvas.performTouchInput { doubleClick(Offset(width * .10f, height * .65f)) }
        compose.runOnIdle { assertEquals(1, resets) }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun boughRefreshDuringAnimatedResetFitsTheNewLayoutFrame() {
        createHost()
        val folder = Files.createTempDirectory("bough-refresh-camera-").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(database)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val origin = "https://notes.example"
        val account = "$origin\u0000one\u0000users/owner"
        val body = io.github.fermin214.moerise.data.boughContract("ready")
        val nextFrame = "d".repeat(64)
        val next = body.replace("a".repeat(64), "e".repeat(64)).replace("b".repeat(64), nextFrame)
            .replace("\"min_x\": -150", "\"min_x\": -350")
        val refreshStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val client = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/app/v1/session" -> respond("""{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"test"}""")
                "/api/app/v1/map" -> {
                    refreshStarted.complete(Unit)
                    release.await()
                    respond(next)
                }
                else -> error("Unexpected request ${request.url}")
            }
        })
        val controller = StarMapController({ repository }, { client }, { account }, scope)
        try {
            runBlocking { repository.putCachedSnapshot(account, boughCacheKind, body) }
            compose.runOnUiThread {
                controller.visible(true)
                host.get().setContent { MoeriseTheme { StarMapScreen(controller, client, true, strings, onMenu = {}) } }
            }
            waitForMainCondition("refresh is waiting with a cached map") {
                refreshStarted.isCompleted && controller.state.value.view != null && controller.state.value.snapshot != null
            }
            compose.runOnUiThread { shadowOf(Looper.getMainLooper()).idleFor(180, TimeUnit.MILLISECONDS) }
            compose.runOnIdle { controller.transform(1.5, panX = 55.0) }
            val reset = compose.onNodeWithTag("map_fit").assertIsDisplayed()
            val before = controller.state.value.view
            compose.mainClock.autoAdvance = false
            reset.performClick()
            compose.mainClock.advanceTimeBy(120)
            assertNotEquals(before, controller.state.value.view)
            release.complete(Unit)
            waitForMainCondition("refresh fits the new frame before the animation completes") {
                !controller.state.value.loading && controller.state.value.snapshot?.layoutFrame == nextFrame
            }
            val overview = checkNotNull(controller.state.value.view)
            assertEquals(-100.0, overview.x)
            compose.mainClock.advanceTimeBy(400)
            compose.runOnIdle { assertEquals(overview, controller.state.value.view) }
            reset.assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
            release.complete(Unit)
            compose.runOnUiThread { scope.cancel() }
            client.close()
            database.close()
            folder.deleteRecursively()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun boughToolsShowResetBeyondTheOverviewThresholdAndResetOnDoubleTap() {
        createHost()
        val folder = Files.createTempDirectory("bough-tools-").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(database)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val account = "https://notes.example\u0000one\u0000users/owner"
        val body = io.github.fermin214.moerise.data.boughContract("ready")
            .replace("\"min_x\": -150", "\"min_x\": -90.2")
            .replace("\"x\": 30,", "\"x\": -40,")
        val controller = StarMapController({ repository }, { null }, { account }, scope)
        val reduced = mutableStateOf(false)
        try {
            runBlocking { repository.putCachedSnapshot(account, boughCacheKind, body) }
            compose.runOnUiThread {
                controller.visible(true)
                host.get().setContent {
                    MoeriseTheme {
                        Box(Modifier.size(340.dp, 520.dp)) {
                            CompositionLocalProvider(LocalReducedMotion provides reduced.value) {
                                StarMapScreen(controller, null, true, strings, onMenu = {})
                            }
                        }
                    }
                }
            }
            val reset = compose.onNodeWithTag("map_fit")
            val replay = compose.onNodeWithTag("map_replay")
            val branch = compose.onNodeWithText("Spring")
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("Spring") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
            val overview = checkNotNull(controller.state.value.view)
            reset.assertDoesNotExist()
            replay.assertIsEnabled()
            val canvas = compose.onNodeWithTag("bough_canvas")
            compose.runOnIdle { controller.transform(1.08, panX = 12.0) }
            reset.assertDoesNotExist()
            compose.runOnIdle { controller.transform(1.18) }
            reset.assertIsDisplayed()
            canvas.performTouchInput { doubleClick(Offset(width * .10f, height * .65f)) }
            waitForMainCondition("double tap returns to overview") { controller.state.value.view == overview }
            reset.assertDoesNotExist()
            branch.performClick()
            waitForMainCondition("camera reaches the branch anchor") { controller.state.value.view?.x == -40.0 }
            reset.assertIsDisplayed()
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("Spring") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
            branch.performClick()
            compose.mainClock.advanceTimeBy(400)
            compose.runOnIdle { assertEquals(overview, controller.state.value.view) }
            reset.assertDoesNotExist()
            compose.runOnIdle { reduced.value = true }
            replay.assertIsDisplayed().assertIsNotEnabled()
        } finally {
            compose.runOnUiThread { scope.cancel() }
            database.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun drawerFollowsAnEligibleDragAndReleasesFocusOnlyAfterSlop() {
        createHost()
        lateinit var drawer: NavigationDrawerState
        lateinit var scroll: ScrollState
        var clicks = 0
        compose.runOnUiThread {
            host.get().setContent {
                val coroutineScope = rememberCoroutineScope()
                drawer = remember { NavigationDrawerState(coroutineScope) }
                scroll = rememberScrollState()
                val focus = LocalFocusManager.current
                val leave = { focus.clearFocus() }
                MoeriseTheme {
                    NavigationDrawer(drawer, true, strings, leave, modifier = Modifier.testTag("drawer_host"),
                        sheet = { Text("Navigation", modifier = Modifier.fillMaxWidth().testTag("drawer_sheet")) }) {
                        Column(Modifier.fillMaxSize().timelineFocusExit(leave).verticalScroll(scroll)) {
                            BasicTextField("", {}, modifier = Modifier.fillMaxWidth().height(80.dp)
                                .drawerGestureRegion().testTag("editor"))
                            Button(onClick = { clicks++ }, modifier = Modifier.testTag("body_click")) { Text("Body") }
                            Spacer(Modifier.height(1000.dp))
                        }
                    }
                }
            }
        }
        val editor = compose.onNodeWithTag("editor")
        val root = compose.onNodeWithTag("drawer_host")
        editor.performClick().assertIsFocused()
        compose.onNodeWithTag("body_click").performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, clicks) }
        root.performTouchInput { swipe(Offset(8.dp.toPx(), 180.dp.toPx()), Offset(225.dp.toPx(), 180.dp.toPx())) }
        compose.runOnIdle { assertEquals(0f, drawer.fraction) }
        editor.performClick().assertIsFocused()
        root.performTouchInput { swipe(Offset(55.dp.toPx(), 40.dp.toPx()), Offset(260.dp.toPx(), 40.dp.toPx()), durationMillis = 200) }
        compose.runOnIdle { assertEquals(0f, drawer.fraction) }
        editor.assertIsFocused()

        root.performTouchInput { down(Offset(48.dp.toPx(), 180.dp.toPx())); moveBy(Offset(1f, 0f)) }
        editor.assertIsFocused()
        root.performTouchInput { moveBy(Offset(120.dp.toPx(), 0f)) }
        val reveal = compose.runOnIdle { drawer.fraction }
        assertTrue(reveal in 0.2f..0.49f)
        editor.assertIsNotFocused()
        root.performTouchInput { moveBy(Offset(-85.dp.toPx(), 0f)) }
        compose.runOnIdle { assertTrue(drawer.fraction in 0f..reveal) }
        root.performTouchInput { up() }
        compose.runOnIdle { assertEquals(0f, drawer.fraction) }
        compose.onNodeWithText("Navigation").assertDoesNotExist()

        editor.performClick().assertIsFocused()
        root.performTouchInput { click(Offset(160.dp.toPx(), 180.dp.toPx())) }
        editor.assertIsNotFocused()
        editor.performClick().assertIsFocused()
        root.performTouchInput { swipeUp(startY = 250.dp.toPx(), endY = 160.dp.toPx()) }
        editor.assertIsNotFocused()
        compose.runOnIdle { assertTrue(scroll.value > 0) }
        root.performTouchInput { swipe(Offset(65.dp.toPx(), 180.dp.toPx()), Offset(115.dp.toPx(), 180.dp.toPx()), durationMillis = 48) }
        compose.runOnIdle { assertTrue(drawer.isOpen) }
        val sheet = compose.onNodeWithTag("drawer_sheet").getUnclippedBoundsInRoot().width
        assertTrue(kotlin.math.abs(sheet.value - minOf(root.getUnclippedBoundsInRoot().width.value * .74f, 276f)) <= 1f)
        root.performTouchInput { swipe(Offset(150.dp.toPx(), 180.dp.toPx()), Offset(95.dp.toPx(), 180.dp.toPx()), durationMillis = 48) }
        compose.runOnIdle { assertFalse(drawer.isOpen) }
    }

    @Test
    fun stopClearsWritingFocusAndManifestKeepsTheImeHiddenOnEntry() {
        createHost()
        compose.runOnUiThread {
            host.get().setContent {
                val focus = LocalFocusManager.current
                ClearWritingOnStop { focus.clearFocus() }
                BasicTextField("未提交", {}, modifier = Modifier.fillMaxWidth().height(80.dp).testTag("editor"))
            }
        }
        val editor = compose.onNodeWithTag("editor")
        editor.performClick().assertIsFocused()
        compose.runOnUiThread { host.pause().stop().restart().start().resume().visible() }
        editor.assertIsNotFocused()
        editor.assertTextContains("未提交")
        val activity = host.get()
        val mode = activity.packageManager.getActivityInfo(ComponentName(activity, MainActivity::class.java), 0).softInputMode
        assertEquals(LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN, mode and LayoutParams.SOFT_INPUT_MASK_STATE)
        assertEquals(LayoutParams.SOFT_INPUT_ADJUST_RESIZE, mode and LayoutParams.SOFT_INPUT_MASK_ADJUST)
    }

    @Test
    @Config(sdk = [31])
    fun floatingImeClosesOnlyUntouchedWritingSheetsWhenItsVisibilityEnds() {
        createHost()
        val folder = Files.createTempDirectory("moerise-floating-ime").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(database)
        val secrets = MemorySecrets()
        val origin = "http://127.0.0.1:1"
        val account = "$origin\u0000instance\u0000users/owner"
        val note = Note("instance", "memos/one", "Original", "NORMAL", "hash", createTime = "2026-11-26T10:00:00Z")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        runBlocking {
            secrets.write("selected-profile", CoreJson.encodeToString(ConnectionProfile(origin, account, "instance", "users/owner", "Owner", "UTC")))
            database.dao().putSyncState(SyncStateEntity(account, "cursor", "generation", true, 1))
            repo.recordLocalNote(account, note)
        }
        val session = SessionController(secrets, true, scope)
        try {
            val mobile = MobileController(session, { repo }, scope)
            compose.runOnUiThread { host.get().setContent { MoeriseApp(mobile) } }
            val editor = compose.onNodeWithTag("quick_editor")
            val sheet = compose.onNodeWithTag("quick_editor_sheet")
            fun waitForEditor(tag: String) {
                compose.waitUntil(10_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            }
            fun openComposer() {
                compose.onNodeWithTag("compose_capsule").assertIsEnabled().performClick()
                waitForEditor("quick_editor")
            }
            fun hideFloatingIme() {
                val decor = requireNotNull(ShadowDialog.getLatestDialog()?.window).decorView
                val bottom = sheet.getUnclippedBoundsInRoot().bottom
                fun ime(visible: Boolean) = compose.runOnUiThread {
                    decor.dispatchApplyWindowInsets(WindowInsets.Builder()
                        .setInsets(WindowInsets.Type.ime(), android.graphics.Insets.NONE)
                        .setVisible(WindowInsets.Type.ime(), visible).build())
                }
                ime(true)
                compose.waitForIdle()
                assertEquals(bottom, sheet.getUnclippedBoundsInRoot().bottom)
                ime(false)
                compose.waitForIdle()
                compose.mainClock.advanceTimeBy(200)
            }
            waitForEditor("compose_capsule")
            openComposer()
            hideFloatingIme()
            waitForMainCondition("the empty composer closes") { !mobile.composerOpen.value }
            editor.assertDoesNotExist()

            compose.runOnIdle { mobile.editNote(note) }
            val editTag = "note_editor_${note.name}"
            waitForEditor(editTag)
            hideFloatingIme()
            waitForMainCondition("the unchanged edit closes") { mobile.noteEditors.value.isEmpty() }
            compose.onNodeWithTag(editTag).assertDoesNotExist()

            openComposer()
            editor.performTextReplacement("保留草稿")
            hideFloatingIme()
            assertTrue(mobile.composerOpen.value)
            editor.assertTextContains("保留草稿")
        } finally {
            compose.runOnUiThread { scope.cancel() }
            session.close()
            database.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun imeExitFreezesAtTheFirstHideFrameAndCancelsOnReversalOrInterruption() {
        val exit = ComposerImeExit()
        exit.insets(220, visible = true, canDismiss = true)
        exit.progress(215) { true }
        assertEquals(220, exit.frozenBottom)
        assertFalse(exit.hidden)
        exit.progress(160) { true }
        exit.progress(165) { true }
        assertNull(exit.frozenBottom)
        exit.finish(visible = true, canDismiss = true)
        exit.startHide(canDismiss = true)
        assertEquals(165, exit.frozenBottom)
        exit.cancel()
        exit.progress(100) { false }
        exit.finish(visible = false, canDismiss = false)
        assertFalse(exit.hidden)
        assertNull(exit.frozenBottom)

        exit.insets(220, visible = true, canDismiss = true)
        exit.startHide(canDismiss = true)
        exit.progress(0) { true }
        exit.finish(visible = false, canDismiss = true)
        assertEquals(220, exit.frozenBottom)
        assertTrue(exit.hidden)
        exit.insets(0, visible = false, canDismiss = true)
        assertTrue(exit.hidden)
        exit.insets(170, visible = true, canDismiss = true)
        assertFalse(exit.hidden)
        assertNull(exit.frozenBottom)
    }

    @Test
    @Config(sdk = [31])
    fun failedImeDismissRestoresTheWritingSheet() {
        createHost()
        var complete: ((Boolean) -> Unit)? = null
        var visibility = 1f
        var frozen: Int? = null
        compose.runOnUiThread {
            host.get().setContent {
                MoeriseTheme {
                    Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
                        val (bottom, alpha) = rememberComposerImeExit({ false }, { true }) { complete = it }
                        frozen = bottom
                        visibility = alpha.value
                        Text("Writing")
                    }
                }
            }
        }
        compose.onNodeWithText("Writing").assertExists()
        fun dispatchIme(visible: Boolean) = compose.runOnUiThread {
            val decor = requireNotNull(ShadowDialog.getLatestDialog()?.window).decorView
            decor.dispatchApplyWindowInsets(WindowInsets.Builder()
                .setInsets(WindowInsets.Type.ime(), android.graphics.Insets.NONE)
                .setVisible(WindowInsets.Type.ime(), visible).build())
        }
        dispatchIme(true)
        compose.waitForIdle()
        dispatchIme(false)
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(200)
        waitForMainCondition("the close attempt starts") { complete != null }
        compose.runOnIdle {
            assertEquals(0, frozen)
            assertEquals(0f, visibility)
            requireNotNull(complete)(false)
        }
        compose.runOnIdle {
            assertNull(frozen)
            assertEquals(1f, visibility)
        }
    }

    @Test
    fun galleryStartsAtTheTappedImageAndSavesThePageSelectedBySwipe() {
        createHost()
        val bitmap = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888).asImageBitmap()
        val saved = mutableListOf<String>()
        var firstImageAvailable = false
        val images = listOf("first.png", "second.png", "third.png").map { name ->
            LightboxItem(name, name, { bitmap.takeUnless { name == "first.png" } }, {
                if (name != "first.png" || firstImageAvailable) ProtectedImageResult.Loaded(bitmap)
                else ProtectedImageResult.Failed(retryable = true)
            }, { saved.add(name) })
        }
        compose.runOnUiThread {
            host.get().setContent {
                MoeriseTheme { ImageGalleryDialog(images, GallerySelection(1, bitmap), strings) {} }
            }
        }
        val index = compose.onNodeWithTag("attachment_page")
        val photo = { name: String -> compose.onNodeWithContentDescription(name) }
        fun swipe(name: String, left: Boolean) = photo(name).performTouchInput {
            val endX = if (left) center.x * .12f else width - center.x * .12f
            swipe(center, Offset(endX, center.y), 200)
        }
        index.assertTextEquals("2 / 3")
        swipe("second.png", left = true)
        index.assertTextEquals("3 / 3")
        photo("third.png").performTouchInput { doubleClick(center) }
        swipe("third.png", left = false)
        index.assertTextEquals("3 / 3")
        photo("third.png").performTouchInput { doubleClick(center) }
        swipe("third.png", left = false)
        index.assertTextEquals("2 / 3")
        photo("second.png").performTouchInput { longClick(center) }
        compose.onNodeWithText("Save to gallery").performClick()
        compose.runOnIdle { assertEquals(listOf("second.png"), saved) }
        photo("second.png").performTouchInput { doubleClick(center) }
        photo("second.png").performTouchInput { doubleClick(center) }
        swipe("second.png", left = true)
        index.assertTextEquals("3 / 3")
        compose.onNodeWithTag("attachment_save").performClick()
        compose.runOnIdle { assertEquals(listOf("second.png", "third.png"), saved) }
        swipe("third.png", left = false)
        swipe("second.png", left = false)
        index.assertTextEquals("1 / 3")
        compose.runOnIdle { firstImageAvailable = true }
        compose.onNodeWithText("Retry").performClick()
        photo("first.png").assertIsDisplayed()
    }

    @OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
    @Test
    fun keyboardCanOpenNavigateAndDismissTheDrawerAndAccessibilityCanCloseIt() {
        createHost(inTouchMode = false)
        var selections = 0
        compose.runOnUiThread {
            host.get().setContent {
                val scope = rememberCoroutineScope()
                val drawer = remember { NavigationDrawerState(scope) }
                MoeriseTheme {
                    NavigationDrawer(drawer, true, strings, {}, modifier = Modifier.testTag("drawer-host"), sheet = {
                        Button(onClick = { selections++ }, modifier = Modifier.testTag("drawer-destination")) { Text("Home") }
                    }) {
                        WebToolbar(strings, onMenu = drawer::open)
                    }
                }
            }
        }
        val root = compose.onNodeWithTag("drawer-host")
        val trigger = compose.onNodeWithTag("open_menu")
        val pane = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Navigation"))
        val destination = compose.onNodeWithTag("drawer-destination")
        root.performKeyInput { pressKey(Key.Tab) }
        trigger.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        pane.assertIsFocused().performKeyInput { pressKey(Key.Tab) }
        destination.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        compose.runOnIdle { assertEquals(1, selections) }
        destination.performKeyInput { pressKey(Key.Escape) }
        pane.assertDoesNotExist()
        trigger.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        pane.performSemanticsAction(SemanticsActions.Dismiss)
        pane.assertDoesNotExist()
        trigger.assertIsFocused()
    }

    @Test
    fun compactCardKeepsTapTargetsAndClosingTheMenuDoesNotRefocusTheEditor() {
        createHost()
        compose.runOnUiThread {
            host.get().setContent {
                val focus = LocalFocusManager.current
                CompositionLocalProvider(LocalLeaveWriting provides { focus.clearFocus() }) {
                    MoeriseTheme {
                        Column {
                            BasicTextField("", {}, modifier = Modifier.fillMaxWidth().height(48.dp).testTag("editor"))
                            TimelineNoteCard(TimelineEntry.Remote(Note("instance", "memos/test", "Remote body\n\n#marked", "NORMAL", "hash",
                                createTime = "2026-11-26T10:00:00Z", tags = listOf("marked"))), "UTC", strings, null, {}, {}, onEdit = {})
                            TimelineNoteCard(TimelineEntry.Local(DraftEntity("queued", "account", "Local body", 1, conflictJson = "{}",
                                createdAt = 1_795_620_000_000L)), "UTC", strings, null, {}, {})
                        }
                    }
                }
            }
        }
        val editor = compose.onNodeWithTag("editor")
        for ((cardTag, actionTags) in listOf(
            "note_card_memos/test" to listOf("note_more_memos/test"),
            "queued_note_queued" to listOf("note_more_queued", "queued_error_queued"),
        )) {
            val card = hasTestTag(cardTag)
            val withinCard = hasAnyAncestor(card)
            val cardBounds = compose.onNode(card).getUnclippedBoundsInRoot()
            val date = compose.onNode(hasTestTag("note_card_date") and withinCard, useUnmergedTree = true).getUnclippedBoundsInRoot()
            val body = compose.onNode(hasTestTag("note_card_body") and withinCard, useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue(date.top - body.bottom in 9.dp..11.dp, "$cardTag: $body → $date")
            assertTrue(cardBounds.bottom - date.bottom in 17.dp..19.dp, "$cardTag: $date → $cardBounds")
            for (tag in actionTags) {
                val bounds = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()
                assertEquals(44.dp, bounds.width)
                assertEquals(44.dp, bounds.height)
                assertTrue(bounds.top >= body.bottom)
                assertTrue(date.top >= bounds.top && date.bottom <= bounds.bottom)
            }
        }
        val markdown = compose.onNode(hasTestTag("note_markdown") and hasAnyAncestor(hasTestTag("note_card_memos/test")))
            .getUnclippedBoundsInRoot()
        val tailTag = compose.onNodeWithText("#marked").getUnclippedBoundsInRoot()
        assertEquals(6.dp, tailTag.top - markdown.bottom)
        val action = compose.onNodeWithTag("note_more_memos/test")

        editor.performClick().assertIsFocused()
        action.performTouchInput { down(center) }
        val withinAction = hasAnyAncestor(hasTestTag("note_more_memos/test"))
        val wash = compose.onNode(hasTestTag("light_icon_feedback") and withinAction, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val icon = compose.onNode(hasTestTag("light_icon_glyph") and withinAction, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val bounds = action.getUnclippedBoundsInRoot()
        assertEquals(30.dp, wash.width)
        assertEquals(30.dp, wash.height)
        assertEquals(bounds.left + bounds.width / 2, wash.left + wash.width / 2)
        assertEquals(bounds.top + bounds.height / 2, wash.top + wash.height / 2)
        assertEquals(icon.left + icon.width / 2, wash.left + wash.width / 2)
        assertEquals(icon.top + icon.height / 2, wash.top + wash.height / 2)
        action.performTouchInput { up() }
        compose.onNode(hasTestTag("light_icon_feedback") and withinAction, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("edit_note_memos/test").performClick()
        editor.assertIsNotFocused()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun localCardKeepsItsMenuAndPreviewsTheStagedImageOffline() {
        createHost()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val files = androidAttachmentFiles(context)
        val bitmap = Bitmap.createBitmap(240, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF567A72.toInt()) }
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        val file = runBlocking { files.stage("paper.png", "image/png", bytes) }
        val draft = DraftEntity("waiting", "origin\u0000instance\u0000users/owner", "Queued body #trail\n\n#day", 1,
            attachmentsJson = CoreJson.encodeToString(AttachmentEdits(staged = listOf(file))))
        val note = Note("instance", "memos/test", draft.content, "NORMAL", "hash", tags = listOf("trail", "day"))
        val entry = mutableStateOf<TimelineEntry>(TimelineEntry.Local(draft))
        val online = mutableStateOf(true)
        val dark = mutableStateOf(false)
        val actions = mutableListOf<String>()
        try {
            compose.runOnUiThread {
                host.get().setContent {
                    MoeriseTheme(darkTheme = dark.value) {
                        Box(Modifier.fillMaxSize().background(MoeriseColors.Paper).padding(horizontal = 14.dp)) {
                            TimelineNoteCard(entry.value, "UTC", strings, null, { actions += it }, { actions += "edit" },
                                onEdit = { actions += "edit" }, onState = { actions += "state" },
                                onDelete = { actions += "delete" }, onWalk = { actions += "walk" }, online = online.value)
                        }
                    }
                }
            }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("decoded_attachment_image").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("decoded_attachment_image").assertIsDisplayed().performClick()
            compose.onNodeWithTag("attachment_preview").assertIsDisplayed()
            compose.onNodeWithContentDescription("Close image").performClick()
            val menu = compose.onNodeWithTag("note_more_waiting")
            menu.performClick()
            for (action in listOf("edit", "archive", "walk", "copy", "delete")) compose.onNodeWithTag("${action}_note_waiting").assertIsDisplayed()
            compose.onNodeWithTag("walk_note_waiting").assertIsNotEnabled()
            compose.runOnIdle { online.value = false }
            compose.onNodeWithTag("archive_note_waiting").assertIsEnabled()
            compose.onNodeWithTag("delete_note_waiting").assertIsEnabled()
            val walk = compose.onNodeWithTag("walk_note_waiting").assertIsEnabled()
            walk.performMouseInput { moveTo(center) }
            walk.performClick()
            menu.performClick()
            compose.onNodeWithTag("delete_note_waiting").performClick()
            compose.onNodeWithTag("delete_confirm_waiting").assertIsEnabled()
            compose.onNodeWithTag("delete_cancel_waiting").performClick()
            compose.runOnIdle { dark.value = true }
            menu.performClick()
            compose.onNodeWithTag("delete_note_waiting").assertIsDisplayed()
            compose.onNodeWithTag("delete_note_waiting").performClick()
            compose.onNodeWithTag("delete_confirm_waiting").assertIsEnabled()
            compose.onNodeWithTag("delete_cancel_waiting").performClick()
            compose.onNodeWithTag("decoded_attachment_image").performClick()
            compose.onNodeWithTag("attachment_preview").assertIsDisplayed()
            compose.onNodeWithContentDescription("Close image").performClick()
            compose.onNodeWithText("#day").performClick()
            menu.performClick()
            compose.runOnIdle { entry.value = TimelineEntry.Remote(note, entry.value.key) }
            for (action in listOf("edit", "archive", "walk", "copy", "delete")) compose.onNodeWithTag("${action}_note_${note.name}").assertIsEnabled()
            compose.onNodeWithTag("edit_note_${note.name}").performClick()
            val existing = draft.copy(targetName = note.name, baselineJson = CoreJson.encodeToString(note), sourceHash = note.sourceHash)
            compose.runOnIdle { entry.value = TimelineEntry.Local(existing, entry.value.key) }
            menu.performClick()
            for (action in listOf("edit", "archive", "walk", "copy", "delete")) compose.onNodeWithTag("${action}_note_waiting").assertIsEnabled()
            compose.onNodeWithTag("archive_note_waiting").performClick()
            compose.runOnIdle { entry.value = TimelineEntry.Local(existing, entry.value.key, note.copy(state = "ARCHIVED")) }
            menu.performClick()
            compose.onNodeWithTag("walk_note_waiting").assertDoesNotExist()
            val restore = compose.onNodeWithTag("archive_note_waiting").assertTextEquals("Restore").assertIsEnabled()
            restore.performClick()
            assertEquals(listOf("walk", "day", "edit", "state", "state"), actions)
        } finally {
            runBlocking { files.remove(file) }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun composerScrimAndSheetAdvanceTogetherAndReducedMotionStartsAtRest() {
        createHost()
        val shows = mutableStateOf(false)
        val reduced = mutableStateOf(false)
        val coordinates = AtomicReference<LayoutCoordinates>()
        compose.runOnUiThread {
            host.get().setContent {
                MoeriseTheme {
                    Box(Modifier.fillMaxSize().background(MoeriseColors.Paper)) {
                        if (shows.value) CompositionLocalProvider(LocalReducedMotion provides reduced.value) {
                            ComposerEntrance(strings, {}) { motion ->
                                Box(motion.size(220.dp, 120.dp).background(MoeriseColors.Accent)
                                    .onGloballyPositioned(coordinates::set).testTag("entrance_sheet"))
                            }
                        }
                    }
                }
            }
        }
        fun paint(): List<Float> {
            val frame = activityBitmap()
            try {
                return listOf(Color(frame.getPixel(frame.width / 2, frame.height / 2)).luminance(),
                    Color(frame.getPixel(frame.width / 2, (frame.height * .93f).toInt())).luminance())
            } finally { frame.recycle() }
        }
        val paper = paint()
        val panel = compose.onNodeWithTag("entrance_sheet")
        fun changeEntrance(visible: Boolean, reduceMotion: Boolean = false) {
            compose.runOnUiThread {
                reduced.value = reduceMotion
                shows.value = visible
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeByFrame()
        }
        fun top() = compose.runOnUiThread { requireNotNull(coordinates.get()).positionInWindow().y }
        compose.mainClock.autoAdvance = false
        try {
            changeEntrance(true)
            assertEquals(paper, paint())
            val initialTop = top()
            compose.mainClock.advanceTimeBy(64)
            val mid = paint()
            val middleTop = panel.fetchSemanticsNode().boundsInWindow.top
            compose.mainClock.advanceTimeBy(500)
            val resting = paint()
            val bounds = panel.getUnclippedBoundsInRoot()
            assertTrue(resting[0] < mid[0] && mid[0] < paper[0], "$paper → $mid → $resting")
            assertTrue(resting[1] < mid[1] && mid[1] < paper[1], "$paper → $mid → $resting")
            assertTrue(initialTop > middleTop && middleTop > panel.fetchSemanticsNode().boundsInWindow.top)
            assertEquals(220.dp, bounds.width)
            assertEquals(120.dp, bounds.height)
            assertEquals(70.dp, bounds.left)
            changeEntrance(false)
            changeEntrance(true, reduceMotion = true)
            assertEquals(resting, paint())
            assertEquals(bounds, panel.getUnclippedBoundsInRoot())
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun deletionRestoresTheCardOnConflictAndOffersACheckWhenTheReceiptIsLost() {
        createHost()
        val folder = Files.createTempDirectory("moerise-optimistic-delete").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(database)
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val session = SessionController(MemorySecrets(), true, scope, themeStore = MemoryUiThemeStore(UiTheme.LIGHT))
        val first = Note("instance", "memos/first", "Delete this card", "NORMAL", "first", createTime = "2026-11-26T12:00:00Z")
        val second = first.copy(name = "memos/second", content = "Following card", createTime = "2026-11-26T11:00:00Z")
        val requests = AtomicInteger()
        val checks = AtomicInteger()
        val unrelatedWrites = AtomicInteger()
        val releaseCheck = CountDownLatch(1)
        val releases = List(2) { CountDownLatch(1) }
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                    "/api/app/v1/capabilities" -> MockResponse().setBody("""{"login_methods":["password"],"notes":"ready"}""")
                    "/api/app/v1/session" -> MockResponse().setBody("""{"instance_id":"instance","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
                    "/api/app/v1/sync/notes" -> MockResponse().setBody(CoreJson.encodeToString(SyncNotesResponse(
                        "delta", nextCursor = "cursor", syncGeneration = "generation")))
                    "/api/app/v1/notes" -> {
                        check(request.method == "POST")
                        unrelatedWrites.incrementAndGet()
                        MockResponse().setResponseCode(503).setBody("""{"error":{"code":"HTTP_503","retryable":true}}""")
                    }
                    "/api/app/v1/notes/second" -> {
                        check(request.method == "DELETE")
                        MockResponse().setResponseCode(404).setBody("""{"error":{"code":"SOURCE_NOT_FOUND"}}""")
                    }
                    "/api/app/v1/notes/first" -> {
                        when (request.method) {
                            "DELETE" -> {
                                val attempt = requests.getAndIncrement()
                                check(releases[attempt].await(10, TimeUnit.SECONDS))
                                if (attempt == 0) MockResponse().setResponseCode(409).setBody(
                                    """{"error":{"code":"SOURCE_CHANGED","message":"Source memo changed; reload the note before writing","retryable":true}}""")
                                else MockResponse().setResponseCode(503).setBody("""{"error":{"code":"WRITE_OUTCOME_UNKNOWN","retryable":true}}""")
                            }
                            "GET" -> {
                                checks.incrementAndGet()
                                check(releaseCheck.await(10, TimeUnit.SECONDS))
                                MockResponse().setResponseCode(404).setBody("""{"error":{"code":"SOURCE_NOT_FOUND"}}""")
                            }
                            else -> error("Unexpected ${request.method}")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        try {
            val origin = server.url("/").toString().removeSuffix("/")
            val account = "$origin\u0000instance\u0000users/owner"
            runBlocking {
                database.dao().putSyncState(SyncStateEntity(account, "cursor", "generation", true, 1))
                repository.recordLocalNote(account, first)
                repository.recordLocalNote(account, second)
            }
            val mobile = MobileController(session, { repository }, scope)
            compose.runOnIdle { session.language(UiLanguage.ENGLISH); session.login(origin, "owner", "test-password") }
            waitForMainCondition("the session and replica are ready") { session.state.value.connected && mobile.timeline.state.value.notes.size == 2 }
            compose.runOnUiThread { host.get().setContent { MoeriseApp(mobile) } }
            val deleting = compose.onNodeWithTag("note_card_${first.name}")
            val following = compose.onNodeWithTag("note_card_${second.name}")
            val followingMenu = compose.onNodeWithTag("note_more_${second.name}")
            val followingDelete = compose.onNodeWithTag("delete_note_${second.name}")
            val followingConfirm = compose.onNodeWithTag("delete_confirm_${second.name}")
            val originalTop = following.getUnclippedBoundsInRoot().top
            followingMenu.performClick()
            followingDelete.performClick()
            followingConfirm.assertIsEnabled()
            fun confirm(attempt: Int) {
                deleting.assertIsDisplayed()
                compose.onNodeWithTag("note_more_${first.name}").performClick()
                compose.onNodeWithTag("delete_note_${first.name}").performClick()
                compose.onNodeWithTag("delete_confirm_${first.name}").performClick()
                waitForMainCondition("the background DELETE is awaiting its receipt") { requests.get() == attempt + 1 }
                waitForMainCondition("the deleted card leaves the timeline") { mobile.timeline.state.value.notes.none { it.name == first.name } }
                deleting.assertDoesNotExist()
                if (attempt == 0) {
                    assertTrue(following.getUnclippedBoundsInRoot().top < originalTop)
                    followingConfirm.assertIsEnabled()
                    followingMenu.performClick()
                    followingDelete.assertIsEnabled().performClick()
                    followingConfirm.performClick()
                    waitForMainCondition("the second card is deleted locally while the first is in flight") {
                        mobile.timeline.state.value.notes.none { it.name == second.name }
                    }
                    following.assertDoesNotExist()
                }
                assertNotNull(runBlocking { repository.localNote(account, first.name) })
                releases[attempt].countDown()
            }
            confirm(0)
            waitForMainCondition("the rejected deletion restores the original card") { mobile.timeline.state.value.notes.any { it.name == first.name } }
            deleting.assertIsDisplayed()
            compose.onNodeWithText("The server note changed. Refresh before deleting.").assertIsDisplayed()
            waitForMainCondition("the rejected delete keeps sync connected") { mobile.sync.state.value.status == SyncStatus.CONNECTED }
            confirm(1)
            waitForMainCondition("the missing receipt has a persisted check entry") {
                mobile.uncertainDeletions.value?.second?.singleOrNull()?.name == first.name
            }
            val check = compose.onNodeWithTag("check_delete_${first.name}").assertIsDisplayed().assertIsEnabled()
            deleting.assertDoesNotExist()
            assertNull(mobile.homeNote.state.value.name)
            assertTrue(check.getUnclippedBoundsInRoot().height >= 44.dp)
            followingMenu.assertDoesNotExist()
            val queued = runBlocking {
                val draft = repository.restore(account).draft
                repository.submit(draft.copy(content = "Unrelated note", revision = 1)).frozen
            }
            waitForMainCondition("the queued note reaches the timeline before the manual check") {
                mobile.timeline.state.value.localDrafts.any { it.id == queued.id }
            }
            check.performClick()
            waitForMainCondition("the selected check reaches Core ahead of the failing queued write") { checks.get() == 1 }
            assertEquals(0, unrelatedWrites.get())
            check.assertIsDisplayed()
            releaseCheck.countDown()
            waitForMainCondition("both deletes settle") {
                runBlocking { repository.action(account, first.name) == null && repository.action(account, second.name) == null }
            }
            deleting.assertDoesNotExist()
            waitForMainCondition("the settled check disappears") { mobile.uncertainDeletions.value?.second?.isEmpty() == true }
            check.assertDoesNotExist()
            assertEquals(2, requests.get())
            waitForMainCondition("ordinary queue draining resumes after the check") { unrelatedWrites.get() == 1 }
            assertNotNull(runBlocking { repository.storedDraftOrNull(account, queued.id) })
            assertNull(runBlocking { repository.localNote(account, second.name) })
            assertNull(runBlocking { repository.localNote(account, first.name) })
        } finally {
            releases.forEach { it.countDown() }
            releaseCheck.countDown()
            try {
                try { compose.runOnUiThread { session.close(); job.cancel() } }
                finally { server.shutdown() }
                waitForMainCondition("deletion coroutines stop") { job.isCompleted }
            } finally { database.close(); folder.deleteRecursively() }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun largeFontExpandsTheDateWithoutShrinkingColophonActions() {
        createHost()
        compose.runOnUiThread {
            host.get().setContent {
                val density = androidx.compose.ui.platform.LocalDensity.current.density
                CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density, 2f)) {
                    MoeriseTheme {
                        TimelineNoteCard(TimelineEntry.Local(DraftEntity("scaled", "account", "正文", 1, conflictJson = "{}",
                            createdAt = 1_795_620_000_000L)), "UTC", strings, null, {}, {}, today = "2026-11-26")
                    }
                }
            }
        }
        val card = compose.onNodeWithTag("queued_note_scaled").getUnclippedBoundsInRoot()
        val body = compose.onNodeWithTag("note_card_body").getUnclippedBoundsInRoot()
        val date = compose.onNodeWithTag("note_card_date").getUnclippedBoundsInRoot()
        assertTrue(date.height >= 32.dp)
        assertTrue(date.top - body.bottom in 9.dp..11.dp)
        assertTrue(card.bottom - body.bottom > 44.dp)
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and
            hasAnyAncestor(hasTestTag("note_card_date")), useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        val layout = layouts.single()
        assertFalse(layout.hasVisualOverflow, "${layout.layoutInput.text}: ${layout.size}; width=${layout.didOverflowWidth}, height=${layout.didOverflowHeight}")
        for (tag in listOf("note_more_scaled", "queued_error_scaled")) {
            val action = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()
            assertEquals(44.dp, action.width)
            assertEquals(44.dp, action.height)
            assertTrue(action.top >= body.bottom)
        }
    }

    @Test
    fun copyingBothCardKindsKeepsOriginalMarkdownWhitespaceAndPureTagLine() {
        createHost()
        val original = "  正文 **强调** #日记\n后文\n\n#想法\n "
        val remote = Note("instance", "memos/copy", original, "NORMAL", "hash", tags = listOf("日记", "想法"))
        val entry = mutableStateOf<TimelineEntry>(TimelineEntry.Local(DraftEntity("copy", "account", original, 1)))
        compose.runOnUiThread {
            host.get().setContent {
                MoeriseTheme { TimelineNoteCard(entry.value, "UTC", strings, null, {}, {}) }
            }
        }
        val clipboard = requireNotNull(host.get().getSystemService(ClipboardManager::class.java))
        for (id in listOf("copy", remote.name)) {
            if (id == remote.name) compose.runOnIdle { entry.value = TimelineEntry.Remote(remote) }
            compose.onNodeWithTag("note_more_$id").performClick()
            compose.onNodeWithTag("copy_note_$id").assertTextContains("Copy").performClick()
            compose.runOnIdle { assertEquals(original, clipboard.primaryClip?.getItemAt(0)?.text?.toString()) }
        }
    }

    @Test
    fun queuedTagsCanBeSelectedBeforeAndAfterConfirmation() {
        createHost()
        val content = "正文 #日记\n\n#想法"
        val remote = Note("instance", "memos/tags", content, "NORMAL", "hash", tags = listOf("日记", "想法"))
        val entry = mutableStateOf<TimelineEntry>(TimelineEntry.Local(DraftEntity("tags", "account", content, 1)))
        val selected = mutableListOf<String>()
        compose.runOnUiThread {
            host.get().setContent {
                MoeriseTheme { TimelineNoteCard(entry.value, "UTC", strings, null, { selected += it }, {}) }
            }
        }
        fun inlineLinks() = compose.onNodeWithText("正文 #日记", useUnmergedTree = true).fetchSemanticsNode()
            .config[SemanticsProperties.Text].flatMap { it.getLinkAnnotations(0, it.length) }
        for (confirmed in listOf(false, true)) {
            if (confirmed) compose.runOnIdle { entry.value = TimelineEntry.Remote(remote) }
            val link = inlineLinks().single().item as LinkAnnotation.Clickable
            compose.runOnIdle { requireNotNull(link.linkInteractionListener).onClick(link) }
            compose.onNodeWithText("#想法").assertHasClickAction().performClick()
        }
        compose.runOnIdle { assertEquals(listOf("日记", "想法", "日记", "想法"), selected) }
    }

    @Test
    fun markdownShowsShortAndLongFirstMountsAndKeepsSingleLineBreaks() {
        createHost()
        val paragraph = "A".repeat(65_531) + " end."
        val text = mutableStateOf(paragraph)
        compose.runOnUiThread {
            host.get().setContent { MoeriseTheme { MarkdownBody(text.value) } }
        }
        compose.onNodeWithText(paragraph).assertExists()
        compose.runOnIdle { text.value = "甲\n乙\n\n> 丙\n> 丁" }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("丙\n丁").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("甲\n乙").assertExists()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun readingQuoteBarsAlignWithRenderedGlyphs() {
        createHost()
        val text = mutableStateOf("> 引用")
        compose.runOnUiThread {
            host.get().setContent {
                MoeriseTheme {
                    MarkdownBody(text.value, Modifier.width(150.dp).background(MoeriseColors.Paper).testTag("quote_body"))
                }
            }
        }
        for (sample in listOf("> 引用", "> " + "长句".repeat(12), "> 首行\n>\n> 末行")) {
            compose.runOnIdle { text.value = sample }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(sample.substringAfterLast("> "), substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            withNodeBitmap(compose.onNodeWithTag("quote_body")) { bitmap ->
                val density = host.get().resources.displayMetrics.density
                val bar = LightMoerisePalette.QuoteBar.toArgb()
                val rows = (0 until bitmap.height).filter { y ->
                    (0 until (5 * density).toInt()).any { bitmap.getPixel(it, y) == bar }
                }
                assertTrue(rows.isNotEmpty(), sample)
                assertEquals((rows.first()..rows.last()).toList(), rows, sample)
                val middle = rows[rows.size / 2]
                assertEquals((2 * density).toInt(), (0 until bitmap.width).count { bitmap.getPixel(it, middle) == bar }, sample)
                val glyphs = (0 until bitmap.height).filter { y ->
                    ((14 * density).toInt() until bitmap.width).any { x ->
                        android.graphics.Color.red(bitmap.getPixel(x, y)) < 160
                    }
                }
                assertTrue(glyphs.isNotEmpty(), sample)
                assertTrue(kotlin.math.abs(rows.first() - glyphs.first()) <= 2 * density,
                    "$sample: bar ${rows.first()}..${rows.last()}, glyphs ${glyphs.first()}..${glyphs.last()}")
                assertTrue(kotlin.math.abs(rows.last() - glyphs.last()) <= 2 * density,
                    "$sample: bar ${rows.first()}..${rows.last()}, glyphs ${glyphs.first()}..${glyphs.last()}")
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun readingQuoteBarsIncludeImageAndDividerBoundaries() {
        createHost()
        val imageColor = android.graphics.Color.rgb(82, 75, 62)
        val png = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888).let { bitmap ->
            try {
                bitmap.eraseColor(imageColor)
                ByteArrayOutputStream().use { output ->
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)); output.toByteArray()
                }
            } finally { bitmap.recycle() }
        }
        val requested = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val origin = "https://quote-boundary.example"
        val client = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session"))
                respond("""{"instance_id":"instance","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
            else { requested.complete(Unit); release.await(); respond(png) }
        }).also { runBlocking { it.bindAccount("$origin\u0000instance\u0000users/owner") } }
        val item = CoreJson.parseToJsonElement("""{"name":"attachments/quote","type":"image/png","filename":"quote.png"}""").jsonObject
        val image = "![图片](/file/attachments/quote)"
        val text = mutableStateOf("> $image\n>\n> 引用正文\n>\n> $image")
        val note = Note("instance", "memos/quote-boundary", text.value, "NORMAL", "hash", attachments = listOf(item))
        try {
            compose.runOnUiThread {
                host.get().setContent {
                    MoeriseTheme {
                        MarkdownBody(text.value, Modifier.width(150.dp).background(MoeriseColors.Paper).testTag("quote_body"),
                            note = note, core = client, strings = strings)
                    }
                }
            }
            fun assertBoundaries(color: Int) {
                withNodeBitmap(compose.onNodeWithTag("quote_body")) { bitmap ->
                    val density = host.get().resources.displayMetrics.density
                    val bar = LightMoerisePalette.QuoteBar.toArgb()
                    val rows = (0 until bitmap.height).filter { y ->
                        (0 until (5 * density).toInt()).any { bitmap.getPixel(it, y) == bar }
                    }
                    val edges = (0 until bitmap.height).filter { y -> bitmap.getPixel(bitmap.width / 2, y) == color }
                    assertTrue(rows.isNotEmpty() && edges.isNotEmpty(), "bar $rows, edges $edges")
                    assertEquals((rows.first()..rows.last()).toList(), rows)
                    assertTrue(kotlin.math.abs(rows.first() - edges.first()) <= 2 * density &&
                        kotlin.math.abs(rows.last() - edges.last()) <= 2 * density,
                        "bar ${rows.first()}..${rows.last()}, content ${edges.first()}..${edges.last()}")
                }
            }
            compose.onNodeWithText("引用正文").assertIsDisplayed()
            waitForMainCondition("the quoted image request has started") { requested.isCompleted }
            assertBoundaries(LightMoerisePalette.Line.toArgb())
            release.complete(Unit)
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("decoded_attachment_image").fetchSemanticsNodes().size == 2 }
            assertBoundaries(imageColor)
            compose.runOnIdle { text.value = "> ---\n>\n> 分隔正文\n>\n> ---" }
            compose.onNodeWithText("分隔正文").assertIsDisplayed()
            assertBoundaries(LightMoerisePalette.Line.toArgb())
        } finally { release.complete(Unit); client.close() }
    }

    @Test
    fun markdownListsKeepTopLevelAlignmentCompactSpacingAndClickableTags() {
        createHost()
        val input = mutableStateOf("前面一段\n- 列表项\n\n1.有序列表\n2、普通写法 #日记")
        val selected = mutableListOf<String>()
        val toggled = mutableListOf<Int>()
        compose.runOnUiThread {
            host.get().setContent {
                MoeriseTheme {
                    MarkdownBody(input.value, tags = listOf("日记"), onTag = { selected += it }, onToggleTask = { toggled += it })
                }
            }
        }
        val intro = compose.onNodeWithText("前面一段").getUnclippedBoundsInRoot()
        val list = compose.onNodeWithText("列表项").getUnclippedBoundsInRoot()
        val ordinary = compose.onNodeWithText("1.有序列表\n2、普通写法 #日记")
        assertEquals(intro.left, ordinary.getUnclippedBoundsInRoot().left)
        assertTrue(list.left > intro.left)
        assertTrue(list.top - intro.bottom in 6.dp..10.dp)
        val text = ordinary.fetchSemanticsNode().config[SemanticsProperties.Text].single()
        val link = text.getLinkAnnotations(0, text.length).single().item as LinkAnnotation.Clickable
        compose.runOnIdle { requireNotNull(link.linkInteractionListener).onClick(link) }
        assertEquals(listOf("日记"), selected)
        compose.runOnIdle { input.value = "1. 甲\n2.\n3. 丙\n- `code\nnext`\n\n正文" }
        for (marker in listOf("1.", "2.", "3.")) compose.onNodeWithText(marker, substring = true).assertExists()
        val code = compose.onNode(hasText("code", substring = true) and hasText("next", substring = true))
        val codeText = code.fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        assertFalse('`' in codeText)
        assertTrue(code.getUnclippedBoundsInRoot().left > intro.left)
        assertEquals(intro.left, compose.onNodeWithText("正文").getUnclippedBoundsInRoot().left)
        compose.runOnIdle { input.value = "1. 甲\n说明一\n2. 乙\n说明二\n3. 丙\n7. 跳号" }
        for (marker in listOf("1.", "2.", "3.", "4.")) {
            val nodes = compose.onAllNodesWithText(marker, substring = true)
            nodes.assertCountEquals(1)
            assertEquals(marker, nodes.fetchSemanticsNodes().single().config[SemanticsProperties.Text].single().text.trim())
        }
        compose.onNodeWithText("7.", substring = true).assertDoesNotExist()
        compose.onNodeWithText("甲\n说明一").assertExists()
        compose.onNodeWithText("乙\n说明二").assertExists()
        val tasks = "开头\r\n\r\n- 列表项\r\n续行\r\n- [ ] 任务"
        compose.runOnIdle { input.value = tasks }
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState,
            androidx.compose.ui.state.ToggleableState.Off)).performClick()
        assertEquals(listOf(tasks.indexOf("[ ]") + 1), toggled)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun walkReadsLocalNotesAndUsesTheOneTimeImmersiveHint() {
        createHost()
        val folder = Files.createTempDirectory("moerise-walk-directory").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(database)
        val secrets = MemorySecrets()
        val origin = "http://127.0.0.1:1"
        val account = "$origin\u0000instance\u0000users/owner"
        val attachment = CoreJson.parseToJsonElement("""{"filename":"notes.pdf"}""") as kotlinx.serialization.json.JsonObject
        val longBody = (1..30).joinToString("\n\n") { "Long first note, paragraph $it" }
        val candidate = Note("instance", "memos/long", longBody, "NORMAL", "hash", createTime = "2026-11-14T20:00:00Z")
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val reduced = mutableStateOf(false)
        runBlocking {
            secrets.write("selected-profile", CoreJson.encodeToString(
                ConnectionProfile(origin, account, "instance", "users/owner", "Owner", "Pacific/Kiritimati")))
            for (index in 1..6) repository.recordLocalNote(account, candidate.copy(
                name = "memos/file-$index", content = "", createTime = "2026-11-16T00:00:00Z", attachments = listOf(attachment)))
            for (index in 1..3) repository.recordLocalNote(account, candidate.copy(
                name = "memos/body-$index", content = "**Substantive body $index** snake_case", createTime = "2026-11-15T00:00:00Z"))
            repository.recordLocalNote(account, candidate)
        }
        val session = SessionController(secrets, true, scope)
        try {
            val mobile = MobileController(session, { repository }, scope)
            waitForMainCondition("the cached account is restored") { session.state.value.profile != null && !session.state.value.loading }
            compose.runOnIdle { mobile.walk.start("memos/missing"); mobile.page("walk") }
            compose.runOnUiThread {
                host.get().setContent {
                    MoeriseTheme {
                        Box(Modifier.width(340.dp).height(320.dp)) {
                            CompositionLocalProvider(LocalReducedMotion provides reduced.value) {
                                DiscoveryScreen("walk", mobile, strings, {}, {}, {}, {})
                            }
                        }
                    }
                }
            }
            waitForMainCondition("an unavailable local seed is reported") { mobile.walk.state.value.seedUnavailable }
            val newPath = compose.onNodeWithTag("walk_new")
            newPath.assertIsDisplayed().performClick()
            waitForMainCondition("a random local note opens") { mobile.walk.state.value.history.size == 1 }
            compose.runOnIdle { mobile.walk.start(candidate.name) }
            waitForMainCondition("the selected long note opens") { mobile.walk.state.value.result?.item?.note?.name == candidate.name }
            compose.onNodeWithTag("walk_start").assertDoesNotExist()
            val intro = compose.onNodeWithText("Long first note, paragraph 1")
            intro.assertIsDisplayed()
            val fixed = newPath.getUnclippedBoundsInRoot()
            compose.onNodeWithTag("discovery_date").performScrollTo().assertIsDisplayed().assertTextEquals("Nov 15, 2026")
            assertEquals(fixed, newPath.getUnclippedBoundsInRoot())
            compose.onNodeWithTag("walk_next").performClick()
            waitForMainCondition("walk advances to step two") { mobile.walk.state.value.cursor == 1 }
            val reading = compose.onNodeWithTag("reading_page")
            reading.performTouchInput { click(Offset(center.x, height * .25f)) }
            compose.onNodeWithTag("immersive_hint").assertIsDisplayed()
            newPath.assertDoesNotExist()
            val piece = compose.onNodeWithTag("reading_piece")
            val bounds = piece.getUnclippedBoundsInRoot()
            reading.performTouchInput {
                down(Offset(width * .25f, height * .25f))
                moveTo(Offset(width * .65f, height * .25f), delayMillis = 180)
            }
            assertEquals(bounds, piece.getUnclippedBoundsInRoot())
            compose.runOnIdle { reduced.value = true }
            reading.performTouchInput { up() }
            assertEquals(0, mobile.walk.state.value.cursor)
            compose.onNodeWithTag("immersive_progress").assertTextEquals("Step 1")
            compose.onNodeWithTag("immersive_date").assertTextEquals("Nov 15, 2026")
            compose.onNodeWithTag("immersive_hint").assertDoesNotExist()
            reading.performTouchInput { click(Offset(center.x, height * .25f)) }
            newPath.assertIsDisplayed()
            compose.onNodeWithTag("immersive_date").assertDoesNotExist()
            reading.performTouchInput { click(Offset(width * .30f, height * .25f)) }
            assertEquals(0, mobile.walk.state.value.cursor)
            newPath.assertIsDisplayed()
            reading.performTouchInput { click(Offset(width * .70f, height * .25f)) }
            assertEquals(1, mobile.walk.state.value.cursor)
            newPath.assertDoesNotExist()
            reading.performTouchInput { click(Offset(width * .30f, height * .25f)) }
            assertEquals(0, mobile.walk.state.value.cursor)
            reading.performTouchInput { click(Offset(width * .50f, height * .25f)) }
            newPath.assertIsDisplayed()
            newPath.performClick()
            waitForMainCondition("a new walk resets history") { mobile.walk.state.value.history.size == 1 }
        } finally {
            compose.runOnUiThread { session.close(); job.cancel() }
            compose.waitForIdle()
            database.close()
            folder.deleteRecursively()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowReadingViewportKeepsTheLargeFontColophonAndBodyInPlace() {
        createHost()
        val folder = Files.createTempDirectory("moerise-walk-font").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(database)
        val secrets = MemorySecrets()
        val origin = "http://127.0.0.1:1"
        val account = "$origin\u0000instance\u0000users/owner"
        val note = Note("instance", "memos/font", "Reading body", "NORMAL", "hash", createTime = "2026-11-14T20:00:00Z")
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        runBlocking {
            secrets.write("selected-profile", CoreJson.encodeToString(
                ConnectionProfile(origin, account, "instance", "users/owner", "Owner", "Pacific/Kiritimati")))
            repository.recordLocalNote(account, note)
        }
        val session = SessionController(secrets, true, scope)
        try {
            val mobile = MobileController(session, { repository }, scope)
            waitForMainCondition("the offline account is restored") { session.state.value.profile != null }
            compose.runOnIdle { mobile.walk.start(note); mobile.page("walk") }
            waitForMainCondition("the offline note has opened") { mobile.walk.state.value.result?.item?.note == note && !mobile.walk.state.value.loading }
            compose.runOnUiThread {
                host.get().setContent {
                    val density = androidx.compose.ui.platform.LocalDensity.current.density
                    CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density, 2f)) {
                        MoeriseTheme {
                            Box(Modifier.width(320.dp).fillMaxHeight()) {
                                DiscoveryScreen("walk", mobile, strings, {}, {}, {}, {})
                            }
                        }
                    }
                }
            }
            val body = compose.onNodeWithText("Reading body")
            assertEquals(320.dp, compose.onNodeWithTag("reading_page").getUnclippedBoundsInRoot().width)
            val anchor = body.fetchSemanticsNode().positionInRoot.y
            body.performTouchInput { click(center) }
            val hint = compose.onNodeWithTag("immersive_hint").assertIsDisplayed()
            val date = compose.onNodeWithTag("immersive_date").assertTextEquals("Nov 15, 2026").assertIsDisplayed()
            val progress = compose.onNodeWithTag("immersive_progress").assertTextEquals("Step 1").assertIsDisplayed()
            val footer = listOf(hint, date, progress).map { node ->
                val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
                val layout = layouts.single()
                assertFalse(layout.hasVisualOverflow, "${layout.layoutInput.text}: ${layout.size}; width=${layout.didOverflowWidth}, height=${layout.didOverflowHeight}")
                assertEquals(node.fetchSemanticsNode().size.height.toFloat(), node.fetchSemanticsNode().boundsInRoot.height)
                node.getUnclippedBoundsInRoot()
            }
            assertTrue(footer[0].bottom <= minOf(footer[1].top, footer[2].top))
            assertTrue(maxOf(footer[1].bottom, footer[2].bottom) - footer[0].top > 64.dp)
            assertEquals(anchor, body.fetchSemanticsNode().positionInRoot.y)
            compose.onNodeWithTag("reading_page").performTouchInput { click(Offset(center.x, height * .25f)) }
            compose.onNodeWithTag("open_menu").assertIsDisplayed()
            assertEquals(anchor, body.fetchSemanticsNode().positionInRoot.y)
        } finally {
            compose.runOnUiThread { session.close(); job.cancel() }
            waitForMainCondition("reading fixture closes") { job.isCompleted }
            database.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun archiveSaveEchoKeepsTheScrollAndComposerEntry() {
        createHost()
        val folder = Files.createTempDirectory("moerise-archive-save-").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(database)
        val secrets = MemorySecrets()
        val origin = "http://127.0.0.1:1"
        val account = "$origin\u0000instance\u0000users/owner"
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        runBlocking {
            secrets.write("selected-profile", CoreJson.encodeToString(ConnectionProfile(origin, account, "instance", "users/owner", "Owner", "UTC")))
            database.dao().putSyncState(SyncStateEntity(account, "cursor", "generation", true, 1))
            for (index in 1..14) repository.recordLocalNote(account, Note("instance", "memos/archive-$index", "Archived note $index",
                "ARCHIVED", "hash", createTime = "2026-11-26T10:00:00Z"))
        }
        val session = SessionController(secrets, true, scope)
        try {
            val mobile = MobileController(session, { repository }, scope)
            compose.runOnUiThread { host.get().setContent { MoeriseApp(mobile) } }
            waitForMainCondition("the local account is ready") { session.state.value.captureAccount == account }
            compose.onNodeWithTag("open_menu").performClick()
            compose.onNodeWithTag("nav_archive").performScrollTo().performClick()
            waitForMainCondition("the archived notes are loaded") { mobile.archive.state.value.notes.size == 14 }
            val timeline = compose.onNodeWithTag("archive_timeline")
            val anchor = compose.onNodeWithTag("note_card_memos/archive-10")
            timeline.performScrollToKey("memos/archive-10")
            val offset = anchor.getUnclippedBoundsInRoot().top - timeline.getUnclippedBoundsInRoot().top
            val entry = compose.onNodeWithTag("quick_compose")
            entry.performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("quick_editor").fetchSemanticsNodes().size == 1 }
            compose.onNodeWithTag("quick_editor").performTextReplacement("Saved from archive")
            compose.onNodeWithTag("quick_save").performClick()
            waitForMainCondition("the archive composer closes after saving") { !mobile.composerOpen.value }
            compose.onNodeWithTag("quick_compose_echo", useUnmergedTree = true).assertTextEquals("Saved").assertIsDisplayed()
            assertEquals(offset, anchor.getUnclippedBoundsInRoot().top - timeline.getUnclippedBoundsInRoot().top)
            entry.performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("quick_editor").fetchSemanticsNodes().size == 1 }
        } finally {
            compose.runOnUiThread { session.close(); job.cancel() }
            compose.waitForIdle()
            database.close(); folder.deleteRecursively()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun archiveAndRestoreRemoveTheOldInkBeforeTheNextCardMovesUp() {
        createHost()
        val folder = Files.createTempDirectory("moerise-archive-ink-").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(database)
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val session = SessionController(MemorySecrets(), true, scope)
        val original = Note("instance", "memos/moving", "M".repeat(23), "NORMAL", "original", createTime = "2026-11-26T12:00:00Z")
        val normalSibling = original.copy(name = "memos/normal", content = "Home sibling", createTime = "2026-11-26T11:00:00Z")
        val archivedSibling = normalSibling.copy(name = "memos/archived", content = "Archive sibling", state = "ARCHIVED")
        val releaseArchive = CountDownLatch(1)
        val releaseRestore = CountDownLatch(1)
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                    "/api/app/v1/capabilities" -> MockResponse().setBody("""{"login_methods":["password"],"notes":"ready"}""")
                    "/api/app/v1/session" -> MockResponse().setBody("""{"instance_id":"instance","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
                    "/api/app/v1/notes/moving" -> if (request.method != "PATCH") MockResponse().setResponseCode(404) else {
                        val archiving = request.body.readUtf8().contains("ARCHIVED")
                        check((if (archiving) releaseArchive else releaseRestore).await(10, TimeUnit.SECONDS))
                        MockResponse().setBody(CoreJson.encodeToString(original.copy(
                            state = if (archiving) "ARCHIVED" else "NORMAL", sourceHash = if (archiving) "archived" else "restored")))
                    }
                    "/api/app/v1/sync/notes" -> MockResponse().setBody(CoreJson.encodeToString(SyncNotesResponse(
                        mode = "delta", items = emptyList(), nextCursor = "cursor", hasMore = false, syncGeneration = "generation")))
                    else -> MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        try {
            val origin = server.url("/").toString().removeSuffix("/")
            val account = "$origin\u0000instance\u0000users/owner"
            runBlocking {
                database.dao().putSyncState(SyncStateEntity(account, "cursor", "generation", true, 1))
                for (note in listOf(original, normalSibling, archivedSibling)) repository.recordLocalNote(account, note)
            }
            val mobile = MobileController(session, { repository }, scope)
            compose.runOnIdle { session.language(UiLanguage.ENGLISH); session.login(origin, "owner", "test-password") }
            waitForMainCondition("the account is connected") { session.state.value.connected && session.state.value.captureAccount == account }
            compose.runOnUiThread { host.get().setContent { MoeriseApp(mobile) } }
            fun move(label: String, sibling: Note, release: CountDownLatch) {
                val card = compose.onNodeWithTag("note_card_${original.name}")
                val peek = compose.onNodeWithTag("note_card_${sibling.name}")
                compose.waitUntil(conditionDescription = "$label shows both cards", timeoutMillis = 10_000) {
                    card.isDisplayed() && peek.isDisplayed()
                }
                val before = peek.getUnclippedBoundsInRoot()
                val ink = compose.onNodeWithText(original.content).fetchSemanticsNode().boundsInWindow
                val samples = mutableListOf<Pair<Int, Int>>()
                val paper = LightMoerisePalette.ScrollPaper.toArgb()
                val bitmap = activityBitmap()
                try {
                    for (column in (ink.left + ink.width * .55f).toInt() until ink.right.toInt())
                        for (line in ink.top.toInt() until ink.bottom.toInt())
                            if (bitmap.getPixel(column, line) != paper) samples += column to line
                } finally { bitmap.recycle() }
                assertTrue(samples.size > 20)
                compose.onNodeWithTag("note_more_${original.name}").performClick()
                val action = compose.onNodeWithTag("archive_note_${original.name}").assertTextEquals(label).assertIsEnabled()
                compose.mainClock.autoAdvance = false
                try {
                    action.performClick()
                    waitForMainCondition("$label changes the visible list before the receipt") {
                        (if (label == "Archive") mobile.timeline else mobile.archive).state.value.notes.none { it.name == original.name }
                    }
                    compose.mainClock.advanceTimeBy(32)
                    card.assertDoesNotExist()
                    assertTrue(peek.getUnclippedBoundsInRoot().top < before.top)
                    val changed = activityBitmap()
                    try { assertTrue(samples.all { (column, line) -> changed.getPixel(column, line) == paper }) }
                    finally { changed.recycle() }
                } finally { compose.mainClock.autoAdvance = true; release.countDown() }
                if (label == "Archive") compose.onNodeWithText("Undo").assertIsDisplayed()
                waitForMainCondition("$label settles") { original.name !in mobile.stateActions.state.value }
                card.assertDoesNotExist()
            }
            move("Archive", normalSibling, releaseArchive)
            compose.onNodeWithTag("open_menu").performClick()
            compose.onNodeWithTag("nav_archive").performScrollTo().performClick()
            waitForMainCondition("the archived note and its neighbor are visible") { mobile.archive.state.value.notes.size == 2 }
            move("Restore", archivedSibling, releaseRestore)
        } finally {
            releaseArchive.countDown(); releaseRestore.countDown()
            try {
                try { compose.runOnUiThread { session.close(); job.cancel() } }
                finally { server.shutdown() }
                waitForMainCondition("archive coroutines stop") { job.isCompleted }
            } finally { database.close(); folder.deleteRecursively() }
        }
    }

    private fun hasTestTagPrefix(prefix: String) = SemanticsMatcher("test tag starts with $prefix") {
        it.config.getOrElse(SemanticsProperties.TestTag) { "" }.startsWith(prefix)
    }

    private fun assertPaperFieldSpacing(first: String, next: String) {
        val field = compose.onNodeWithTag(first, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val title = compose.onNodeWithTag("${first}_label", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val input = compose.onNode(hasTestTag("${first}_empty") or hasTestTag("${first}_filled"), useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
        val nextTitle = compose.onNodeWithTag("${next}_label", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val inner = input.top - title.bottom
        val outer = nextTitle.top - field.bottom
        assertTrue(inner in 3.dp..6.dp && outer in 20.dp..24.dp && outer > inner)
        assertTrue(field.height >= 44.dp && field.bottom - input.bottom in 3.dp..5.dp)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun logoutCheckboxAlignsWithTheTitleAndWholeRowControlsTheWarning() {
        createHost()
        val state = mutableStateOf(LogoutState("account"))
        var confirmed: Boolean? = null
        compose.runOnUiThread {
            host.get().setContent {
                MoeriseTheme { LogoutDialog(state.value, false, strings, { confirmed = it }, {}) }
            }
        }
        val title = compose.onNodeWithTag("logout_title").getUnclippedBoundsInRoot()
        val check = compose.onNodeWithTag("logout_checkmark", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val label = compose.onNodeWithTag("logout_clear_label", useUnmergedTree = true)
        assertEquals(title.left, check.left)
        assertEquals(label.getUnclippedBoundsInRoot().top, check.top)
        val toggle = compose.onNodeWithTag("logout_clear_local").assertIsOff()
        assertTrue(toggle.getUnclippedBoundsInRoot().height >= 44.dp)
        label.performTouchInput { click(center) }
        toggle.assertIsOn()
        val confirm = compose.onNodeWithTag("logout_confirm").assertTextEquals("Confirm deletion and sign out")
        val window = requireNotNull(ShadowDialog.getLatestDialog().window).decorView
        withNodeBitmap(confirm, window) { pixels ->
            assertTrue((0 until pixels.width).any { column -> (0 until pixels.height).any { line ->
                Color(pixels.getPixel(column, line)) == LightMoerisePalette.Danger
            } })
        }
        confirm.performClick()
        assertEquals(true, confirmed)
        compose.runOnIdle { state.value = state.value.copy(counts = LocalRemovalCounts(2, 3, 1)) }
        toggle.assertDoesNotExist()
        compose.onNodeWithTag("logout_cleanup_counts").assertTextEquals("2 queued notes, 3 conflict copies, 1 staged attachments.")
        confirm.assertTextEquals("Delete and sign out")
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conflictPromptAppliesMultilineTextAndSelectedAttachments() {
        createHost()
        val folder = Files.createTempDirectory("moerise-conflict-prompt").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val editor = EditorController({ repo }, { null }, scope)
        val account = "http://127.0.0.1:1\u0000instance\u0000users/owner"
        val file = StagedAttachment("local-a", "a.txt", "text/plain", 1, "hash-a")
        val unused = file.copy(id = "local-b", filename = "b.txt")
        val remote = Note("instance", "memos/one", "Server text", "NORMAL", "server-hash",
            attachments = listOf(buildJsonObject { put("name", "attachments/remote"); put("filename", "remote.txt") }))
        val draft = DraftEntity("conflict", account, "Local text", 1, targetName = remote.name, sourceHash = "old-hash",
            attachmentsJson = CoreJson.encodeToString(AttachmentEdits(staged = listOf(file, unused))),
            conflictJson = buildJsonObject {
                put("submitted", buildJsonObject { put("content", "Submitted text") })
                put("remote", CoreJson.encodeToJsonElement(kotlinx.serialization.serializer<Note>(), remote))
            }.toString())
        val open = mutableStateOf(false)
        try {
            runBlocking { repo.persist(draft); editor.openStored(account, draft.id) }
            compose.runOnUiThread {
                host.get().setContent {
                    MoeriseTheme {
                        Button(onClick = { open.value = true }) { Text("Open merge") }
                        if (open.value) {
                            val editorState = editor.state.collectAsState().value
                            ConflictDialog(editorState, editor, strings, { _, _ -> error("Unexpected fork") }, { open.value = false })
                        }
                    }
                }
            }
            compose.onNodeWithText("Open merge").performClick()
            val field = compose.onNodeWithTag("conflict_merge_content", useUnmergedTree = true).performScrollTo()
            val label = compose.onNodeWithTag("conflict_merge_content_label", useUnmergedTree = true).getUnclippedBoundsInRoot()
            val input = compose.onNodeWithTag("conflict_merge_content_filled", useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue(field.getUnclippedBoundsInRoot().height >= 44.dp)
            assertTrue(input.top - label.bottom in 3.dp..6.dp)
            field.performTextReplacement("合并正文\n第二行\n第三行")
            compose.onNodeWithTag("conflict_add_local-a").performScrollTo().assertIsOn()
            compose.onNodeWithTag("conflict_add_local-b").performScrollTo().assertIsOn().performClick().assertIsOff()
            compose.onNodeWithTag("conflict_remove_attachments/remote").performScrollTo().assertIsOff().performClick().assertIsOn()
            compose.onNodeWithTag("conflict_apply").performClick()
            assertFalse(open.value)
            waitForMainCondition("the merged text and attachments are committed") {
                editor.state.value.savedRevision == draft.revision + 1
            }
            val saved = runBlocking { repo.storedDraft(account, draft.id).draft }
            assertEquals("合并正文\n第二行\n第三行", saved.content)
            assertEquals(AttachmentEdits(staged = listOf(file), removed = listOf("attachments/remote")), saved.attachmentEdits())
            assertEquals(remote.sourceHash, saved.sourceHash)
            assertNull(saved.conflictJson)
        } finally {
            compose.runOnUiThread { scope.cancel() }
            db.close()
            folder.deleteRecursively()
        }
    }

    private fun assertButtonPalette(node: SemanticsNodeInteraction, fill: Color, frame: Color, window: View = host.get().window.decorView) {
        withNodeBitmap(node, window) { pixels ->
            assertTrue((0 until pixels.width).any { x -> Color(pixels.getPixel(x, pixels.height / 4)) == fill })
            assertTrue((0 until pixels.width).any { x -> Color(pixels.getPixel(x, pixels.height / 2)) == frame })
        }
    }

    private fun activityBitmap(waitForIdle: Boolean = true, window: View = host.get().window.decorView): Bitmap {
        if (waitForIdle) compose.waitForIdle()
        return compose.runOnUiThread {
            Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888).apply {
                window.draw(android.graphics.Canvas(this))
            }
        }
    }

    private fun <Result> withNodeBitmap(node: SemanticsNodeInteraction, window: View = host.get().window.decorView, read: (Bitmap) -> Result): Result {
        val bounds = node.fetchSemanticsNode().boundsInWindow
        val frame = activityBitmap(window = window)
        try {
            val pixels = Bitmap.createBitmap(frame, bounds.left.toInt(), bounds.top.toInt(), bounds.width.toInt(), bounds.height.toInt())
            try { return read(pixels) }
            finally { if (pixels !== frame) pixels.recycle() }
        } finally { frame.recycle() }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(shadows = [ReadingMagnifierShadow::class])
    fun onlineWalkFallsBackToLocalNotesAndReviewUsesTheFullServiceDate() {
        createHost()
        val folder = Files.createTempDirectory("moerise-online-directory").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(database)
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val session = SessionController(MemorySecrets(), true, scope)
        val timezone = "Asia/Hong_Kong"
        val beforeMidnight = "2026-10-29T15:55:00Z"
        val afterMidnight = Instant.parse("2026-10-29T16:05:00Z")
        assertEquals("Oct 29, 2026", displayNoteDay(beforeMidnight, timezone, english = true))
        assertEquals("Oct 30, 2026", displayNoteDay(afterMidnight.toString(), timezone, english = true))
        val recent = Note("instance", "memos/recent", "Review first paragraph", "NORMAL", "hash",
            createTime = Instant.ofEpochMilli(epochMillis() - 600_000).toString())
        val openingNote = recent.copy(name = "memos/opening", content = (1..30).joinToString("\n\n") { "Walk opening paragraph $it" })
        val longReview = recent.copy(name = "memos/long-review", createTime = beforeMidnight,
            content = (1..32).joinToString("\n\n") { "Review paragraph $it" })
        val review = ReviewBatch("day", "2026-10-30", timezone, listOf(
            ReviewItem(recent.name, recent.sourceHash, recent.createTime, unavailable = false, note = recent),
            ReviewItem("memos/missing", "deleted", recent.createTime, unavailable = true),
            ReviewItem(longReview.name, longReview.sourceHash, longReview.createTime, unavailable = false, note = longReview),
        ))
        val syncAvailable = java.util.concurrent.atomic.AtomicBoolean()
        val initialWalkRequests = java.util.concurrent.atomic.AtomicInteger()
        val openingTurnRequests = java.util.concurrent.atomic.AtomicInteger()
        val holdShortRetry = java.util.concurrent.atomic.AtomicBoolean()
        val shortRetryArrived = CountDownLatch(1)
        val releaseShortRetry = CountDownLatch(1)
        val settingsAvailable = java.util.concurrent.atomic.AtomicBoolean()
        val advance = java.util.concurrent.atomic.AtomicBoolean()
        val freshTurnArrived = CountDownLatch(1)
        val releaseFreshTurn = CountDownLatch(1)
        val abandonedTurnArrived = CountDownLatch(1)
        val releaseAbandonedTurn = CountDownLatch(1)
        val abandonFirstTurn = java.util.concurrent.atomic.AtomicBoolean()
        val fourthRequests = java.util.concurrent.atomic.AtomicInteger()
        val syncedNotes = listOf(recent, recent.copy(name = "memos/synced", content = "Synced while the walk was open"))
        val third = recent.copy(name = "memos/third", createTime = beforeMidnight, content = "Third walk note")
        val previewUrl = "https://example.org/preview"
        val fourth = recent.copy(name = "memos/fourth", createTime = afterMidnight.toString(), content = "Fourth prefetched walk note\n\n<$previewUrl>")
        val openedUrls = mutableListOf<String>()
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                    "/api/app/v1/capabilities" -> MockResponse().setBody("""{"version":"0.4.0","login_methods":["password"],"notes":"ready","telemetry":{"schema":1,"allowed":true}}""")
                    "/api/app/v1/session" -> MockResponse().setBody("""{"instance_id":"instance","user":{"name":"users/owner"},"timezone":"$timezone","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
                    "/api/app/v1/walks/start" -> if (initialWalkRequests.incrementAndGet() == 1) MockResponse().setBody(
                        CoreJson.encodeToString(WalkResult("random", WalkHit(openingNote), listOf(openingNote.name), false, emptyList())))
                    else MockResponse().setResponseCode(503).setBody("""{"error":{"code":"INDEX_NOT_READY"}}""")
                    "/api/app/v1/walks/next" -> {
                        val body = request.body.readUtf8()
                        if (!advance.get()) {
                            if (abandonFirstTurn.compareAndSet(true, false)) {
                                abandonedTurnArrived.countDown()
                                check(releaseAbandonedTurn.await(10, TimeUnit.SECONDS))
                            }
                            if (body.contains(openingNote.name)) openingTurnRequests.incrementAndGet()
                            else if (holdShortRetry.compareAndSet(true, false)) {
                                shortRetryArrived.countDown()
                                check(releaseShortRetry.await(10, TimeUnit.SECONDS))
                            }
                            MockResponse().setResponseCode(503).setBody("""{"error":{"code":"INDEX_NOT_READY"}}""")
                        } else {
                            val path = (CoreJson.parseToJsonElement(body) as kotlinx.serialization.json.JsonObject)["path"]
                            val visited = (path as kotlinx.serialization.json.JsonArray).map { (it as kotlinx.serialization.json.JsonPrimitive).content }
                            val target = when (visited.lastOrNull()) {
                                fourth.name -> null
                                third.name -> fourth.also { fourthRequests.incrementAndGet() }
                                else -> {
                                    freshTurnArrived.countDown()
                                    check(releaseFreshTurn.await(10, TimeUnit.SECONDS))
                                    third
                                }
                            }
                            MockResponse().setBody(CoreJson.encodeToString(WalkResult("continue", target?.let(::WalkHit),
                                visited + listOfNotNull(target?.name), target == null, emptyList())))
                        }
                    }
                    "/api/app/v1/sync/notes" -> {
                        val available = syncAvailable.get()
                        MockResponse().setBody(CoreJson.encodeToString(SyncNotesResponse(
                            mode = if (request.requestUrl?.queryParameter("cursor") == null) "full" else "delta",
                            items = if (available) syncedNotes else emptyList(),
                            nextCursor = if (available) "synced" else "empty", syncGeneration = "walk-test")))
                    }
                    "/api/app/v1/reviews/daily" -> MockResponse().setBody(CoreJson.encodeToString(review))
                    "/api/app/v1/settings" -> if (settingsAvailable.get()) MockResponse().setBody(settingsPayload(timezone)) else MockResponse().setResponseCode(404)
                    else -> MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        try {
            val origin = server.url("/").toString().removeSuffix("/")
            val owner = "$origin\u0000instance\u0000users/owner"
            runBlocking { database.dao().putSyncState(SyncStateEntity(owner, "empty", "walk-test", true, 1)) }
            val preferences = MemoryInstallPreferences().apply { write("choice-v1", "on") }
            val mobile = MobileController(session, { repository }, scope, installPreferences = preferences)
            fun walkRows() = preferences.read("aggregate")?.let { CoreJson.decodeFromString<UsageWindow>(it) }
                ?.batch?.rows.orEmpty().filter { it.operation == "walk" }
            compose.runOnIdle { session.login(server.url("/").toString(), "owner", "test-password") }
            waitForMainCondition("the Core test account is connected") { session.state.value.connected }
            compose.runOnUiThread {
                session.language(UiLanguage.ENGLISH)
                host.get().setContent {
                    val urls = remember { object : UriHandler {
                        override fun openUri(uri: String) { openedUrls += uri }
                    } }
                    CompositionLocalProvider(LocalUriHandler provides urls) { MoeriseApp(mobile) }
                }
            }
            compose.waitUntil(10_000) { compose.onNodeWithTag("open_menu").isDisplayed() }
            compose.runOnIdle { mobile.privacy.editorDisplayed(null) }
            waitForMainCondition("usage sharing is available") { mobile.privacy.state.value.allowed == true }
            compose.onNodeWithTag("open_menu").performClick()
            waitForMainCondition("opening the drawer prefetches a walk") { initialWalkRequests.get() == 1 }
            assertNull(mobile.walk.state.value.result)
            assertTrue(walkRows().isEmpty())
            compose.onNodeWithTag("nav_walk").performScrollTo().performClick()
            waitForMainCondition("entering the walk consumes the prepared note") { mobile.walk.state.value.result?.item?.note == openingNote }
            assertEquals(1, initialWalkRequests.get())
            assertEquals(listOf("user" to 1), walkRows().map { it.source to it.count })
            val reading = compose.onNodeWithTag("reading_page")
            fun assertOnePage() = compose.onAllNodesWithTag("reading_piece", useUnmergedTree = true).assertCountEquals(1)
            fun assertFoot(progress: String, date: String) {
                compose.onNodeWithTag("immersive_progress").assertTextEquals(progress)
                compose.onNodeWithTag("immersive_date").assertTextEquals(date)
                assertOnePage()
            }
            val openingLine = compose.onNodeWithText("Walk opening paragraph 1").assertIsDisplayed()
            val openingTop = openingLine.fetchSemanticsNode().positionInRoot.y
            reading.performTouchInput { click(Offset(center.x, height * .25f)) }
            reading.performTouchInput { click(Offset(width * .85f, height * .25f)) }
            waitForMainCondition("turning from a long note fails") { mobile.walk.state.value.error == "INDEX_NOT_READY" }
            compose.onNodeWithTag("discovery_retry").assertDoesNotExist()
            reading.performTouchInput { click(Offset(center.x, height * .25f)) }
            val failedTurnRequests = openingTurnRequests.get()
            compose.onNodeWithTag("discovery_error").assertIsDisplayed()
            compose.onNodeWithTag("discovery_retry").assertIsDisplayed().performClick()
            waitForMainCondition("the on-screen retry sends a new request") {
                openingTurnRequests.get() == failedTurnRequests + 1 && mobile.walk.state.value.error == "INDEX_NOT_READY"
            }
            assertEquals(openingTop, openingLine.fetchSemanticsNode().positionInRoot.y)
            compose.onNodeWithTag("walk_new").performClick()
            waitForMainCondition("a new online path fails") { mobile.walk.state.value.error == "INDEX_NOT_READY" }
            compose.onNodeWithTag("discovery_retry").assertIsDisplayed()
            val account = requireNotNull(session.state.value.profile).accountKey
            syncAvailable.set(true)
            val sync = compose.runOnUiThread { scope.async { repository.syncNotes(account, requireNotNull(session.core)) } }
            waitForMainCondition("the Room sync finishes") { sync.isCompleted }
            runBlocking { sync.await() }
            compose.runOnIdle { session.connectionFailed(account) }
            waitForMainCondition("an open walk starts from newly synced Room notes on disconnect") {
                val walk = mobile.walk.state.value
                walk.offline && walk.result?.path?.size == 1
            }
            compose.onNodeWithTag("walk_next").assertIsEnabled().performClick()
            waitForMainCondition("offline continue uses the other synced note") {
                mobile.walk.state.value.result?.path?.toSet() == syncedNotes.map { it.name }.toSet()
            }
            val path = mobile.walk.state.value.result?.path
            val reconnect = compose.runOnUiThread { scope.async { session.checkConnection() } }
            waitForMainCondition("the Core session check finishes") { reconnect.isCompleted }
            assertTrue(runBlocking { reconnect.await() })
            waitForMainCondition("the walk reconnects") { !mobile.walk.state.value.offline }
            assertEquals(path, mobile.walk.state.value.result?.path)
            val shortNote = compose.onNodeWithText(requireNotNull(mobile.walk.state.value.result?.item?.note?.content)).assertIsDisplayed()
            val shortTop = shortNote.fetchSemanticsNode().positionInRoot.y
            reading.performTouchInput { click(center) }
            compose.onNodeWithTag("immersive_progress").assertIsDisplayed()
            abandonFirstTurn.set(true)
            reading.performTouchInput { click(Offset(width - 2f, 2f)) }
            waitForMainCondition("the walk is waiting for the next note") {
                abandonedTurnArrived.count == 0L && mobile.walk.state.value.loading
            }
            reading.performTouchInput {
                down(Offset(width * .25f, center.y))
                moveTo(Offset(width * .75f, center.y), delayMillis = 180)
            }
            shortNote.assertIsDisplayed()
            assertOnePage()
            assertTrue(mobile.walk.state.value.loading)
            reading.performTouchInput { up() }
            assertFalse(mobile.walk.state.value.loading)
            releaseAbandonedTurn.countDown()
            waitForMainCondition("backward drag takes over the pending walk") { mobile.walk.state.value.cursor == 0 }
            reading.performTouchInput { click(Offset(width * .85f, height * .25f)) }
            waitForMainCondition("the previous path can be replayed") { mobile.walk.state.value.cursor == 1 }
            reading.performTouchInput { click(Offset(width - 2f, 2f)) }
            waitForMainCondition("the next request fails") { mobile.walk.state.value.error == "INDEX_NOT_READY" }
            compose.onNodeWithTag("immersive_progress").assertIsDisplayed()
            assertEquals(1, mobile.walk.state.value.cursor)
            assertEquals(shortTop, shortNote.fetchSemanticsNode().positionInRoot.y)
            reading.performTouchInput { click(center) }
            assertEquals(shortTop, shortNote.fetchSemanticsNode().positionInRoot.y)
            holdShortRetry.set(true)
            compose.onNodeWithTag("discovery_retry").assertIsDisplayed().performClick()
            waitForMainCondition("the short note retry is in flight") { shortRetryArrived.count == 0L && mobile.walk.state.value.loading }
            compose.onNodeWithTag("discovery_error").assertDoesNotExist()
            assertEquals(shortTop, shortNote.fetchSemanticsNode().positionInRoot.y)
            releaseShortRetry.countDown()
            waitForMainCondition("the retry reports its failure") { mobile.walk.state.value.error == "INDEX_NOT_READY" }
            assertEquals(shortTop, shortNote.fetchSemanticsNode().positionInRoot.y)
            reading.performTouchInput { click(center) }
            reading.performTouchInput {
                down(Offset(width * .85f, center.y))
                moveTo(Offset(width * .30f, center.y), delayMillis = 180)
            }
            assertOnePage()
            assertEquals(shortTop, shortNote.fetchSemanticsNode().positionInRoot.y)
            reading.performTouchInput { up() }
            waitForMainCondition("the weak-network turn fails") { mobile.walk.state.value.error == "INDEX_NOT_READY" }
            assertOnePage()
            shortNote.assertIsDisplayed()
            reading.performTouchInput { click(Offset(center.x, height * .25f)) }
            advance.set(true)
            compose.onNodeWithTag("discovery_retry").assertIsDisplayed().performClick()
            waitForMainCondition("retry awaits the response without moving the current note") {
                freshTurnArrived.count == 0L && mobile.walk.state.value.loading
            }
            assertOnePage()
            shortNote.assertIsDisplayed()
            reading.performTouchInput { click(Offset(center.x, height * .25f)) }
            reading.performTouchInput {
                down(Offset(width * .25f, center.y))
                moveTo(Offset(width * .37f, center.y), delayMillis = 180)
            }
            shortNote.assertIsDisplayed()
            assertOnePage()
            assertTrue(mobile.walk.state.value.loading)
            compose.mainClock.autoAdvance = false
            try {
                reading.performTouchInput { advanceEventTime(150); up() }
                assertTrue(mobile.walk.state.value.loading)
                releaseFreshTurn.countDown()
                waitForMainCondition("the delayed turn provides the next page") { mobile.walk.state.value.cursor == 2 }
                compose.mainClock.advanceTimeBy(32)
                compose.onNodeWithText("Third walk note").assertIsDisplayed()
                shortNote.assertDoesNotExist()
                assertFoot("Step 3", "Oct 29, 2026")
            } finally { compose.mainClock.autoAdvance = true }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("immersive_hint").fetchSemanticsNodes().isEmpty() }
            waitForMainCondition("the following note is prefetched") { mobile.walk.prefetchedNext()?.item?.note == fourth }
            reading.performTouchInput {
                down(Offset(width * .80f, center.y))
                moveTo(Offset(width * .65f, center.y), delayMillis = 180)
            }
            assertFoot("Step 3", "Oct 29, 2026")
            assertEquals(2, mobile.walk.state.value.cursor)
            reading.performTouchInput { advanceEventTime(150); up() }
            assertFoot("Step 3", "Oct 29, 2026")
            assertEquals(2, mobile.walk.state.value.cursor)
            reading.performTouchInput {
                down(Offset(width * .80f, center.y))
                moveTo(Offset(width * .30f, center.y), delayMillis = 180)
            }
            compose.onNodeWithText("Third walk note").assertIsDisplayed()
            assertEquals(2, mobile.walk.state.value.cursor)
            reading.performTouchInput { up() }
            compose.onNodeWithText("Fourth prefetched walk note").assertIsDisplayed()
            compose.onNodeWithText("Third walk note").assertDoesNotExist()
            assertFoot("Step 4", "Oct 30, 2026")
            assertEquals(1, fourthRequests.get())
            reading.performTouchInput { click(Offset(width * .15f, height * .25f)) }
            assertFoot("Step 3", "Oct 29, 2026")
            reading.performTouchInput { click(center) }
            val nextWalk = compose.onNodeWithTag("walk_next").assertIsDisplayed()
            compose.mainClock.autoAdvance = false
            try {
                val bounds = nextWalk.getUnclippedBoundsInRoot()
                nextWalk.performClick()
                compose.mainClock.advanceTimeBy(32)
                assertEquals(bounds, nextWalk.getUnclippedBoundsInRoot())
                assertEquals(3, mobile.walk.state.value.cursor)
                compose.onNodeWithText(previewUrl, useUnmergedTree = true).assertIsDisplayed()
                assertOnePage()
                assertTrue(openedUrls.isEmpty())
            } finally { compose.mainClock.autoAdvance = true }
            waitForMainCondition("continue advances to the saved fourth step") { mobile.walk.state.value.cursor == 3 }
            compose.onNodeWithText(previewUrl, useUnmergedTree = true).performTouchInput { click(center) }
            assertEquals(listOf(previewUrl), openedUrls)
            reading.performTouchInput { click(Offset(center.x, height * .25f)) }
            assertFoot("Step 4", "Oct 30, 2026")
            reading.performTouchInput { click(Offset(width * .15f, height * .25f)) }
            assertFoot("Step 3", "Oct 29, 2026")
            reading.performTouchInput { click(center) }
            runBlocking { repository.recordLocalNote(account, longReview) }
            compose.onNodeWithTag("open_menu").performClick()
            compose.onNodeWithTag("nav_review").performScrollTo().performClick()
            waitForMainCondition("the review batch loads") { mobile.review.state.value.batch?.id == review.id }
            val paragraph = compose.onNodeWithText("Review first paragraph")
            val date = compose.onNodeWithTag("discovery_date").assertTextEquals(displayNoteDay(recent.createTime, timezone, true))
            assertTrue(paragraph.getUnclippedBoundsInRoot().bottom < date.getUnclippedBoundsInRoot().top)
            val before = paragraph.fetchSemanticsNode().positionInRoot.y
            val sheet = reading.fetchSemanticsNode().boundsInRoot
            assertTrue(before in (sheet.top + sheet.height * .38f)..(sheet.top + sheet.height * .52f))
            val textLayouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            paragraph.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(textLayouts)) }
            val letter = textLayouts.single().getBoundingBox(2).center
            compose.runOnIdle { ReadingMagnifierShadow.shown = false }
            paragraph.performTouchInput { longClick(letter) }
            compose.runOnIdle { assertTrue(ReadingMagnifierShadow.shown) }
            compose.onNodeWithTag("review_next").assertIsDisplayed()
            assertEquals(0, mobile.review.state.value.position)
            reading.performTouchInput { click(Offset(center.x, height * .25f)) }
            compose.onNodeWithTag("immersive_date").assertIsDisplayed()
            assertEquals(before, paragraph.fetchSemanticsNode().positionInRoot.y)
            reading.performTouchInput { click(Offset(center.x, height * .25f)) }
            assertEquals(before, paragraph.fetchSemanticsNode().positionInRoot.y)
            reading.performTouchInput { swipe(Offset(width * .25f, center.y), Offset(width * .85f, center.y), 180) }
            compose.onNodeWithTag("nav_walk").performScrollTo().performClick()
            compose.onNodeWithTag("nav_walk").assertDoesNotExist()
            compose.onNodeWithText("Third walk note").assertIsDisplayed()
            reading.performTouchInput { click(Offset(width * .5f, height * .25f)) }
            compose.onNodeWithTag("open_menu").assertDoesNotExist()
            compose.onNodeWithTag("immersive_progress").assertTextEquals("Step 3").assertIsDisplayed()
            reading.performTouchInput { swipe(Offset(width * .25f, center.y), Offset(width * .85f, center.y), 180) }
            waitForMainCondition("immersive right swipe replays the previous walk step") { mobile.walk.state.value.cursor == 1 }
            compose.onNodeWithTag("nav_walk").assertDoesNotExist()
            reading.performTouchInput { swipe(Offset(width * .85f, center.y), Offset(width * .25f, center.y), 180) }
            waitForMainCondition("immersive left swipe replays the next walk step") { mobile.walk.state.value.cursor == 2 }
            reading.performTouchInput { click(Offset(width * .15f, height * .25f)) }
            waitForMainCondition("left tap replays the previous step") { mobile.walk.state.value.cursor == 1 }
            reading.performTouchInput { click(Offset(width * .85f, height * .25f)) }
            waitForMainCondition("right tap replays the next step") { mobile.walk.state.value.cursor == 2 }
            compose.runOnIdle { host.get().onBackPressedDispatcher.onBackPressed() }
            reading.assertDoesNotExist()
            compose.onNodeWithTag("compose_capsule").assertIsDisplayed()
            compose.onNodeWithTag("open_menu").performClick()
            compose.onNodeWithTag("nav_review").performScrollTo().performClick()
            val reviewButton = compose.onNodeWithTag("review_next").assertIsDisplayed()
            val firstFrame = activityBitmap()
            try {
                reading.performTouchInput {
                    down(Offset(width * .80f, center.y))
                    moveTo(Offset(width * .66f, center.y), delayMillis = 180)
                }
                assertEquals(0, mobile.review.state.value.position)
                assertOnePage()
                val moving = activityBitmap()
                try { assertTrue(firstFrame.sameAs(moving)) } finally { moving.recycle() }
                reading.performTouchInput { advanceEventTime(150); up() }
                assertEquals(0, mobile.review.state.value.position)
            } finally { firstFrame.recycle() }
            compose.mainClock.autoAdvance = false
            try {
                val bounds = reviewButton.getUnclippedBoundsInRoot()
                reviewButton.performClick()
                compose.mainClock.advanceTimeBy(32)
                assertEquals(bounds, reviewButton.getUnclippedBoundsInRoot())
                assertEquals(1, mobile.review.state.value.position)
                compose.onNodeWithText("This note was deleted or is no longer accessible.").assertIsDisplayed()
                reviewButton.performClick()
                compose.mainClock.advanceTimeBy(32)
                assertEquals(2, mobile.review.state.value.position)
                compose.onNodeWithText("Review paragraph 1").assertIsDisplayed()
            } finally { compose.mainClock.autoAdvance = true }
            reading.performTouchInput { click(Offset(center.x, height * .25f)) }
            assertFoot("3 / 3", "Oct 29, 2026")
            reading.performTouchInput { click(Offset(width * .15f, height * .25f)) }
            assertFoot("2 / 3", "")
            reading.performTouchInput { click(Offset(width * .15f, height * .25f)) }
            paragraph.assertIsDisplayed()
            assertFoot("1 / 3", displayNoteDay(recent.createTime, timezone, true))
            reading.performTouchInput { click(Offset(center.x, height * .25f)) }
            reviewButton.assertIsDisplayed()
            reading.performTouchInput { click(Offset(width * .85f, height * .25f)) }
            waitForMainCondition("the right edge turns to the second note in navigation mode") { mobile.review.state.value.position == 1 }
            reviewButton.assertDoesNotExist()
            reading.performTouchInput {
                down(Offset(width * .25f, center.y))
                moveTo(Offset(width * .85f, center.y), delayMillis = 180)
            }
            assertFoot("2 / 3", "")
            reading.performTouchInput { up() }
            paragraph.assertIsDisplayed()
            assertFoot("1 / 3", displayNoteDay(recent.createTime, timezone, true))
            reading.performTouchInput { click(Offset(center.x, height * .25f)) }
            reading.performTouchInput { swipe(Offset(width * .85f, center.y), Offset(width * .25f, center.y), 180) }
            compose.onNodeWithTag("immersive_progress").assertTextEquals("2 / 3").assertIsDisplayed()
            waitForMainCondition("navigation left swipe advances the review") { mobile.review.state.value.position == 1 }
            reading.performTouchInput { click(Offset(center.x, height * .25f)) }
            compose.onNodeWithTag("discovery_open").assertDoesNotExist()
            compose.onNodeWithTag("review_item_2").performClick()
            compose.onNodeWithText("Review paragraph 32").performScrollTo().assertIsDisplayed()
            date.performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("discovery_open").assertDoesNotExist()
            reading.performTouchInput { click(Offset(center.x, height * .25f)) }
            compose.onNodeWithTag("immersive_progress").assertIsDisplayed()
            compose.runOnIdle { host.get().onBackPressedDispatcher.onBackPressed() }
            reading.assertDoesNotExist()
            compose.onNodeWithTag("compose_capsule").assertIsDisplayed()
            compose.onNodeWithTag("open_menu").performClick()
            compose.onNodeWithTag("nav_settings").performClick()
            val reload = compose.onNodeWithTag("settings_reload")
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("settings_reload").fetchSemanticsNodes().size == 1 }
            reload.performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("settings_tab_3").performScrollTo().performClick()
            compose.onNodeWithTag("settings_sync").performScrollTo().assertIsDisplayed()
            val logout = compose.onNodeWithTag("account_logout").performScrollTo().assertIsDisplayed()
            val logoutBounds = logout.getUnclippedBoundsInRoot()
            assertTrue(logoutBounds.height >= 44.dp)
            assertTrue(logoutBounds.width < 150.dp)
            compose.onNodeWithTag("settings_tab_0").performScrollTo().performClick()
            compose.runOnIdle { mobile.walk.configurationChanged(false) }
            settingsAvailable.set(true)
            reload.performScrollTo().performClick()
            waitForMainCondition("the first settings snapshot unlocks walking") {
                mobile.settings.state.value.snapshot != null && mobile.walk.state.value.embeddingEnabled == true
            }
            compose.onNodeWithTag("settings_scroll").performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -10_000f) }
            val generalTab = compose.onNodeWithTag("settings_tab_0").assertIsDisplayed()
            generalTab.assertIsSelected()
            val tabBounds = generalTab.getUnclippedBoundsInRoot()
            val rule = compose.onNodeWithTag("settings_tab_rule")
            assertEquals(tabBounds.bottom, rule.getUnclippedBoundsInRoot().top)
            assertTrue(rule.getUnclippedBoundsInRoot().width > 300.dp)
            withNodeBitmap(generalTab) { pixels ->
                assertEquals(LightMoerisePalette.Accent, Color(pixels.getPixel(pixels.width / 2, pixels.height - 1)))
                assertEquals(LightMoerisePalette.ScrollPaper, Color(pixels.getPixel(pixels.width / 2, 2)))
            }
            compose.onNodeWithText("Show Bough").assertIsDisplayed()
            compose.onNodeWithTag("settings_tab_1").performScrollTo().performClick()
            val model = compose.onNodeWithText("qwen3.7-text-embedding", useUnmergedTree = true).performScrollTo()
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            model.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            assertEquals(1, layout.lineCount)
            assertFalse(layout.isLineEllipsized(0))
            assertTrue(layout.size.width - layout.getLineRight(0) <= 1f)
            val chevron = compose.onNode(hasTestTag("settings_book_chevron") and hasAnyAncestor(hasTestTag("settings_embedding")),
                useUnmergedTree = true)
            assertEquals(8.dp, chevron.getUnclippedBoundsInRoot().left - model.getUnclippedBoundsInRoot().right)
            assertEquals(rule.getUnclippedBoundsInRoot().right, chevron.getUnclippedBoundsInRoot().right)
            assertEquals(rule.getUnclippedBoundsInRoot().right, logoutBounds.right)
        } finally {
            releaseAbandonedTurn.countDown()
            releaseFreshTurn.countDown()
            releaseShortRetry.countDown()
            try {
                try { compose.runOnUiThread { job.cancel(); session.close() } }
                finally { server.shutdown() }
                waitForMainCondition("the walk and review coroutines stop") { job.isCompleted }
            } finally { database.close(); folder.deleteRecursively() }
        }
    }

    @Test
    fun settingsIndexRendersOnlyAttentionStatesAndTheirProgress() {
        createHost()
        val settings = mutableStateOf(SettingsUiState(ready = true,
            values = mapOf("embedding.enabled" to "true", "embedding.model" to "test-embedding")))
        compose.runOnUiThread {
            host.get().setContent {
                MoeriseTheme {
                    Column {
                        SettingsIndexStatus(settings.value, strings)
                        Text("Stargazing")
                    }
                }
            }
        }
        val progress = compose.onNodeWithContentDescription("Semantic index progress")
        val stargazing = compose.onNodeWithText("Stargazing")
        val quietLabels = listOf("Loading index status…", "Semantic index ready", "Semantic index disabled")
        fun update(indexStatus: String?, error: String? = null, conflict: Boolean = false) {
            compose.runOnIdle {
                settings.value = settings.value.copy(
                    models = indexStatus?.let {
                        CoreJson.parseToJsonElement("""{"index_status":"$it","vector_index":{"building":{"chunks":12,"completed_chunks":4}}}""").jsonObject
                    },
                    conflict = conflict,
                    checkErrors = error?.let { mapOf("models" to it) }.orEmpty(),
                )
            }
        }
        val initialBounds = stargazing.getUnclippedBoundsInRoot()
        for (status in listOf(null, "ready", "disabled")) {
            update(status)
            quietLabels.forEach { compose.onNodeWithText(it).assertDoesNotExist() }
            progress.assertDoesNotExist()
            assertEquals(initialBounds, stargazing.getUnclippedBoundsInRoot())
        }
        update("waiting")
        compose.onNodeWithText("Semantic index waiting for sync or build").assertIsDisplayed()
        progress.assertDoesNotExist()
        update("building")
        compose.onNodeWithText("Building semantic index，4/12 chunks").assertIsDisplayed()
        progress.assertIsDisplayed()
        update("unavailable")
        compose.onNodeWithText("Semantic index build failed; waiting to retry，4/12 chunks").assertIsDisplayed()
        progress.assertIsDisplayed()
        update("unavailable", error = "SOURCE_UNAVAILABLE")
        compose.onNodeWithText(settingsMessage("SOURCE_UNAVAILABLE", strings)).assertIsDisplayed()
        progress.assertDoesNotExist()
        update("building", conflict = true)
        compose.onNodeWithText("Index status is out of date. Reload Settings.").assertIsDisplayed()
        progress.assertDoesNotExist()
        update("ready")
        compose.onNodeWithText("Index status is out of date. Reload Settings.").assertDoesNotExist()
        progress.assertDoesNotExist()
        assertEquals(initialBounds, stargazing.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "w360dp-h900dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun settingsDialogsShareFieldGeometryAndKeepSecretEditsAndChecksLocal() {
        createHost()
        val folder = Files.createTempDirectory("moerise-settings-dialog-").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(database)
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val session = SessionController(MemorySecrets(), true, scope)
        val checkFails = java.util.concurrent.atomic.AtomicBoolean()
        val settings = AtomicReference(settingsPayload("UTC"))
        val savedSettings = AtomicReference<String>()
        val submittedSettings = AtomicReference<JsonObject>()
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                    "/api/app/v1/capabilities" -> MockResponse().setBody("""{"login_methods":["password"],"notes":"ready"}""")
                    "/api/app/v1/session" -> MockResponse().setBody("""{"instance_id":"instance","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
                    "/api/app/v1/settings" -> if (request.method == "PATCH") {
                        val patch = CoreJson.parseToJsonElement(request.body.readUtf8()).jsonObject
                        submittedSettings.set(patch.getValue("settings").jsonObject)
                        MockResponse().setBody(savedSettings.get().also(settings::set))
                    } else MockResponse().setBody(settings.get())
                    "/api/app/v1/models" -> MockResponse().setBody("""{"version":1,"embedding":{},"index_status":"ready"}""")
                    "/api/app/v1/admin/notifications" -> MockResponse().setBody("""{"notifications":[]}""")
                    "/api/app/v1/models/embedding/check" -> if (checkFails.get())
                        MockResponse().setResponseCode(503).setBody("""{"error":{"code":"EMBEDDING_AUTH"}}""")
                        else MockResponse().setBody("""{"version":1,"status":"ok","duration_ms":17}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        try {
            val mobile = MobileController(session, { repository }, scope, initialForeground = false)
            compose.runOnIdle { session.language(UiLanguage.ENGLISH); session.login(server.url("/").toString(), "owner", "test-password") }
            waitForMainCondition("the account is connected") { session.state.value.connected }
            compose.runOnUiThread { host.get().setContent { MoeriseTheme { SettingsScreen(mobile, strings, {}, {}) } } }
            waitForMainCondition("settings load") { mobile.settings.state.value.snapshot != null }
            compose.onNodeWithTag("settings_embedding").assertDoesNotExist()
            compose.onNodeWithTag("settings_tab_1").performScrollTo().performClick()
            compose.onNodeWithTag("settings_embedding").performScrollTo().performClick()
            val check = compose.onNodeWithTag("settings_embedding_check")
            val checkText = compose.onNodeWithText("Check Embedding connection", useUnmergedTree = true)
            val advanced = compose.onNodeWithTag("settings_embedding_advanced")
            val advancedText = compose.onNode(
                hasText("Advanced settings") and hasAnyAncestor(hasTestTag("settings_embedding_advanced")),
                useUnmergedTree = true,
            )
            val secret = compose.onNodeWithTag("settings_secret_embedding_api_key_value", useUnmergedTree = true)
            val clear = compose.onNodeWithTag("settings_secret_embedding_api_key_clear")
            val result = compose.onNodeWithTag("settings_embedding_check_result")
            fun stateDescriptionIs(value: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value)
            check.performScrollTo().assertIsEnabled()
            val titleLeft = compose.onNodeWithTag("settings_embedding_base_url_label", useUnmergedTree = true).getUnclippedBoundsInRoot().left
            assertEquals(titleLeft, checkText.getUnclippedBoundsInRoot().left)
            assertEquals(titleLeft, advancedText.getUnclippedBoundsInRoot().left)
            advanced.performScrollTo().assert(stateDescriptionIs("Closed")).performTouchInput { click(Offset(width - 8f, center.y)) }
            advanced.assert(stateDescriptionIs("Expanded"))
            compose.onNodeWithTag("settings_embedding_advanced_arrow", useUnmergedTree = true).assertExists()
            advanced.performClick()
            check.performScrollTo().performClick()
            waitForMainCondition("the model connection is checked") { mobile.settings.state.value.checks["embedding"] != null }
            result.performScrollTo().assertTextEquals("Connection successful (17 ms)")
            compose.onAllNodesWithText("Connection successful (17 ms)").assertCountEquals(1)
            compose.onNodeWithText("Connection successful.").assertDoesNotExist()
            checkFails.set(true)
            check.performScrollTo().performClick()
            waitForMainCondition("the connection failure reaches the dialog") { mobile.settings.state.value.checkErrors["embedding"] == "EMBEDDING_AUTH" }
            result.performScrollTo().assertTextContains("The embedding API key was rejected", substring = true)
            secret.performScrollTo().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            compose.onNodeWithText("Saved · leave blank to keep", useUnmergedTree = true).assertExists()
            secret.performTextReplacement("candidate-key")
            assertEquals(SecretEdit("replace", "candidate-key"), mobile.settings.state.value.secrets["embedding_api_key"])
            check.assertDoesNotExist()
            secret.performTextReplacement("")
            check.assertExists()
            clear.performScrollTo().assertTextEquals("Clear").performClick()
            secret.assertIsNotEnabled()
            compose.onNodeWithText("Clears on save", useUnmergedTree = true).assertExists()
            assertEquals(SecretEdit("clear"), mobile.settings.state.value.secrets["embedding_api_key"])
            clear.assertTextEquals("Restore").performClick()
            secret.assertIsEnabled()
            assertEquals(SecretEdit(), mobile.settings.state.value.secrets["embedding_api_key"])
            compose.onNodeWithText("Close").performClick()
            compose.onNodeWithTag("settings_tab_2").performScrollTo().performClick()
            val channels = compose.onNodeWithTag("settings_channels")
            channels.assert(stateDescriptionIs("Closed"))
            compose.onNodeWithTag("settings_channel_kind").assertDoesNotExist()
            compose.onNodeWithText("Recent deliveries").assertDoesNotExist()
            val delivery = compose.onNodeWithTag("settings_notifications_enabled").assertIsOff()
            assertTrue(delivery.getUnclippedBoundsInRoot().height >= 44.dp)
            delivery.performClick().assertIsOff()
            compose.onNodeWithText("Configure a messaging channel first").assertExists()
            channels.assert(stateDescriptionIs("Expanded"))
            fun assertChannels(names: List<String>) {
                for (name in names) compose.onNodeWithText(name, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
                for (key in listOf("qq", "telegram", "feishu-app", "feishu-webhook")) compose.onNodeWithText(key, useUnmergedTree = true).assertDoesNotExist()
            }
            assertChannels(listOf("QQ private chat", "Telegram", "Feishu app bot", "Feishu group webhook"))
            fun assertSingleUnderline(tag: String, showUnderline: Boolean = true) {
                val field = compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
                val bounds = field.boundsInWindow
                val density = field.layoutInfo.density.density
                val window = requireNotNull(ShadowDialog.getLatestDialog().window)
                val pixels = activityBitmap(window = window.decorView)
                try {
                    val sampleX = (if (showUnderline) bounds.right - 10 * density else bounds.left - 10 * density).toInt()
                    val bottom = bounds.bottom.toInt()
                    val paper = pixels.getPixel(sampleX, bottom + (4 * density).toInt())
                    val start = if (showUnderline) bottom - kotlin.math.ceil(density).toInt() else bottom
                    assertEquals(showUnderline, (start until bottom).any { pixels.getPixel(sampleX, it) != paper })
                    assertTrue((bottom until bottom + (12 * density).toInt()).all { pixels.getPixel(sampleX, it) == paper })
                } finally { pixels.recycle() }
            }
            compose.onNodeWithText("Review rules", useUnmergedTree = true).performScrollTo().performTouchInput { click(center) }
            for (tag in listOf("settings_review_count", "settings_review_min_age_hours", "settings_review_recent_days"))
                assertSingleUnderline(tag)
            assertPaperFieldSpacing("settings_review_count", "settings_review_min_age_hours")
            assertSingleUnderline("settings_review_include_archived", showUnderline = false)
            compose.onNodeWithText("Close").performClick()
            compose.onNodeWithText("QQ private chat", useUnmergedTree = true).performScrollTo().performTouchInput { click(center) }
            assertSingleUnderline("settings_channel_qq_app_id")
            assertSingleUnderline("settings_secret_qq_app_secret_value")
            compose.onNodeWithText("Enter QQ AppSecret", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("settings_secret_qq_app_secret_clear").assertDoesNotExist()
            compose.onNodeWithText("Close").performClick()
            compose.onNodeWithText("Feishu group webhook", useUnmergedTree = true).performScrollTo().performTouchInput { click(center) }
            val images = compose.onNodeWithTag("settings_channel_webhook_images")
            val webhookKey = compose.onNodeWithTag("settings_secret_webhook_app_secret_value", useUnmergedTree = true)
            val clearWebhookKey = compose.onNodeWithTag("settings_secret_webhook_app_secret_clear")
            webhookKey.performScrollTo().assertIsNotEnabled()
            compose.onNodeWithTag("settings_channel_webhook_app_id").assertDoesNotExist()
            images.performScrollTo().performClick()
            webhookKey.performScrollTo().assertIsEnabled().performTextReplacement("candidate-webhook-key")
            images.performScrollTo().performClick()
            assertEquals(SecretEdit(), mobile.settings.state.value.secrets["webhook_app_secret"])
            clearWebhookKey.performScrollTo().performClick()
            assertEquals(SecretEdit("clear"), mobile.settings.state.value.secrets["webhook_app_secret"])
            clearWebhookKey.performClick()
            webhookKey.assertIsNotEnabled()
            val dialogWindow = compose.onNodeWithTag("settings_editor_window", useUnmergedTree = true)
            val panel = compose.onNodeWithTag("settings_editor_panel", useUnmergedTree = true)
            val discard = compose.onNodeWithText("Discard unsaved changes?")
            panel.performTouchInput { click(Offset(8f, center.y)) }
            panel.assertIsDisplayed()
            dialogWindow.performTouchInput { click(Offset(8f, center.y)) }
            panel.assertDoesNotExist()
            discard.assertDoesNotExist()

            compose.onNodeWithText("Review rules", useUnmergedTree = true).performScrollTo().performTouchInput { click(center) }
            val count = compose.onNodeWithTag("settings_review_count")
            count.performTextReplacement("6")
            dialogWindow.performTouchInput { click(Offset(8f, center.y)) }
            discard.assertIsDisplayed()
            compose.onNodeWithText("Keep editing").performClick()
            count.assertTextContains("6")
            dialogWindow.performTouchInput { click(Offset(8f, center.y)) }
            compose.onNodeWithText("Discard changes").performClick()
            panel.assertDoesNotExist()
            assertEquals("5", mobile.settings.state.value.values["review.count"])

            fun deliverySettings(version: Int, kind: String, enabled: Boolean, telegramConfigured: Boolean) =
                settingsPayload("UTC")
                    .replace("\"version\":1", "\"version\":$version")
                    .replace("\"kind\":\"none\"", "\"kind\":\"$kind\"")
                    .replace("\"enabled\":false,\"times\"", "\"enabled\":$enabled,\"times\"")
                    .replace("\"secrets\":{", "\"secrets\":{\"bot_token\":{\"configured\":$telegramConfigured},\"webhook_url\":{\"configured\":true},")
            val expected = CoreJson.parseToJsonElement("""{"channel":{"kind":"feishu-webhook"},"notifications":{"enabled":true}}""")
            for ((version, previousKind) in listOf(2 to "none", 4 to "telegram")) {
                val telegramConfigured = previousKind == "none"
                settings.set(deliverySettings(version, previousKind, false, telegramConfigured))
                savedSettings.set(deliverySettings(version + 1, "feishu-webhook", true, telegramConfigured))
                compose.runOnIdle { mobile.settings.reload() }
                waitForMainCondition("the delivery settings are ready") { mobile.settings.state.value.ready }
                delivery.performScrollTo().assertIsOff().performClick()
                if (telegramConfigured) {
                    delivery.assertIsOff()
                    compose.onNodeWithText("Choose a delivery channel first").assertExists()
                    compose.onNodeWithTag("settings_channel_kind").performScrollTo().performClick()
                    compose.onNode(hasText("Feishu group webhook") and
                        SemanticsMatcher.expectValue(SemanticsProperties.Selected, false)).performClick()
                }
                waitForMainCondition("delivery and its channel are saved") {
                    mobile.settings.state.value.values["notifications.enabled"] == "true"
                }
                delivery.performScrollTo().assertIsOn()
                assertEquals(expected, submittedSettings.get())
            }
        } finally {
            try {
                try { compose.runOnUiThread { job.cancel(); session.close() } }
                finally { server.shutdown() }
                waitForMainCondition("settings coroutines stop") { job.isCompleted }
            } finally { database.close(); folder.deleteRecursively() }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun longNoteFoldKeepsItsCallToActionTightToTheShortFeather() {
        createHost()
        val note = Note("instance", "memos/fold", (1..35).joinToString("\n\n") { "Paragraph $it" }, "NORMAL", "hash",
            tags = listOf("tail"))
        val expanded = mutableStateOf(false)
        val large = mutableStateOf(false)
        compose.runOnUiThread {
            host.get().setContent {
                val density = androidx.compose.ui.platform.LocalDensity.current.density
                CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
                    androidx.compose.ui.unit.Density(density, if (large.value) 2f else 1f)) {
                    MoeriseTheme(darkTheme = large.value) {
                        Column(Modifier.width(if (large.value) 280.dp else 360.dp).verticalScroll(rememberScrollState())) {
                            TimelineNoteCard(TimelineEntry.Remote(note), "UTC", strings, null, {}, {},
                                expanded = expanded.value, onExpand = { expanded.value = it })
                        }
                    }
                }
            }
        }
        for (largeDarkNarrow in listOf(false, true)) {
            compose.runOnIdle { large.value = largeDarkNarrow; expanded.value = false }
            val shade = compose.onNodeWithTag("note_fold_shade").getUnclippedBoundsInRoot()
            val toggle = compose.onNodeWithTag("note_fold_toggle")
            val bounds = toggle.getUnclippedBoundsInRoot()
            val caption = compose.onNodeWithTag("note_fold_label", useUnmergedTree = true).getUnclippedBoundsInRoot()
            val date = compose.onNodeWithTag("note_card_date").getUnclippedBoundsInRoot()
            val more = compose.onNodeWithTag("note_more_memos/fold").getUnclippedBoundsInRoot()
            if (!largeDarkNarrow) assertTrue(shade.height in 47.dp..50.dp)
            assertEquals(shade.bottom, bounds.top)
            assertTrue(bounds.height >= 36.dp && bounds.width >= 44.dp)
            assertTrue(caption.top - shade.bottom in 4.dp..6.dp)
            assertTrue(date.top - caption.bottom in 9.dp..14.dp, "$caption → $date")
            assertTrue(caption.top - shade.bottom < date.top - caption.bottom)
            assertTrue(bounds.bottom <= date.top)
            assertTrue(bounds.bottom <= more.top && bounds.right <= more.left)
            toggle.performClick()
            compose.onNodeWithTag("note_fold_shade").assertDoesNotExist()
            compose.onNodeWithText("Collapse").performScrollTo().assertIsDisplayed()
            val body = compose.onNodeWithTag("note_markdown").getUnclippedBoundsInRoot()
            val tag = compose.onNodeWithText("#tail").getUnclippedBoundsInRoot()
            assertEquals(6.dp, tag.top - body.bottom)
            val collapse = toggle.getUnclippedBoundsInRoot()
            val collapseLabel = compose.onNodeWithTag("note_fold_label", useUnmergedTree = true).getUnclippedBoundsInRoot()
            val expandedDate = compose.onNodeWithTag("note_card_date").getUnclippedBoundsInRoot()
            assertTrue(tag.bottom <= collapse.top && collapse.bottom <= expandedDate.top)
            assertTrue(collapseLabel.top - collapse.top < expandedDate.top - collapseLabel.bottom)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun confirmedTagMetadataKeepsTheDecodedInlineImageOnTheFirstFrame() =
        checkImageHandoff(promoteToTail = false)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun longImageBlockKeepsTheDecodedImageWhenPromotedToTheTail() =
        checkImageHandoff(promoteToTail = true)

    private fun checkImageHandoff(promoteToTail: Boolean) {
        createHost()
        val origin = "http://127.0.0.1:1"
        val bitmap = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.RED)
        val png = ByteArrayOutputStream().use { stream ->
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
            stream.toByteArray()
        }
        bitmap.recycle()
        val client = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session")) {
                respond("""{"instance_id":"instance","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
            } else {
                respond(png)
            }
        })
        val account = "$origin\u0000instance\u0000users/owner"
        val attachment = CoreJson.parseToJsonElement(
            """{"name":"attachments/pic","filename":"protected.png","type":"image/png","content_url":"/api/app/v1/notes/one/attachments/pic/content"}""",
        ) as kotlinx.serialization.json.JsonObject
        val text = if (promoteToTail) "New text ".repeat(510).trimEnd() else "New text"
        val tagLine = if (promoteToTail) "#work.log" else "#pending"
        val breakBeforeTag = if (promoteToTail) "\n\n" else "\n"
        val body = "![protected](/file/attachments/pic/protected.png)\n$text$breakBeforeTag$tagLine"
        val baseline = Note("instance", "memos/one", "Old text", "NORMAL", "before", attachments = listOf(attachment))
        val confirmed = baseline.copy(content = body, sourceHash = "after", tags = if (promoteToTail) listOf("work.log") else emptyList())
        val draft = DraftEntity("one", account, body, 1, baseline.name, baseline.sourceHash, baselineJson = CoreJson.encodeToString(baseline))
        val entry = mutableStateOf<TimelineEntry>(TimelineEntry.Local(draft))
        val allowTailParse = CompletableDeferred<Unit>()
        val image = compose.onNode(hasTestTag("decoded_attachment_image") and hasContentDescription("protected.png") and
            hasAnyAncestor(hasTestTag("note_markdown")), useUnmergedTree = true)
        val tagInBody = hasText(tagLine, substring = true) and hasAnyAncestor(hasTestTag("note_markdown"))
        val textInBody = hasText(text, substring = true) and hasAnyAncestor(hasTestTag("note_markdown"))
        try {
            compose.runOnUiThread {
                host.get().setContent {
                    val parse = LocalParseMarkdownTail.current
                    CompositionLocalProvider(LocalParseMarkdownTail provides { content, parser, references ->
                        allowTailParse.await()
                        parse(content, parser, references)
                    }) {
                        MoeriseTheme { TimelineNoteCard(entry.value, "UTC", strings, client, {}, {}) }
                    }
                }
            }
            compose.waitUntil(10_000) { image.isDisplayed() }
            if (promoteToTail) {
                compose.onNode(tagInBody, useUnmergedTree = true).assertExists()
                compose.runOnIdle { entry.value = TimelineEntry.Remote(confirmed) }
                compose.waitUntil(10_000) { compose.onAllNodes(tagInBody, useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
            } else {
                compose.onNode(tagInBody, useUnmergedTree = true).assertDoesNotExist()
                compose.mainClock.autoAdvance = false
                compose.runOnIdle {
                    entry.value = TimelineEntry.Remote(confirmed)
                    Snapshot.sendApplyNotifications()
                    shadowOf(Looper.getMainLooper()).idle()
                }
                compose.mainClock.advanceTimeByFrame()
                compose.onNodeWithTag("note_card_${confirmed.name}", useUnmergedTree = true).assertExists()
                compose.onNode(tagInBody, useUnmergedTree = true).assertExists()
            }
            image.assertIsDisplayed()
            compose.mainClock.autoAdvance = true
            allowTailParse.complete(Unit)
            if (!promoteToTail) {
                compose.waitUntil(10_000) { compose.onAllNodes(tagInBody, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
            }
            compose.onNode(textInBody, useUnmergedTree = true).assertExists()
            image.assertIsDisplayed()
        } finally {
            allowTailParse.complete(Unit)
            compose.mainClock.autoAdvance = true
            client.close()
        }
    }

    @Test
    fun attachmentResultAfterStopReturnsToTheComposerAndCanSaveWithoutText() =
        checkAttachmentResult(recreate = false)

    @Test
    fun attachmentResultDeliveredAfterRecreationWaitsForDraftRestoration() =
        checkAttachmentResult(recreate = true)

    @Test
    fun failedEditRestorationReleasesThePickerForTheComposer() =
        checkAttachmentResult(recreate = true, inlineRestoreFails = true)

    private fun checkAttachmentResult(recreate: Boolean, inlineRestoreFails: Boolean = false) {
        createHost()
        val folder = Files.createTempDirectory("moerise-picker").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val picked = Uri.fromFile(folder.resolve("only.txt").apply { writeText("attachment only") })
        val context = host.get().applicationContext
        val secrets = MemorySecrets()
        val origin = "http://127.0.0.1:1"
        val account = "$origin\u0000instance\u0000users/owner"
        val library = androidAttachmentFiles(context)
        val repo = NoteRepository(db, library)
        runBlocking { secrets.write("selected-profile", CoreJson.encodeToString(ConnectionProfile(origin, account,
            "instance", "users/owner", "Owner", "UTC"))) }
        var job = SupervisorJob()
        var scope = CoroutineScope(Dispatchers.Main.immediate + job)
        var session = SessionController(secrets, true, scope)
        var mobile = MobileController(session, { repo }, scope, initialForeground = false)
        val restore = CompletableDeferred<Unit>()
        var staged: StagedAttachment? = null
        fun showApp(controller: MobileController) {
            host.get().setContent { MoeriseApp(controller) }
        }
        fun deliver(requestCode: Int) {
            val result = Intent().apply { clipData = ClipData.newRawUri("only.txt", picked) }
            assertTrue(host.get().activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, result))
        }
        fun nextPickerRequest(): Int {
            val launched = requireNotNull(shadowOf(host.get()).nextStartedActivityForResult)
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, launched.intent.action)
            return launched.requestCode
        }
        try {
            compose.runOnUiThread { showApp(mobile) }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("compose_capsule").fetchSemanticsNodes().size == 1 }
            val field = compose.onNodeWithTag("quick_editor")
            val inline = Note("instance", "memos/inline", "Original", "NORMAL", "hash")
            val target = if (inlineRestoreFails) {
                compose.runOnIdle { mobile.editNote(inline) }
                val tag = "note_editor_${inline.name}"
                compose.waitUntil(10_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }
                compose.waitUntil(10_000) { runBlocking { repo.feature(account, ACTIVE_NOTE_EDITOR)?.contains(inline.name) == true } }
                compose.onNodeWithTag(tag)
            } else {
                compose.onNodeWithTag("compose_capsule").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("quick_editor").fetchSemanticsNodes().size == 1 }
                field
            }
            target.performClick().assertIsFocused()
            compose.onNodeWithTag("add_attachment").assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            if (inlineRestoreFails) runBlocking {
                repo.putFeature(account, ACTIVE_NOTE_EDITOR, "[]")
            }
            val requestCode = compose.runOnUiThread { nextPickerRequest() }
            compose.runOnUiThread {
                if (recreate) {
                    host.recreate().visible()
                    job.cancel()
                    session.close()
                    job = SupervisorJob()
                    scope = CoroutineScope(Dispatchers.Main.immediate + job)
                    session = SessionController(secrets, true, scope)
                    val restoredMobile = MobileController(session, { restore.await(); repo }, scope, initialForeground = false)
                    mobile = restoredMobile
                    showApp(restoredMobile)
                } else {
                    host.pause().stop()
                    deliver(requestCode)
                    host.restart().start().resume().visible()
                }
                shadowOf(Looper.getMainLooper()).idle()
            }
            if (recreate) {
                compose.waitForIdle()
                compose.runOnIdle {
                    assertNull(mobile.editor.state.value.draft)
                    deliver(requestCode)
                    restore.complete(Unit)
                }
            }
            if (inlineRestoreFails) {
                waitForMainCondition("inline editor restoration fails with the composer still available") {
                    assertNull(mobile.editor.state.value.error)
                    mobile.localError.value == "LOCAL_READ_FAILED"
                }
                compose.waitForIdle()
                assertTrue(mobile.editor.state.value.draft?.attachmentEdits()?.staged?.isEmpty() == true)
                compose.onNodeWithTag("compose_capsule").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("quick_editor").fetchSemanticsNodes().size == 1 }
                field.performClick().assertIsFocused()
                compose.onNodeWithTag("add_attachment").assertIsEnabled()
                    .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
                compose.runOnUiThread {
                    val next = nextPickerRequest()
                    host.pause().stop()
                    deliver(next)
                    host.restart().start().resume().visible()
                    shadowOf(Looper.getMainLooper()).idle()
                }
            }
            waitForMainCondition("the picked file is staged in the composer") {
                val state = mobile.editor.state.value
                assertNull(state.error)
                state.draft?.attachmentEdits()?.staged?.size == 1 && !state.importing
            }
            staged = mobile.editor.state.value.draft?.attachmentEdits()?.staged?.single()
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("quick_save") and isEnabled()).fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithTag("quick_save").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            waitForMainCondition("the attachment-only note is queued") {
                mobile.sync.state.value.notes.singleOrNull()?.attachmentEdits()?.staged?.size == 1
            }
            val saved = mobile.sync.state.value.notes.single()
            assertEquals("", saved.content)
            assertEquals(assertNotNull(staged).id, saved.attachmentEdits().staged.single().id)
            assertEquals("{}", runBlocking { repo.feature(account, ACTIVE_NOTE_EDITOR) })
        } finally {
            compose.runOnUiThread { job.cancel(); session.close() }
            compose.waitForIdle()
            runBlocking { staged?.let { library.remove(it) } }
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun sidebarHasDirectArchiveAndSingleAccessibleSettingsRow() {
        createHost()
        val scope = CoroutineScope(SupervisorJob())
        val session = SessionController(MemorySecrets(), true, scope)
        try {
            val privacy = PrivacyController(null, session, scope)
            var destination: String? = null
            compose.runOnUiThread {
                host.get().setContent {
                    MoeriseTheme {
                        Row {
                            Box(Modifier.weight(1f)) {
                                WebSidebar("home", strings, "Owner", SearchState(), "2026-11",
                                    onClose = {}, onNavigate = { destination = it }, onMonth = {}, onDate = {}, onTag = {})
                            }
                            Box(Modifier.weight(1f)) { PrivacySettings(privacy, strings) }
                        }
                    }
                }
            }
            compose.onNodeWithTag("nav_archive").assertExists()
            compose.onNodeWithTag("nav_settings").assert(hasContentDescription("Settings") and hasText("Owner")).performClick()
            assertEquals("settings", destination)
            compose.onNodeWithTag("account_logout").assertDoesNotExist()
            compose.onNodeWithTag("sidebar_sync").assertDoesNotExist()
            compose.onNodeWithTag("account_menu").assertDoesNotExist()
            compose.onNodeWithTag("diagnostic_summary").assertIsEnabled()
            compose.onNodeWithText("Report an issue").assertIsEnabled()
            compose.onNodeWithText("Copy diagnostic summary").assertDoesNotExist()
        } finally { session.close(); scope.cancel() }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun sidebarSelectionsAndCalendarMarkersUseWarmPaperColors() {
        createHost()
        val selectedDay = mutableStateOf("")
        val page = mutableStateOf("home")
        val filters = SearchState(tags = listOf(TagCount("selected", 3)),
            calendar = CalendarPage("2026-11", listOf(DayCount("2026-11-16", 1), DayCount("2026-11-17", 2))))
        compose.runOnUiThread {
            host.get().setContent {
                MoeriseTheme {
                    Box(Modifier.width(276.dp).background(LightMoerisePalette.Paper)) {
                        WebSidebar(page.value, strings, "Owner", filters, "2026-11", {}, { page.value = it },
                            {}, { selectedDay.value = it }, {}, selectedTags = setOf("selected"),
                            selectedDate = selectedDay.value, today = "2026-11-16")
                    }
                }
            }
        }
        fun background(node: SemanticsNodeInteraction) = withNodeBitmap(node) { Color(it.getPixel(it.width / 2, 2)) }
        val today = compose.onNodeWithContentDescription("2026-11-16, 1 notes")
        val medium = compose.onNodeWithContentDescription("2026-11-17, 2 notes")
        val light = background(today)
        val shaded = background(medium)
        assertEquals(Color(0xFFE3E7E3), light)
        assertEquals(Color(0xFFCCD7D3), shaded)
        for (cell in listOf(light, shaded)) {
            assertTrue((cell.luminance() + .05f) / (LightMoerisePalette.Accent.luminance() + .05f) >= 4.5f)
        }
        fun dot() = withNodeBitmap(today) { Color(it.getPixel(it.width / 2, it.height - 5)) }
        assertEquals(LightMoerisePalette.Accent, dot())
        today.performClick()
        assertEquals(LightMoerisePalette.Accent, background(today))
        assertEquals(LightMoerisePalette.OnAccent, dot())
        assertEquals(LightMoerisePalette.SelectedWash, background(compose.onNodeWithTag("nav_home").assertIsSelected()))
        val settings = compose.onNodeWithTag("nav_settings")
        settings.performClick().assertIsSelected()
        assertEquals(LightMoerisePalette.SelectedWash, withNodeBitmap(settings) { Color(it.getPixel(it.width / 2, it.height - 2)) })
        val tag = compose.onNodeWithText("selected").performScrollTo().assertIsSelected()
        assertEquals(LightMoerisePalette.SelectedWash, background(tag))
    }

    @Test
    fun sidebarCalendarPickerSwitchesMonthYearAndReturnsToCurrentMonth() {
        createHost()
        val month = mutableStateOf("2026-12")
        val summary = CalendarSummary(
            months = mapOf("2026-12" to 6, "2024-05" to 3),
            years = mapOf(2026 to 30, 2024 to 10),
        )
        val filters = SearchState(
            calendar = CalendarPage("2026-12", listOf(DayCount("2026-12-22", 2))),
            calendarSummary = summary,
        )
        compose.runOnUiThread {
            host.get().setContent {
                MoeriseTheme {
                    Box(Modifier.width(276.dp).background(LightMoerisePalette.Paper)) {
                        WebSidebar("home", Strings(UiLanguage.CHINESE), "Owner", filters, month.value, {}, {},
                            { month.value = it }, {}, {}, today = "2026-12-22")
                    }
                }
            }
        }
        compose.onNodeWithTag("calendar_this_month").assertDoesNotExist()
        compose.onNodeWithTag("calendar_title").performClick()
        compose.onNodeWithTag("calendar_month_2026-12").assertExists()
        compose.onNodeWithTag("calendar_title").performClick()
        compose.onNodeWithTag("calendar_year_2024").performClick()
        compose.onNodeWithTag("calendar_month_2024-05").performClick()
        compose.waitForIdle()
        assertEquals("2024-05", month.value)
        compose.onNodeWithTag("calendar_this_month").assertExists().performClick()
        compose.waitForIdle()
        assertEquals("2026-12", month.value)
        compose.onNodeWithTag("calendar_this_month").assertDoesNotExist()
        for ((boundary, arrow) in listOf("1000-01" to "上", "9999-12" to "下")) {
            compose.runOnIdle { month.value = boundary }
            compose.onNodeWithContentDescription("${arrow}个月").assertIsNotEnabled()
            compose.onNodeWithTag("calendar_title").performClick()
            compose.onNodeWithContentDescription("${arrow}一年").assertIsNotEnabled()
            compose.onNodeWithTag("calendar_title").performClick()
            compose.onNodeWithContentDescription("${arrow}十二年").assertIsNotEnabled()
            compose.onNodeWithTag("calendar_this_month").performClick()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowEnglishCalendarTitlesFitWithLargeFontsAndKeepTheirNavigationStationary() {
        createHost()
        val fontScale = mutableStateOf(1f)
        val month = mutableStateOf("2025-09")
        compose.runOnUiThread {
            host.get().setContent {
                val density = androidx.compose.ui.platform.LocalDensity.current.density
                CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
                    androidx.compose.ui.unit.Density(density, fontScale.value)) {
                    MoeriseTheme {
                        Box(Modifier.width((320 * .74f).dp)) {
                            WebSidebar("home", strings, "Owner", SearchState(), month.value, {}, {},
                                { month.value = it }, {}, {}, today = "2026-12-22")
                        }
                    }
                }
            }
        }
        val title = compose.onNodeWithTag("calendar_title")
        for (scale in listOf(1f, 2f)) {
            compose.runOnIdle { fontScale.value = scale; month.value = "2025-09" }
            val dayTop = compose.onNodeWithTag("nav_home").getUnclippedBoundsInRoot().top
            for ((label, previous, next) in listOf(
                Triple("September 2025", "Previous month", "Next month"),
                Triple("2025", "Previous year", "Next year"),
                Triple("2016–2027", "Previous 12 years", "Next 12 years"),
            )) {
                val textNode = compose.onNodeWithText(label, useUnmergedTree = true)
                val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                textNode.assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                    assertTrue(it(layouts))
                }
                val layout = layouts.single()
                assertEquals(label.length, layout.getLineEnd(layout.lineCount - 1))
                for (line in 0 until layout.lineCount) {
                    assertFalse(layout.isLineEllipsized(line))
                    assertTrue(layout.getLineLeft(line) >= -1f && layout.getLineRight(line) <= layout.size.width + 1f &&
                        layout.getLineBottom(line) <= layout.size.height + 1f,
                        "$label at $scale: line $line, ${layout.getLineLeft(line)}..${layout.getLineRight(line)}, bottom ${layout.getLineBottom(line)}, size ${layout.size}")
                }
                val titleBounds = title.getUnclippedBoundsInRoot()
                for (control in listOf(compose.onNodeWithTag("calendar_this_month"),
                    compose.onNodeWithContentDescription(previous), compose.onNodeWithContentDescription(next))) {
                    val bounds = control.assertIsDisplayed().getUnclippedBoundsInRoot()
                    assertTrue(titleBounds.right <= bounds.left || titleBounds.bottom <= bounds.top)
                }
                assertTrue(kotlin.math.abs((compose.onNodeWithTag("nav_home").getUnclippedBoundsInRoot().top - dayTop).value) <= 1f)
                title.performClick()
            }
            compose.onNodeWithTag("calendar_this_month").performClick()
            assertEquals("2026-12", month.value)
        }
    }

    @Test
    fun noteCardFreeSelectMenuOpensCleanReadableTextDialog() {
        createHost()
        val note = Note(
            instanceId = "inst",
            name = "memos/quote1",
            content = "想法\n\n> **第一段**\n>\n> 第二段\n\n#摘录",
            state = "NORMAL",
            sourceHash = "h1",
            tags = listOf("摘录"),
            createTime = "2026-12-22T02:00:00Z",
            updateTime = "2026-12-22T02:00:00Z",
        )
        compose.runOnUiThread {
            host.get().setContent {
                MoeriseTheme {
                    TimelineNoteCard(
                        entry = TimelineEntry.Remote(note),
                        timezone = "UTC",
                        strings = Strings(UiLanguage.CHINESE),
                        core = null,
                        onTag = {},
                        onOpenLocal = {},
                        today = "2026-12-22",
                    )
                }
            }
        }
        compose.onNodeWithTag("note_more_memos/quote1").performClick()
        compose.onNodeWithTag("select_note_memos/quote1").assertExists().performClick()
        compose.onNodeWithTag("free_select_dialog").assertExists()
        fun textView(view: View): android.widget.TextView? {
            if (view is android.widget.ScrollView) return view.getChildAt(0) as? android.widget.TextView
            return if (view is ViewGroup) (0 until view.childCount).firstNotNullOfOrNull { textView(view.getChildAt(it)) } else null
        }
        val decor = compose.runOnUiThread { requireNotNull(ShadowDialog.getLatestDialog().window).decorView }
        waitForMainCondition("the selectable native text view is mounted") {
            textView(decor)?.isAttachedToWindow == true
        }
        compose.runOnIdle {
            val view = requireNotNull(textView(decor))
            assertEquals("想法\n\n第一段\n\n第二段", view.text.toString())
            assertTrue(view.isTextSelectable)
        }
        compose.onNodeWithTag("free_select_close").performClick()
        compose.onNodeWithTag("free_select_dialog").assertDoesNotExist()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(shadows = [ReadingMagnifierShadow::class])
    fun cardBodyLongPressSelectsTextAndInlineTagsAndActionsStayClickable() {
        createHost()
        val short = Note("instance", "memos/select-short", "Short extract 短文#摘录", "NORMAL", "short", tags = listOf("摘录"))
        val long = short.copy(name = "memos/select-long", sourceHash = "long",
            content = "Long extract 长文#摘录\n\n" + (1..20).joinToString("\n\n") { "Paragraph $it" })
        val selected = mutableListOf<String>()
        compose.runOnUiThread {
            host.get().setContent {
                val expanded = remember { mutableStateOf(false) }
                MoeriseTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        TimelineNoteCard(TimelineEntry.Remote(short), "UTC", strings, null, { selected += it }, {})
                        TimelineNoteCard(TimelineEntry.Remote(long), "UTC", strings, null, { selected += it }, {},
                            expanded = expanded.value, onExpand = { expanded.value = it })
                    }
                }
            }
        }
        for ((index, label) in listOf("Short extract 短文#摘录", "Long extract 长文#摘录").withIndex()) {
            val text = compose.onNodeWithText(label)
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            val layout = layouts.single()
            val link = layout.layoutInput.text.getLinkAnnotations(0, label.length).single()
            text.performTouchInput { click(layout.getBoundingBox(link.start + 1).center) }
            compose.runOnIdle { assertEquals(index + 1, selected.size) }
            compose.runOnIdle { ReadingMagnifierShadow.shown = false }
            text.performTouchInput { longClick(layout.getBoundingBox(2).center) }
            compose.runOnIdle {
                assertTrue(ReadingMagnifierShadow.shown)
                assertEquals(index + 1, selected.size)
            }
        }
        compose.runOnIdle { assertEquals(listOf("摘录", "摘录"), selected) }
        compose.onNodeWithText("Expand").performClick()
        compose.onNodeWithText("Collapse").performScrollTo().performClick()
        compose.onNodeWithTag("note_more_memos/select-long").performScrollTo().performClick()
        compose.onNodeWithTag("copy_note_memos/select-long").assertExists()
    }

    @Test
    @OptIn(ExperimentalFoundationApi::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(shadows = [ReadingMagnifierShadow::class])
    fun foldedParagraphAndListCopyOnlyVisibleText() {
        val newContextMenu = ComposeFoundationFlags.isNewContextMenuEnabled
        ComposeFoundationFlags.isNewContextMenuEnabled = false
        try {
            verifyFoldedSelectionCopy()
        } finally {
            ComposeFoundationFlags.isNewContextMenuEnabled = newContextMenu
        }
    }

    private fun verifyFoldedSelectionCopy() {
        createHost()
        val paragraph = "Opening excerpt " + "visible words with a few details ".repeat(40) + "hidden ending"
        val list = (1..24).joinToString("\n") { "- List item $it" }
        val content = mutableStateOf(paragraph)
        val clipboard = requireNotNull(host.get().getSystemService(ClipboardManager::class.java))
        var copy: (() -> Unit)? = null
        var selectAll: (() -> Unit)? = null
        val toolbar = object : TextToolbar {
            override val status get() = if (copy == null) TextToolbarStatus.Hidden else TextToolbarStatus.Shown
            override fun showMenu(rect: Rect, onCopyRequested: (() -> Unit)?, onPasteRequested: (() -> Unit)?,
                onCutRequested: (() -> Unit)?, onSelectAllRequested: (() -> Unit)?) {
                copy = onCopyRequested
                selectAll = onSelectAllRequested
            }
            override fun hide() { copy = null; selectAll = null }
        }
        compose.runOnUiThread {
            host.get().setContent {
                MoeriseTheme {
                    CompositionLocalProvider(LocalTextToolbar provides toolbar) {
                        key(content.value) {
                            val note = Note("instance", "memos/fold-copy", content.value, "NORMAL", "fold-copy")
                            TimelineNoteCard(TimelineEntry.Remote(note), "UTC", strings, null, {}, {}, expanded = false)
                        }
                    }
                }
            }
        }
        for ((body, first, hidden) in listOf(Triple(paragraph, "Opening excerpt", "hidden ending"), Triple(list, "List item 1", "List item 24"))) {
            compose.runOnIdle { content.value = body }
            compose.onNodeWithText("Expand").assertIsDisplayed()
            val text = compose.onNodeWithText(first, substring = body == paragraph, useUnmergedTree = true)
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            val visible = layouts.single().layoutInput.text.text
            if (body == paragraph) assertTrue(visible.length < paragraph.length)
            text.performTouchInput { longClick(layouts.single().getBoundingBox(2).center) }
            compose.runOnIdle { requireNotNull(selectAll) { first }.invoke() }
            compose.runOnIdle { requireNotNull(copy).invoke() }
            val copied = compose.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.text.toString() }
            assertTrue(copied.startsWith(first), copied)
            assertTrue(copied.length > first.length, copied)
            assertFalse(hidden in copied, copied)
            if (body == paragraph) assertEquals(visible, copied)
        }
    }

    @Test
    fun longNoteCardMeasuresTheBodyBeforeClippingIt() {
        createHost()
        val content = (1..22).joinToString("\n\n") { "Paragraph number $it" }
        val note = Note("instance", "memos/long", content, "NORMAL", "hash")
        compose.runOnUiThread {
            host.get().setContent {
                val expanded = remember { mutableStateOf(false) }
                MoeriseTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        TimelineNoteCard(TimelineEntry.Remote(note), "UTC", strings, null, {}, {},
                            expanded = expanded.value, onExpand = { expanded.value = it })
                    }
                }
            }
        }
        val body = compose.onNodeWithTag("note_card_body")
        val expand = compose.onNodeWithText("Expand")
        compose.waitUntil(10_000) { expand.isDisplayed() }
        val toggle = compose.onNodeWithTag("note_fold_toggle").getUnclippedBoundsInRoot()
        assertEquals(264.dp, toggle.top - body.getUnclippedBoundsInRoot().top)
        assertEquals(toggle.top, body.getUnclippedBoundsInRoot().bottom)
        compose.onNodeWithTag("note_card_date").assertIsDisplayed()
        val actions = compose.onNodeWithTag("note_more_memos/long").assertIsDisplayed()
        assertTrue(body.getUnclippedBoundsInRoot().bottom <= actions.getUnclippedBoundsInRoot().top)
        expand.performClick()
        compose.waitUntil(10_000) { body.getUnclippedBoundsInRoot().height > 400.dp }
        compose.onNodeWithText("Collapse").performScrollTo().performClick()
        compose.waitUntil(10_000) { body.getUnclippedBoundsInRoot().height <= 350.dp }
    }

    @Test
    fun toolbarShowsOnlySyncStatesThatNeedAttention() {
        createHost()
        val status = mutableStateOf(SyncStatus.CONNECTED)
        compose.runOnUiThread {
            host.get().setContent {
                MoeriseTheme {
                    CompositionLocalProvider(LocalReducedMotion provides true) {
                        WebToolbar(strings, {}, syncStatus = status.value, onSync = {})
                    }
                }
            }
        }
        val button = compose.onNodeWithTag("sync_notes")
        button.assertDoesNotExist()
        val labels = mapOf(SyncStatus.PENDING to "Pending sync", SyncStatus.ATTENTION to "Sync conflict",
            SyncStatus.SIGN_IN to "Sign in again", SyncStatus.OFFLINE to "Offline")
        for ((state, label) in labels) {
            compose.runOnIdle { status.value = state }
            button.assertIsDisplayed().assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label))
        }
        compose.runOnIdle { status.value = SyncStatus.SYNCING }
        button.assertDoesNotExist()
        compose.runOnIdle { status.value = SyncStatus.CONNECTED }
        button.assertDoesNotExist()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun decodedAttachmentGrowthFoldsTheWholeCard() {
        createHost()
        val bitmap = Bitmap.createBitmap(220, 240, Bitmap.Config.ARGB_8888)
        val png = ByteArrayOutputStream().use { output ->
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)); output.toByteArray()
        }
        bitmap.recycle()
        val release = CompletableDeferred<Unit>()
        val origin = "https://image-growth.example"
        val client = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session"))
                respond("""{"instance_id":"instance","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
            else { release.await(); respond(png) }
        }).also { client -> runBlocking { client.bindAccount("$origin\u0000instance\u0000users/owner") } }
        val item = CoreJson.parseToJsonElement("""{"name":"attachments/square","type":"image/png","filename":"image.png"}""")
            as kotlinx.serialization.json.JsonObject
        val content = (1..8).joinToString("\n\n") { "Paragraph $it" }
        val note = Note("instance", "memos/growth", content, "NORMAL", "before", tags = listOf("end"), attachments = listOf(item))
        try {
            compose.runOnUiThread {
                host.get().setContent {
                    val expanded = remember { mutableStateOf(false) }
                    MoeriseTheme {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            TimelineNoteCard(TimelineEntry.Remote(note), "UTC", strings, client, {}, {},
                                expanded = expanded.value, onExpand = { expanded.value = it })
                        }
                    }
                }
            }
            val body = compose.onNodeWithTag("note_card_body")
            compose.onNodeWithText("Expand").assertDoesNotExist()
            release.complete(Unit)
            val expand = compose.onNodeWithText("Expand")
            compose.waitUntil(10_000) { expand.isDisplayed() }
            val image = compose.onNodeWithTag("decoded_attachment_image").getUnclippedBoundsInRoot()
            val bounds = body.getUnclippedBoundsInRoot()
            assertEquals(bounds.left, image.left)
            assertEquals(264.dp, bounds.height)
            expand.performClick()
            compose.onNodeWithText("#end").performScrollTo().assertIsDisplayed()
            assertTrue(body.getUnclippedBoundsInRoot().height > 400.dp)
        } finally { release.complete(Unit); client.close() }
    }

    @Test
    fun welcomeRemainsOptInWithAHorizontalSwitch() {
        createHost()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val session = SessionController(MemorySecrets(), true, scope)
        val privacy = PrivacyController(MemoryInstallPreferences(), session, scope)
        try {
            compose.runOnUiThread { host.get().setContent { MoeriseTheme { WelcomeDialog(privacy, strings) } } }
            compose.onNodeWithText("Welcome to Moerise").assertIsDisplayed()
            compose.onNodeWithTag("privacy_share").assertIsOff()
            val track = compose.onNodeWithTag("privacy_switch_track", useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertEquals(40.dp, track.width)
            assertEquals(24.dp, track.height)
            assertTrue(compose.onNodeWithTag("privacy_share").getUnclippedBoundsInRoot().height >= 48.dp)
            compose.onNodeWithTag("welcome_enter").performClick()
            compose.onNodeWithText("Welcome to Moerise").assertDoesNotExist()
            assertFalse(privacy.state.value.enabled)
        } finally { compose.runOnUiThread { session.close(); job.cancel() } }
    }

    @Test
    fun settingsDialogsRenderWarmRowsAndAlignTokenAndRollbackActions() {
        createHost()
        val origin = "https://settings-lists.example"
        val tokenReads = java.util.concurrent.atomic.AtomicInteger()
        val allowTokens = CompletableDeferred<Unit>()
        val revisions = """{"revisions":[
            {"id":2,"name":"memos/one","title":"Latest note","operation":"edit","reason":"Reason",
             "actor_id":"agent","actor_name":"Agent","batch_id":"a-batch","created_at":"2026-11-01T00:00:00Z"},
            {"id":1,"name":"memos/one","title":"Original note","operation":"create",
             "actor_id":"agent","actor_name":"Agent","batch_id":"a-batch","created_at":"2026-11-01T00:00:00Z"}]}"""
        val client = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/app/v1/session" -> respond("""{"instance_id":"instance","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
                "/api/app/v1/ai/tokens" -> {
                    if (tokenReads.incrementAndGet() > 1) allowTokens.await()
                    respond("""{"tokens":[{"id":"one","name":"Client","scopes":["notes:read"]}]}""")
                }
                "/api/app/v1/ai/revisions" -> respond(revisions)
                "/api/app/v1/ai/revisions/rollback" -> respond("""{"rolled_back":[],"skipped_deleted":[],"skipped_modified":[{"id":2,"name":"memos/one","source_hash":"new"}]}""")
                "/api/app/v1/trash" -> respond("""{"notes":[]}""")
                else -> error(request.url.encodedPath)
            }
        })
        val lists = SettingsLists(client)
        val target = mutableStateOf("ai-tokens")
        try {
            runBlocking { withTimeout(5_000) { lists.prewarm() } }
            compose.runOnUiThread {
                host.get().setContent { MoeriseTheme { LocalDataDialog(target.value, lists, strings, {}) {} } }
            }
            compose.onNodeWithTag("settings_data_loading").assertDoesNotExist()
            val row = compose.onNodeWithTag("ai_token_row").getUnclippedBoundsInRoot()
            val label = compose.onNodeWithText("Client").getUnclippedBoundsInRoot()
            val button = compose.onNodeWithTag("ai_token_delete").getUnclippedBoundsInRoot()
            assertEquals(row.right, button.right)
            assertTrue(kotlin.math.abs((label.top + label.bottom - button.top - button.bottom).value) <= 2)
            assertTrue(compose.onNodeWithText("Read notes").getUnclippedBoundsInRoot().top >= row.bottom)
            allowTokens.complete(Unit)
            compose.runOnIdle { target.value = "ai-revisions" }
            compose.onNodeWithTag("settings_data_loading").assertDoesNotExist()
            compose.onAllNodesWithTag("ai_batch_header").assertCountEquals(1)
            compose.onAllNodesWithText("Roll back").assertCountEquals(0)
            compose.onNodeWithTag("ai_batch_toggle").performClick()
            compose.onAllNodesWithText("Roll back").assertCountEquals(1)
            compose.onNodeWithText("Roll back batch").performClick()
            val overwrite = compose.onNodeWithTag("ai_overwrite_conflicts")
            compose.waitUntil(5_000) { overwrite.isDisplayed() }
            assertEquals(compose.onNodeWithTag("ai_rollback_result").getUnclippedBoundsInRoot().right,
                overwrite.getUnclippedBoundsInRoot().right)
        } finally { allowTokens.complete(Unit); client.close() }
    }

    @Test
    fun coldSettingsListsKeepTheirTitlesAndBottomActionsInPlace() {
        createHost()
        val origin = "https://cold-settings-lists.example"
        val payloads = mapOf(
            "ai-tokens" to ("/ai/tokens" to (1..8).joinToString(",", "{\"tokens\":[", "]}") {
                """{"id":"$it","name":"Client $it","scopes":["notes:read"]}"""
            }),
            "ai-revisions" to ("/ai/revisions" to (1..8).joinToString(",", "{\"next_before\":1,\"revisions\":[", "]}") {
                """{"id":$it,"name":"memos/note-$it","title":"Revision $it","operation":"edit","actor_id":"agent","actor_name":"Agent","created_at":"2026-11-01T00:00:00Z"}"""
            }),
            "trash" to ("/trash" to (1..8).joinToString(",", "{\"notes\":[", "],\"next_page_token\":\"\"}") {
                """{"instance_id":"instance","name":"memos/note-$it","content":"Trashed $it","state":"TRASHED","source_hash":"hash"}"""
            }),
        )
        val gates = payloads.mapValues { CompletableDeferred<Unit>() }
        val target = mutableStateOf("ai-tokens")
        val client = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            val path = request.url.encodedPath.substringAfter("/api/app/v1")
            if (path == "/session") respond("""{"instance_id":"instance","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
            else {
                val entry = payloads.entries.single { it.value.first == path }
                gates.getValue(entry.key).await()
                respond(entry.value.second)
            }
        })
        try {
            val lists = SettingsLists(client)
            compose.runOnUiThread {
                host.get().setContent { MoeriseTheme { key(target.value) { LocalDataDialog(target.value, lists, strings, {}) {} } } }
            }
            val content = compose.onNodeWithTag("settings_data_list")
            val close = compose.onNodeWithText("Close")
            for ((dialog, title, row) in listOf(
                Triple("ai-tokens", "Access tokens", "Client 1"),
                Triple("ai-revisions", "AI changes", "Revision 1"),
                Triple("trash", "Trash", "Trashed 1"),
            )) {
                compose.runOnIdle { target.value = dialog }
                compose.onNodeWithTag("settings_data_loading").assertIsDisplayed()
                val header = compose.onNodeWithText(title)
                val before = listOf(header, content, close).map { it.getUnclippedBoundsInRoot() }
                gates.getValue(dialog).complete(Unit)
                compose.waitUntil(5_000) { compose.onNodeWithText(row).isDisplayed() }
                assertEquals(before, listOf(header, content, close).map { it.getUnclippedBoundsInRoot() })
            }
        } finally { gates.values.forEach { it.complete(Unit) }; client.close() }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun preheatedImagesAppearInLeftAlignedSingleAndMultipleLayouts() {
        createHost()
        val context = host.get().applicationContext
        val png = Bitmap.createBitmap(20, 30, Bitmap.Config.ARGB_8888).let { bitmap ->
            ByteArrayOutputStream().use { output ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                bitmap.recycle()
                output.toByteArray()
            }
        }
        val origin = "https://preheated-images.example"
        val downloads = java.util.concurrent.atomic.AtomicInteger()
        val client = CoreClient(origin, SessionCookies(origin, MemorySecrets()), MockEngine { request ->
            if (request.url.encodedPath.endsWith("/session"))
                respond("""{"instance_id":"instance","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
            else {
                downloads.incrementAndGet()
                respond(png)
            }
        })
        val single = CoreJson.parseToJsonElement("""{"name":"attachments/one","filename":"one.png","type":"image/png"}""")
            as kotlinx.serialization.json.JsonObject
        val other = CoreJson.parseToJsonElement("""{"name":"attachments/two","filename":"two.png","type":"image/png"}""")
            as kotlinx.serialization.json.JsonObject
        val note = Note("instance", "memos/next", "Aligned", "NORMAL", "v1", attachments = listOf(single))
        val multiple = note.copy(attachments = listOf(single, other))
        val shown = mutableStateOf(note)
        try {
            runBlocking {
                ProtectedImageCache.clear(context)
                client.bindAccount("$origin\u0000instance\u0000users/owner")
                withTimeout(5_000) { ProtectedImageCache.preheat(context, client, listOf(note, multiple)) }
            }
            assertEquals(2, downloads.get())
            compose.runOnUiThread {
                host.get().setContent {
                    MoeriseTheme {
                        Column(Modifier.fillMaxWidth().padding(start = 16.dp).testTag("attachment_column")) {
                            Text(shown.value.content)
                            NoteAttachments(shown.value, client, strings)
                        }
                    }
                }
            }
            val left = compose.onNodeWithText("Aligned").getUnclippedBoundsInRoot().left
            assertEquals(left, compose.onNodeWithTag("note_single_image").getUnclippedBoundsInRoot().left)
            compose.onAllNodesWithTag("decoded_attachment_image", useUnmergedTree = true).assertCountEquals(1)
            compose.runOnIdle { shown.value = multiple }
            assertEquals(left, compose.onNodeWithTag("note_image_grid").getUnclippedBoundsInRoot().left)
            compose.onAllNodesWithTag("decoded_attachment_image", useUnmergedTree = true).assertCountEquals(2)
            compose.onNodeWithContentDescription("two.png").performClick()
            compose.onNodeWithTag("attachment_page").assertTextEquals("2 / 2")
            compose.runOnIdle { shown.value = multiple.copy(content = "New body", sourceHash = "new-hash") }
            compose.onNodeWithTag("attachment_page").assertTextEquals("2 / 2")
            assertEquals(2, downloads.get())
        } finally { client.close(); runBlocking { ProtectedImageCache.clear(context) } }
    }

    @Test
    fun computerPairingUsesPinnedHttpsAndReopensInComputerMode() {
        createHost()
        val (tls, fingerprint) = lanLoopbackTLS()
        val token = "a".repeat(43)
        val server = MockWebServer().apply {
            useHttps(tls.socketFactory, false)
            enqueue(MockResponse().setBody("ready"))
            enqueue(MockResponse().setHeader("Set-Cookie", "__Host-moerise_session=paired-value; Path=/; Max-Age=86400; Secure; HttpOnly")
                .setBody("""{"instance_id":"paired","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"fixture-csrf"}"""))
            start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        }
        val link = LanPairingLink(listOf("127.0.0.1"), server.port, fingerprint, token)
        val secrets = MemorySecrets()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val session = SessionController(secrets, true, scope)
        val screen = mutableStateOf(0)
        try {
            compose.runOnUiThread { host.get().setContent { MoeriseTheme {
                androidx.compose.runtime.key(screen.value) { ConnectionScreen(session, strings) }
            } } }
            val mode = compose.onNodeWithTag("connection_mode")
            val brand = compose.onNodeWithText("Moerise").assertIsDisplayed()
            val mark = compose.onNodeWithTag("login_brand_mark").assertIsDisplayed()
            val brandBounds = brand.getUnclippedBoundsInRoot()
            val markBounds = mark.getUnclippedBoundsInRoot()
            mode.assertTextEquals("Connect computer").performClick()
            assertEquals(brandBounds, brand.getUnclippedBoundsInRoot())
            assertEquals(markBounds, mark.getUnclippedBoundsInRoot())
            compose.onNodeWithText("Connect computer").assertDoesNotExist()
            compose.onNodeWithTag("server_login").assertDoesNotExist()
            compose.onNodeWithTag("scan_to_pair").assertIsDisplayed()
            compose.onNodeWithTag("paste_to_pair").assertIsDisplayed().performClick()
            compose.onNodeWithTag("pairing_link").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            mode.assertTextEquals("Connect server").performClick()
            compose.onNodeWithTag("server_login").assertIsDisplayed()
            compose.onNodeWithTag("scan_to_pair").assertDoesNotExist()
            mode.performClick()
            compose.runOnIdle { session.pair(link) }
            waitForMainCondition("computer pairing succeeds") { !session.state.value.busy }
            assertTrue(session.state.value.connected, "Pairing ended with ${session.state.value.error}")
            assertEquals(fingerprint, session.state.value.profile?.lanFingerprint)
            assertEquals("/health/live", server.takeRequest(1, TimeUnit.SECONDS)?.path)
            val exchange = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("/api/app/v1/pairing/exchange", exchange.path)
            assertEquals(link.origin("127.0.0.1"), exchange.getHeader("Origin"))
            assertEquals(CoreJson.parseToJsonElement("""{"token":"$token"}"""), CoreJson.parseToJsonElement(exchange.body.readUtf8()))
            assertNotNull(runBlocking { secrets.read(sessionCookieKey(link.origin("127.0.0.1"))) })
            compose.runOnIdle { screen.value++ }
            mode.assertTextEquals("Connect server")
            compose.onNodeWithTag("scan_to_pair").assertIsDisplayed()
            mode.performClick()
            compose.onNodeWithTag("server_login").assertIsDisplayed()
        } finally {
            compose.runOnUiThread { session.close(); job.cancel() }
            server.shutdown()
        }
    }

    @Test
    fun failedLoginKeepsTheMaskedPasswordAndSuccessClearsIt() {
        createHost()
        val release = CountDownLatch(1)
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/api/app/v1/capabilities" -> MockResponse().setBody("""{"login_methods":["password"],"notes":"ready"}""")
                    "/api/app/v1/session" -> {
                        val credentials = CoreJson.parseToJsonElement(request.body.readUtf8())
                        assertEquals(CoreJson.parseToJsonElement("""{"username":"owner","password":"fixture-pass"}"""), credentials)
                        if (attempts.incrementAndGet() == 1) {
                            check(release.await(10, TimeUnit.SECONDS))
                            MockResponse().setResponseCode(401).setBody("""{"error":{"code":"INVALID_CREDENTIALS"}}""")
                        } else MockResponse().setBody("""{"instance_id":"instance","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2099-01-01T00:00:00Z","csrf_token":"token"}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val session = SessionController(MemorySecrets(), true, scope)
        try {
            var connected = false
            compose.runOnUiThread { host.get().setContent { MoeriseTheme { ConnectionScreen(session, strings) { connected = true } } } }
            val mark = compose.onNodeWithTag("login_brand_mark").getUnclippedBoundsInRoot()
            val brand = compose.onNodeWithText("Moerise").getUnclippedBoundsInRoot()
            compose.onNodeWithText("Welcome back").assertDoesNotExist()
            compose.onNodeWithText("欢迎回来").assertDoesNotExist()
            fun center(rect: androidx.compose.ui.unit.DpRect) = (rect.left.value + rect.right.value) / 2
            assertTrue(kotlin.math.abs(center(brand) - center(mark)) <= 2f)
            val origin = compose.onNodeWithTag("server_origin").assertIsDisplayed()
            val user = compose.onNodeWithTag("server_username")
            val submit = compose.onNodeWithTag("server_login").assertIsNotEnabled()
            val password = compose.onNodeWithTag("server_password")
            assertEquals(36.dp, compose.onNodeWithText("Server address", useUnmergedTree = true).getUnclippedBoundsInRoot().top - brand.bottom)
            assertPaperFieldSpacing("server_origin", "server_username")
            assertTrue(kotlin.math.abs((submit.getUnclippedBoundsInRoot().top - password.getUnclippedBoundsInRoot().bottom).value - 28f) <= 4)
            origin.performTextReplacement(server.url("/").toString().removeSuffix("/"))
            user.performTextReplacement(" owner ")
            submit.assertIsNotEnabled()
            password.performTextReplacement("fixture-pass")
            compose.onNodeWithTag("toggle_password").performClick()
            password.assertTextContains("fixture-pass")
            submit.assertIsEnabled().performScrollTo().performClick()
            waitForMainCondition("login is busy") { session.state.value.busy }
            password.assertIsNotEnabled().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            origin.assertIsNotEnabled()
            user.assertIsNotEnabled()
            submit.assertIsNotEnabled()
            compose.onNodeWithTag("login_language").assertIsNotEnabled()
            release.countDown()
            waitForMainCondition("login was rejected") { session.state.value.error == "INVALID_CREDENTIALS" }
            compose.onNodeWithText("Check your username and password, then sign in again.").assertIsDisplayed()
            user.assertTextContains(" owner ")
            compose.onNodeWithTag("server_password_filled", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("toggle_password").performClick()
            password.assertTextContains("fixture-pass")
            compose.onNodeWithTag("server_login").performScrollTo().performClick()
            waitForMainCondition("login succeeds") { connected }
            compose.onNodeWithTag("server_password_empty", useUnmergedTree = true).assertExists()
            origin.assertDoesNotExist()
            compose.onNodeWithTag("server_change").assertIsDisplayed().performClick()
            origin.assertIsDisplayed().assertTextContains(server.url("/").toString().removeSuffix("/"))
        } finally {
            release.countDown()
            compose.runOnUiThread { session.close(); job.cancel() }
            server.shutdown()
        }
    }

    @Test
    fun aRestoredSettingsScreenReleasesTheStartupConnectionWithoutReportingHomeReady() {
        createHost()
        val folder = Files.createTempDirectory("moerise-restored-settings").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(database)
        val origin = "http://127.0.0.1:1"
        val account = "$origin\u0000instance\u0000users/owner"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val firstDraw = CompletableDeferred<Unit>()
        val secrets = MemorySecrets()
        runBlocking {
            secrets.write("selected-profile", CoreJson.encodeToString(ConnectionProfile(origin, account, "instance", "users/owner", "Owner", "UTC")))
            repository.recordLocalNote(account, Note("instance", "memos/one", "Cached note", "NORMAL", "hash"))
        }
        var requests = 0
        var homeReported = false
        val session = SessionController(secrets, true, scope, removalRepository = { repository },
            beforeStartupConnection = { firstDraw.await() }, onNetworkRequest = { requests++ })
        try {
            val mobile = MobileController(session, { repository }, scope, initialForeground = false)
            fun install(onFirstScreen: () -> Unit = {}) {
                host.get().setContent { MoeriseApp(mobile, onFirstScreen, onHomeReady = { homeReported = true }) }
            }
            waitForMainCondition("the offline account is ready") { session.state.value.captureAccount == account }
            compose.runOnUiThread { install() }
            compose.onNodeWithTag("open_menu").performClick()
            compose.onNodeWithTag("nav_settings").performClick()
            compose.onNodeWithTag("settings_page").assertIsDisplayed()
            compose.runOnUiThread {
                assertEquals(0, requests)
                val saved = Bundle()
                host.pause().saveInstanceState(saved).stop().destroy()
                host = Robolectric.buildActivity(ComponentActivity::class.java).create(saved).start().restoreInstanceState(saved).resume().visible()
                homeReported = false
                install { firstDraw.complete(Unit) }
            }
            compose.onNodeWithTag("settings_page").assertIsDisplayed()
            waitForMainCondition("the restored settings layout releases the connection") { requests > 0 }
            assertFalse(homeReported)
        } finally {
            compose.runOnUiThread { session.close(); scope.cancel() }
            database.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun coldCaptureAcceptsInputWhileTheInitialTimelineReadIsSuspended() = coldCapture(blockTimeline = true)

    @Test
    fun coldCapturePreservesTheActiveEditWhileItsRestoreIsSuspended() = coldCapture(blockTimeline = false)

    @Test
    fun coldCaptureKeepsTheOldHomeDraftAvailableBeforeSubmitting() =
        coldCapture(blockTimeline = false, oldHomeDraft = true)

    @Test
    fun offlineTagFilterLoadsAllFortyNotesFromTheReplica() {
        createHost()
        val folder = Files.createTempDirectory("moerise-offline-filter-").toFile()
        val db = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(db)
        val origin = "http://127.0.0.1:1"
        val account = "$origin\u0000instance\u0000users/owner"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val network = CompletableDeferred<Unit>()
        val notes = (40 downTo 1).map { index ->
            Note("instance", "memos/n${index.toString().padStart(2, '0')}", "Filtered note $index", "NORMAL", "hash",
                "2026-01-01T00:00:00Z", tags = listOf("local"))
        }
        val secrets = MemorySecrets()
        runBlocking {
            secrets.write("selected-profile", CoreJson.encodeToString(ConnectionProfile(origin, account, "instance", "users/owner", "Owner", "UTC")))
            db.dao().putSyncState(SyncStateEntity(account, "cursor", "generation", true, 1))
            for (note in notes) repo.recordLocalNote(account, note)
            repo.recordLocalNote(account, notes.first().copy(name = "memos/nonmatching", tags = emptyList()))
        }
        val session = SessionController(secrets, true, scope, beforeStartupConnection = { network.await() },
            languageStore = MemoryUiLanguageStore().apply { write(UiLanguage.ENGLISH) })
        try {
            val mobile = MobileController(session, { repo }, scope, initialForeground = false)
            compose.runOnUiThread { host.get().setContent { MoeriseApp(mobile) } }
            waitForMainCondition("the local replica is ready") { mobile.timeline.state.value.fresh }
            compose.runOnIdle {
                mobile.search.change(SearchQuery(tags = setOf("local")))
                mobile.search.search()
            }
            waitForMainCondition("the first filter page is ready") { mobile.search.state.value.next == "local:20" }
            assertFalse(session.state.value.connected)
            val list = compose.onNodeWithTag("home_timeline")
            list.performScrollToIndex(22)
            waitForMainCondition("the last filter page arrived offline") { mobile.search.state.value.notes.size == 40 }
            assertEquals(notes, mobile.search.state.value.notes)
            assertEquals("", mobile.search.state.value.next)
            list.performScrollToKey(notes.last().name)
            compose.onNodeWithTag("note_card_${notes.last().name}").assertIsDisplayed()
        } finally {
            compose.runOnUiThread { session.close(); scope.cancel() }
            db.close()
            folder.deleteRecursively()
        }
    }

    private fun coldCapture(blockTimeline: Boolean, oldHomeDraft: Boolean = false) {
        createHost()
        val folder = Files.createTempDirectory("moerise-restored-editor").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(database)
        val secrets = MemorySecrets()
        val origin = "http://127.0.0.1:1"
        val account = "$origin\u0000instance\u0000users/owner"
        val note = Note("instance", "memos/restored", "Restored draft", "NORMAL", "hash")
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val network = CompletableDeferred<Unit>()
        val profiles = AndroidConnectionProfileStore(host.get())
        val oldDraft = runBlocking {
            profiles.write(CoreJson.encodeToString(ConnectionProfile(origin, account, "instance", "users/owner", "Owner", "UTC")))
            secrets.write("session:$origin", "cookie fixture")
            database.dao().putSyncState(SyncStateEntity(account, "cursor", "generation", true, 1))
            repository.recordLocalNote(account, note)
            val draft = repository.restore(account, note.takeUnless { oldHomeDraft }).draft
                .copy(content = "尚未提交的旧编辑", revision = 1)
            repository.persist(draft)
            if (!blockTimeline) repository.putFeature(account, ACTIVE_NOTE_EDITOR, if (oldHomeDraft)
                """{"kind":"new","draft_id":"${draft.id}"}"""
            else """{"kind":"edit","draft_id":"${draft.id}","key":"${note.name}"}""")
            draft
        }
        val session = SessionController(secrets, true, scope, removalRepository = { repository }, profileStore = profiles,
            languageStore = MemoryUiLanguageStore().apply { write(UiLanguage.ENGLISH) },
            beforeStartupConnection = { network.await() })
        try {
            val mobile = MobileController(session, { repository }, scope, initialForeground = false,
                readHomePage = { repo, key, state, size ->
                    if (blockTimeline) { started.complete(Unit); release.await() }
                    repo.localNotesPage(key, state, size, 0)
                }, loadDrafts = {
                    if (!blockTimeline) { started.complete(Unit); release.await() }
                    repository
                })
            compose.runOnUiThread { host.get().setContent { MoeriseApp(mobile) } }
            val capsule = compose.onNodeWithTag("compose_capsule")
            waitForMainCondition("the blocked read has started and security checks have passed") {
                started.isCompleted && session.state.value.captureAccount == account
            }
            capsule.assertIsDisplayed().assertIsEnabled().performClick()
            val editor = compose.onNodeWithTag("quick_editor")
            compose.waitUntil(10_000) { editor.isDisplayed() }
            val newContent = "冷启即写\n第二行"
            editor.performTextReplacement(newContent)
            fun closeCapture() {
                editor.assertTextContains(newContent)
                compose.onNodeWithTag("quick_cancel").performClick()
                waitForMainCondition("the new capture has been persisted") { !mobile.composerOpen.value }
            }
            assertFalse(release.isCompleted)
            if (blockTimeline) assertTrue(mobile.timeline.state.value.notes.isEmpty())
            else assertNull(mobile.restoredEditors.value)
            if (oldHomeDraft) closeCapture()
            release.complete(Unit)
            waitForMainCondition("both startup reads have completed") {
                mobile.restoredEditors.value == account && note in mobile.timeline.state.value.notes
            }
            compose.onNodeWithTag("note_editor_${note.name}").assertDoesNotExist()
            if (!oldHomeDraft) closeCapture()
            assertEquals(setOf(newContent, oldDraft.content),
                runBlocking { repository.drafts(account).map { it.content }.toSet() })
            if (oldHomeDraft) {
                val menu = compose.onNodeWithTag("note_more_${oldDraft.id}")
                compose.waitUntil(10_000) { menu.isDisplayed() }
                menu.performClick()
                compose.onNodeWithTag("edit_note_${oldDraft.id}").performClick()
                val restored = compose.onNodeWithTag("note_editor_${oldDraft.id}")
                compose.waitUntil(10_000) { restored.isDisplayed() }
                restored.assertTextContains(oldDraft.content)
                assertEquals(newContent, runBlocking { repository.restore(account).draft.content })
                assertTrue(runBlocking { repository.queuedWrites(account).isEmpty() })
            }
        } finally {
            network.complete(Unit)
            release.complete(Unit)
            compose.runOnUiThread { session.close(); job.cancel() }
            database.close()
            folder.deleteRecursively()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun writingQuoteBarsJoinEmptyAndWrappedLinesAndAlignWithGlyphs() {
        createHost()
        val resolver = host.get().contentResolver
        val animationScale = Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        val folder = Files.createTempDirectory("moerise-quote-editor").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(database)
        val secrets = MemorySecrets()
        val origin = "http://127.0.0.1:1"
        val account = "$origin\u0000instance\u0000users/owner"
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        runBlocking {
            secrets.write("selected-profile", CoreJson.encodeToString(ConnectionProfile(origin, account, "instance", "users/owner", "Owner", "UTC")))
            database.dao().putSyncState(SyncStateEntity(account, "cursor", "generation", true, 1))
        }
        val session = SessionController(secrets, true, scope, themeStore = MemoryUiThemeStore(UiTheme.LIGHT))
        try {
            Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
            val mobile = MobileController(session, { repository }, scope, initialForeground = true)
            compose.runOnUiThread { host.get().setContent { MoeriseApp(mobile) } }
            waitForMainCondition("the cached draft is ready for writing") { mobile.restoredEditors.value == account }
            compose.onNodeWithTag("compose_capsule").assertIsEnabled().performClick()
            val editor = compose.onNodeWithTag("quick_editor")
            compose.waitUntil(10_000) { editor.isDisplayed() }
            val text = "> 引用\n>\n> \n> " + "引用".repeat(16) + "\n\n> 引用\n正文\n> 引用"
            editor.performTextReplacement(text)
            editor.assertTextContains(text)
            val window = requireNotNull(ShadowDialog.getLatestDialog()?.window)
            val density = host.get().resources.displayMetrics.density
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            editor.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            assertTrue(layouts.single().lineCount > text.lines().size)
            withNodeBitmap(compose.onNodeWithTag("writing_scroll"), window.decorView) { bitmap ->
                val bar = LightMoerisePalette.QuoteBar.toArgb()
                val rows = (0 until bitmap.height).filter { y ->
                    (0 until (6 * density).toInt()).any { bitmap.getPixel(it, y) == bar }
                }
                val blocks = rows.fold(mutableListOf<IntRange>()) { groups, row ->
                    if (groups.lastOrNull()?.last == row - 1) groups[groups.lastIndex] = groups.last().first..row
                    else groups.add(row..row)
                    groups
                }
                assertEquals(3, blocks.size, blocks.toString())
                assertTrue(blocks.first().count() > 4 * 24 * density, blocks.toString())
                for (block in blocks) {
                    val middle = (block.first + block.last) / 2
                    assertEquals((2 * density).toInt(), (0 until (6 * density).toInt()).count {
                        bitmap.getPixel(it, middle) == bar
                    })
                    val glyphs = ((block.first - 5 * density).toInt().coerceAtLeast(0)..
                        (block.last + 5 * density).toInt().coerceAtMost(bitmap.height - 1)).filter { y ->
                        ((8 * density).toInt() until bitmap.width).any { x ->
                            android.graphics.Color.red(bitmap.getPixel(x, y)) < 160
                        }
                    }
                    assertTrue(glyphs.isNotEmpty())
                    assertTrue(kotlin.math.abs(block.first - glyphs.first()) <= 2 * density &&
                        kotlin.math.abs(block.last - glyphs.last()) <= 2 * density,
                        "bar $block, glyphs ${glyphs.first()}..${glyphs.last()}")
                }
            }

            val mixed = "> 引用\n> # 标题\n> - 列表\n> ---\n> ```md\n> 代码\n> ```\n> 结束"
            editor.performTextReplacement(mixed)
            editor.assertTextContains(mixed)
            withNodeBitmap(compose.onNodeWithTag("writing_scroll"), window.decorView) { bitmap ->
                val bar = LightMoerisePalette.QuoteBar.toArgb()
                val rows = (0 until bitmap.height).filter { y ->
                    (0 until (6 * density).toInt()).any { bitmap.getPixel(it, y) == bar }
                }
                assertTrue(rows.size > 6 * 24 * density, "bar rows $rows")
                assertEquals((rows.first()..rows.last()).toList(), rows)
            }
        } finally {
            compose.runOnUiThread { job.cancel(); session.close() }
            waitForMainCondition("quote fixture closes") { job.isCompleted }
            Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, animationScale)
            database.close(); folder.deleteRecursively()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun switchingThemeRecolorsRenderedTagsAndTheOpenComposer() {
        createHost()
        val resolver = host.get().contentResolver
        val animationScale = Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        val folder = Files.createTempDirectory("moerise-theme-editor").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(database)
        val secrets = MemorySecrets()
        val origin = "http://127.0.0.1:1"
        val account = "$origin\u0000instance\u0000users/owner"
        val content = "正文 **加粗 #tag**"
        val note = Note("instance", "memos/themed", content, "NORMAL", "hash", tags = listOf("tag"))
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        runBlocking {
            secrets.write("selected-profile", CoreJson.encodeToString(ConnectionProfile(origin, account, "instance", "users/owner", "Owner", "UTC")))
            database.dao().putSyncState(SyncStateEntity(account, "cursor", "generation", true, 1))
            repository.recordLocalNote(account, note)
        }
        val session = SessionController(secrets, true, scope, themeStore = MemoryUiThemeStore(UiTheme.LIGHT))
        try {
            Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
            val mobile = MobileController(session, { repository }, scope, initialForeground = true)
            compose.runOnUiThread { host.get().setContent { MoeriseApp(mobile) } }
            val rendered = compose.onNodeWithText("正文 加粗 #tag", useUnmergedTree = true)
            fun tagInk(): Color? = rendered.fetchSemanticsNode().config[SemanticsProperties.Text].single().let { text ->
                val index = text.text.indexOf("#tag")
                (text.getLinkAnnotations(index, text.length).single().item as LinkAnnotation.Clickable).styles?.style?.color
            }
            compose.waitUntil(10_000) { rendered.isDisplayed() }
            assertEquals(LightMoerisePalette.InkTag, tagInk())
            waitForMainCondition("the cached draft is ready for writing") { mobile.restoredEditors.value == account }
            compose.onNodeWithTag("compose_capsule").assertIsEnabled().performClick()
            val editor = compose.onNodeWithTag("quick_editor")
            compose.waitUntil(10_000) { editor.isDisplayed() }
            editor.performTextReplacement("草稿 #tag")
            val panel = compose.onNodeWithTag("quick_editor_sheet")
            val window = requireNotNull(ShadowDialog.getLatestDialog()?.window)
            val bars = WindowCompat.getInsetsController(window, window.decorView)
            fun sheetPaint() = withNodeBitmap(panel, window.decorView) { pixels ->
                val column = pixels.width / 2
                val surface = Color(pixels.getPixel(column, pixels.height - 2))
                val edge = (0..2).map { Color(pixels.getPixel(column, it)) }
                    .maxBy { kotlin.math.abs(it.luminance() - surface.luminance()) }
                listOf(surface, edge)
            }
            assertEquals(listOf(LightMoerisePalette.SheetSurface, LightMoerisePalette.CardBorder), sheetPaint())
            assertTrue(bars.isAppearanceLightStatusBars)
            compose.runOnIdle { session.theme(UiTheme.DARK) }
            val palette = DarkMoerisePalette
            assertEquals(palette.InkTag, tagInk())
            val (surface, line) = sheetPaint()
            assertEquals(palette.SheetSurface, surface)
            val expectedLine = palette.CardBorder.compositeOver(palette.SheetSurface)
            assertTrue(kotlin.math.abs(expectedLine.red - line.red) < .012f && kotlin.math.abs(expectedLine.green - line.green) < .012f,
                "$line != $expectedLine")
            assertFalse(bars.isAppearanceLightStatusBars)
            assertFalse(bars.isAppearanceLightNavigationBars)
            editor.assertTextContains("草稿 #tag")
        } finally {
            compose.runOnUiThread { job.cancel(); session.close() }
            waitForMainCondition("theme fixture closes") { job.isCompleted }
            Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, animationScale)
            database.close(); folder.deleteRecursively()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun composerTracksRepeatedNewlinesAndTopCardSurvivesConfirmationBeforeRoomRead() {
        createHost()
        val folder = Files.createTempDirectory("moerise-top-save-").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(database)
        val initial = (1..60).joinToString("\n") { "第 $it 行 **正文**" }
        val saved = Note("instance", "memos/new-top", "$initial\n\n\n", "NORMAL", "new",
            createTime = Instant.now().toString())
        val older = saved.copy(name = "memos/older", content = "Older note", sourceHash = "old",
            createTime = "2026-11-25T10:00:00Z")
        val posted = CompletableDeferred<Unit>()
        val confirmPost = CountDownLatch(1)
        val pauseProjection = CompletableDeferred<Unit>()
        val readingProjection = CompletableDeferred<Unit>()
        val resumeProjection = CompletableDeferred<Unit>()
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                    "/api/app/v1/session" -> MockResponse().setBody(
                        """{"instance_id":"instance","user":{"name":"users/owner"},"csrf_token":"csrf","timezone":"UTC","expires_at":"2099-01-01T00:00:00Z"}""")
                    "/api/app/v1/notes" -> if (request.method == "POST") {
                        posted.complete(Unit)
                        check(confirmPost.await(10, TimeUnit.SECONDS))
                        MockResponse().setResponseCode(201).setBody(CoreJson.encodeToString(saved))
                    } else MockResponse().setResponseCode(404)
                    "/api/app/v1/sync/notes" -> MockResponse().setBody(CoreJson.encodeToString(
                        SyncNotesResponse("delta", nextCursor = "next", syncGeneration = "generation")))
                    else -> MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        val origin = server.url("/").toString().removeSuffix("/")
        val account = "$origin\u0000instance\u0000users/owner"
        val secrets = MemorySecrets()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        runBlocking {
            secrets.write("selected-profile", CoreJson.encodeToString(
                ConnectionProfile(origin, account, "instance", "users/owner", "Owner", "UTC")))
            database.dao().putSyncState(SyncStateEntity(account, "cursor", "generation", true, 1))
            repository.recordLocalNote(account, older)
        }
        val session = SessionController(secrets, true, scope)
        try {
            val mobile = MobileController(session, { repository }, scope, initialForeground = false,
                readHomePage = { repo, key, filter, size ->
                    if (pauseProjection.isCompleted) {
                        readingProjection.complete(Unit)
                        resumeProjection.await()
                    }
                    repo.localNotesPage(key, filter, size, 0)
                })
            compose.runOnUiThread { host.get().setContent { MoeriseApp(mobile) } }
            val existing = compose.onNodeWithTag("note_card_${older.name}")
            compose.waitUntil(10_000) { existing.isDisplayed() && session.state.value.connected }
            val timeline = compose.onNodeWithTag("home_timeline")
            val start = existing.getUnclippedBoundsInRoot().top - timeline.getUnclippedBoundsInRoot().top
            compose.onNodeWithTag("compose_capsule").performClick()
            val editor = compose.onNodeWithTag("quick_editor")
            compose.waitUntil(10_000) { editor.isDisplayed() }
            editor.performClick().performTextReplacement(initial)
            editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange,
                androidx.compose.ui.text.TextRange(initial.length)))
            val scroll = compose.onNodeWithTag("writing_scroll", useUnmergedTree = true)
            fun position() = scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
            val viewport = scroll.getUnclippedBoundsInRoot().height
            assertTrue(viewport > 64.dp)
            var lastPosition = position()
            assertTrue(lastPosition > 0)
            repeat(3) {
                editor.performTextInput("\n")
                val offset = position()
                assertTrue(offset > lastPosition)
                lastPosition = offset
                val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                editor.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
                val layout = layouts.single()
                val cursorBottom = layout.getCursorRect(layout.layoutInput.text.length).bottom - offset
                assertTrue(cursorBottom <= viewport.value * host.get().resources.displayMetrics.density + 1)
                assertEquals(viewport, scroll.getUnclippedBoundsInRoot().height)
                compose.onNodeWithTag("quick_save").assertIsDisplayed()
            }
            pauseProjection.complete(Unit)
            compose.onNodeWithTag("quick_save").performClick()
            waitForMainCondition("new note enters the write queue") { mobile.newTimelineKey.value != null }
            val queuedId = requireNotNull(mobile.newTimelineKey.value).removePrefix("queued:")
            val queued = compose.onNodeWithTag("queued_note_$queuedId")
            fun topOf(card: SemanticsNodeInteraction) = card.getUnclippedBoundsInRoot().top - timeline.getUnclippedBoundsInRoot().top
            compose.waitUntil(10_000) { queued.isDisplayed() && topOf(queued) == start }
            val delivery = compose.runOnIdle { scope.async { mobile.sync.synchronizeOnce(SyncTrigger.MANUAL) } }
            waitForMainCondition("create request is waiting for its receipt") { posted.isCompleted }
            queued.assertIsDisplayed()
            confirmPost.countDown()
            waitForMainCondition("create is confirmed while the timeline projection is suspended") {
                readingProjection.isCompleted && delivery.isCompleted
            }
            val card = compose.onNodeWithTag("note_card_${saved.name}")
            queued.assertDoesNotExist()
            card.assertIsDisplayed()
            assertEquals(start, topOf(card))
            assertEquals("queued:$queuedId", mobile.timeline.state.value.displayKeys[saved.name])
            resumeProjection.complete(Unit)
            assertTrue(runBlocking { delivery.await() })
            card.assertIsDisplayed()
            assertEquals(start, topOf(card))
        } finally {
            confirmPost.countDown()
            resumeProjection.complete(Unit)
            compose.runOnUiThread { job.cancel(); session.close() }
            compose.waitForIdle()
            server.shutdown()
            database.close()
            folder.deleteRecursively()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun floatingComposerPreservesTheTimelineAndFirstScreenPrewarmsFilters() {
        createHost()
        val folder = Files.createTempDirectory("moerise-composer-focus").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repository = NoteRepository(database)
        val secrets = MemorySecrets()
        val origin = "http://127.0.0.1:1"
        val account = "$origin\u0000instance\u0000users/owner"
        val note = Note("instance", "memos/test", "Original", "NORMAL", "hash", createTime = "2026-11-26T10:00:00Z", tags = listOf("writing"))
        val now = AtomicReference(Instant.parse("2026-11-26T23:59:30Z"))
        val clock = AdjustableClock(now)
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        runBlocking {
            secrets.write("selected-profile", CoreJson.encodeToString(ConnectionProfile(origin, account, "instance", "users/owner", "Owner", "UTC")))
            database.dao().putSyncState(SyncStateEntity(account, "cursor", "generation", true, 1))
            repository.recordLocalNote(account, note)
            for (index in 1..12) {
                val older = note.copy(createTime = "2026-11-25T10:00:00Z", tags = emptyList())
                repository.recordLocalNote(account, older.copy(name = "memos/home-$index", content = "Home note $index",
                    tags = if (index == 1) listOf("writer", "prewriting") else emptyList()))
                repository.recordLocalNote(account, older.copy(name = "memos/archive-$index", content = "Archive note $index",
                    state = "ARCHIVED", tags = listOf("archive-only")))
            }
        }
        val session = SessionController(secrets, true, scope)
        try {
            val mobile = MobileController(session, { repository }, scope, initialForeground = true)
            compose.runOnUiThread {
                host.get().setContent { CompositionLocalProvider(LocalServiceClock provides clock) { MoeriseApp(mobile) } }
            }
            fun waitForTag(tag: String) {
                compose.waitUntil(10_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }
            }
            val composer = compose.onNodeWithTag("quick_editor")
            val inline = compose.onNodeWithTag("note_editor_${note.name}")
            fun edit() {
                compose.runOnIdle { mobile.editNote(note) }
                waitForTag("note_editor_${note.name}")
                inline.performClick().assertIsFocused()
            }
            fun openComposer() {
                waitForTag("compose_capsule")
                compose.onNodeWithTag("compose_capsule").performClick()
                waitForTag("quick_editor")
            }
            fun closed() = waitForMainCondition("the writing sheet closes") {
                !mobile.composerOpen.value && mobile.noteEditors.value.isEmpty()
            }
            waitForTag("compose_capsule")
            compose.onAllNodes(hasAnyAncestor(hasTestTag("compose_capsule")) and
                SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Image), useUnmergedTree = true).assertCountEquals(0)
            val capsule = compose.onNodeWithTag("compose_capsule")
            val capsuleBottom = capsule.getUnclippedBoundsInRoot().bottom
            fun ime(bottom: Int) = compose.runOnUiThread {
                host.get().window.decorView.dispatchApplyWindowInsets(WindowInsets.Builder()
                    .setSystemWindowInsets(android.graphics.Insets.of(0, 0, 0, bottom)).build())
            }
            compose.onNodeWithTag("open_search").performClick()
            compose.onNodeWithTag("search_query").assertIsFocused()
            ime(180)
            compose.onNodeWithTag("ime_visible").assertExists()
            val raisedCapsule = capsule.getUnclippedBoundsInRoot().bottom
            assertTrue(raisedCapsule < capsuleBottom)
            assertEquals(51.dp, capsule.getUnclippedBoundsInRoot().height)
            ime(0)
            compose.onNodeWithTag("search_close").performClick()
            val datedCard = compose.onNodeWithTag("note_card_${note.name}")
            val date = compose.onNode(hasTestTag("note_card_date") and hasAnyAncestor(hasTestTag("note_card_${note.name}")))
            compose.waitUntil(10_000) { date.isDisplayed() }
            date.assertTextEquals("10:00")
            val initialOffset = datedCard.getUnclippedBoundsInRoot().top
            openComposer()
            composer.assertIsFocused().performTextReplacement("跨日草稿")
            val panel = compose.onNodeWithTag("quick_editor_sheet")
            val sheet = panel.getUnclippedBoundsInRoot()
            assertEquals(0.dp, sheet.left)
            assertEquals(360.dp, sheet.width)
            val dialogWindow = requireNotNull(ShadowDialog.getLatestDialog()?.window).decorView
            withNodeBitmap(panel, dialogWindow) { pixels ->
                assertEquals(LightMoerisePalette.SheetSurface, Color(pixels.getPixel(1, pixels.height - 2)))
                assertEquals(LightMoerisePalette.SheetSurface, Color(pixels.getPixel(pixels.width - 2, pixels.height - 2)))
            }
            compose.onNodeWithTag("quick_cancel").assertIsDisplayed()
            assertButtonPalette(compose.onNodeWithTag("quick_save"), LightMoerisePalette.Accent, LightMoerisePalette.OnAccent, dialogWindow)
            assertTrue(compose.onNodeWithTag("quick_save").getUnclippedBoundsInRoot().left -
                compose.onNodeWithTag("quick_cancel").getUnclippedBoundsInRoot().right >= 8.dp)
            now.set(Instant.parse("2026-11-27T00:00:00Z"))
            compose.mainClock.advanceTimeBy(30_100)
            date.assertTextEquals("Nov 26")
            composer.assertIsFocused().assertTextContains("跨日草稿")
            assertEquals(initialOffset, datedCard.getUnclippedBoundsInRoot().top)
            compose.onNodeWithTag("quick_cancel").performClick()
            closed()
            waitForMainCondition("first-screen tag and calendar data are available") {
                mobile.filterReads.cached("NORMAL", serviceMonth("UTC")) != null
            }
            fun checkQuickComposerPosition(page: String, firstKey: String) {
                val timeline = compose.onNodeWithTag("${page}_timeline")
                timeline.performScrollToKey(firstKey)
                val anchor = compose.onNodeWithTag("note_card_$firstKey")
                val offset = anchor.getUnclippedBoundsInRoot().top - timeline.getUnclippedBoundsInRoot().top
                assertTrue(anchor.isDisplayed())
                compose.onNodeWithTag(if (page == "home") "compose_capsule" else "quick_compose").assertIsDisplayed().performClick()
                waitForTag("quick_cancel")
                compose.onNodeWithTag("quick_cancel").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("quick_editor").fetchSemanticsNodes().isEmpty() }
                assertTrue(anchor.isDisplayed())
                assertEquals(offset, anchor.getUnclippedBoundsInRoot().top - timeline.getUnclippedBoundsInRoot().top)
            }
            compose.onNodeWithTag("quick_compose").assertDoesNotExist()
            waitForMainCondition("home timeline includes the scroll anchor") {
                mobile.timeline.state.value.notes.any { it.name == "memos/home-10" }
            }
            checkQuickComposerPosition("home", "memos/home-10")
            compose.onNodeWithTag("open_menu").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            compose.onNodeWithTag("nav_archive").performScrollTo().assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            waitForTag("archive_timeline")
            waitForMainCondition("archive timeline includes the scroll anchor") {
                mobile.archive.state.value.notes.any { it.name == "memos/archive-10" }
            }
            checkQuickComposerPosition("archive", "memos/archive-10")
            fun openDrawer() = compose.onNodeWithTag("open_menu").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            val calendarDate = compose.onNodeWithContentDescription("2026-11-26, 1 notes")
            val archiveTag = compose.onNode(hasText("archive-only") and hasAnyAncestor(hasTestTag("sidebar_scroll")))
            for (destination in listOf("settings", "review")) {
                openDrawer()
                if (destination == "review") {
                    compose.onNodeWithTag("nav_archive").performScrollTo().performClick()
                    waitForTag("archive_timeline")
                    openDrawer()
                }
                waitForMainCondition("archive tags and normal calendar are ready") {
                    mobile.sidebar.state.value.let {
                        it.tags.any { tag -> tag.tag == "archive-only" } && it.calendar?.days?.contains(DayCount("2026-11-26", 1)) == true
                    }
                }
                calendarDate.assertExists()
                archiveTag.performScrollTo().performClick()
                assertEquals(setOf("archive-only"), mobile.search.state.value.query.tags)
                openDrawer()
                val link = compose.onNodeWithTag("nav_$destination")
                if (destination == "review") link.performScrollTo()
                link.performClick()
                if (destination == "settings") {
                    waitForTag("settings_reload")
                    assertFalse(session.state.value.connected)
                    compose.onNodeWithTag("settings_tab_3").performScrollTo().performClick()
                    compose.onNodeWithTag("account_logout").performScrollTo().assertIsEnabled().performClick()
                    waitForTag("logout_confirm")
                    compose.onNodeWithText("Cancel").performClick()
                }
                openDrawer()
                waitForMainCondition("normal tags are ready in $destination") {
                    mobile.sidebar.state.value.tags.any { it.tag == "writing" }
                }
                compose.onNode(hasText("writing") and hasAnyAncestor(hasTestTag("sidebar_scroll"))).assertExists()
                archiveTag.assertDoesNotExist()
                calendarDate.performScrollTo().performClick()
                assertEquals(SearchQuery(date = "2026-11-26"), mobile.search.state.value.query)
                openDrawer()
                calendarDate.performScrollTo().performClick()
                assertEquals(SearchQuery(), mobile.search.state.value.query)
            }
            waitForTag("home_timeline")
            openComposer()
            val queuedBody = (1..24).joinToString("\n\n") { "New note $it" }
            composer.performClick().assertIsFocused().performTextReplacement(queuedBody)
            composer.assertTextContains(queuedBody)
            val entrance = scope.async(start = CoroutineStart.UNDISPATCHED) { mobile.newTimelineKey.first { it != null } }
            val queued = try {
                compose.mainClock.autoAdvance = false
                compose.onNodeWithTag("quick_save").assertIsEnabled()
                    .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
                waitForMainCondition("the composer clears after the local commit") {
                    mobile.editor.state.value.let { it.draft?.content == "" || it.error != null }
                }
                assertNull(mobile.editor.state.value.error)
                val saved = runBlocking { repository.queuedNotes(account).single() }
                assertEquals(queuedBody, saved.content)
                val queuedKey = "queued:${saved.id}"
                assertEquals(queuedKey, runBlocking { withTimeout(5_000) { entrance.await() } })
                closed()
                compose.mainClock.advanceTimeBy(48)
                val card = compose.onNodeWithTag("queued_note_${saved.id}")
                card.assertIsDisplayed()
                assertEquals(queuedKey, mobile.newTimelineKey.value)
                compose.runOnUiThread { mobile.search.change(SearchQuery(tags = setOf("writing"))) }
                compose.mainClock.advanceTimeBy(32)
                card.assertDoesNotExist()
                assertNull(mobile.newTimelineKey.value)
                compose.runOnUiThread { mobile.search.change(SearchQuery()) }
                compose.mainClock.advanceTimeBy(32)
                card.assertExists()
                assertNull(mobile.newTimelineKey.value)
                saved
            } finally {
                compose.mainClock.autoAdvance = true
            }
            openDrawer()
            compose.onNodeWithTag("nav_archive").performScrollTo().performClick()
            waitForTag("archive_timeline")
            openDrawer()
            compose.onNodeWithTag("nav_home").performScrollTo().performClick()
            waitForTag("home_timeline")
            assertNull(mobile.newTimelineKey.value)
            val queuedKey = "queued:${queued.id}"
            val timeline = compose.onNodeWithTag("home_timeline")
            timeline.performScrollToKey(queuedKey)
            compose.onNodeWithText("Expand").performClick()
            val confirmed = note.copy(name = "memos/confirmed", content = queuedBody, tags = emptyList(), sourceHash = "confirmed")
            runBlocking { repository.finishQueued(repository.queuedWrites(account).single { it.draftId == queued.id }, confirmed) }
            compose.runOnIdle {
                mobile.timeline.acceptChangedNote(account, queuedKey, confirmed, null, queuedKey)
            }
            waitForTag("note_card_${confirmed.name}")
            val confirmedCard = "note_card_${confirmed.name}"
            fun toggle(label: String, card: String) = compose.onNode(hasText(label) and hasAnyAncestor(hasTestTag(card)))
            toggle("Collapse", confirmedCard).performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            compose.waitUntil(10_000) { toggle("Expand", confirmedCard).isDisplayed() }
            assertTrue(compose.onNodeWithTag(confirmedCard).isDisplayed())
            val edited = runBlocking {
                val stored = repository.restore(account, confirmed).draft
                repository.submit(stored.copy(content = "$queuedBody\n\nEdited offline", revision = stored.revision + 1)).frozen
            }
            waitForTag("queued_note_${edited.id}")
            timeline.performScrollToKey(queuedKey)
            compose.waitUntil(10_000) { toggle("Expand", "queued_note_${edited.id}").isDisplayed() }
            runBlocking { repository.finishQueued(repository.queuedWrites(account).single { it.draftId == edited.id },
                confirmed.copy(content = edited.content, sourceHash = "edited")) }
            waitForTag("note_card_${confirmed.name}")
            toggle("Expand", confirmedCard).assertExists()

            edit()
            inline.performTextReplacement("Local edit")
            compose.onNodeWithTag("cancel_note_${note.name}").performClick()
            closed()
            openComposer()
            composer.assertIsFocused().performTextReplacement("Floating draft")
            compose.onNodeWithTag("quick_cancel").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("quick_editor").fetchSemanticsNodes().isEmpty() }
            assertEquals("Floating draft", runBlocking { repository.restore(account).draft.content })

            openComposer()
            composer.assertIsDisplayed().performClick().assertIsFocused().performTextReplacement("#WRITING left #wri right")
            composer.performSemanticsAction(SemanticsActions.SetSelection) { select ->
                val cursor = "#WRITING left #wri".length
                assertTrue(select(cursor, cursor, false))
            }
            compose.onNodeWithTag("writing_tags").assertDoesNotExist()
            composer.performTextInput("t")
            waitForTag("writing_tags")
            fun suggestion(tag: String) = compose.onNode(hasText("#$tag") and hasAnyAncestor(hasTestTag("writing_tags")))
            suggestion("writing").assertDoesNotExist()
            val prefixChip = suggestion("writer").getUnclippedBoundsInRoot()
            val substringChip = suggestion("prewriting").getUnclippedBoundsInRoot()
            val tags = compose.onNodeWithTag("writing_tags").getUnclippedBoundsInRoot()
            assertTrue(prefixChip.left < substringChip.left)
            assertTrue(prefixChip.height >= 32.dp)
            assertTrue(compose.onNodeWithTag("quick_save").getUnclippedBoundsInRoot().top - tags.bottom >= 8.dp)

            fun inputConnection(view: View): InputConnection? {
                if (view.onCheckIsTextEditor()) return view.onCreateInputConnection(EditorInfo())
                if (view is ViewGroup) return (0 until view.childCount).firstNotNullOfOrNull { inputConnection(view.getChildAt(it)) }
                return null
            }
            val input = compose.runOnUiThread {
                val window = requireNotNull(ShadowDialog.getLatestDialog()?.window)
                requireNotNull(inputConnection(window.decorView))
            }
            compose.runOnUiThread { assertTrue(input.setComposingText("pin yin", 1)) }
            composer.assertTextContains("#WRITING left #writpin yin right", substring = true)
            suggestion("writer").assertIsDisplayed()
            suggestion("prewriting").assertIsDisplayed()
            suggestion("writing").assertDoesNotExist()
            compose.runOnUiThread { assertTrue(input.finishComposingText()) }
            compose.onNodeWithTag("writing_tags").assertDoesNotExist()

            composer.assertIsDisplayed().performClick().assertIsFocused().performTextReplacement("left #w right")
            composer.performSemanticsAction(SemanticsActions.SetSelection) { select ->
                assertTrue(select("left #w".length, "left #w".length, false))
            }
            composer.performTextInput("r")
            waitForTag("writing_tags")
            compose.onNode(hasText("#writing") and hasAnyAncestor(hasTestTag("writing_tags"))).performClick()
            composer.assertTextContains("left #writing right")

            composer.performTextReplacement("左 右")
            composer.performSemanticsAction(SemanticsActions.SetSelection) { select ->
                assertTrue(select(2, 2, false))
            }
            compose.onNodeWithTag("insert_tag").performClick()
            composer.assertIsFocused().assertTextContains("左 # 右")
            waitForTag("writing_tags")
            compose.onNode(hasText("#writing") and hasAnyAncestor(hasTestTag("writing_tags"))).performClick()
            composer.assertIsFocused().assertTextContains("左 #writing 右")
            compose.onNodeWithTag("quick_cancel").performClick()
            closed()

            compose.onNodeWithTag("home_timeline").performScrollToKey(note.name)
            compose.onNodeWithText("#writing").performClick()
            waitForMainCondition("the writing tag filter returns the edited note") {
                mobile.search.state.value.notes.map { it.name } == listOf(note.name)
            }
            edit()
            inline.performTextReplacement("Edited")
            inline.assertTextContains("Edited")
            compose.onNodeWithTag("save_note_${note.name}").assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            closed()
            compose.onNodeWithTag("quick_editor").assertDoesNotExist()
            assertEquals(setOf("writing"), mobile.search.state.value.query.tags)
            waitForMainCondition("the edit drops out of the active filter before confirmation") { mobile.search.state.value.notes.isEmpty() }
            compose.onNodeWithText("Edited", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithText("Original", useUnmergedTree = true).assertDoesNotExist()
            val long = note.copy(name = "memos/long", content = "Long text\n".repeat(32))
            compose.runOnIdle { mobile.editNote(long) }
            val longEditor = "note_editor_${long.name}"
            waitForTag(longEditor)
            compose.onNodeWithTag(longEditor).assertIsNotFocused()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, androidx.compose.ui.text.TextRange.Zero))
            compose.onNodeWithTag("cancel_note_${long.name}").performClick()
            closed()
            assertEquals(setOf("writing"), mobile.search.state.value.query.tags)
        } finally {
            compose.runOnUiThread { job.cancel(); session.close() }
            compose.waitForIdle()
            database.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun sidebarTagsKeepOrderAndScrollPositionAcrossDrawerReopen() {
        createHost()
        val tags = (0 until 60).map { index -> TagCount("tag-${index.toString().padStart(2, '0')}", 100 - index) }
        val filters = SearchState(tags = tags)
        val drawerVisible = mutableStateOf(true)
        val selected = mutableStateOf(emptySet<String>())
        compose.runOnUiThread {
            host.get().setContent {
                MoeriseTheme {
                    val hoistedScroll = remember { ScrollState(0) }
                    if (drawerVisible.value) {
                        WebSidebar(
                            page = "home",
                            strings = strings,
                            userName = "owner",
                            filters = filters,
                            month = "2027-01",
                            onClose = { drawerVisible.value = false },
                            onNavigate = {},
                            onMonth = {},
                            onDate = {},
                            onTag = { tag ->
                                selected.value = if (tag in selected.value) selected.value - tag else selected.value + tag
                                drawerVisible.value = false
                            },
                            selectedTags = selected.value,
                            scroll = hoistedScroll,
                        )
                    }
                }
            }
        }
        val target = compose.onNodeWithText("tag-50")
        target.performScrollTo()
        val topBefore = target.getUnclippedBoundsInRoot().top
        target.performClick()
        compose.waitForIdle()
        assertEquals(setOf("tag-50"), selected.value)
        assertFalse(drawerVisible.value)
        compose.runOnIdle { drawerVisible.value = true }
        compose.waitForIdle()
        val topAfter = compose.onNodeWithText("tag-50").assertIsDisplayed().getUnclippedBoundsInRoot().top
        assertEquals(topBefore, topAfter)
        compose.onNodeWithText("tag-49").assertIsDisplayed().performClick()
        assertEquals(setOf("tag-50", "tag-49"), selected.value)
    }

    private class AdjustableClock(private val now: AtomicReference<Instant>, private val zone: ZoneId = ZoneOffset.UTC) : Clock() {
        override fun instant(): Instant = now.get()
        override fun getZone(): ZoneId = zone
        override fun withZone(zone: ZoneId): Clock = AdjustableClock(now, zone)
    }
}
