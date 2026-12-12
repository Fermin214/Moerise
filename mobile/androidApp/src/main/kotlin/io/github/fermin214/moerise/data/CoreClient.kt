package io.github.fermin214.moerise.data

import io.github.fermin214.moerise.domain.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.Serializable
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.io.EOFException
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.atomic.AtomicReference
import java.io.InputStream
import java.io.OutputStream
import kotlin.time.TimeSource


val CoreJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
const val CORE_REQUEST_TIMEOUT_MILLIS = 65_000L
data class RemoteLogout(val cookie: String?, val csrf: String?)

class CoreClient(
    val origin: String,
    private val cookies: SessionCookies,
    private val engine: HttpClientEngine = platformHttpEngine(),
    private val onUnauthorized: suspend (String) -> Unit = {},
    private val onRequestFailure: (Long, Exception) -> Unit = { _, _ -> },
    private val onRequest: () -> Unit = {},
    private val accountNamespace: String = origin,
) : AutoCloseable {
    private data class SessionState(
        val account: String? = null,
        val identity: SessionIdentity? = null,
        val generation: Long = 0,
        val revoked: Boolean = false,
    )

    private val sessionLock = Mutex()
    private val attachmentCommitLock = Mutex()
    @Volatile private var attachmentCommitsPaused = false
    private val attachmentDownloads = Semaphore(2)
    private val sessionState = AtomicReference(SessionState())
    private val client = HttpClient(engine) {
        followRedirects = false
        expectSuccess = false
        install(HttpCookies) { storage = cookies }
        install(HttpTimeout) {
            requestTimeoutMillis = CORE_REQUEST_TIMEOUT_MILLIS
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = CORE_REQUEST_TIMEOUT_MILLIS
        }
    }

    suspend fun bindAccount(accountKey: String) = attachmentCommitLock.withLock {
        sessionState.updateAndGet { it.copy(account = accountKey, generation = if (it.account == accountKey) it.generation else it.generation + 1) }
        Unit
    }
    internal val sessionGeneration get() = sessionState.get().generation
    internal fun isSessionCurrent(generation: Long): Boolean =
        sessionState.get().let { it.generation == generation && !it.revoked }

    internal val attachmentAccountKey get() = sessionState.get().let { if (it.revoked) null else it.account }
    internal suspend fun attachmentAccount(): String {
        val current = sessionState.get()
        require(!current.revoked) { "SESSION_UNAUTHORIZED" }
        return current.account ?: session().accountKey(accountNamespace)
    }

    internal data class AttachmentAccess(val account: String, val generation: Long)

    internal suspend fun imageExportAccess(note: Note, item: JsonObject): AttachmentAccess {
        attachmentResource(note, item)
        require(item in note.attachments && item["type"]?.jsonPrimitive?.content?.matches(imageMimeType) == true)
        val account = attachmentAccount()
        val generation = sessionGeneration
        val access = AttachmentAccess(account, generation)
        checkAttachmentAccess(access)
        require(account.split('\u0000', limit = 3).getOrNull(1) == note.instanceId)
        return access
    }

    internal fun checkAttachmentAccess(access: AttachmentAccess) {
        val current = sessionState.get()
        if (attachmentCommitsPaused || current.revoked || current.generation != access.generation || current.account != access.account)
            throw CancellationException("Attachment session changed")
    }

    internal suspend fun <T> withAttachmentCommit(access: AttachmentAccess, action: () -> T): T = attachmentCommitLock.withLock {
        checkAttachmentAccess(access)
        action()
    }

    internal suspend fun pauseAttachmentCommits() = attachmentCommitLock.withLock { attachmentCommitsPaused = true }

    private suspend fun invalidateSession() {
        val previous = withContext(NonCancellable) { attachmentCommitLock.withLock { revokeLocalSession() } }
        previous.account?.let { onUnauthorized(it) }
    }

    private fun revokeLocalSession(clearAccount: Boolean = false) = sessionState.getAndUpdate {
        it.copy(account = if (clearAccount) null else it.account, identity = null, generation = it.generation + 1, revoked = true)
    }

    private fun sessionUnauthorized() = CoreException(401, ApiError("SESSION_UNAUTHORIZED"))

    var lastCapabilities: Capabilities? = null
        private set
    suspend fun capabilities(): Capabilities = CoreJson.decodeFromString<Capabilities>(send(HttpMethod.Get, "/capabilities"))
        .also { lastCapabilities = it }

    suspend fun claim(username: String, password: String, token: String) {
        val body = buildJsonObject {
            put("username", username)
            put("password", password)
            put("setup_token", token)
        }.toString()
        send(HttpMethod.Post, "/setup", body)
    }

    suspend fun changePassword(current: String, next: String) {
        val body = buildJsonObject { put("current_password", current); put("new_password", next) }.toString()
        authenticated(HttpMethod.Post, "/account/password", body, null)
        invalidateSession()
    }

    suspend fun trash(): List<Note> {
        val body = authenticated(HttpMethod.Get, "/trash", null, null)
        return CoreJson.decodeFromString<NotePage>(body).notes
    }

    suspend fun aiTokens(): List<AIToken> = CoreJson.decodeFromString<AITokens>(
        authenticated(HttpMethod.Get, "/ai/tokens", null, null),
    ).tokens

    suspend fun createAIToken(name: String, scopes: List<String>): String = CoreJson.decodeFromString<CreatedAIToken>(
        authenticated(HttpMethod.Post, "/ai/tokens", CoreJson.encodeToString(CreateAIToken(name, scopes)), null),
    ).token

    suspend fun revokeAIToken(id: String) {
        require(id.matches(Regex("[a-f0-9-]{36}")))
        authenticated(HttpMethod.Delete, "/ai/tokens/$id", null, null)
    }

    suspend fun aiRevisions(before: Long = 0): AIRevisions = CoreJson.decodeFromString<AIRevisions>(
        authenticated(HttpMethod.Get, if (before > 0) "/ai/revisions?before=$before" else "/ai/revisions", null, null),
    )

    suspend fun rollbackAI(input: AIRollback): AIRollbackResult = CoreJson.decodeFromString<AIRollbackResult>(
        authenticated(HttpMethod.Post, "/ai/revisions/rollback", CoreJson.encodeToString(input), null),
    )

    suspend fun restoreTrash(name: String) {
        authenticated(HttpMethod.Post, "/trash/${trashNoteId(name)}/restore", null, null)
    }

    suspend fun purgeTrash(name: String? = null) {
        val path = if (name == null) "/trash" else "/trash/${trashNoteId(name)}"
        authenticated(HttpMethod.Delete, path, null, null)
    }

    private fun trashNoteId(name: String): String = name.removePrefix("memos/").also {
        require(name.startsWith("memos/") && it.matches(Regex("[A-Za-z0-9_-]+")))
    }

    suspend fun previewDataImport(open: () -> InputStream, flomo: Boolean): DataImportReport {
        val identity = sessionLock.withLock { sessionState.get().identity ?: refreshSession() }
        val format = if (flomo) "flomo" else "auto"
        onRequest()
        val response = client.preparePost("$origin/api/app/v1/import/preview?format=$format") {
            timeout { requestTimeoutMillis = Long.MAX_VALUE }
            header(HttpHeaders.Origin, origin)
            header("X-CSRF-Token", identity.csrfToken)
            setBody(object : OutgoingContent.WriteChannelContent() {
                override val contentType = ContentType.Application.OctetStream
                override suspend fun writeTo(channel: ByteWriteChannel) = withContext(Dispatchers.IO) {
                    open().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            channel.writeFully(buffer, 0, count)
                        }
                    }
                }
            })
        }.execute { checkedTransferReply(it) }
        return CoreJson.decodeFromString(response)
    }

    suspend fun finishDataImport(id: String, keepBoth: Boolean, cancel: Boolean = false): DataImportReport? {
        val identity = sessionLock.withLock { sessionState.get().identity ?: refreshSession() }
        val action = if (cancel) "cancel" else "commit"
        val body = buildJsonObject { put("preview_id", id); put("keep_both", keepBoth) }.toString()
        onRequest()
        val response = client.preparePost("$origin/api/app/v1/import/$action") {
            timeout { requestTimeoutMillis = Long.MAX_VALUE }
            header(HttpHeaders.Origin, origin)
            header("X-CSRF-Token", identity.csrfToken)
            contentType(ContentType.Application.Json)
            setBody(body)
        }.execute { checkedTransferReply(it) }
        return if (cancel) null else CoreJson.decodeFromString<DataImportReport>(response)
    }

    suspend fun exportData(open: () -> OutputStream) {
        sessionLock.withLock { sessionState.get().identity ?: refreshSession() }
        val generation = sessionGeneration
        onRequest()
        client.prepareGet("$origin/api/app/v1/export") {
            timeout { requestTimeoutMillis = Long.MAX_VALUE }
        }.execute { response ->
            if (!response.status.isSuccess()) checkedTransferReply(response)
            val stream = response.bodyAsChannel()
            withContext(Dispatchers.IO) {
                open().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        if (!isSessionCurrent(generation)) throw CancellationException("Session changed")
                        val count = stream.readAvailable(buffer, 0, buffer.size)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }
        }
    }

    private suspend fun checkedTransferReply(response: io.ktor.client.statement.HttpResponse): String {
        if (response.status.value == 401) invalidateSession()
        val text = response.bodyAsText()
        if (!response.status.isSuccess()) {
            val detail = runCatching { CoreJson.decodeFromString<ErrorEnvelope>(text).error }
                .getOrElse { ApiError("HTTP_${response.status.value}") }
            throw CoreException(response.status.value, detail)
        }
        return text
    }

    suspend fun login(username: String, password: String): SessionIdentity = openSession("/session", buildJsonObject {
        put("username", username); put("password", password)
    }.toString())

    internal suspend fun exchangePairing(token: String): SessionIdentity =
        openSession("/pairing/exchange", buildJsonObject { put("token", token) }.toString())

    private suspend fun openSession(path: String, body: String): SessionIdentity = sessionLock.withLock {
        val before = sessionState.get()
        val next = CoreJson.decodeFromString<SessionIdentity>(send(HttpMethod.Post, path, body))
        require(next.csrfToken.isNotBlank() && next.instanceId.isNotBlank() && next.user.name.isNotBlank())
        if (!attachmentCommitLock.withLock {
                sessionState.compareAndSet(before, before.copy(account = next.accountKey(accountNamespace), identity = next,
                    generation = before.generation + 1, revoked = false))
            })
            throw sessionUnauthorized()
        next
    }

    suspend fun session(): SessionIdentity = sessionLock.withLock { refreshSession() }

    suspend fun boundedMap(): String? {
        sessionLock.withLock { sessionState.get().identity ?: refreshSession() }
        onRequest()
        return client.prepareGet("$origin/api/app/v1/map").execute { response ->
            if (response.status.value == 401) invalidateSession()
            if (!response.status.isSuccess()) return@execute null
            val bytes = ByteArray(8 * 1024 * 1024 + 1)
            val channel = response.bodyAsChannel()
            var size = 0
            while (size < bytes.size) {
                val count = channel.readAvailable(bytes, size, bytes.size - size)
                if (count < 0) break
                size += count
            }
            if (size < bytes.size) bytes.decodeToString(0, size) else null
        }
    }

    suspend fun syncNotes(cursor: String = "", limit: Int = 100): SyncNotesResponse {
        val query = buildString {
            append("/sync/notes?limit=")
            append(limit.coerceIn(1, 200))
            if (cursor.isNotEmpty()) {
                append("&cursor=")
                append(cursor.encodeURLQueryComponent(encodeFull = true))
            }
        }
        return CoreJson.decodeFromString(api(HttpMethod.Get, query))
    }

    private suspend fun refreshSession(): SessionIdentity {
        val before = sessionState.get()
        if (before.revoked) throw sessionUnauthorized()
        val next = withTimeout(CORE_REQUEST_TIMEOUT_MILLIS) {
            CoreJson.decodeFromString<SessionIdentity>(send(HttpMethod.Get, "/session"))
        }
        if (!isSessionCurrent(before.generation)) throw sessionUnauthorized()
        val key = next.accountKey(accountNamespace)
        if (before.account != null && before.account != key) {
            invalidateSession()
            throw IdentityChangedException()
        }
        if (!attachmentCommitLock.withLock { sessionState.compareAndSet(before, before.copy(account = key, identity = next)) })
            throw sessionUnauthorized()
        return next
    }

    suspend fun api(method: HttpMethod, path: String, body: String? = null, idempotencyKey: String? = null,
        reportFailure: Boolean = true): String {
        val started = epochMillis()
        return try { authenticated(method, path, body, idempotencyKey) } catch (error: Exception) {
            if (reportFailure && path != "/telemetry" && error !is CancellationException) onRequestFailure(started, error)
            throw error
        }
    }

    internal suspend fun patchNoteState(path: String, body: String, key: String, online: () -> Boolean): String {
        val started = epochMillis()
        return try { authenticated(HttpMethod.Patch, path, body, key, online) }
        catch (error: Exception) {
            if (error !is CancellationException) onRequestFailure(started, error)
            throw error
        }
    }

    private suspend fun authenticated(method: HttpMethod, path: String, body: String?, idempotencyKey: String?,
        online: (() -> Boolean)? = null): String {
        suspend fun preflight(previous: SessionIdentity? = null): SessionIdentity = try {
            sessionLock.withLock {
                sessionState.get().identity?.takeUnless { it.csrfToken == previous?.csrfToken } ?: refreshSession()
            }
        } catch (error: Exception) {
            if (online == null || error is CancellationException && !currentCoroutineContext().isActive) throw error
            throw StateRequestNotSent(error)
        }

        val current = preflight()
        try {
            return send(method, path, body, current.csrfToken, idempotencyKey, online = online)
        } catch (error: CoreException) {
            if (error.detail.code != "CSRF_REJECTED" || path == "/telemetry") throw error
            val refreshed = preflight(current)
            return send(method, path, body, refreshed.csrfToken, idempotencyKey, online = online)
        }
    }

    @Serializable
    private data class AttachmentUpload(val token: String, val filename: String, val type: String, val size: Long, val sha256: String)

    internal suspend fun uploadAttachment(file: StagedAttachment, open: () -> InputStream): String {
        val current = sessionLock.withLock { sessionState.get().identity ?: refreshSession() }
        val generation = sessionGeneration
        val boundary = "moerise-${newLocalId()}"
        val quoted = file.filename.replace("\"", "\\\"")
        val prefix = ("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$quoted\"\r\n" +
            "Content-Type: ${file.type}\r\n\r\n").encodeToByteArray()
        val suffix = "\r\n--$boundary--\r\n".encodeToByteArray()
        suspend fun sendUpload(identity: SessionIdentity): AttachmentUpload {
            onRequest()
            val response = client.preparePost("$origin/api/app/v1/attachments") {
                timeout { requestTimeoutMillis = Long.MAX_VALUE }
                header(HttpHeaders.Origin, origin)
                header("X-CSRF-Token", identity.csrfToken)
                setBody(object : OutgoingContent.WriteChannelContent() {
                    override val contentType = ContentType.MultiPart.FormData.withParameter("boundary", boundary)
                    override val contentLength = prefix.size + file.size + suffix.size
                    override suspend fun writeTo(channel: ByteWriteChannel) = withContext(Dispatchers.IO) {
                        channel.writeFully(prefix)
                        open().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                ensureActive()
                                if (!isSessionCurrent(generation)) throw CancellationException("Session changed")
                                val count = input.read(buffer)
                                if (count < 0) break
                                channel.writeFully(buffer, 0, count)
                            }
                        }
                        channel.writeFully(suffix)
                    }
                })
            }.execute { checkedTransferReply(it) }
            if (!isSessionCurrent(generation)) throw CancellationException("Session changed")
            return CoreJson.decodeFromString(response)
        }
        val uploaded = try { sendUpload(current) }
        catch (failure: CoreException) {
            if (failure.detail.code != "CSRF_REJECTED") throw failure
            sendUpload(session())
        }
        require(uploaded.filename == file.filename && uploaded.type == file.type && uploaded.size == file.size &&
            uploaded.sha256 == file.sha256 && uploaded.token.isNotBlank()) { "ATTACHMENT_CHANGED" }
        return uploaded.token
    }

    private fun attachmentResource(note: Note, attachment: JsonObject): String {
        require(noteResource.matches(note.name))
        val name = attachment["name"]?.jsonPrimitive?.content ?: error("INVALID_ATTACHMENT")
        require(attachmentResourceName.matches(name) &&
            note.attachments.any { it["name"]?.jsonPrimitive?.content == name })
        return name
    }

    suspend fun downloadAttachment(
        note: Note,
        attachment: JsonObject,
        onChunk: suspend (ByteArray, Int) -> Unit,
    ) = attachmentDownloads.withPermit {
        val name = attachmentResource(note, attachment)
        val current = sessionLock.withLock { sessionState.get().identity ?: refreshSession() }
        require(note.instanceId == current.instanceId)
        val path = "/notes/${note.name.removePrefix("memos/")}/attachments/${name.removePrefix("attachments/")}/content"
        onRequest()
        val generation = sessionGeneration
        client.prepareGet("$origin/api/app/v1$path") {
            timeout { requestTimeoutMillis = Long.MAX_VALUE }
        }.execute { response ->
            if (response.status.value == 401) invalidateSession()
            if (response.status.value !in 200..299) {
                val detail = runCatching { CoreJson.decodeFromString<ErrorEnvelope>(response.bodyAsText()).error }
                    .getOrElse { ApiError("HTTP_${response.status.value}") }
                throw CoreException(response.status.value, detail)
            }
            val length = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val count = channel.readAvailable(buffer, 0, buffer.size)
                if (count < 0) break
                if (count == 0) continue
                total += count
                if (!isSessionCurrent(generation)) throw CancellationException("Session changed")
                onChunk(buffer, count)
            }
            require(length == null || total == length) { "ATTACHMENT_DOWNLOAD_INCOMPLETE" }
        }
    }

    private suspend fun send(method: HttpMethod, path: String, body: String? = null, csrf: String? = null,
        idempotencyKey: String? = null, cookie: String? = null, online: (() -> Boolean)? = null): String {
        val started = TimeSource.Monotonic.markNow()
        val readOnly = method == HttpMethod.Get ||
            method == HttpMethod.Post && path == "/search"
        if (!readOnly) discardIdleHttpConnections(engine)
        if (online?.invoke() == false) throw StateRequestNotSent()
        try {
            return sendOnce(method, path, body, csrf, idempotencyKey, cookie)
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            val remaining = CORE_REQUEST_TIMEOUT_MILLIS - started.elapsedNow().inWholeMilliseconds
            // 只读请求遇到 EOF 时清除失效的空闲连接再重连；写操作不重放，两个请求共用时限。
            if (!readOnly || remaining <= 0 ||
                generateSequence<Throwable>(error) { it.cause }.take(5).none { it is EOFException }) throw error
            discardIdleHttpConnections(engine)
            return sendOnce(method, path, body, csrf, idempotencyKey, cookie, remaining)
        }
    }

    private suspend fun sendOnce(method: HttpMethod, path: String, body: String?, csrf: String?, idempotencyKey: String?, cookie: String?, timeoutMillis: Long = CORE_REQUEST_TIMEOUT_MILLIS): String {
        require(path.startsWith("/") && !path.startsWith("//") && '#' !in path)
        onRequest()
        try {
            return client.prepareRequest("$origin/api/app/v1$path") {
                this.method = method
                timeout { requestTimeoutMillis = timeoutMillis; socketTimeoutMillis = timeoutMillis }
                if (method != HttpMethod.Get && method != HttpMethod.Head) {
                    header(HttpHeaders.Origin, origin)
                    csrf?.let { header("X-CSRF-Token", it) }
                }
                idempotencyKey?.let { header("Idempotency-Key", it) }
                cookie?.let { header(HttpHeaders.Cookie, it) }
                if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
            }.execute { response ->
                if (response.status.value == 401) invalidateSession()
                val text = response.bodyAsText()
                if (response.status.value !in 200..299) {
                    val detail = runCatching { CoreJson.decodeFromString<ErrorEnvelope>(text).error }
                        .getOrElse { ApiError("HTTP_${response.status.value}") }
                    throw CoreException(response.status.value, detail)
                }
                text
            }
        } catch (error: IOException) {
            logClientFailure("${method.value} ${path.substringBefore('?').split('/')[1]}", error)
            throw error
        }
    }

    suspend fun clearLocalSession(): RemoteLogout {
        val csrf = attachmentCommitLock.withLock { revokeLocalSession(clearAccount = true).identity?.csrfToken }
        return RemoteLogout(cookies.detach()?.let(::renderCookieHeader), csrf)
    }

    suspend fun revokeSession(request: RemoteLogout) {
        check(request.cookie == null || request.csrf != null) { "REMOTE_LOGOUT_INCOMPLETE" }
        if (request.cookie != null && request.csrf != null) {
            send(HttpMethod.Delete, "/session", csrf = request.csrf, cookie = request.cookie)
        }
    }

    suspend fun logout() {
        revokeSession(clearLocalSession())
    }

    override fun close() {
        revokeLocalSession(clearAccount = true)
        client.close()
        engine.close()
        closeIdleHttpConnections(engine)
    }

    internal suspend fun retire() {
        withContext(NonCancellable + Dispatchers.IO) { attachmentCommitLock.withLock { close() } }
    }

    private companion object {
        val noteResource = Regex("^memos/[A-Za-z0-9_-]+$")
        val attachmentResourceName = Regex("^attachments/[A-Za-z0-9_-]+$")
        val imageMimeType = Regex("^image/[a-z0-9!#&^_.+-]+$")
    }
}
