package io.github.fermin214.moerise.data

import android.content.Context
import io.github.fermin214.moerise.domain.SessionIdentity
import kotlinx.coroutines.Dispatchers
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

class AndroidConnectionProfileStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("session-profile", Context.MODE_PRIVATE)

    internal fun migrated() = preferences.getBoolean("migrated", false)
    internal fun read() = preferences.getString(selectedProfile, null)
    internal suspend fun write(value: String?, migrated: Boolean = true) = withContext(Dispatchers.IO) {
        check(preferences.edit().putString(selectedProfile, value).putBoolean("migrated", migrated).commit()) {
            "LOCAL_PREFERENCES_FAILED"
        }
    }
}

class ConnectionRepository(private val secrets: SecretStore, private val profiles: AndroidConnectionProfileStore? = null) {
    private val lock = Mutex()

    private suspend fun readSelection(): ConnectionProfile? {
        val store = profiles ?: return secrets.read(selectedProfile)?.let { CoreJson.decodeFromString(it) }
        val saved = store.read()
        if (store.migrated()) return saved?.let { CoreJson.decodeFromString(it) }
        val encoded = saved ?: secrets.read(selectedProfile)
        val profile = encoded?.let { CoreJson.decodeFromString<ConnectionProfile>(it) }
        if (encoded != null) {
            if (saved == null) store.write(encoded, migrated = false)
            secrets.write(selectedProfile, null)
        }
        store.write(encoded)
        return profile
    }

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
