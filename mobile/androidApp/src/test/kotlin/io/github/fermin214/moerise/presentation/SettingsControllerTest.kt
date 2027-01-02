package io.github.fermin214.moerise.presentation

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import io.github.fermin214.moerise.data.CoreClient
import io.github.fermin214.moerise.data.CoreJson
import io.github.fermin214.moerise.data.MemorySecrets
import io.github.fermin214.moerise.data.NoteRepository
import io.github.fermin214.moerise.data.SessionCookies
import io.github.fermin214.moerise.data.testDatabase
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.*

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class SettingsControllerTest {
    private val identity = """{"instance_id":"one","user":{"name":"users/owner"},"timezone":"UTC","expires_at":"2027-01-01T00:00:00Z","csrf_token":"token"}"""
    private val key = "https://notes.example\u0000one\u0000users/owner"

    private fun settingsPayload(embeddingEnabled: Boolean = false, version: Int = 2): String = buildJsonObject {
        put("version", version)
        put("settings", buildJsonObject {
            put("timezone", "Asia/Shanghai")
            put("review", buildJsonObject {
                put("count", 5); put("min_age_hours", 12); put("recent_days", 14); put("include_archived", false)
            })
            put("notifications", buildJsonObject {
                put("enabled", true)
                put("times", buildJsonArray { add("09:00") })
            })
            put("stargazing", buildJsonObject {
                put("enabled", true)
            })
            put("embedding", buildJsonObject {
                put("enabled", embeddingEnabled); put("provider", "openai-compatible"); put("protocol", "openai-compatible")
                put("base_url", ""); put("model", ""); put("dimensions", 1536); put("send_dimensions", false)
                put("batch_size", 8); put("timeout_seconds", 30); put("max_concurrency", 2); put("max_retries", 1)
                put("query_instruction", "")
            })
            put("channel", buildJsonObject {
                put("kind", "none"); put("app_id", ""); put("user_open_id", ""); put("destination", "")
                put("qq_app_id", ""); put("feishu_mode", "websocket"); put("webhook_images", false); put("webhook_app_id", "")
            })
        })
        put("channel_status", buildJsonObject {})
        put("secrets", buildJsonObject {})
        put("channel_capabilities", buildJsonObject {})
    }.toString()

    @Test
    fun settingsFormProducesMinimalStargazingPatch() {
        val raw = CoreJson.parseToJsonElement(settingsPayload()).jsonObject
        val snapshot = SettingsForm.readSnapshot(raw)
        val values = SettingsForm.values(snapshot)
        assertEquals("true", values["stargazing.enabled"])
        val state = SettingsUiState(
            snapshot = snapshot,
            values = values + ("stargazing.enabled" to "false"),
            times = SettingsForm.times(snapshot),
        )
        val patch = SettingsForm.patch(snapshot, state)
        assertEquals(
            false,
            patch.getValue("settings").jsonObject.getValue("stargazing").jsonObject.getValue("enabled").jsonPrimitive.boolean,
        )
    }

    @Test
    fun disablingCredentialsBuildsOneLegalPatchWithoutAProbe() {
        val snapshot = SettingsForm.readSnapshot(CoreJson.parseToJsonElement(settingsPayload()).jsonObject)
        val settings = snapshot.getValue("settings").jsonObject
        val configured = JsonObject(snapshot + ("settings" to JsonObject(settings + mapOf(
            "channel" to JsonObject(settings.getValue("channel").jsonObject + ("kind" to JsonPrimitive("telegram"))),
            "notifications" to JsonObject(settings.getValue("notifications").jsonObject + ("enabled" to JsonPrimitive(true))),
        ))))
        val clearing = buildJsonObject {
            put("settings", buildJsonObject {})
            put("secrets", buildJsonObject { put("bot_token", buildJsonObject { put("action", "clear") }) })
        }
        val patch = SettingsForm.linkedPatch(configured, clearing, "telegram")
        assertEquals("""{"notifications":{"enabled":false}}""", patch.getValue("settings").toString())
        assertNull(SettingsForm.candidate(configured, patch, "telegram"))
        val embedding = SettingsForm.linkedPatch(configured, buildJsonObject {
            put("settings", buildJsonObject {})
            put("secrets", buildJsonObject { put("embedding_api_key", buildJsonObject { put("action", "clear") }) })
        }, "embedding")
        assertEquals("""{"embedding":{"enabled":false}}""", embedding.getValue("settings").toString())
        assertNull(SettingsForm.candidate(configured, embedding, "embedding"))
    }

    @Test
    fun clearingFeishuCallbackTokenRequiresExplicitAppSecretClear() {
        val snapshot = SettingsForm.readSnapshot(CoreJson.parseToJsonElement(settingsPayload()).jsonObject)
        val settings = snapshot.getValue("settings").jsonObject
        val configured = JsonObject(snapshot + mapOf(
            "settings" to JsonObject(settings + ("channel" to JsonObject(settings.getValue("channel").jsonObject + mapOf(
                "kind" to JsonPrimitive("feishu-app"), "feishu_mode" to JsonPrimitive("callback"),
            )))),
            "secrets" to CoreJson.parseToJsonElement("""{"app_secret":{"configured":true}}"""),
        ))
        val patch = CoreJson.parseToJsonElement("""{"settings":{},"secrets":{
            "verification_token":{"action":"clear"},"app_secret":{"action":"replace","value":"replacement-secret"}
        }}""").jsonObject
        val rejected = assertFailsWith<IllegalArgumentException> { SettingsForm.linkedPatch(configured, patch, "feishu-app") }
        assertEquals("FEISHU_CALLBACK_CLEAR_REQUIRES_APP_SECRET", rejected.message)
        assertEquals("replacement-secret", patch.getValue("secrets").jsonObject.getValue("app_secret")
            .jsonObject.getValue("value").jsonPrimitive.content)
        val clear = CoreJson.parseToJsonElement("""{"action":"clear"}""")
        val confirmed = JsonObject(patch + ("secrets" to JsonObject(patch.getValue("secrets").jsonObject + ("app_secret" to clear))))
        val linked = SettingsForm.linkedPatch(configured, confirmed, "feishu-app")
        assertEquals("""{"notifications":{"enabled":false}}""", linked.getValue("settings").toString())
        assertEquals(confirmed["secrets"], linked["secrets"])
        assertNull(SettingsForm.candidate(configured, linked, "feishu-app"))
    }

    @Test
    fun atomicDisableUsesTheCommittedVersionEvenAfterLeavingSettings() = runBlocking<Unit> {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val first = CompletableDeferred<JsonObject>()
        val resume = CompletableDeferred<Unit>()
        val disabled = CompletableDeferred<JsonObject>()
        var snapshot = settingsPayload().replace("\"kind\":\"none\"", "\"kind\":\"telegram\"")
        val core = CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/session") -> respond(identity)
                request.method == HttpMethod.Get -> respond(snapshot)
                request.method == HttpMethod.Patch -> {
                    val patch = CoreJson.parseToJsonElement((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject
                    val version = patch.getValue("version").jsonPrimitive.int
                    if (version == 2) {
                        first.complete(patch)
                        resume.await()
                        snapshot = snapshot.replace("\"version\":2", "\"version\":3")
                            .replace("\"stargazing\":{\"enabled\":true}", "\"stargazing\":{\"enabled\":false}")
                    } else {
                        snapshot = snapshot.replace("\"version\":3", "\"version\":4")
                            .replace("\"notifications\":{\"enabled\":true", "\"notifications\":{\"enabled\":false")
                        disabled.complete(patch)
                    }
                    respond(snapshot)
                }
                else -> error(request.url.encodedPath)
            }
        })
        try {
            val committed = CompletableDeferred<Unit>()
            val controller = SettingsController({ core }, { key }, scope, { _, after, _ ->
                if (SettingsForm.version(after) == 4L) committed.complete(Unit)
            })
            controller.load()
            withTimeout(5_000) { controller.state.first { it.ready } }
            controller.saveAtomic("stargazing.enabled", "false")
            withTimeout(5_000) { first.await() }
            controller.saveAtomic("notifications.enabled", "false")
            controller.leave()
            assertFalse(disabled.isCompleted)
            resume.complete(Unit)
            val patch = withTimeout(5_000) { disabled.await().also { committed.await() } }
            assertEquals("""{"version":3,"settings":{"notifications":{"enabled":false}},"secrets":{}}""", patch.toString())
            controller.load()
            val reopened = withTimeout(5_000) { controller.state.first { it.ready } }
            assertEquals("false", reopened.values["notifications.enabled"])
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
        }
    }

    @Test
    fun enablingDeliveryWithAChannelSendsBothChangesInOnePatch() = runBlocking<Unit> {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val submitted = CompletableDeferred<JsonObject>()
        val initial = settingsPayload().replace("\"notifications\":{\"enabled\":true", "\"notifications\":{\"enabled\":false")
            .replace("\"secrets\":{}", "\"secrets\":{\"bot_token\":{\"configured\":true}}")
        val saved = initial.replace("\"version\":2", "\"version\":3")
            .replace("\"kind\":\"none\"", "\"kind\":\"telegram\"")
            .replace("\"notifications\":{\"enabled\":false", "\"notifications\":{\"enabled\":true")
        val core = CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/session") -> respond(identity)
                request.method == HttpMethod.Patch -> {
                    submitted.complete(CoreJson.parseToJsonElement(
                        (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject)
                    respond(saved)
                }
                else -> respond(initial)
            }
        })
        try {
            val controller = SettingsController({ core }, { key }, scope)
            controller.load()
            withTimeout(5_000) { controller.state.first { it.ready } }
            controller.saveAtomic("channel.kind" to "telegram", "notifications.enabled" to "true")
            assertEquals(CoreJson.parseToJsonElement(
                """{"version":2,"settings":{"channel":{"kind":"telegram"},"notifications":{"enabled":true}},"secrets":{}}"""),
                withTimeout(5_000) { submitted.await() })
            val committed = withTimeout(5_000) {
                controller.state.first { it.values["notifications.enabled"] == "true" && it.atomicValues.isEmpty() }
            }
            assertEquals("telegram", committed.values["channel.kind"])
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close()
        }
    }

    @Test
    fun settingsReentryAndColdStartPresentAccountSnapshotDuringRefresh() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("moerise-settings-cache").toFile()
        val database = testDatabase(folder.resolve("data.sqlite3").absolutePath)
        val repo = NoteRepository(database)
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val reads = AtomicInteger()
        val writes = AtomicInteger()
        val refreshing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val link = "https://t.me/fixture_bot?start=private-binding"
        val payload = settingsPayload().replace("\"channel_status\":{}",
            """"channel_status":{"telegram":{"state":"configured","link":"$link"}}""")
        val core = CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/app/v1/session" -> respond(identity)
                "/api/app/v1/settings" -> {
                    if (request.method == HttpMethod.Patch) {
                        writes.incrementAndGet()
                        respond(payload.replace("\"version\":2", "\"version\":4"))
                    } else if (reads.incrementAndGet() == 1) {
                        respond(payload)
                    } else {
                        refreshing.complete(Unit); release.await()
                        respond(payload.replace("\"version\":2", "\"version\":3").replace("Asia/Shanghai", "America/Chicago"))
                    }
                }
                else -> error(request.url.encodedPath)
            }
        })
        var owner = key
        fun controller() = SettingsController({ core }, { owner }, scope, repository = { repo })
        try {
            val settings = controller()
            withContext(dispatcher) { settings.prefetch(); settings.load() }
            val cached = assertNotNull(repo.readCachedSnapshot(key, "settings"))
            assertFalse(cached.body.contains("private-binding"))
            assertFalse(cached.body.contains("\"link\""))
            withTimeout(5_000) { refreshing.await() }
            assertFalse(settings.state.value.loading)
            assertFalse(settings.state.value.ready)
            assertEquals(2L, SettingsForm.version(settings.state.value.snapshot!!))
            withContext(dispatcher) {
                settings.leave()
                settings.load()
                assertEquals("Asia/Shanghai", settings.state.value.values["timezone"])
                settings.clear()
            }
            repo.putCachedSnapshot(key, "settings", payload)
            val restarted = controller()
            withContext(dispatcher) { restarted.load() }
            withTimeout(5_000) { restarted.state.first { it.snapshot != null } }
            assertFalse(restarted.state.value.loading)
            assertFalse(restarted.state.value.ready)
            assertEquals("Asia/Shanghai", restarted.state.value.values["timezone"])
            assertFalse(restarted.state.value.snapshot.toString().contains("private-binding"))
            assertFalse(assertNotNull(repo.readCachedSnapshot(key, "settings")).body.contains("private-binding"))
            withContext(dispatcher) {
                restarted.saveAtomic("timezone", "UTC")
                restarted.change("timezone", "UTC")
                restarted.save()
                assertTrue(restarted.state.value.atomicValues.isEmpty())
                assertFalse(restarted.dirty())
            }
            release.complete(Unit)
            val refreshed = withTimeout(5_000) { restarted.state.first { it.ready } }
            assertEquals("America/Chicago", refreshed.values["timezone"])
            assertEquals(3L, SettingsForm.version(refreshed.snapshot!!))
            assertTrue(refreshed.snapshot.toString().contains(link))
            assertEquals(0, writes.get())
            withContext(dispatcher) {
                restarted.clearCachedSnapshot(key)
                assertNull(restarted.state.value.snapshot)
                owner = "https://notes.example\u0000two\u0000users/another"
                restarted.load()
                assertNull(restarted.state.value.snapshot)
            }
            assertNull(repo.readCachedSnapshot(key, "settings"))
        } finally {
            release.complete(Unit)
            scope.coroutineContext[Job]!!.cancelAndJoin()
            core.close(); dispatcher.close(); database.close(); folder.deleteRecursively()
        }
    }

    @Test
    fun threeTabPollingTargetsRelevantEndpoints() = runBlocking<Unit> {
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val modelsCalls = AtomicInteger()
        val historyCalls = AtomicInteger()
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("/session") -> respond(identity)
                request.url.encodedPath.endsWith("/settings") -> respond(settingsPayload())
                request.url.encodedPath.endsWith("/models") -> {
                    modelsCalls.incrementAndGet()
                    respond("""{"version":2,"embedding":{"enabled":false},"index_status":"disabled"}""")
                }
                request.url.encodedPath.endsWith("/admin/notifications") -> {
                    historyCalls.incrementAndGet()
                    respond("""{"notifications":[]}""")
                }
                else -> respond("""{}""", HttpStatusCode.NotFound)
            }
        }
        val core = CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), engine)
        try {
            val controller = SettingsController({ core }, { key }, scope)
            withContext(dispatcher) { controller.load() }
            withTimeout(10_000) { controller.state.first { it.ready } }
            assertNull(controller.state.value.models)
            assertEquals(0, modelsCalls.get())
            assertEquals(0, historyCalls.get())

            withContext(dispatcher) { controller.selectTab(2) }
            withTimeout(10_000) { controller.state.first { it.deliveries != null } }
            assertEquals(1, historyCalls.get())

            val modelsBeforeAccount = modelsCalls.get()
            val historyBeforeAccount = historyCalls.get()
            withContext(dispatcher) { controller.selectTab(3) }
            delay(50)
            assertEquals(modelsBeforeAccount, modelsCalls.get())
            assertEquals(historyBeforeAccount, historyCalls.get())

        } finally {
            scope.cancel()
            core.close()
            dispatcher.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun modelPollingFollowsBuildAndErrorsUntilTheSettingsVersionSettles() = runBlocking<Unit> {
        val scheduler = TestCoroutineScheduler()
        val testDispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        var embeddingEnabled = false
        var version = 2
        var modelReads = 0
        var indexStatus = "ready"
        var modelError = false
        val engine = MockEngine(MockEngineConfig().apply {
            dispatcher = testDispatcher
            addHandler { request ->
                when (request.url.encodedPath) {
                    "/api/app/v1/session" -> respond(identity)
                    "/api/app/v1/settings" -> {
                        if (request.method == HttpMethod.Patch) version++
                        respond(settingsPayload(embeddingEnabled, version))
                    }
                    "/api/app/v1/models/embedding/check" -> respond("""{"version":$version,"status":"ok"}""")
                    "/api/app/v1/map/rebuild" -> respond("""{"status":"queued"}""")
                    "/api/app/v1/models" -> {
                        modelReads++
                        if (modelError) respond("""{"error":{"code":"SOURCE_UNAVAILABLE"}}""", HttpStatusCode.ServiceUnavailable)
                        else respond("""{"version":$version,"embedding":{"enabled":true},"index_status":"$indexStatus"}""")
                    }
                    else -> respond("{}", HttpStatusCode.NotFound)
                }
            }
        })
        val core = CoreClient("https://notes.example", SessionCookies("https://notes.example", MemorySecrets()), engine)
        val controller = SettingsController({ core }, { key }, scope)
        fun tick(milliseconds: Long = 5000) {
            scheduler.advanceTimeBy(milliseconds)
            scheduler.runCurrent()
        }
        fun currentStatus() = controller.state.value.models?.get("index_status")?.jsonPrimitive?.content
        suspend fun awaitStatus(expected: String) {
            withTimeout(5_000) {
                do {
                    scheduler.runCurrent()
                    assertNull(controller.state.value.error)
                    if (currentStatus() != expected) delay(5)
                } while (currentStatus() != expected)
            }
        }
        try {
            controller.load()
            controller.selectTab(1)
            scheduler.runCurrent()
            assertTrue(controller.state.value.ready)
            tick(10_000)
            assertEquals(0, modelReads)

            embeddingEnabled = true
            controller.reload()
            scheduler.runCurrent()
            assertEquals("ready", currentStatus())
            controller.selectTab(3)
            controller.selectTab(1)
            tick(10_000)
            assertEquals(1, modelReads)

            controller.leave()
            assertNull(currentStatus())
            indexStatus = "unavailable"
            controller.load()
            controller.selectTab(1)
            scheduler.runCurrent()
            assertEquals("unavailable", currentStatus())
            assertEquals(2, modelReads)
            assertEquals(2L, SettingsForm.version(assertNotNull(controller.state.value.snapshot)))

            controller.change("embedding.model", "new-model")
            indexStatus = "waiting"
            controller.save("embedding")
            awaitStatus("waiting")
            assertEquals(3L, SettingsForm.version(assertNotNull(controller.state.value.snapshot)))

            indexStatus = "building"
            tick()
            assertEquals("building", currentStatus())

            // Background pauses polling without losing state; foreground resumes polling
            controller.foreground(false)
            val readsWhileBg = modelReads
            tick(15_000)
            assertEquals(readsWhileBg, modelReads)
            controller.foreground(true)
            scheduler.runCurrent()

            indexStatus = "unavailable"
            tick()
            assertEquals("unavailable", currentStatus())

            modelError = true
            tick()
            assertNull(controller.state.value.models)
            assertEquals("SOURCE_UNAVAILABLE", controller.state.value.checkErrors["models"])

            modelError = false
            indexStatus = "ready"
            tick()
            assertEquals("ready", currentStatus())
            assertNull(controller.state.value.checkErrors["models"])
            tick(10_000)
            val readsAfterReady = modelReads

            indexStatus = "disabled"
            controller.load()
            controller.selectTab(1)
            awaitStatus("disabled")
            controller.selectTab(3)
            controller.selectTab(1)
            tick(10_000)
            assertEquals(readsAfterReady + 1, modelReads)
        } finally {
            controller.clear()
            core.close()
            scope.cancel()
        }
    }
}
