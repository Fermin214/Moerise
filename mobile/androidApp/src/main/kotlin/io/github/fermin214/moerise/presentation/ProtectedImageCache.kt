package io.github.fermin214.moerise.presentation

import android.content.Context
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import io.github.fermin214.moerise.data.CoreClient
import io.github.fermin214.moerise.data.sha256
import io.github.fermin214.moerise.domain.CoreException
import io.github.fermin214.moerise.domain.Note
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*

internal sealed interface ProtectedImageResult {
    data class Loaded(val bitmap: ImageBitmap) : ProtectedImageResult
    data class Failed(val retryable: Boolean, val external: Boolean = false) : ProtectedImageResult
}

internal object ProtectedImageCache {
    private const val inlineLimit = 8 * 1024 * 1024
    private const val diskLimit = 128L * 1024 * 1024
    private val memory = object : LruCache<String, ImageBitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.asAndroidBitmap().allocationByteCount
    }
    private val lock = Mutex()
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val decoders = Semaphore(2)
    private class ImageLoad(val task: Deferred<ProtectedImageResult>, var retain: Boolean, var users: Int = 0)
    private val loading = mutableMapOf<String, ImageLoad>()
    private val mutableEpoch = MutableStateFlow(0L)
    val epoch = mutableEpoch.asStateFlow()

    private fun key(account: String, note: Note, item: JsonObject) =
        "$account\u0000${note.name}\u0000${item["name"]?.jsonPrimitive?.content}\u0000${item["content_url"]?.jsonPrimitive?.content}"

    private fun destination(root: File, account: String, id: String) =
        File(File(root, sha256(account.encodeToByteArray())), sha256(id.encodeToByteArray()))

    fun peek(core: CoreClient, note: Note, item: JsonObject, stamp: Long): ImageBitmap? =
        core.attachmentAccountKey?.let { memory.get(key(it, note, item)) }?.takeIf { stamp == epoch.value }

    suspend fun openOriginal(context: Context, core: CoreClient, access: CoreClient.AttachmentAccess,
        note: Note, item: JsonObject, stamp: Long) = lock.withLock {
        checkEpoch(stamp)
        core.checkAttachmentAccess(access)
        val file = destination(File(context.cacheDir, "image_cache"), access.account, key(access.account, note, item))
        file.takeIf { it.length() in 1..inlineLimit.toLong() }?.inputStream()
    }

    suspend fun clear(context: Context) = withContext(Dispatchers.IO) {
        lock.withLock {
            mutableEpoch.value++
            loading.values.forEach { it.task.cancel() }
            loading.clear()
            memory.evictAll()
            check(File(context.cacheDir, "image_cache").deleteRecursively()) { "LOCAL_REMOVE_FAILED" }
        }
    }

    suspend fun preheat(context: Context, core: CoreClient, notes: List<Note>) {
        val stamp = epoch.value
        for (note in notes) for (item in note.attachments.filter(JsonObject::isImageAttachment)) {
            currentCoroutineContext().ensureActive()
            try {
                if (peek(core, note, item, stamp) == null) load(context, core, note, item, stamp, retain = false)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
            }
        }
    }

    suspend fun load(context: Context, core: CoreClient, note: Note, item: JsonObject, stamp: Long,
        retain: Boolean = true): ProtectedImageResult {
        if ((item["size"]?.jsonPrimitive?.longOrNull ?: 0L) > inlineLimit) return ProtectedImageResult.Failed(false, external = true)
        val account = try { core.attachmentAccount() }
        catch (error: Exception) {
            if (error is CancellationException && (error !is TimeoutCancellationException || !currentCoroutineContext().isActive)) throw error
            return failure(error)
        }
        if (account.split('\u0000').getOrNull(1) != note.instanceId) return ProtectedImageResult.Failed(false)
        val id = key(account, note, item)
        val pending = lock.withLock {
            checkEpoch(stamp)
            memory.get(id)?.let { return ProtectedImageResult.Loaded(it) }
            val entry = loading[id] ?: ImageLoad(workers.async(start = CoroutineStart.LAZY) {
                val job = coroutineContext[Job]
                try {
                    fetch(context, core, note, item, account, id, stamp)
                } finally {
                    withContext(NonCancellable) {
                        lock.withLock { if (loading[id]?.task === job) loading.remove(id) }
                    }
                }
            }, retain).also { loading[id] = it; it.task.start() }
            entry.retain = entry.retain || retain
            entry.users++
            entry
        }
        try {
            return pending.task.await().also { checkEpoch(stamp, core, account) }
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    pending.users--
                    if (loading[id] === pending && pending.users == 0 && !pending.retain) {
                        loading.remove(id)
                        pending.task.cancel()
                    }
                }
            }
        }
    }

    private suspend fun fetch(context: Context, core: CoreClient, note: Note, item: JsonObject, account: String,
        id: String, stamp: Long): ProtectedImageResult = decoders.withPermit {
        val root = File(context.cacheDir, "image_cache")
        val destination = destination(root, account, id)
        try {
            val cached = lock.withLock {
                checkEpoch(stamp, core, account)
                runCatching { destination.takeIf { it.length() in 1..inlineLimit.toLong() }?.readBytes() }.getOrNull()
            }
            val decoded = cached?.let { decodeProtectedImage(it) }
            val bytes = if (decoded == null) core.attachmentBytes(note, item, inlineLimit) else cached
            val bitmap = decoded ?: decodeProtectedImage(requireNotNull(bytes)) ?: return@withPermit ProtectedImageResult.Failed(false, external = true)
            lock.withLock {
                currentCoroutineContext().ensureActive()
                checkEpoch(stamp, core, account)
                if (decoded == null) runCatching {
                    destination.parentFile?.mkdirs()
                    val temporary = File(destination.parentFile, "${destination.name}.part")
                    try {
                        val image = requireNotNull(bytes)
                        prune(root, destination, image.size)
                        temporary.writeBytes(image)
                        check(temporary.renameTo(destination))
                    } finally { temporary.delete() }
                }
                destination.setLastModified(System.currentTimeMillis())
                memory.put(id, bitmap)
            }
            ProtectedImageResult.Loaded(bitmap)
        } catch (error: Exception) {
            if (error is CancellationException && (error !is TimeoutCancellationException || !currentCoroutineContext().isActive)) throw error
            failure(error)
        }
    }

    private fun checkEpoch(stamp: Long) {
        if (stamp != epoch.value) throw CancellationException("Image cache cleared")
    }

    private fun checkEpoch(stamp: Long, core: CoreClient, account: String) {
        checkEpoch(stamp)
        if (core.attachmentAccountKey != account) throw CancellationException("Image account changed")
    }

    private fun failure(error: Exception) = ProtectedImageResult.Failed(when (error) {
        is CoreException -> error.status == 408 || error.status == 429 || error.status >= 500
        is IllegalArgumentException -> error.message == "ATTACHMENT_DOWNLOAD_INCOMPLETE"
        else -> true
    }, external = error is IllegalArgumentException && error.message == "ATTACHMENT_DOWNLOAD_TOO_LARGE")

    private fun prune(root: File, keep: File, incoming: Int) {
        val files = root.walkTopDown().filter { it.isFile }.toList()
        var total = files.sumOf { it.length() }
        for (file in files.filter { it != keep }.sortedBy { it.lastModified() }) {
            if (total + incoming <= diskLimit) break
            val length = file.length()
            if (file.delete()) total -= length
        }
        check(total + incoming <= diskLimit)
    }
}
