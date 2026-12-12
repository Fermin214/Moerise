package io.github.fermin214.moerise.presentation

import android.content.ClipData
import android.content.Intent
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log
import android.graphics.BitmapFactory
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import io.github.fermin214.moerise.data.*
import io.github.fermin214.moerise.domain.Note
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

fun androidAttachmentFiles(context: android.content.Context) =
    AttachmentFiles(File(context.applicationContext.noBackupFilesDir, "attachments").absolutePath)

private val stagedImages = object : android.util.LruCache<Pair<String, String>, ImageBitmap>(12 * 1024 * 1024) {
    override fun sizeOf(key: Pair<String, String>, value: ImageBitmap): Int = value.width * value.height * 4
}

internal fun cachedStagedImage(file: StagedAttachment): ImageBitmap? = stagedImages.get(file.id to file.sha256)

internal suspend fun loadStagedImage(context: Context, file: StagedAttachment, target: Int = ATTACHMENT_THUMBNAIL_EDGE): ImageBitmap? {
    if (target == ATTACHMENT_THUMBNAIL_EDGE) cachedStagedImage(file)?.let { return it }
    return try {
        decodeProtectedImage(androidAttachmentFiles(context).original(file), target)?.also {
            if (target == ATTACHMENT_THUMBNAIL_EDGE) stagedImages.put(file.id to file.sha256, it)
        }
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        null
    }
}

private object OpenFileCache {
    val lock = Mutex()
    val epoch = AtomicLong()
    const val maximum = 256L * 1024 * 1024
    fun prune(parent: File, keep: File? = null) {
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        val folders = parent.listFiles().orEmpty().filter { it != keep }.sortedBy { it.lastModified() }
        folders.filter { it.lastModified() < cutoff }.forEach { it.deleteRecursively() }
        var total = parent.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        for (folder in folders.filter { it.exists() }) {
            if (total <= maximum) break
            val bytes = folder.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            if (folder.deleteRecursively()) total -= bytes
        }
    }
}

suspend fun clearAttachmentCache(context: android.content.Context) = withContext(Dispatchers.IO) {
    OpenFileCache.epoch.incrementAndGet()
    GalleryExports.clear(context.applicationContext) {
        ProtectedImageCache.clear(context.applicationContext)
        OpenFileCache.lock.withLock {
            check(File(context.applicationContext.cacheDir, "attachments").deleteRecursively()) { "LOCAL_REMOVE_FAILED" }
        }
    }
}

internal suspend fun recoverGalleryExports(context: Context) = withContext(Dispatchers.IO) {
    GalleryExports.recover(context.applicationContext)
}

internal suspend fun saveImageToGallery(context: Context, note: Note, item: JsonObject, core: CoreClient) {
    val cacheStamp = ProtectedImageCache.epoch.value
    val access = core.imageExportAccess(note, item)
    val mime = item.getValue("type").jsonPrimitive.content
    exportGalleryImage(context, item["filename"]?.jsonPrimitive?.content.orEmpty(), mime,
        checkAccess = {
            core.checkAttachmentAccess(access)
            if (cacheStamp != ProtectedImageCache.epoch.value) throw CancellationException("Attachment cache cleared")
        }, commit = { core.withAttachmentCommit(access, it) }) { output, checkCurrent ->
        val cached = ProtectedImageCache.openOriginal(context, core, access, note, item, cacheStamp)
        if (cached != null) cached.use { input -> copyGalleryImage(input, output, checkCurrent) }
        else core.downloadAttachment(note, item) { buffer, count ->
            checkCurrent()
            output.write(buffer, 0, count)
        }
    }
}

internal suspend fun saveImageToGallery(context: Context, file: StagedAttachment) {
    exportGalleryImage(context, file.filename, file.type) { output, checkCurrent ->
        androidAttachmentFiles(context).original(file).inputStream().use { input -> copyGalleryImage(input, output, checkCurrent) }
    }
}

private fun copyGalleryImage(input: InputStream, output: OutputStream, checkCurrent: () -> Unit) {
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        checkCurrent()
        output.write(buffer, 0, count)
    }
}

private suspend fun exportGalleryImage(context: Context, originalName: String, mime: String,
    checkAccess: () -> Unit = {}, commit: suspend (() -> Unit) -> Unit = { it() },
    writeOriginal: suspend (OutputStream, () -> Unit) -> Unit) {
    val stamp = GalleryExports.generation.get()
    val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "img"
    val filename = originalName.takeIf(::validFilename) ?: "Moerise.$extension"
    val temporary = "moerise-pending-${UUID.randomUUID()}.$extension"
    val app = context.applicationContext
    withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        fun current() {
            job.ensureActive()
            checkAccess()
            if (stamp != GalleryExports.generation.get()) throw CancellationException("Attachment cache cleared")
        }
        var uri: Uri? = null
        try {
            uri = GalleryExports.begin(app, temporary, mime, ::current)
            requireNotNull(app.contentResolver.openOutputStream(uri, "w")).use { output -> writeOriginal(output, ::current) }
            GalleryExports.publish(app, temporary, uri, filename, commit, ::current)
        } finally {
            withContext(NonCancellable) { GalleryExports.discard(app, temporary, uri) }
        }
    }
}

internal object GalleryExports {
    private val lock = Mutex()
    val generation = AtomicLong()
    private var clearing = 0
    private val active = mutableSetOf<String>()
    private val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    private val path = "${Environment.DIRECTORY_PICTURES}/Moerise/"
    private const val pending = MediaStore.Images.Media.IS_PENDING
    private const val name = MediaStore.Images.Media.DISPLAY_NAME
    private const val relative = MediaStore.Images.Media.RELATIVE_PATH
    private const val id = MediaStore.Images.Media._ID

    private fun records(context: Context) = context.getSharedPreferences("pending-gallery-exports", Context.MODE_PRIVATE)

    suspend fun recover(context: Context) = lock.withLock {
        recoverRecords(context)
    }

    suspend fun clear(context: Context, clearFiles: suspend () -> Unit) {
        lock.withLock { clearing++; generation.incrementAndGet() }
        try {
            lock.withLock { recoverRecords(context, includeActive = true) }
        } finally {
            try { clearFiles() }
            finally { withContext(NonCancellable) { lock.withLock { clearing-- } } }
        }
    }

    suspend fun begin(context: Context, temporary: String, mime: String, checkCurrent: () -> Unit): Uri = lock.withLock {
        if (clearing != 0) throw CancellationException("Attachment cache clearing")
        recoverRecords(context)
        checkCurrent()
        val ledger = records(context)
        check(ledger.edit().putString(temporary, "").commit())
        active += temporary
        val uri = requireNotNull(context.contentResolver.insert(collection, ContentValues().apply {
            put(name, temporary); put(relative, path); put(MediaStore.Images.Media.MIME_TYPE, mime); put(pending, 1)
        }))
        check(ledger.edit().putString(temporary, uri.toString()).commit())
        uri
    }

    suspend fun publish(context: Context, temporary: String, uri: Uri, filename: String, commit: suspend (() -> Unit) -> Unit,
        checkCurrent: () -> Unit) = lock.withLock {
        commit {
            checkCurrent()
            check(context.contentResolver.update(uri, ContentValues().apply {
                put(name, filename); put(pending, 0)
            }, null, null) == 1)
        }
        records(context).edit().remove(temporary).commit()
    }

    suspend fun discard(context: Context, temporary: String, uri: Uri?) = lock.withLock {
        active -= temporary
        val ledger = records(context)
        if (ledger.contains(temporary)) {
            removePending(context, temporary, uri ?: ledger.getString(temporary, null)?.takeIf(String::isNotBlank)?.let(Uri::parse))
            check(ledger.edit().remove(temporary).commit())
        }
    }

    private fun recoverRecords(context: Context, includeActive: Boolean = false) {
        val ledger = records(context)
        for ((temporary, stored) in ledger.all) {
            if (!includeActive && temporary in active) continue
            removePending(context, temporary, (stored as? String)?.takeIf(String::isNotBlank)?.let(Uri::parse))
            check(ledger.edit().remove(temporary).commit())
        }
    }

    @Suppress("DEPRECATION")
    private fun removePending(context: Context, temporary: String, uri: Uri?) {
        val resolver = context.contentResolver
        val filter = if (uri == null) "$pending=1 AND $relative=? AND $name=?" else "$pending=1"
        val pendingRows = requireNotNull(resolver.query(MediaStore.setIncludePending(uri ?: collection), arrayOf(id),
            filter, if (uri == null) arrayOf(path, temporary) else null, null)).use { rows ->
            buildList { while (rows.moveToNext()) add(ContentUris.withAppendedId(collection, rows.getLong(0))) }
        }
        for (row in pendingRows) check(resolver.delete(row, "$pending=1", null) == 1)
    }
}

internal suspend fun cacheAttachmentForOpening(
    context: android.content.Context, note: Note, item: JsonObject, core: CoreClient, filename: String,
): File {
    val cacheEpoch = OpenFileCache.epoch.get()
    val account = core.attachmentAccount()
    val file = withContext(Dispatchers.IO) {
        OpenFileCache.lock.withLock {
            if (cacheEpoch != OpenFileCache.epoch.get()) throw CancellationException("Account changed")
            val parent = File(context.cacheDir, "attachments").apply { mkdirs() }
            OpenFileCache.prune(parent)
            val identity = "$account\u0000${note.name}\u0000${note.sourceHash}\u0000${item["name"]}"
            val folder = File(parent, sha256(identity.encodeToByteArray())).apply { mkdirs() }
            val destination = File(folder, filename)
            if (!destination.exists()) {
                val temporary = File(folder, ".download")
                try {
                    temporary.outputStream().use { output ->
                        core.downloadAttachment(note, item) { bytes, count -> output.write(bytes, 0, count) }
                    }
                    if (cacheEpoch != OpenFileCache.epoch.get()) throw CancellationException("Account changed")
                    check(temporary.renameTo(destination))
                } finally { temporary.delete() }
            }
            folder.setLastModified(System.currentTimeMillis())
            OpenFileCache.prune(parent, folder)
            destination
        }
    }
    if (cacheEpoch != OpenFileCache.epoch.get() || core.attachmentAccountKey != account)
        throw CancellationException("Account changed")
    return file
}

@Composable
internal fun AttachmentPicker(mobile: MobileController): Pair<(DraftEntity) -> Unit, (String) -> Boolean> {
    val context = LocalContext.current.applicationContext
    var target by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    var returnedUris by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (target != null) {
            if (uris.isEmpty()) {
                target = null
                returnedUris = null
            } else returnedUris = ArrayList(uris.map(Uri::toString))
        }
    }
    LaunchedEffect(mobile, target, returnedUris) {
        val (account, id) = target ?: return@LaunchedEffect
        val uris = returnedUris?.map(Uri::parse) ?: return@LaunchedEffect
        val editor = mobile.awaitAttachmentTarget(account, id)
        target = null
        returnedUris = null
        editor?.attachmentScope?.launch { importAttachments(context, uris, mobile, editor, account, id) }
    }
    val pick: (DraftEntity) -> Unit = { draft ->
        val editor = mobile.attachmentTarget(draft.accountKey, draft.id)
        if (target == null && editor != null) {
            target = arrayListOf(draft.accountKey, draft.id)
            try { launcher.launch(arrayOf("*/*")) }
            catch (_: ActivityNotFoundException) {
                target = null
                editor.attachmentError("ATTACHMENT_READ_FAILED", draft.id)
            }
        }
    }
    return pick to { id -> target?.getOrNull(1) == id }
}

private suspend fun importAttachments(context: android.content.Context, uris: List<Uri>, mobile: MobileController,
    editor: EditorController, account: String, id: String) {
    if (!editor.importing(id, true)) return
    val files = androidAttachmentFiles(context)
    val staged = mutableListOf<StagedAttachment>()
    var accepted = false
    try {
        withContext(Dispatchers.IO) {
            for (uri in uris) {
                val resolver = context.contentResolver
                val reported = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
                val filename = reported?.takeIf(::validFilename) ?: "attachment"
                val type = resolver.getType(uri)?.lowercase()?.takeIf {
                    Regex("^[a-z0-9!#&^_.+-]+/[a-z0-9!#&^_.+-]+$").matches(it)
                } ?: "application/octet-stream"
                resolver.openInputStream(uri)?.use { input -> staged += files.stage(filename, type, input) }
                    ?: error("ATTACHMENT_READ_FAILED")
            }
        }
        accepted = mobile.attachmentTarget(account, id) === editor && editor.attach(account, id, staged)
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        editor.attachmentError(if (error is IllegalArgumentException) error.message ?: "ATTACHMENT_READ_FAILED" else "ATTACHMENT_READ_FAILED", id)
    } finally {
        if (!accepted) withContext(NonCancellable) { staged.forEach { runCatching { files.remove(it) } } }
        editor.importing(id, false)
    }
}

@Composable
fun OpenAttachmentButton(note: Note, item: JsonObject, core: CoreClient, strings: Strings,
    label: String? = null, textColor: Color = Color.Unspecified) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(note.name, note.sourceHash, item) { mutableStateOf(false) }
    var error by remember(note.name, note.sourceHash, item) { mutableStateOf<String?>(null) }
    val filename = item["filename"]?.jsonPrimitive?.content?.takeIf(::validFilename) ?: "attachment"
    TextButton(onClick = {
        if (!busy) scope.launch {
            busy = true
            error = null
            try {
                val file = cacheAttachmentForOpening(context, note, item, core, filename)
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
                context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, item["type"]?.jsonPrimitive?.content ?: "application/octet-stream")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    clipData = ClipData.newRawUri(filename, uri)
                })
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                Log.w("MoeriseAttachment", "open_failed=${failure.javaClass.simpleName}")
                error = if (failure is ActivityNotFoundException)
                    strings.text("没有可打开此类型文件的应用。", "No app is available to open this file type.")
                else strings.text("附件读取失败，请重试。", "Could not read the file. Try again.")
            } finally { busy = false }
        }
    }, enabled = !busy) { Text(if (busy) strings.text("下载中…", "Downloading…") else label ?: filename, color = textColor) }
    error?.let { Text(it) }
}

internal const val ATTACHMENT_THUMBNAIL_EDGE = 512
internal const val ATTACHMENT_PREVIEW_EDGE = 2048

internal suspend fun decodeProtectedImage(file: File, maximumEdge: Int): ImageBitmap? = withContext(Dispatchers.IO) {
    file.inputStream().use { input ->
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFileDescriptor(input.fd, null, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
        val options = BitmapFactory.Options().apply { inSampleSize = 1 }
        while (maxOf(bounds.outWidth, bounds.outHeight) / options.inSampleSize > maximumEdge) options.inSampleSize *= 2
        BitmapFactory.decodeFileDescriptor(input.fd, null, options)?.asImageBitmap()
    }
}
