package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.*
import io.github.fermin214.moerise.domain.ApiError
import io.github.fermin214.moerise.domain.CoreException
import io.github.fermin214.moerise.domain.IdentityChangedException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class SessionUiState(
    val loading: Boolean = true,
    val profile: ConnectionProfile? = null,
    val connected: Boolean = false,
    val needsLogin: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
    val setupOrigin: String? = null,
    val activeCore: CoreClient? = null,
) {
    val captureAccount: String? get() = profile?.accountKey?.takeUnless { loading || busy || needsLogin }
    val localImageAccount: String? get() = captureAccount
}

class SessionController(
    private val secrets: SecretStore,
    private val allowLoopbackHttp: Boolean,
    private val scope: CoroutineScope,
    private val onConnectionFailure: (Exception) -> Unit = {},
    private val removalRepository: (suspend () -> NoteRepository)? = null,
    private val clearProtectedDownloads: suspend () -> Unit = {},
    private val themeStore: UiThemeStore = MemoryUiThemeStore(),
    private val onThemeChange: (UiTheme) -> Unit = {},
    private val languageStore: UiLanguageStore = MemoryUiLanguageStore(),
    profileStore: AndroidConnectionProfileStore? = null,
    private val beforeStartupConnection: suspend () -> Unit = {},
    private val onNetworkRequest: () -> Unit = {},
) : AutoCloseable {
    private val repository = ConnectionRepository(secrets, profileStore)
    private val mutableState = MutableStateFlow(SessionUiState())
    val state = mutableState.asStateFlow()
    private val mutablePreferencesError = MutableStateFlow<String?>(null)
    val preferencesError = mutablePreferencesError.asStateFlow()
    private val initialLanguage = try { languageStore.read() } catch (error: Exception) {
        mutablePreferencesError.value = "LOCAL_PREFERENCES_FAILED"
        null
    }
    private val mutableLanguage = MutableStateFlow(initialLanguage ?: UiLanguage.SYSTEM)
    val language = mutableLanguage.asStateFlow()
    private val mutableThemeError = MutableStateFlow<String?>(null)
    val themeError = mutableThemeError.asStateFlow()
    private val initialTheme = try { themeStore.read() } catch (error: Exception) {
        mutableThemeError.value = "LOCAL_PREFERENCES_FAILED"
        UiTheme.SYSTEM
    }
    private val mutableTheme = MutableStateFlow(initialTheme)
    val theme = mutableTheme.asStateFlow()
    private val languageLock = Mutex()
    private val invalidationLock = Mutex()
    private val connectionLock = Mutex()
    private val invalidationCleanups = mutableMapOf<String, Deferred<Result<Unit>>>()
    private var languageRevision = 0L
    @Volatile private var generation = 0L
    private var settingsRevision = 0L
    private var connectionRevision = 0L
    private var operation: Job? = null
    private var startupFrame: CompletableDeferred<Unit>? = null
    private class StartupProbe(val generation: Long) {
        val result = CompletableDeferred<Boolean?>()
        var connectionRevision = 0L
    }
    private var startupProbe: StartupProbe? = null
    internal var onPaired: (String) -> Unit = {}
    internal var onRequestFailure: (Long, Exception) -> Unit = { _, _ -> }
    internal var clearSettingsSnapshot: suspend (String) -> Unit = { account ->
        removalRepository?.invoke()?.deleteCachedSnapshot(account, "settings")
    }
    var core: CoreClient? = null
        private set

    init {
        operation = scope.launch { restore(waitForFrame = true) }
        if (initialLanguage == null) scope.launch {
            try {
                state.first { !it.loading }
                startupFrame?.await()
                if (languageRevision != 0L) return@launch
                val value = withContext(Dispatchers.IO) { secrets.read("ui-language") }
                val saved = UiLanguage.entries.firstOrNull { it.name == value } ?: UiLanguage.SYSTEM
                languageLock.withLock {
                    if (languageRevision != 0L) return@withLock
                    withContext(Dispatchers.IO) { languageStore.write(saved) }
                    if (languageRevision == 0L) mutableLanguage.value = saved
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (languageRevision == 0L) mutablePreferencesError.value = "LOCAL_PREFERENCES_FAILED"
            }
        }
    }

    fun language(value: UiLanguage) {
        val revision = ++languageRevision
        mutableLanguage.value = value
        scope.launch {
            try {
                languageLock.withLock {
                    if (revision != languageRevision) return@withLock
                    withContext(Dispatchers.IO) { languageStore.write(value) }
                    if (revision == languageRevision) mutablePreferencesError.value = null
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (revision == languageRevision) mutablePreferencesError.value = "LOCAL_PREFERENCES_FAILED"
            }
        }
    }

    fun theme(value: UiTheme) {
        mutableTheme.value = value
        val saved = runCatching { themeStore.write(value) }.isSuccess
        val applied = saved && runCatching { onThemeChange(value) }.isSuccess
        mutableThemeError.value = if (applied) null else "LOCAL_PREFERENCES_FAILED"
    }

    private fun client(origin: String, stamp: Long, trust: LanTrust? = null, namespace: String = origin): CoreClient =
        CoreClient(origin, SessionCookies(origin, secrets),
            engine = if (trust == null) platformHttpEngine() else platformHttpEngine(buildOkHttpClient(origin, trust.verifier())),
            accountNamespace = namespace, onUnauthorized = { account ->
            invalidateDownloads(stamp, account)
        }, onRequestFailure = { started, error ->
            scope.launch { if (generation == stamp) onRequestFailure(started, error) }
        }, onRequest = onNetworkRequest)

    private suspend fun client(profile: ConnectionProfile, stamp: Long): CoreClient =
        client(profile.origin, stamp, repository.lanTrust(profile), profile.accountNamespace).also { it.bindAccount(profile.accountKey) }

    private fun pendingInvalidation(account: String) = "protected-download-cleanup:$account"

    private suspend fun invalidateDownloads(stamp: Long, account: String) {
        try {
            withContext(NonCancellable) {
                val task = invalidationLock.withLock {
                    if (generation != stamp || state.value.profile?.accountKey != account || state.value.needsLogin)
                        return@withContext
                    secrets.write(pendingInvalidation(account), "pending")
                    if (generation == stamp) mutableState.update {
                        it.copy(connected = false, needsLogin = true,
                            error = if (it.profile?.lanFingerprint != null) "LAN_REPAIR_REQUIRED" else it.error)
                    }
                    cleanupTaskLocked(account)
                }
                task.start()
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            reportInvalidationFailure(stamp)
        }
    }

    private fun reportInvalidationFailure(stamp: Long) {
        if (generation == stamp) mutableState.update {
            it.copy(connected = false, needsLogin = true, error = "LOCAL_REMOVE_FAILED")
        }
    }

    private fun cleanupTaskLocked(account: String): Deferred<Result<Unit>> =
        invalidationCleanups[account]?.takeUnless { it.isCompleted } ?: scope.async(start = CoroutineStart.LAZY) {
            try {
                clearProtectedDownloads()
                clearSettingsSnapshot(account)
                invalidationLock.withLock { secrets.write(pendingInvalidation(account), null) }
                Result.success(Unit)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                mutableState.update {
                    if (it.profile?.accountKey == account && it.needsLogin) it.copy(error = "LOCAL_REMOVE_FAILED") else it
                }
                Result.failure(error)
            }
        }.also {
            invalidationCleanups.entries.removeAll { entry -> entry.value.isCompleted }
            invalidationCleanups[account] = it
        }

    private suspend fun awaitInvalidation(account: String) {
        val task = invalidationLock.withLock {
            if (secrets.contains(pendingInvalidation(account))) cleanupTaskLocked(account) else null
        }
        task?.await()?.getOrThrow()
    }

    private suspend fun restore(waitForFrame: Boolean = false) {
        val stamp = ++generation
        val previousCore = core
        core = null
        try {
            previousCore?.retire()
            currentCoroutineContext().ensureActive()
            val profile = restoreSelection()
            if (stamp != generation) return
            val waitingForStartupFrame = waitForFrame && profile != null
            val frame = if (waitingForStartupFrame) CompletableDeferred<Unit>() else null
            val probe = if (waitingForStartupFrame) StartupProbe(stamp) else null
            startupFrame = frame
            startupProbe = probe
            try {
                try {
                    mutableState.value = SessionUiState(loading = false, profile = profile)
                    if (waitingForStartupFrame) beforeStartupConnection()
                } finally {
                    if (startupFrame === frame) startupFrame = null
                    frame?.complete(Unit)
                }
                if (profile == null || stamp != generation) return
                connectionLock.withLock {
                    probe?.connectionRevision = connectionRevision
                    val connected = checkConnectionLocked(stamp)
                    probe?.result?.complete(connected)
                }
            } finally {
                if (probe?.result?.complete(null) == true && startupProbe === probe) startupProbe = null
            }
        } catch (error: Exception) {
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            onConnectionFailure(error)
            if (stamp == generation) mutableState.update { it.copy(loading = false, error = errorCode(error)) }
        }
    }

    private suspend fun restoreSelection(): ConnectionProfile? = coroutineScope {
        val profile = repository.selected() ?: return@coroutineScope null
        val key = profile.accountKey
        try {
            val downloads = async { awaitInvalidation(key) }
            val credential = async { repository.hasRestoreCredential(profile) }
            val notes = removalRepository?.invoke()
            val pendingLogout = notes?.hasPendingLogout(key) == true
            downloads.await()
            if (!pendingLogout) {
                if (!credential.await() && profile.lanFingerprint == null) {
                    clearSettingsSnapshot(key)
                    repository.clear()
                    return@coroutineScope null
                }
                return@coroutineScope profile
            }
            clearProtectedDownloads()
            clearSettingsSnapshot(key)
            SessionCookies(profile.origin, secrets).clear()
            repository.clear()
            checkNotNull(notes).completePendingLogout(key)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            throw IllegalArgumentException("LOCAL_REMOVE_FAILED", error)
        }
        null
    }

    fun login(originText: String, username: String, password: String, setupToken: String = "") {
        if (state.value.busy) return
        val stamp = ++generation
        val previousCore = core
        core = null
        mutableState.update { it.copy(busy = true, error = null, connected = false) }
        val previous = operation
        previous?.cancel()
        operation = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var active: CoreClient? = null
            try {
                previousCore?.retire()
                previous?.join()
                val previousProfile = restoreSelection()
                if (previousProfile == null && state.value.profile != null)
                    mutableState.update { it.copy(profile = null, connected = false) }
                val origin = normalizeOrigin(originText, allowLoopbackHttp)
                active = client(origin, stamp)
                val capabilities = active.capabilities()
                if (capabilities.setupRequired) {
                    if (setupToken.isBlank()) {
                        if (stamp == generation) mutableState.update { it.copy(busy = false, setupOrigin = originText) }
                        return@launch
                    }
                    active.claim(username, password, setupToken)
                    if (stamp == generation) mutableState.update { it.copy(setupOrigin = null) }
                }
                require(capabilities.notes != "migrating_from_memos") { "MIGRATING_FROM_MEMOS" }
                require("password" in capabilities.loginMethods && capabilities.notes == "ready") { "INCOMPATIBLE_CORE" }
                val identity = active.login(username, password)
                if (stamp != generation) return@launch
                val account = identity.accountKey(origin)
                previousProfile?.accountKey?.takeUnless { it == account }?.let { clearSettingsSnapshot(it) }
                val notes = removalRepository?.invoke()
                if (notes?.hasPendingLogout(account) == true) {
                    clearSettingsSnapshot(account)
                    notes.completePendingLogout(account)
                }
                val profile = repository.select(origin, identity) {
                    if (stamp != generation) throw CancellationException("Account changed")
                    it
                }
                repository.removeLANCredentials(previousProfile)
                if (previousProfile?.lanFingerprint != null && previousProfile.origin != origin)
                    SessionCookies(previousProfile.origin, secrets).clear()
                core = active
                active = null
                mutableState.value = SessionUiState(loading = false, profile = profile, connected = true)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (stamp == generation) mutableState.update { it.copy(busy = false, error = errorCode(error)) }
            } finally { active?.retire() }
        }
    }

    internal fun pair(link: LanPairingLink, allowNewAuthority: Boolean = false) {
        if (state.value.busy) return
        val stamp = ++generation
        val previousCore = core
        core = null
        mutableState.update { it.copy(busy = true, error = null, connected = false) }
        val previous = operation
        previous?.cancel()
        operation = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                previousCore?.retire()
                previous?.join()
                val profile = restoreSelection()
                require(profile?.lanFingerprint == null || profile.lanFingerprint == link.fingerprint || allowNewAuthority) {
                    "LAN_REPAIR_REQUIRED"
                }
                val (origin, trust) = probeLan(link.hosts.map(link::origin), link.fingerprint)
                val temporary = PairingSecrets()
                val temporaryClient = CoreClient(origin, SessionCookies(origin, temporary),
                    engine = platformHttpEngine(buildOkHttpClient(origin, trust.verifier())), onRequest = onNetworkRequest,
                )
                val identity = try { temporaryClient.exchangePairing(link.token) } finally { temporaryClient.retire() }
                val cookie = checkNotNull(temporary.read(sessionCookieKey(origin))) { "LAN_PAIRING_FAILED" }
                val account = repository.pairProfile(origin, identity, trust.fingerprint, profile).accountKey
                profile?.accountKey?.takeUnless { it == account }?.let { clearSettingsSnapshot(it) }
                awaitInvalidation(account)
                currentCoroutineContext().ensureActive()
                val selected = withContext(NonCancellable) { repository.selectPaired(origin, identity, trust, cookie, profile) }
                if (stamp != generation) return@launch
                core = client(origin, stamp, trust, selected.accountNamespace).also { it.bindAccount(account) }
                mutableState.value = SessionUiState(loading = false, profile = selected, connected = true)
                onPaired(account)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (stamp == generation) mutableState.update { it.copy(busy = false, error = errorCode(error)) }
            }
        }
    }

    fun retrySession() {
        if (state.value.busy) return
        val previous = operation
        previous?.cancel()
        operation = scope.launch {
            withContext(NonCancellable) { previous?.join() }
            currentCoroutineContext().ensureActive()
            restore()
        }
    }

    suspend fun checkConnection(reuseStartupResult: Boolean = false): Boolean {
        val stamp = generation
        val probe = startupProbe?.takeIf { it.generation == stamp }
        val result = if (reuseStartupResult || !state.value.connected && probe?.result?.isCompleted == false)
            probe?.result?.await() else null
        if (stamp != generation) return false
        if (probe != null && startupProbe === probe) startupProbe = null
        if (result != null && probe?.connectionRevision == connectionRevision) return result && state.value.connected
        return connectionLock.withLock { checkConnectionLocked(stamp) }
    }

    private suspend fun checkConnectionLocked(stamp: Long): Boolean {
        if (stamp != generation || state.value.busy || state.value.needsLogin) return false
        val timeStamp = settingsRevision
        val connectionStamp = connectionRevision
        val profile = state.value.profile ?: return false
        return try {
            val active = core ?: client(profile, stamp).also { core = it }
            if (stamp == generation) mutableState.update { it.copy(activeCore = active) }
            refreshConnection(active, profile, stamp, timeStamp, connectionStamp)
        } catch (error: Exception) {
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            onConnectionFailure(error)
            if (stamp == generation) mutableState.update {
                val unauthorized = error is IdentityChangedException || error is CoreException && error.status == 401
                val code = errorCode(error)
                val repair = profile.lanFingerprint != null && (unauthorized || code == "LAN_REPAIR_REQUIRED")
                it.copy(connected = false, needsLogin = it.needsLogin || unauthorized || repair,
                    error = when {
                        repair -> "LAN_REPAIR_REQUIRED"
                        profile.lanFingerprint != null -> "LAN_CONNECTION_FAILED"
                        else -> code
                    })
            }
            false
        }
    }

    private suspend fun refreshConnection(active: CoreClient, profile: ConnectionProfile, stamp: Long, timeStamp: Long,
        connectionStamp: Long): Boolean {
        val sessionGeneration = active.sessionGeneration
        val identity = withTimeout(CORE_REQUEST_TIMEOUT_MILLIS) { active.session() }
        if (stamp != generation || !active.isSessionCurrent(sessionGeneration)) return false
        val refreshed = repository.select(profile.origin, identity, profile) { selected ->
            if (stamp != generation) throw CancellationException("Account changed")
            if (!active.isSessionCurrent(sessionGeneration)) throw CoreException(401, ApiError("SESSION_UNAUTHORIZED"))
            if (timeStamp == settingsRevision) selected else selected.copy(
                timezone = state.value.profile?.timezone ?: selected.timezone,
                stargazingEnabled = state.value.profile?.stargazingEnabled ?: selected.stargazingEnabled)
        }
        return invalidationLock.withLock {
            if (stamp != generation || connectionStamp != connectionRevision ||
                !active.isSessionCurrent(sessionGeneration) || state.value.needsLogin)
                return@withLock false
            mutableState.update { it.copy(profile = if (timeStamp == settingsRevision) refreshed
                else refreshed.copy(timezone = it.profile?.timezone ?: refreshed.timezone,
                    stargazingEnabled = it.profile?.stargazingEnabled ?: refreshed.stargazingEnabled),
                connected = true, error = null, activeCore = active) }
            true
        }
    }

    fun acceptSettings(accountKey: String, timezone: String, stargazingEnabled: Boolean) {
        if (state.value.profile?.accountKey != accountKey) return
        serviceMonth(timezone)
        ++settingsRevision
        mutableState.update { if (it.profile?.accountKey == accountKey)
            it.copy(profile = it.profile.copy(timezone = timezone, stargazingEnabled = stargazingEnabled)) else it }
        scope.launch {
            try {
                repository.updateSettings(accountKey) {
                    state.value.profile?.takeIf { it.accountKey == accountKey }
                }
            }
            catch (error: Exception) {
                if (error is CancellationException) throw error
                if (state.value.profile?.accountKey == accountKey) mutablePreferencesError.value = "LOCAL_PREFERENCES_FAILED"
            }
        }
    }

    fun connectionFailed(account: String) {
        if (account != state.value.profile?.accountKey) return
        ++connectionRevision
        mutableState.update { it.copy(connected = false) }
    }

    suspend fun stopForRemoval() {
        ++generation
        mutableState.update { it.copy(connected = false, busy = true) }
        core?.pauseAttachmentCommits()
        operation?.cancelAndJoin()
        operation = null
    }

    fun recoverAfterRemovalFailure() {
        mutableState.update { it.copy(busy = false) }
        retrySession()
    }

    suspend fun logout(clearDownloads: suspend () -> Unit = clearProtectedDownloads) {
        stopForRemoval()
        val account = state.value.profile?.accountKey
        val notes = removalRepository?.invoke()
        if (account != null) notes?.markPendingLogout(account)
        try {
            clearDownloads()
            if (account != null) clearSettingsSnapshot(account)
            finishLogout()
            if (account != null) notes?.completePendingLogout(account)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (account != null && notes != null) hidePendingLogout()
            throw error
        }
    }

    internal suspend fun logoutAfterRemoval(account: String, notes: NoteRepository, clearDownloads: suspend () -> Unit) {
        try {
            clearDownloads()
            clearSettingsSnapshot(account)
            repository.forgetLANPartition(account)
            finishLogout()
            notes.completePendingLogout(account)
        } catch (error: Exception) {
            hidePendingLogout()
            throw error
        }
    }

    private suspend fun hidePendingLogout() {
        core?.retire()
        core = null
        mutableState.value = SessionUiState(loading = false, error = "LOCAL_REMOVE_FAILED")
    }

    internal fun reportRemovalFailure() {
        mutableState.update { if (it.profile == null) it.copy(error = "LOCAL_REMOVE_FAILED") else it }
    }

    private suspend fun finishLogout() {
        val active = core
        val logout = active?.clearLocalSession()
        if (active == null) state.value.profile?.let { profile ->
            SessionCookies(profile.origin, secrets).clear()
        }
        repository.clear()
        core = null
        mutableState.value = SessionUiState(loading = false)
        scope.launch {
            try { if (logout != null) active?.revokeSession(logout) }
            catch (error: Exception) {
                if (error is CancellationException) throw error
                runCatching { repository.recordLogoutFailure(errorCode(error)) }
            }
            finally { active?.retire() }
        }
    }

    override fun close() {
        ++generation
        operation?.cancel()
        val active = core
        core = null
        if (active != null) scope.launch(start = CoroutineStart.UNDISPATCHED) { active.retire() }
    }
}

fun errorCode(error: Exception): String = when (error) {
    is CoreException -> error.detail.code
    is IdentityChangedException -> "ACCOUNT_CHANGED"
    is IllegalArgumentException -> error.message ?: "INVALID_ARGUMENT"
    else -> { logClientFailure("client", error); "CONNECTION_FAILED" }
}
