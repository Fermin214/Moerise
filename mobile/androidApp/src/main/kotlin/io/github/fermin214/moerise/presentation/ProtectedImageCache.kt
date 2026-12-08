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
    private const val diskLimit = 512L * 1024 * 1024
    private val memory = object : LruCache<String, ImageBitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.asAndroidBitmap().allocationByteCount
    }
    private val lock = Mutex()
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val decoders = Semaphore(2)
    private class ImageLoad(val task: Deferred<ProtectedImageResult>, var retain: Boolean, var users: Int = 0)
    private val loading = mutableMapOf<String, ImageLoad>()
    private val preparedRoots = mutableSetOf<File>()
    private val mutableEpoch = MutableStateFlow(0L)
    val epoch = mutableEpoch.asStateFlow()

    private fun key(account: String, note: Note, item: JsonObject) =
        "$account\u0000${note.name}\u0000${item["name"]?.jsonPrimitive?.content}\u0000${item["content_url"]?.jsonPrimitive?.content}"

    private fun destination(root: File, account: String, id: String) =
        File(File(root, sha256(account.encodeToByteArray())), sha256(id.encodeToByteArray()))

    private fun prepareRoot(root: File) {
        if (root in preparedRoots) return
        root.walkTopDown().filter { it.isFile && it.name.endsWith(".part") }.forEach {
            check(it.delete() || !it.exists()) { "LOCAL_REMOVE_FAILED" }
        }
        preparedRoots.add(root)
    }

    fun peek(core: CoreClient, note: Note, item: JsonObject, stamp: Long): ImageBitmap? =
        core.attachmentAccountKey?.let { memory.get("${key(it, note, item)}:$ATTACHMENT_THUMBNAIL_EDGE") }?.takeIf { stamp == epoch.value }

    suspend fun openOriginal(context: Context, core: CoreClient, access: CoreClient.AttachmentAccess,
        note: Note, item: JsonObject, stamp: Long) = lock.withLock {
        checkEpoch(stamp)
        core.checkAttachmentAccess(access)
        val root = File(context.cacheDir, "image_cache")
        prepareRoot(root)
        val file = destination(root, access.account, key(access.account, note, item))
        file.takeIf { it.isFile && it.length() > 0 }?.also { it.setLastModified(System.currentTimeMillis()) }?.inputStream()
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
        retain: Boolean = true, target: Int = ATTACHMENT_THUMBNAIL_EDGE): ProtectedImageResult {
        val account = try { core.attachmentAccount() }
        catch (error: Exception) {
            if (error is CancellationException && (error !is TimeoutCancellationException || !currentCoroutineContext().isActive)) throw error
            return failure(error)
        }
        if (account.split('\u0000').getOrNull(1) != note.instanceId) return ProtectedImageResult.Failed(false)
        val id = key(account, note, item)
        val loadKey = "$id:$target"
        val pending = lock.withLock {
            checkEpoch(stamp)
            memory.get(loadKey)?.let { return ProtectedImageResult.Loaded(it) }
            val entry = loading[loadKey] ?: ImageLoad(workers.async(start = CoroutineStart.LAZY) {
                val job = coroutineContext[Job]
                try {
                    fetch(context, core, note, item, account, id, stamp, target)
                } finally {
                    withContext(NonCancellable) {
                        lock.withLock { if (loading[loadKey]?.task === job) loading.remove(loadKey) }
                    }
                }
            }, retain).also { loading[loadKey] = it; it.task.start() }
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
                    if (loading[loadKey] === pending && pending.users == 0 && !pending.retain) {
                        loading.remove(loadKey)
                        pending.task.cancel()
                    }
                }
            }
        }
    }

    private suspend fun fetch(context: Context, core: CoreClient, note: Note, item: JsonObject, account: String,
        id: String, stamp: Long, target: Int): ProtectedImageResult = decoders.withPermit {
        val root = File(context.cacheDir, "image_cache")
        val destination = destination(root, account, id)
        var temporary: File? = null
        try {
            val cached = lock.withLock {
                checkEpoch(stamp, core, account)
                prepareRoot(root)
                destination.takeIf { it.isFile && it.length() > 0 }?.also { it.setLastModified(System.currentTimeMillis()) }
            }
            val bitmap = cached?.let { runCatching { decodeProtectedImage(it, target) }.getOrElse { error ->
                if (error is CancellationException) throw error
                null
            } } ?: run {
                val staged = lock.withLock {
                    checkEpoch(stamp, core, account)
                    destination.parentFile?.mkdirs()
                    File.createTempFile("download-", ".part", destination.parentFile).also { temporary = it }
                }
                staged.outputStream().use { output ->
                    core.downloadAttachment(note, item) { buffer, count -> output.write(buffer, 0, count) }
                }
                val decoded = decodeProtectedImage(staged, target)
                    ?: return@withPermit ProtectedImageResult.Failed(false, external = true)
                lock.withLock {
                    checkEpoch(stamp, core, account)
                    if (staged.length() <= diskLimit) {
                        prune(root, destination, staged.length())
                        if (staged.renameTo(destination)) destination.setLastModified(System.currentTimeMillis())
                    }
                }
                decoded
            }
            lock.withLock {
                currentCoroutineContext().ensureActive()
                checkEpoch(stamp, core, account)
                if (target == ATTACHMENT_THUMBNAIL_EDGE) memory.put("$id:$target", bitmap)
            }
            ProtectedImageResult.Loaded(bitmap)
        } catch (error: Exception) {
            if (error is CancellationException && (error !is TimeoutCancellationException || !currentCoroutineContext().isActive)) throw error
            failure(error)
        } finally { temporary?.delete() }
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
    })

    private fun prune(root: File, replaced: File, incoming: Long) {
        val files = root.walkTopDown().filter { it.isFile && it != replaced && !it.name.endsWith(".part") }.toList()
        var total = files.sumOf { it.length() }
        for (file in files.sortedBy { it.lastModified() }) {
            if (total + incoming <= diskLimit) break
            val length = file.length()
            if (file.delete()) total -= length
        }
        check(total + incoming <= diskLimit)
    }
}
