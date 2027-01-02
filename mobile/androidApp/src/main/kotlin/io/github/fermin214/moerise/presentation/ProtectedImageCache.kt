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
import java.util.concurrent.ConcurrentHashMap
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
    data object CacheMiss : ProtectedImageResult
    data class Failed(val retryable: Boolean, val external: Boolean = false) : ProtectedImageResult
}

internal object ProtectedImageCache {
    private const val diskLimit = 512L * 1024 * 1024
    private const val dimsFilename = "dims.tsv"
    private val memory = object : LruCache<String, ImageBitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.asAndroidBitmap().allocationByteCount
    }
    private val ratios = ConcurrentHashMap<String, Float>()
    private val loadedRatioAccounts = ConcurrentHashMap.newKeySet<String>()
    private val lock = Mutex()
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val decoders = Semaphore(2)
    private class ImageLoad(
        val task: Deferred<ProtectedImageResult>,
        var retain: Boolean,
        val allowsNetwork: Boolean,
        var users: Int = 0,
    )
    private val loading = mutableMapOf<String, ImageLoad>()
    private val preparedRoots = mutableSetOf<File>()
    private val mutableEpoch = MutableStateFlow(0L)
    val epoch = mutableEpoch.asStateFlow()
    private val mutableRatiosVersion = MutableStateFlow(0L)
    val ratiosVersion = mutableRatiosVersion.asStateFlow()

    private fun key(account: String, note: Note, item: JsonObject) =
        "$account\u0000${note.name}\u0000${item["name"]?.jsonPrimitive?.content}\u0000${item["content_url"]?.jsonPrimitive?.content}"

    private fun accountDir(root: File, account: String) = File(root, sha256(account.encodeToByteArray()))

    private fun dimsDir(context: Context, account: String) =
        File(File(context.cacheDir, "image_dims"), sha256(account.encodeToByteArray()))

    private fun destination(root: File, account: String, id: String) =
        File(accountDir(root, account), sha256(id.encodeToByteArray()))

    private fun prepareRoot(root: File) {
        if (root in preparedRoots) return
        root.walkTopDown().filter { it.isFile && it.name.endsWith(".part") }.forEach {
            check(it.delete() || !it.exists()) { "LOCAL_REMOVE_FAILED" }
        }
        preparedRoots.add(root)
    }

    private fun ensureRatiosLoaded(context: Context, account: String) {
        if (account in loadedRatioAccounts) return
        val parsed = mutableMapOf<String, Float>()
        runCatching {
            val file = File(dimsDir(context, account), dimsFilename)
            if (file.isFile) {
                file.forEachLine { line ->
                    val tab = line.indexOf('\t')
                    if (tab <= 0) return@forEachLine
                    val hash = line.substring(0, tab)
                    val ratio = line.substring(tab + 1).toFloatOrNull()
                    if (ratio != null && ratio.isFinite() && ratio > 0f) {
                        parsed["$account:$hash"] = ratio
                    }
                }
            }
        }
        if (parsed.isNotEmpty()) {
            ratios.putAll(parsed)
            mutableRatiosVersion.value++
        }
        loadedRatioAccounts.add(account)
    }

    private fun recordRatio(context: Context, account: String, id: String, bitmap: ImageBitmap) {
        val h = bitmap.height
        val w = bitmap.width
        if (w <= 0 || h <= 0) return
        val ratio = w.toFloat() / h.toFloat()
        val hash = sha256(id.encodeToByteArray())
        val mapKey = "$account:$hash"
        val prev = ratios.put(mapKey, ratio)
        if (prev != null && kotlin.math.abs(prev - ratio) < 0.001f) return
        mutableRatiosVersion.value++
        runCatching {
            val dir = dimsDir(context, account)
            dir.mkdirs()
            File(dir, dimsFilename).appendText("$hash\t$ratio\n")
        }
    }

    fun peek(core: CoreClient?, note: Note, item: JsonObject, stamp: Long, accountKey: String? = null): ImageBitmap? {
        if (stamp != epoch.value) return null
        val account = core?.attachmentAccountKey ?: accountKey ?: return null
        return memory.get("${key(account, note, item)}:$ATTACHMENT_THUMBNAIL_EDGE")
    }

    fun peekRatio(context: Context, accountKey: String?, note: Note, item: JsonObject, stamp: Long): Float? {
        if (stamp != epoch.value || accountKey == null) return null
        val id = key(accountKey, note, item)
        val cachedBmp = memory.get("$id:$ATTACHMENT_THUMBNAIL_EDGE")
        if (cachedBmp != null && cachedBmp.height > 0) return cachedBmp.width.toFloat() / cachedBmp.height.toFloat()
        return ratios["$accountKey:${sha256(id.encodeToByteArray())}"]
    }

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
            ratios.clear()
            loadedRatioAccounts.clear()
            mutableRatiosVersion.value++
            check(File(context.cacheDir, "image_dims").deleteRecursively()) { "LOCAL_REMOVE_FAILED" }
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

    suspend fun preheatCachedOnly(
        context: Context,
        accountKey: String,
        notes: List<Note>,
        maxImages: Int = 6,
        budgetMs: Long = 150L,
    ) {
        val stamp = epoch.value
        withContext(Dispatchers.IO) {
            withTimeoutOrNull(budgetMs) {
                ensureRatiosLoaded(context, accountKey)
                var count = 0
                for (note in notes) {
                    for (item in note.attachments.filter(JsonObject::isImageAttachment)) {
                        if (count >= maxImages) return@withTimeoutOrNull
                        currentCoroutineContext().ensureActive()
                        if (peek(null, note, item, stamp, accountKey) == null) {
                            count++
                            runCatching { loadCachedOnly(context, accountKey, note, item, stamp, retain = false) }
                        }
                    }
                }
            }
        }
    }

    suspend fun loadCachedOnly(
        context: Context,
        accountKey: String,
        note: Note,
        item: JsonObject,
        stamp: Long,
        retain: Boolean = true,
        target: Int = ATTACHMENT_THUMBNAIL_EDGE,
    ): ProtectedImageResult = loadInternal(context, accountKey, null, note, item, stamp, allowNetwork = false, retain = retain, target = target)

    suspend fun load(
        context: Context,
        core: CoreClient,
        note: Note,
        item: JsonObject,
        stamp: Long,
        retain: Boolean = true,
        target: Int = ATTACHMENT_THUMBNAIL_EDGE,
    ): ProtectedImageResult {
        val account = try { core.attachmentAccount() }
        catch (error: Exception) {
            if (error is CancellationException && (error !is TimeoutCancellationException || !currentCoroutineContext().isActive)) throw error
            return failure(error)
        }
        return loadInternal(context, account, core, note, item, stamp, allowNetwork = true, retain = retain, target = target)
    }

    private suspend fun loadInternal(
        context: Context,
        account: String,
        core: CoreClient?,
        note: Note,
        item: JsonObject,
        stamp: Long,
        allowNetwork: Boolean,
        retain: Boolean,
        target: Int,
    ): ProtectedImageResult {
        if (account.split('\u0000').getOrNull(1) != note.instanceId) return ProtectedImageResult.Failed(false)
        val id = key(account, note, item)
        val loadKey = "$id:$target"
        val pending = lock.withLock {
            checkEpoch(stamp)
            memory.get(loadKey)?.let { return ProtectedImageResult.Loaded(it) }
            val existing = loading[loadKey]
            val entry = if (existing != null && (!allowNetwork || existing.allowsNetwork)) {
                existing
            } else {
                val created = ImageLoad(workers.async(start = CoroutineStart.LAZY) {
                    val job = coroutineContext[Job]
                    try {
                        fetch(context, core, note, item, account, id, stamp, target, allowNetwork)
                    } finally {
                        withContext(NonCancellable) {
                            lock.withLock { if (loading[loadKey]?.task === job) loading.remove(loadKey) }
                        }
                    }
                }, retain = retain, allowsNetwork = allowNetwork)
                loading[loadKey] = created
                created.task.start()
                created
            }
            entry.retain = entry.retain || retain
            entry.users++
            entry
        }
        try {
            return pending.task.await().also {
                if (core != null) checkEpoch(stamp, core, account) else checkEpoch(stamp)
            }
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

    private suspend fun fetch(
        context: Context,
        core: CoreClient?,
        note: Note,
        item: JsonObject,
        account: String,
        id: String,
        stamp: Long,
        target: Int,
        allowNetwork: Boolean,
    ): ProtectedImageResult = decoders.withPermit {
        val root = File(context.cacheDir, "image_cache")
        val destination = destination(root, account, id)
        var temporary: File? = null
        try {
            val cached = lock.withLock {
                if (core != null) checkEpoch(stamp, core, account) else checkEpoch(stamp)
                prepareRoot(root)
                destination.takeIf { it.isFile && it.length() > 0 }?.also { it.setLastModified(System.currentTimeMillis()) }
            }
            val bitmap = cached?.let { runCatching { decodeProtectedImage(it, target) }.getOrElse { error ->
                if (error is CancellationException) throw error
                null
            } } ?: run {
                if (!allowNetwork || core == null) return@withPermit ProtectedImageResult.CacheMiss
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
                if (core != null) checkEpoch(stamp, core, account) else checkEpoch(stamp)
                recordRatio(context, account, id, bitmap)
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
        if (core.attachmentAccountKey != account) throw CancellationException("Attachment account changed")
    }

    private fun prune(root: File, keep: File, incoming: Long) {
        val files = root.walkTopDown().filter { it.isFile && it != keep && !it.name.endsWith(".part") && it.name != dimsFilename }
            .sortedBy { it.lastModified() }.toList()
        var total = files.sumOf { it.length() } + incoming
        for (file in files) {
            if (total <= diskLimit) break
            val size = file.length()
            if (file.delete()) total -= size
        }
    }

    private fun failure(error: Exception) = ProtectedImageResult.Failed(
        retryable = !(error is CoreException && error.status in setOf(401, 403, 404)),
        external = error is CoreException && error.status == 415,
    )
}
