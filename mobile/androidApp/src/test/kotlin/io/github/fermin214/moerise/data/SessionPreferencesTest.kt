package io.github.fermin214.moerise.data

import android.app.UiModeManager
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

import io.github.fermin214.moerise.presentation.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class SessionPreferencesTest {
    @BeforeTest
    @AfterTest
    fun resetSelectedProfile() {
        val context = RuntimeEnvironment.getApplication()
        assertTrue(context.getSharedPreferences("session-profile", Context.MODE_PRIVATE).edit().clear().commit())
    }

    @Test
    fun connectionProfileMigratesOnceAndClearsAcrossRecreation() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        val origin = "https://notes.example"
        val profile = ConnectionProfile(origin, "$origin\u0000instance\u0000users/owner", "instance",
            "users/owner", "笔记", "Asia/Shanghai", false)
        val original = CoreJson.encodeToString(profile)
        val legacy = MemorySecrets()
        val reads = mutableListOf<String>()
        val secrets = object : SecretStore by legacy {
            override suspend fun read(key: String): String? {
                reads += key
                return legacy.read(key)
            }
        }
        legacy.write("selected-profile", original)
        legacy.write("session:$origin", "encrypted cookie fixture")
        fun repository() = ConnectionRepository(secrets, AndroidConnectionProfileStore(context))
        assertEquals(profile, repository().selected())
        assertEquals(listOf("selected-profile"), reads)
        assertNull(legacy.read("selected-profile"))
        assertEquals(profile, repository().selected())
        assertEquals(profile.copy(timezone = "UTC"), repository().updateSettings(profile.accountKey) { profile.copy(timezone = "UTC") })
        assertEquals(profile.copy(timezone = "UTC"), repository().selected())
        legacy.write("selected-profile", original)
        repository().clear()
        assertNull(repository().selected())
        assertNull(legacy.read("selected-profile"))
        assertEquals(listOf("selected-profile"), reads)
        assertEquals("encrypted cookie fixture", legacy.read("session:$origin"))
    }

    @Test
    fun stagedProfileSurvivesInterruptionAfterDeletingTheLegacyProfile() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        val profile = ConnectionProfile("https://notes.example", "account", "instance", "users/owner", "Owner", "UTC")
        val store = AndroidConnectionProfileStore(context)
        store.write(CoreJson.encodeToString(profile), migrated = false)
        val secrets = object : SecretStore {
            override suspend fun contains(key: String) = false
            override suspend fun read(key: String): String? = error("Staged profile should be authoritative")
            override suspend fun write(key: String, value: String?) { assertNull(value) }
        }
        assertEquals(profile, ConnectionRepository(secrets, store).selected())
        assertTrue(store.migrated())
    }

    @Test
    fun profileRewrittenByOldClientWinsOnlyAfterItIsPersisted() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("session-profile", Context.MODE_PRIVATE)
        val disk = FailingProfilePreferences(preferences)
        val store = AndroidConnectionProfileStore(disk)
        val profile = ConnectionProfile("https://notes.example", "owner", "instance", "users/owner", "Owner", "UTC")
        val selectedByOldClient = profile.copy(accountKey = "other", userName = "users/other", displayName = "Other")
        val legacy = CoreJson.encodeToString(selectedByOldClient)
        val secrets = MemorySecrets().apply { write("selected-profile", legacy) }
        store.write(CoreJson.encodeToString(profile))
        val repository = ConnectionRepository(secrets, store)
        disk.fail = true
        assertFailsWith<IllegalStateException> { repository.selected() }
        assertEquals(CoreJson.encodeToString(profile), preferences.getString("selected-profile", null))
        assertEquals(legacy, secrets.read("selected-profile"))
        disk.fail = false
        assertEquals(selectedByOldClient, repository.selected())
        assertNull(secrets.read("selected-profile"))
        assertEquals(selectedByOldClient, ConnectionRepository(secrets, AndroidConnectionProfileStore(context)).selected())
    }

    @Test
    fun failedMigrationCommitCannotDeleteTheOnlyPersistedSelection() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("session-profile", Context.MODE_PRIVATE)
        val disk = FailingProfilePreferences(preferences)
        val profile = ConnectionProfile("https://notes.example", "account", "instance", "users/owner", "笔记", "UTC")
        val encoded = CoreJson.encodeToString(profile)
        val secrets = MemorySecrets().apply { write("selected-profile", encoded) }
        val store = AndroidConnectionProfileStore(disk)
        val repository = ConnectionRepository(secrets, store)
        disk.fail = true
        repeat(2) {
            assertFailsWith<IllegalStateException> { repository.selected() }
            assertEquals(encoded, secrets.read("selected-profile"))
            assertNull(store.read())
            assertNull(preferences.getString("selected-profile", null))
        }
        assertEquals(encoded, disk.getString("selected-profile", null))
        disk.fail = false
        assertEquals(profile, repository.selected())
        assertEquals(encoded, preferences.getString("selected-profile", null))
        assertNull(secrets.read("selected-profile"))
    }

    @Test
    fun protectedDownloadMarkerIsCheckedOnDiskWithoutDecryption() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        val key = "protected-download-cleanup:account"
        val id = java.security.MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val directory = context.noBackupFilesDir.resolve("credentials").apply { mkdirs() }
        val backup = directory.resolve("$id.bak")
        val secrets = AndroidSecretStore(context)
        assertFalse(secrets.contains(key))
        backup.writeText("unreadable encrypted marker")
        try {
            assertTrue(secrets.contains(key))
            assertTrue(backup.exists())
            secrets.write(key, null)
            assertFalse(secrets.contains(key))
        } finally { backup.delete() }
    }

    @Test
    @Config(sdk = [31], qualifiers = "notnight")
    fun applicationNightModeIsCalibratedFromSynchronousPreferences() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("ui-preferences", Context.MODE_PRIVATE)
        assertTrue(preferences.edit().putString("ui-theme", "DARK").commit())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val store = AndroidUiThemeStore(context)
        val manager = shadowOf(context.getSystemService(UiModeManager::class.java))
        val session = SessionController(MemorySecrets(), false, scope, themeStore = store,
            onThemeChange = { applyApplicationNightMode(context, it) })
        try {
            assertTrue(session.state.value.loading)
            assertEquals(UiTheme.DARK, session.theme.value)
            assertTrue(session.theme.value.isDark(context.resources.configuration.isDarkMode()))
            applyApplicationNightMode(context, session.theme.value)
            assertEquals(UiModeManager.MODE_NIGHT_YES, manager.applicationNightMode)
            session.theme(UiTheme.LIGHT)
            assertEquals(UiModeManager.MODE_NIGHT_NO, manager.applicationNightMode)
            session.theme(UiTheme.SYSTEM)
            assertEquals(UiModeManager.MODE_NIGHT_AUTO, manager.applicationNightMode)
            SessionController(MemorySecrets(), false, scope, themeStore = AndroidUiThemeStore(context)).use { restart ->
                assertEquals(UiTheme.SYSTEM, restart.theme.value)
            }
        } finally {
            session.close()
            scope.cancel()
            preferences.edit().clear().commit()
        }
    }

    @Test
    @Config(sdk = [31], qualifiers = "notnight")
    fun failedThemeSaveKeepsThePersistedApplicationNightMode() {
        val context = RuntimeEnvironment.getApplication()
        val uiModeManager = context.getSystemService(UiModeManager::class.java)
        val manager = shadowOf(uiModeManager)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val store = object : UiThemeStore {
            override fun read() = UiTheme.DARK
            override fun write(theme: UiTheme) { error("storage unavailable") }
        }
        try {
            uiModeManager.setNightMode(UiModeManager.MODE_NIGHT_NO)
            applyApplicationNightMode(context, store.read())
            val configuration = Configuration(context.resources.configuration).apply { uiMode = Configuration.UI_MODE_NIGHT_YES }
            SessionController(MemorySecrets(), false, scope, themeStore = store,
                onThemeChange = { applyApplicationNightMode(context, it) }).use { session ->
                session.theme(UiTheme.LIGHT)
                assertEquals(UiTheme.LIGHT, session.theme.value)
                assertEquals("LOCAL_PREFERENCES_FAILED", session.themeError.value)
                assertEquals(UiModeManager.MODE_NIGHT_YES, manager.applicationNightMode)
                session.theme(UiTheme.SYSTEM)
                assertEquals(UiTheme.SYSTEM, session.theme.value)
                assertTrue(configuration.isDarkMode())
                assertFalse(session.theme.value.resolveDark(context, configuration, useSystemSetting = session.themeError.value != null))
                assertEquals("LOCAL_PREFERENCES_FAILED", session.themeError.value)
                assertEquals(UiModeManager.MODE_NIGHT_YES, manager.applicationNightMode)
            }
            SessionController(MemorySecrets(), false, scope, themeStore = store).use {
                assertEquals(UiTheme.DARK, it.theme.value)
            }
        } finally { scope.cancel() }
    }

    @Test
    @Config(qualifiers = "notnight")
    fun legacyWindowUsesSavedPaletteBeforeCompositionAndKeepsThemeOnWriteFailure() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val host = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val store = object : UiThemeStore {
            override fun read() = UiTheme.DARK
            override fun write(theme: UiTheme) { error("storage unavailable") }
        }
        try {
            SessionController(MemorySecrets(), false, scope, themeStore = store).use { session ->
                val activity = host.get()
                val window = activity.window
                window.applyMoeriseTheme(session.theme.value.isDark(activity.resources.configuration.isDarkMode()))
                assertEquals(DarkMoerisePalette.Paper.toArgb(), (window.decorView.background as ColorDrawable).color)
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                assertFalse(controller.isAppearanceLightStatusBars)
                assertFalse(controller.isAppearanceLightNavigationBars)
                session.theme(UiTheme.LIGHT)
                assertEquals(UiTheme.LIGHT, session.theme.value)
                assertEquals("LOCAL_PREFERENCES_FAILED", session.themeError.value)
                window.applyMoeriseTheme(session.theme.value.isDark(true))
                assertEquals(LightMoerisePalette.Paper.toArgb(), (window.decorView.background as ColorDrawable).color)
                assertTrue(controller.isAppearanceLightStatusBars)
                assertTrue(controller.isAppearanceLightNavigationBars)
            }
        } finally {
            scope.cancel()
            host.pause().stop().destroy()
        }
    }

    @Test
    fun lateInitialPreferenceCannotReplaceSelectionAndIoFailureDoesNotEscapeScope() = runBlocking<Unit> {
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val uncaught = mutableListOf<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, error -> uncaught += error })
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val failWrite = AtomicBoolean(true)
        var saved: String? = null
        val secrets = object : SecretStore {
            override suspend fun read(key: String): String? {
                if (key != "ui-language") return null
                arrived.complete(Unit); release.await()
                return "CHINESE"
            }
            override suspend fun write(key: String, value: String?) = error("Legacy preferences are read only")
        }
        val store = object : io.github.fermin214.moerise.presentation.UiLanguageStore {
            override fun read() = null
            override fun write(language: UiLanguage) {
                if (failWrite.get()) throw java.io.IOException("storage unavailable")
                saved = language.name
            }
        }
        val session = SessionController(secrets, false, scope, languageStore = store)
        try {
            withTimeout(10_000) { arrived.await() }
            withContext(dispatcher) { session.language(UiLanguage.ENGLISH) }
            withTimeout(10_000) { session.preferencesError.first { it != null } }
            release.complete(Unit)
            withContext(dispatcher) { yield() }
            assertEquals(UiLanguage.ENGLISH, session.language.value)
            assertEquals("LOCAL_PREFERENCES_FAILED", session.preferencesError.value)
            assertTrue(uncaught.isEmpty())
            failWrite.set(false)
            withContext(dispatcher) { session.language(UiLanguage.SYSTEM); session.language(UiLanguage.CHINESE) }
            withTimeout(10_000) { session.preferencesError.first { it == null } }
            assertEquals("CHINESE", saved)
            assertEquals(UiLanguage.CHINESE, session.language.value)
            assertTrue(uncaught.isEmpty())
        } finally { release.complete(Unit); session.close(); scope.coroutineContext[Job]!!.cancelAndJoin(); dispatcher.close() }
    }
}

internal class FailingProfilePreferences(private val persisted: SharedPreferences) : SharedPreferences by persisted {
    var fail = false
    private var value = persisted.getString("selected-profile", null)
    private var migrated = persisted.getBoolean("migrated", false)
    override fun getString(key: String, defValue: String?) = if (key == "selected-profile") value else persisted.getString(key, defValue)
    override fun getBoolean(key: String, defValue: Boolean) = if (key == "migrated") migrated else persisted.getBoolean(key, defValue)

    override fun edit(): SharedPreferences.Editor {
        val editor = persisted.edit()
        var nextValue = value
        var nextMigrated = migrated
        return object : SharedPreferences.Editor by editor {
            override fun putString(key: String, value: String?) = apply {
                check(key == "selected-profile")
                nextValue = value
            }
            override fun putBoolean(key: String, value: Boolean) = apply {
                check(key == "migrated")
                nextMigrated = value
            }
            override fun commit(): Boolean {
                value = nextValue
                migrated = nextMigrated
                return !fail && editor.putString("selected-profile", value).putBoolean("migrated", migrated).commit()
            }
        }
    }
}
