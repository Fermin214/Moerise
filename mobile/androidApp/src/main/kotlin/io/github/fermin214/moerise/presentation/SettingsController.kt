package io.github.fermin214.moerise.presentation

import io.github.fermin214.moerise.data.CoreClient
import io.github.fermin214.moerise.data.CoreJson
import io.github.fermin214.moerise.data.NoteRepository
import io.github.fermin214.moerise.domain.CoreException
import io.ktor.http.HttpMethod
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

class SettingsController(
    private val core: () -> CoreClient?,
    private val account: () -> String?,
    private val scope: CoroutineScope,
    private val onChanged: (JsonObject, JsonObject, Set<String>) -> Unit = { _, _, _ -> },
    private val onFeedback: (String) -> Unit = {},
    private val onSnapshot: (JsonObject) -> Unit = {},
    private val repository: (suspend () -> NoteRepository)? = null,
) {
    private val mutable = MutableStateFlow(SettingsUiState())
    val state = mutable.asStateFlow()
    private var visible = false
    private var generation = 0L
    private var owner: String? = null
    private var client: CoreClient? = null
    private var sessionSnapshot: JsonObject? = null
    private var operation: Job? = null
    private var polling: Job? = null
    private var settingsTab = 0
    private val resendJobs = mutableMapOf<String, Job>()
    private val checkJobs = mutableMapOf<String, Job>()
    private var editRevision = 0L
    private val fieldRevisions = mutableMapOf<String, Long>()
    private val secretRevisions = mutableMapOf<String, Long>()
    private var timesRevision = 0L
    private val submitLock = Mutex()
    private val submissions = mutableMapOf<Job, Boolean>()
    private val atomicRevisions = mutableMapOf<String, Long>()
    private var atomicRevision = 0L

    fun load() = load(false)

    fun reload() = load(true)

    private fun bindSession() {
        if (owner != account() || client !== core()) {
            val retained = sessionSnapshot.takeIf { owner == account() }
            clear()
            sessionSnapshot = retained
        }
        owner = account()
        client = core()
    }

    suspend fun prefetch() {
        if (visible) return
        bindSession()
        val active = client ?: return
        val key = owner ?: return
        if (!key.startsWith("${active.origin}\u0000")) return
        try {
            submitLock.withLock {
                if (visible || !ownsSession(active, key)) return
                restoreSnapshot(active, key)
                if (visible || !ownsSession(active, key)) return
                val snapshot = SettingsForm.readSnapshot(read(active.api(HttpMethod.Get, "/settings", reportFailure = false)))
                if (ownsSession(active, key)) acceptSnapshot(active, key, snapshot)
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
        }
    }

    suspend fun clearCachedSnapshot(key: String) {
        if (owner == key) clear()
        submitLock.withLock { repository?.invoke()?.deleteCachedSnapshot(key, "settings") }
    }

    private suspend fun restoreSnapshot(active: CoreClient?, key: String) {
        if (sessionSnapshot != null) return
        val cached = try {
            val repo = repository?.invoke() ?: return
            val entry = repo.readCachedSnapshot(key, "settings") ?: return
            val original = read(entry.body)
            SettingsForm.readSnapshot(original, includeBindingLink = false).also { safe ->
                if (safe != original && ownsSession(active, key))
                    repo.putCachedSnapshot(key, "settings", safe.toString(), entry.fetchedAt)
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            null
        }
        if (cached != null && ownsSession(active, key)) sessionSnapshot = cached
    }

    private suspend fun persistSnapshot(active: CoreClient, key: String, snapshot: JsonObject) {
        try {
            val repo = repository?.invoke() ?: return
            if (ownsSession(active, key)) repo.putCachedSnapshot(key, "settings",
                SettingsForm.readSnapshot(snapshot, includeBindingLink = false).toString())
        } catch (error: Exception) {
            if (error is CancellationException) throw error
        }
    }

    private fun presentSnapshot(snapshot: JsonObject, draft: SettingsUiState? = null, ready: Boolean = false): SettingsUiState {
        val original = draft?.snapshot
        val oldValues = original?.let(SettingsForm::values).orEmpty()
        val retained = draft?.values.orEmpty().filter { (path, value) -> value != oldValues[path] }
        return (draft ?: SettingsUiState()).copy(snapshot = snapshot, values = SettingsForm.values(snapshot) + retained,
            secrets = draft?.secrets ?: SettingsForm.secretNames.associateWith { SecretEdit() },
            times = draft?.times?.takeIf { original != null && it != SettingsForm.times(original) } ?: SettingsForm.times(snapshot),
            models = state.value.models?.takeIf { versionMatches(it, SettingsForm.version(snapshot, positive = false)) },
            checkErrors = draft?.checkErrors.orEmpty() - "models",
            loading = false, ready = ready, error = null, conflict = false)
    }

    private suspend fun acceptSnapshot(active: CoreClient, key: String, snapshot: JsonObject) {
        val previous = sessionSnapshot
        sessionSnapshot = snapshot
        previous?.takeIf { it != snapshot }?.let { onChanged(it, snapshot, emptySet()) }
        onSnapshot(snapshot)
        persistSnapshot(active, key, snapshot)
    }

    private fun load(preserveDraft: Boolean) {
        bindSession()
        val draft = state.value.takeIf { preserveDraft && it.snapshot != null }
        val stamp = ++generation
        cancelWork()
        visible = true
        if (draft == null) resetRevisions()
        mutable.value = draft?.copy(ready = false, error = null, atomicValues = emptyMap(),
            models = null, checkErrors = draft.checkErrors - "models")
            ?: sessionSnapshot?.let { presentSnapshot(it) } ?: SettingsUiState(loading = true)
        val active = client
        val key = owner
        if (key == null || active != null && !key.startsWith("${active.origin}\u0000")) {
            mutable.value = SettingsUiState(error = "ACCOUNT_CHANGED")
            return
        }
        operation = scope.launch(start = CoroutineStart.LAZY) {
            try {
                submitLock.withLock {
                    restoreSnapshot(active, key)
                    if (!owns(stamp, active, key)) return@withLock
                    if (state.value.snapshot == null) sessionSnapshot?.let { mutable.value = presentSnapshot(it) }
                    if (active == null) return@withLock
                    val response = read(active.api(HttpMethod.Get, "/settings"))
                    if (!owns(stamp, active, key)) return@withLock
                    val snapshot = SettingsForm.readSnapshot(response)
                    acceptSnapshot(active, key, snapshot)
                    if (owns(stamp, active, key))
                        mutable.value = presentSnapshot(snapshot, state.value.takeIf { it.snapshot != null }, ready = true)
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (owns(stamp, active, key)) mutable.update { it.copy(error = errorCode(error)) }
            } finally {
                if (owns(stamp, active, key)) {
                    operation = null
                    mutable.update { it.copy(loading = false) }
                    if (active != null && state.value.ready) poll(stamp, active, key)
                }
            }
        }
        operation?.start()
    }

    fun leave() {
        visible = false
        ++generation
        cancelWork()
        mutable.update { it.copy(loading = false, ready = false, busy = false,
            secrets = it.secrets.mapValues { SecretEdit() }, checking = emptySet(), resending = emptySet(),
            models = it.models?.takeIf { result -> indexStatus(result) in setOf("ready", "disabled") },
            checks = emptyMap(), checkErrors = emptyMap(), status = null, atomicValues = emptyMap()) }
    }

    fun clear() {
        leave()
        submissions.keys.toList().forEach { it.cancel() }
        submissions.clear()
        atomicRevisions.clear()
        owner = null
        client = null
        sessionSnapshot = null
        resetRevisions()
        mutable.value = SettingsUiState()
    }

    fun change(path: String, value: String) {
        if (!editable() || path !in SettingsForm.paths) return
        val changes = linkedMapOf(path to value)
        when (path) {
            "embedding.provider" -> changes["embedding.protocol"] =
                if (value == "bailian") "dashscope" else "openai-compatible"
            "embedding.protocol" -> changes["embedding.provider"] =
                if (value == "dashscope") "bailian" else "openai-compatible"
        }
        if (path == "channel.kind" && value == "none") changes["notifications.enabled"] = "false"
        val changed = changes.filter { (name, text) -> state.value.values[name] != text }
        if (changed.isEmpty()) return
        if (path == "channel.webhook_images" && value == "false" && state.value.secrets["webhook_app_secret"]?.action == "replace") {
            secret("webhook_app_secret", "keep")
        }
        for (name in changed.keys) fieldRevisions[name] = ++editRevision
        mutable.update { it.copy(values = it.values + changed,
            error = if (it.conflict) "SETTINGS_CONFLICT" else null, status = null) }
        SettingsForm.modelGroups.filter { path.startsWith("$it.") }.forEach(::cancelCheck)
    }

    fun secret(name: String, action: String, value: String = "") {
        if (!editable() || name !in SettingsForm.secretNames) return
        if (action !in setOf("keep", "replace", "clear") || action != "replace" && value.isNotEmpty()) {
            mutable.update { it.copy(error = "SETTINGS_INPUT_INVALID", status = null) }
            return
        }
        val next = SecretEdit(action, value)
        if (state.value.secrets[name] == next) return
        secretRevisions[name] = ++editRevision
        mutable.update { it.copy(secrets = it.secrets + (name to next),
            error = if (it.conflict) "SETTINGS_CONFLICT" else null, status = null) }
        SettingsForm.modelGroups.firstOrNull { name == "${it}_api_key" }?.let(::cancelCheck)
    }

    fun addTime() {
        if (!editable() || state.value.times.size >= 24) return
        timesRevision = ++editRevision
        mutable.update { it.copy(times = it.times + "",
            error = if (it.conflict) "SETTINGS_CONFLICT" else null, status = null) }
    }

    fun removeTime(index: Int) {
        if (!editable() || state.value.times.size <= 1 || index !in state.value.times.indices) return
        timesRevision = ++editRevision
        mutable.update { it.copy(times = it.times.filterIndexed { position, _ -> position != index },
            error = if (it.conflict) "SETTINGS_CONFLICT" else null, status = null) }
    }

    fun changeTime(index: Int, value: String) {
        if (!editable() || index !in state.value.times.indices || state.value.times[index] == value) return
        timesRevision = ++editRevision
        mutable.update { it.copy(times = it.times.mapIndexed { position, text -> if (position == index) value else text },
            error = if (it.conflict) "SETTINGS_CONFLICT" else null, status = null) }
    }

    fun selectTab(tab: Int) {
        if (settingsTab == tab) return
        settingsTab = tab
        val active = client ?: return
        val key = owner ?: return
        if (visible && state.value.ready && submissions.isEmpty() && !state.value.conflict) {
            poll(generation, active, key)
        }
    }

    fun retryDelivery(id: String) {
        if (!editable() || state.value.busy || id in state.value.resending || !Regex("[A-Za-z0-9_-]+").matches(id)) return
        val active = client ?: return
        val key = owner ?: return
        val stamp = generation
        mutable.update { it.copy(resending = it.resending + id, error = null) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                active.api(HttpMethod.Post, "/admin/notifications/$id/retry", "{}")
                if (owns(stamp, active, key)) refreshHistory(stamp, active, key)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (owns(stamp, active, key)) mutable.update { it.copy(error = errorCode(error)) }
            } finally {
                if (resendJobs[id] === currentCoroutineContext()[Job]) {
                    resendJobs.remove(id)
                    mutable.update { it.copy(resending = it.resending - id) }
                }
            }
        }
        resendJobs[id] = job
        job.start()
    }

    private suspend fun refreshHistory(stamp: Long, active: CoreClient, key: String) {
        val response = read(active.api(HttpMethod.Get, "/admin/notifications?kind=review"))
        val items = (response["notifications"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        if (owns(stamp, active, key)) mutable.update { it.copy(deliveries = items) }
    }

    fun dirty(): Boolean {
        val draft = state.value
        val snapshot = draft.snapshot ?: return false
        return draft.values != SettingsForm.values(snapshot) || draft.times != SettingsForm.times(snapshot) ||
            draft.secrets.values.any { it.action != "keep" }
    }

    fun discardDraft() {
        val snapshot = state.value.snapshot ?: return
        mutable.update { it.copy(values = SettingsForm.values(snapshot), times = SettingsForm.times(snapshot),
            secrets = SettingsForm.secretNames.associateWith { SecretEdit() }, status = null,
            error = if (it.conflict) "SETTINGS_CONFLICT" else null) }
        ++editRevision
    }

    fun saveAtomic(path: String, value: String) {
        if (path !in setOf("timezone", "channel.kind", "notifications.enabled", "stargazing.enabled") || !editable() || state.value.conflict) return
        val stamp = ++atomicRevision
        atomicRevisions[path] = stamp
        mutable.update { it.copy(atomicValues = it.atomicValues + (path to value)) }
        val patch = buildJsonObject {
            put("settings", buildJsonObject {
                if (path == "timezone") put(path, SettingsForm.value(path, value))
                else put(path.substringBefore('.'), buildJsonObject { put(path.substringAfter('.'), SettingsForm.value(path, value)) })
            })
            put("secrets", buildJsonObject {})
        }
        submit(patch, target = null, editing = false) {
            if (atomicRevisions[path] == stamp) {
                atomicRevisions.remove(path)
                mutable.update { it.copy(atomicValues = it.atomicValues - path) }
            }
        }
    }

    fun save(target: String? = null) {
        if (!editable() || state.value.busy || state.value.conflict) return
        val submitted = state.value
        val snapshot = submitted.snapshot ?: return
        val patch = try { SettingsForm.patch(snapshot, submitted) }
        catch (error: Exception) {
            mutable.update { it.copy(error = errorCode(error), status = null) }
            return
        }
        if (patch.getValue("settings").jsonObject.isEmpty() &&
            patch.getValue("secrets").jsonObject.isEmpty()) {
            mutable.update { it.copy(error = null, status = "SETTINGS_UNCHANGED") }
            return
        }
        submit(patch, target, editing = true)
    }

    private fun submit(patch: JsonObject, target: String?, editing: Boolean, finished: () -> Unit = {}) {
        val active = client ?: return
        val key = owner ?: return
        val revision = editRevision
        val fieldsAtSubmit = fieldRevisions.toMap()
        val secretsAtSubmit = secretRevisions.toMap()
        val timesAtSubmit = timesRevision
        val stamp = generation
        fun activeSubmission() = if (editing) owns(stamp, active, key) else ownsSession(active, key)
        cancelModels()
        mutable.update { it.copy(busy = editing || it.busy, error = null, status = null, checks = emptyMap(),
            checkErrors = it.checkErrors.filterKeys { target -> target == "models" }) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                submitLock.withLock {
                    if (!activeSubmission() || state.value.conflict || editing && revision != editRevision) return@withLock
                    val snapshot = sessionSnapshot ?: return@withLock
                    val body = SettingsForm.linkedPatch(snapshot, patch, target)
                    val changes = body.getValue("settings").jsonObject
                    val secrets = body.getValue("secrets").jsonObject
                    val candidate = SettingsForm.candidate(snapshot, body, target)
                    if (candidate != null) {
                        val result = read(active.api(HttpMethod.Post, candidate.first, candidate.second.toString()))
                        if (!owns(stamp, active, key) || revision != editRevision) return@withLock
                        if (!versionMatches(result, SettingsForm.version(snapshot))) { conflict(); return@withLock }
                        require(result["status"]?.jsonPrimitive?.contentOrNull == "ok") { "MODEL_CHECK_PROTOCOL" }
                    }
                    val response = read(active.api(HttpMethod.Patch, "/settings", body.toString()))
                    if (!activeSubmission()) return@withLock
                    val saved = SettingsForm.readSnapshot(response)
                    require(SettingsForm.version(saved) > SettingsForm.version(snapshot)) { "SETTINGS_RESPONSE_INVALID" }
                    sessionSnapshot = saved
                    val savedValues = SettingsForm.values(saved)
                    val baseline = SettingsForm.values(snapshot)
                    val nextDay = "review" in changes || "times" in
                        ((changes["notifications"] as? JsonObject) ?: emptyMap<String, JsonElement>())
                    val stopped = baseline["notifications.enabled"] == "true" && savedValues["notifications.enabled"] == "false" &&
                        (target in SettingsForm.channelSecrets || changes["channel"]?.jsonObject?.get("kind")?.jsonPrimitive?.content == "none")
                    if (state.value.snapshot != null) mutable.update { live ->
                        live.copy(snapshot = saved,
                            values = savedValues.mapValues { (path, value) ->
                                val submittedField = changes[path.substringBefore('.')]?.let { group ->
                                    if (path == "timezone") true else path.substringAfter('.') in group.jsonObject
                                } == true
                                if (editing && submittedField && fieldRevisions[path] == fieldsAtSubmit[path] ||
                                    live.values[path] == baseline[path]) value else live.values[path] ?: value
                            },
                            times = if (editing && timesRevision == timesAtSubmit) SettingsForm.times(saved) else live.times,
                            secrets = live.secrets.mapValues { (name, edit) ->
                                if (editing && name in secrets && secretRevisions[name] == secretsAtSubmit[name]) SecretEdit() else edit
                            },
                            models = null, checkErrors = live.checkErrors - "models",
                            conflict = false, error = null, status = if (editing && revision == editRevision) "SETTINGS_SAVED" else null)
                    }
                    onChanged(snapshot, saved, secrets.keys)
                    onFeedback(when {
                        stopped -> "SETTINGS_PUSH_STOPPED"
                        nextDay -> "SETTINGS_SAVED_TOMORROW"
                        else -> "SETTINGS_SAVED"
                    })
                    persistSnapshot(active, key, saved)
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (activeSubmission()) {
                    val code = errorCode(error)
                    if (code == "SETTINGS_CONFLICT") conflict()
                    else mutable.update { it.copy(error = code) }
                    if (!visible) onFeedback(code)
                }
            } finally {
                submissions.remove(currentCoroutineContext()[Job])
                finished()
                if (editing && owns(stamp, active, key)) mutable.update { it.copy(busy = false) }
                if (visible && state.value.ready && ownsSession(active, key) && submissions.isEmpty() && !state.value.conflict && operation == null) {
                    poll(generation, active, key)
                }
            }
        }
        submissions[job] = editing
        job.start()
    }

    fun modelDirty(group: String): Boolean {
        if (group !in SettingsForm.modelGroups) return false
        val current = state.value
        val snapshot = current.snapshot ?: return false
        for (name in SettingsForm.groups.getValue(group)) {
            val path = "$group.$name"
            val text = current.values[path] ?: return true
            val original = SettingsForm.original(snapshot, path)
            if (text.isEmpty() && (original == null || original == JsonNull)) continue
            if (SettingsForm.same(JsonPrimitive(text), original)) continue
            val value = try { SettingsForm.value(path, text) } catch (_: IllegalArgumentException) { return true }
            if (!SettingsForm.same(value, original)) return true
        }
        return current.secrets["${group}_api_key"]?.action?.let { it != "keep" } ?: false
    }

    fun canCheckModel(group: String): Boolean {
        val current = state.value
        return visible && owner != null && owner == account() && client === core() &&
            group in SettingsForm.modelGroups && current.snapshot != null &&
            (current.snapshot["version"] as? JsonPrimitive)?.longOrNull?.let { it >= 1 } == true &&
            current.ready && !current.busy && !current.conflict && group !in current.checking &&
            (SettingsForm.original(current.snapshot, "$group.enabled") as? JsonPrimitive)?.booleanOrNull == true &&
            !modelDirty(group)
    }

    fun checkModel(group: String) {
        if (!editable() || !canCheckModel(group)) return
        val active = client ?: return
        val key = owner ?: return
        val snapshot = state.value.snapshot ?: return
        val version = SettingsForm.version(snapshot)
        val stamp = generation
        mutable.update { it.copy(checking = it.checking + group, checks = it.checks - group, checkErrors = it.checkErrors - group) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = withTimeout(60_000) {
                    read(active.api(HttpMethod.Post, "/models/$group/check", buildJsonObject { put("version", version) }.toString()))
                }
                if (!owns(stamp, active, key) || checkJobs[group] !== currentCoroutineContext()[Job]) return@launch
                if (!versionMatches(result, version)) { conflict(); return@launch }
                require((result["status"] as? JsonPrimitive)?.content == "ok" &&
                    (result["duration_ms"] as? JsonPrimitive)?.takeUnless { it.isString }
                        ?.longOrNull?.let { it >= 0 } == true) { "MODEL_CHECK_PROTOCOL" }
                mutable.update { it.copy(checks = it.checks + (group to result), checkErrors = it.checkErrors - group) }
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (owns(stamp, active, key) && checkJobs[group] === currentCoroutineContext()[Job]) {
                    if (error is CoreException && error.detail.code == "SETTINGS_CONFLICT") conflict()
                    else mutable.update { it.copy(checkErrors = it.checkErrors +
                        (group to if (error is TimeoutCancellationException) "MODEL_CHECK_TIMEOUT" else errorCode(error))) }
                }
            } finally {
                if (owns(stamp, active, key) && checkJobs[group] === currentCoroutineContext()[Job]) {
                    checkJobs.remove(group)
                    mutable.update { it.copy(checking = it.checking - group) }
                }
            }
        }
        checkJobs[group] = job
        job.start()
    }

    fun rebuildMap() {
        if (!editable() || state.value.rebuildingMap) return
        val active = client ?: return
        val key = owner ?: return
        val stamp = generation
        mutable.update { it.copy(rebuildingMap = true, error = null, status = null) }
        scope.launch {
            try {
                active.api(HttpMethod.Post, "/map/rebuild", "{}")
                if (owns(stamp, active, key)) {
                    mutable.update { it.copy(status = "SETTINGS_MAP_REBUILT", models = null, checkErrors = it.checkErrors - "models") }
                    if (settingsTab == 1 && state.value.ready && submissions.isEmpty() && operation == null) poll(stamp, active, key)
                    onFeedback("SETTINGS_MAP_REBUILT")
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (owns(stamp, active, key)) mutable.update { it.copy(error = errorCode(error)) }
            } finally {
                if (owns(stamp, active, key)) mutable.update { it.copy(rebuildingMap = false) }
            }
        }
    }

    private fun poll(stamp: Long, active: CoreClient, key: String) {
        polling?.cancel()
        polling = null
        if (settingsTab !in 1..2) return
        val tab = settingsTab
        if (tab == 1) {
            val snapshot = state.value.snapshot ?: return
            if ((SettingsForm.original(snapshot, "embedding.enabled") as? JsonPrimitive)?.booleanOrNull != true) return
            state.value.models?.let { if (!retryIndexStatus(it)) return }
        }
        polling = scope.launch(start = CoroutineStart.LAZY) {
            while (owns(stamp, active, key) && !state.value.conflict) {
                if (tab == 2) {
                    try {
                        val version = state.value.snapshot?.let { SettingsForm.version(it, positive = false) } ?: return@launch
                        val response = read(active.api(HttpMethod.Get, "/settings"))
                        if (!owns(stamp, active, key)) return@launch
                        if (!versionMatches(response, version)) { conflict(); return@launch }
                        mutable.update { live -> live.copy(snapshot = live.snapshot?.let {
                            JsonObject(it + ("channel_status" to SettingsForm.channelStatus(response)))
                        }, checkErrors = live.checkErrors - "channels") }
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        if (!owns(stamp, active, key)) return@launch
                        if (error is CoreException && error.detail.code == "SETTINGS_CONFLICT") { conflict(); return@launch }
                        mutable.update { it.copy(checkErrors = it.checkErrors + ("channels" to errorCode(error))) }
                    }
                    try {
                        refreshHistory(stamp, active, key)
                        mutable.update { it.copy(checkErrors = it.checkErrors - "history") }
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        if (!owns(stamp, active, key)) return@launch
                        mutable.update { it.copy(checkErrors = it.checkErrors + ("history" to errorCode(error))) }
                    }
                } else {
                    val target = "models"
                    try {
                        val version = state.value.snapshot?.let { SettingsForm.version(it, positive = false) } ?: return@launch
                        val models = read(active.api(HttpMethod.Get, "/models"))
                        ensureActive()
                        if (!owns(stamp, active, key)) return@launch
                        if (!versionMatches(models, version)) { conflict(); return@launch }
                        require(SettingsForm.modelGroups.all { models[it] is JsonObject }) { "MODEL_STATUS_PROTOCOL" }
                        mutable.update { it.copy(models = models, checkErrors = it.checkErrors - target) }
                        if (!retryIndexStatus(models)) return@launch
                    } catch (error: Exception) {
                        ensureActive()
                        if (!owns(stamp, active, key)) return@launch
                        if (error is CoreException && error.detail.code == "SETTINGS_CONFLICT") { conflict(); return@launch }
                        mutable.update { it.copy(models = null, checkErrors = it.checkErrors + (target to errorCode(error))) }
                    }
                }
                delay(5000)
            }
        }
        polling?.start()
    }

    private fun indexStatus(models: JsonObject?): String? = (models?.get("index_status") as? JsonPrimitive)?.contentOrNull

    private fun retryIndexStatus(models: JsonObject?): Boolean = indexStatus(models) in setOf("waiting", "building", "unavailable")

    private fun conflict() {
        cancelModels()
        mutable.update { it.copy(conflict = true, error = "SETTINGS_CONFLICT", status = null,
            models = null, checks = emptyMap(), checkErrors = emptyMap()) }
    }

    private fun editable(): Boolean {
        if (!visible) return false
        if (owner != account() || client !== core()) { clear(); return false }
        return state.value.ready
    }

    private fun owns(stamp: Long, active: CoreClient?, key: String): Boolean {
        if (!visible || stamp != generation) return false
        if (key != account() || active !== core()) { clear(); return false }
        return ownsSession(active, key)
    }

    private fun ownsSession(active: CoreClient?, key: String) =
        owner == key && client === active && key == account() && active === core()

    internal fun cancelCheck(group: String) {
        checkJobs.remove(group)?.cancel()
        mutable.update { it.copy(checking = it.checking - group, checks = it.checks - group, checkErrors = it.checkErrors - group) }
    }

    private fun cancelModels() {
        polling?.cancel()
        polling = null
        val pendingChecks = checkJobs.values.toList()
        checkJobs.clear()
        pendingChecks.forEach { it.cancel() }
        mutable.update { it.copy(checking = emptySet()) }
    }

    private fun cancelWork() {
        operation?.cancel()
        operation = null
        submissions.filterValues { it }.keys.forEach { it.cancel() }
        resendJobs.values.toList().forEach { it.cancel() }
        resendJobs.clear()
        cancelModels()
    }

    private fun resetRevisions() {
        editRevision = 0
        fieldRevisions.clear()
        secretRevisions.clear()
        timesRevision = 0
    }

    private fun versionMatches(response: JsonObject, version: Long): Boolean =
        (response["version"] as? JsonPrimitive)?.let { !it.isString && it.longOrNull == version } == true

    private fun read(body: String): JsonObject = try {
        CoreJson.parseToJsonElement(body) as? JsonObject ?: throw IllegalArgumentException("SETTINGS_RESPONSE_INVALID")
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("SETTINGS_RESPONSE_INVALID")
    }
}
