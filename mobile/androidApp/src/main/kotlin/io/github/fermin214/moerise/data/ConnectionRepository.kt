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
    val lanFingerprint: String? = null,
) {
    internal val accountNamespace get() = accountKey.substringBefore('\u0000')
}

private const val selectedProfile = "selected-profile"

private fun lanTrustKey(fingerprint: String, origin: String) = "lan-authority:$fingerprint:$origin"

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

    internal suspend fun lanTrust(profile: ConnectionProfile): LanTrust? = profile.lanFingerprint?.let { fingerprint ->
        val saved = secrets.read(lanTrustKey(fingerprint, profile.origin))?.let { CoreJson.decodeFromString<LanTrust>(it) }
        require(saved != null && saved.fingerprint == fingerprint && profile.origin in saved.candidateOrigins) { "LAN_REPAIR_REQUIRED" }
        saved
    }

    private fun partitionKey(instance: String, user: String) = "lan-partitions:$instance\u0000$user"

    private suspend fun partitions(key: String): Map<String, String> = secrets.read(key)
        ?.let { CoreJson.decodeFromString(it) } ?: emptyMap()

    internal suspend fun pairProfile(origin: String, identity: SessionIdentity, fingerprint: String, previous: ConnectionProfile?): ConnectionProfile = lock.withLock {
        pairedProfile(origin, identity, fingerprint, previous,
            partitions(partitionKey(identity.instanceId, identity.user.name))[fingerprint])
    }

    internal suspend fun forgetLANPartition(account: String) = lock.withLock {
        val parts = account.split('\u0000', limit = 3)
        if (parts.size != 3 || !parts[0].startsWith("lan:")) return@withLock
        val key = partitionKey(parts[1], parts[2])
        val remaining = partitions(key).filterValues { it != account }
        secrets.write(key, remaining.takeIf { it.isNotEmpty() }?.let { CoreJson.encodeToString(it) })
    }

    internal suspend fun selectPaired(
        origin: String, identity: SessionIdentity, trust: LanTrust, cookie: String, previous: ConnectionProfile?,
    ): ConnectionProfile = lock.withLock {
        val key = partitionKey(identity.instanceId, identity.user.name)
        val partitions = partitions(key)
        val profile = pairedProfile(origin, identity, trust.fingerprint, previous, partitions[trust.fingerprint])
        secrets.write(key, CoreJson.encodeToString(partitions + (trust.fingerprint to profile.accountKey)))
        secrets.write(lanTrustKey(trust.fingerprint, origin), CoreJson.encodeToString(trust))
        secrets.write(sessionCookieKey(origin), cookie)
        writeSelection(profile)
        if (previous?.lanFingerprint != null && (previous.lanFingerprint != trust.fingerprint || previous.origin != origin))
            removeLANCredentials(previous)
        if (previous?.lanFingerprint != null && previous.origin != origin)
            secrets.write(sessionCookieKey(previous.origin), null)
        profile
    }

    internal suspend fun removeLANCredentials(profile: ConnectionProfile?) {
        profile?.lanFingerprint?.let { secrets.write(lanTrustKey(it, profile.origin), null) }
    }

    suspend fun selected(): ConnectionProfile? = lock.withLock { readSelection() }

    suspend fun select(
        origin: String,
        identity: SessionIdentity,
        previous: ConnectionProfile? = null,
        accept: (ConnectionProfile) -> ConnectionProfile = { it },
    ): ConnectionProfile = lock.withLock {
        val profile = accept(if (previous?.lanFingerprint != null) pairedProfile(origin, identity, previous.lanFingerprint, previous)
            else connectionProfile(origin, identity, identity.accountKey(origin)))
        writeSelection(profile)
        profile
    }
    suspend fun clear() = lock.withLock {
        val saved = profiles?.read()?.let { CoreJson.decodeFromString<ConnectionProfile>(it) }
        removeLANCredentials(if (profiles == null) readSelection() else saved)
        writeSelection(null)
    }
    suspend fun updateSettings(accountKey: String, profile: () -> ConnectionProfile?): ConnectionProfile? = lock.withLock {
        val selected = readSelection()
            ?.takeIf { it.accountKey == accountKey } ?: return@withLock null
        val value = profile()?.takeIf { it.accountKey == accountKey } ?: return@withLock null
        selected.copy(timezone = value.timezone, stargazingEnabled = value.stargazingEnabled)
            .also { writeSelection(it) }
    }
    suspend fun recordLogoutFailure(code: String) { secrets.write("logout-error", "${epochMillis()}:$code") }
}

private fun connectionProfile(origin: String, identity: SessionIdentity, key: String) =
    ConnectionProfile(origin, key, identity.instanceId, identity.user.name, identity.user.displayName,
        identity.timezone, identity.stargazingEnabled)

internal fun pairedProfile(origin: String, identity: SessionIdentity, fingerprint: String, previous: ConnectionProfile?, remembered: String? = null): ConnectionProfile {
    val previousKey = previous?.takeIf { it.lanFingerprint != null && it.instanceId == identity.instanceId &&
        it.userName == identity.user.name }?.accountKey
    val key = previousKey ?: remembered ?: identity.accountKey("lan:$fingerprint")
    return connectionProfile(origin, identity, key).copy(lanFingerprint = fingerprint)
}
