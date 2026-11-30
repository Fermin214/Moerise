package io.github.fermin214.moerise.data

import android.content.Context
import android.content.SharedPreferences
import io.github.fermin214.moerise.domain.SessionIdentity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class ConnectionProfile(
    val origin: String,
    val accountKey: String,
    val instanceId: String,
    val userName: String,
    val displayName: String,
    val timezone: String,
    val stargazingEnabled: Boolean = true,
)

private const val selectedProfile = "selected-profile"

class AndroidConnectionProfileStore internal constructor(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences("session-profile", Context.MODE_PRIVATE))

    private data class Selection(val value: String?, val migrated: Boolean)
    private var committed: Selection? = null

    private fun selection() = committed ?: Selection(preferences.getString(selectedProfile, null),
        preferences.getBoolean("migrated", false)).also { committed = it }

    internal fun migrated() = selection().migrated
    internal fun read() = selection().value
    internal suspend fun write(value: String?, migrated: Boolean = true) = withContext(NonCancellable + Dispatchers.IO) {
        selection()
        check(preferences.edit().putString(selectedProfile, value).putBoolean("migrated", migrated).commit()) {
            "LOCAL_PREFERENCES_FAILED"
        }
        committed = Selection(value, migrated)
    }
}

class ConnectionRepository(private val secrets: SecretStore, private val profiles: AndroidConnectionProfileStore? = null) {
    private val lock = Mutex()

    private suspend fun readSelection(): ConnectionProfile? {
        val store = profiles ?: return secrets.read(selectedProfile)?.let { CoreJson.decodeFromString(it) }
        if (secrets.contains(selectedProfile)) {
            val legacy = secrets.read(selectedProfile)
            val profile = legacy?.let { CoreJson.decodeFromString<ConnectionProfile>(it) }
            store.write(legacy)
            secrets.write(selectedProfile, null)
            return profile
        }
        val saved = store.read()
        if (!store.migrated()) store.write(saved)
        return saved?.let { CoreJson.decodeFromString(it) }
    }

    internal suspend fun hasRestoreCredential(profile: ConnectionProfile) =
        profiles == null || secrets.contains(sessionCookieKey(profile.origin))

    private suspend fun writeSelection(profile: ConnectionProfile?) {
        val value = profile?.let { CoreJson.encodeToString(it) }
        if (profiles == null) secrets.write(selectedProfile, value)
        else {
            if (secrets.contains(selectedProfile)) secrets.write(selectedProfile, null)
            profiles.write(value)
        }
    }

    suspend fun selected(): ConnectionProfile? = lock.withLock { readSelection() }

    suspend fun select(
        origin: String,
        identity: SessionIdentity,
        accept: (ConnectionProfile) -> ConnectionProfile = { it },
    ): ConnectionProfile = lock.withLock {
        val profile = accept(ConnectionProfile(origin, identity.accountKey(origin), identity.instanceId,
            identity.user.name, identity.user.displayName, identity.timezone, identity.stargazingEnabled))
        writeSelection(profile)
        profile
    }
    suspend fun clear() = lock.withLock { writeSelection(null) }
    suspend fun updateSettings(accountKey: String, profile: () -> ConnectionProfile?): ConnectionProfile? = lock.withLock {
        val selected = readSelection()
            ?.takeIf { it.accountKey == accountKey } ?: return@withLock null
        val value = profile()?.takeIf { it.accountKey == accountKey } ?: return@withLock null
        selected.copy(timezone = value.timezone, stargazingEnabled = value.stargazingEnabled)
            .also { writeSelection(it) }
    }
    suspend fun recordLogoutFailure(code: String) { secrets.write("logout-error", "${epochMillis()}:$code") }
}
