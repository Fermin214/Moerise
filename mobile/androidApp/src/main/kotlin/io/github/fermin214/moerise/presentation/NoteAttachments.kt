package io.github.fermin214.moerise.presentation

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.fermin214.moerise.data.AttachmentEdits
import io.github.fermin214.moerise.data.CoreClient
import io.github.fermin214.moerise.data.StagedAttachment
import io.github.fermin214.moerise.domain.Note
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

internal fun JsonObject.isImageAttachment() = (this["type"] as? JsonPrimitive)?.contentOrNull?.startsWith("image/") == true

internal class LightboxItem(
    val id: String,
    val filename: String,
    val thumbnail: () -> ImageBitmap?,
    val loadFull: suspend () -> ProtectedImageResult,
    val saveToGallery: suspend () -> Unit,
    val canSave: Boolean = true,
)

internal data class GallerySelection(val index: Int, val bitmap: ImageBitmap?)

private fun stagedLightboxItem(context: Context, file: StagedAttachment) = LightboxItem(
    id = file.id, filename = file.filename, thumbnail = { cachedStagedImage(file) },
    loadFull = { loadStagedImage(context, file, ATTACHMENT_PREVIEW_EDGE)?.let { ProtectedImageResult.Loaded(it) }
        ?: ProtectedImageResult.Failed(retryable = false) },
    saveToGallery = { saveImageToGallery(context, file) },
)

private fun protectedLightboxItem(context: Context, core: CoreClient?, note: Note, item: JsonObject, epoch: Long,
    strings: Strings, accountKey: String? = null) = LightboxItem(
    id = item["name"]?.jsonPrimitive?.content ?: item.toString(),
    filename = item["filename"]?.jsonPrimitive?.content ?: strings.text("图片", "Image"),
    thumbnail = { ProtectedImageCache.peek(core, note, item, epoch, accountKey) },
    loadFull = {
        when {
            core != null -> ProtectedImageCache.load(context, core, note, item, epoch, target = ATTACHMENT_PREVIEW_EDGE)
            accountKey != null -> ProtectedImageCache.loadCachedOnly(context, accountKey, note, item, epoch, target = ATTACHMENT_PREVIEW_EDGE)
            else -> ProtectedImageResult.Failed(retryable = true)
        }
    },
    saveToGallery = {
        val active = requireNotNull(core) { "NETWORK_ERROR" }
        saveImageToGallery(context, note, item, active)
    },
    canSave = core != null,
)

@Composable
fun NoteAttachments(
    note: Note?,
    core: CoreClient?,
    strings: Strings,
    staged: List<StagedAttachment> = emptyList(),
    accountKey: String? = null,
) {
    val effectiveAccount = core?.attachmentAccountKey ?: accountKey
    val hasRemoteAccess = core != null || effectiveAccount != null
    val remote = if (hasRemoteAccess) note?.attachments.orEmpty() else emptyList()
    if (remote.isEmpty() && staged.isEmpty()) return
    val (remoteImages, remoteFiles) = remote.partition(JsonObject::isImageAttachment)
    val (localImages, localFiles) = staged.partition { it.type.startsWith("image/") }
    val context = LocalContext.current.applicationContext
    val epoch by ProtectedImageCache.epoch.collectAsState()
    val gallery = remember(effectiveAccount, core != null, note?.instanceId, note?.name, remoteImages, localImages, epoch, strings) {
        buildList {
            if (note != null && hasRemoteAccess) remoteImages.forEach { add(protectedLightboxItem(context, core, note, it, epoch, strings, effectiveAccount)) }
            localImages.forEach { add(stagedLightboxItem(context, it)) }
        }
    }
    var selectedId by remember(effectiveAccount, note?.instanceId, note?.name, epoch) { mutableStateOf<String?>(null) }
    var selectedBitmap by remember(effectiveAccount, note?.instanceId, note?.name, epoch) { mutableStateOf<ImageBitmap?>(null) }
    val selection = remember(gallery, selectedId, selectedBitmap) {
        val id = selectedId ?: return@remember null
        val index = gallery.indexOfFirst { it.id == id }
        if (index >= 0) GallerySelection(index, selectedBitmap) else null
    }
    val image: @Composable (Int, Modifier, Boolean) -> Unit = { index, modifier, square ->
        val onPreview: (ImageBitmap?) -> Unit = {
            selectedId = gallery.getOrNull(index)?.id
            selectedBitmap = it
        }
        if (index < remoteImages.size && note != null && hasRemoteAccess) {
            val item = remoteImages[index]
            ProtectedAttachmentImage(note, item, core, strings, modifier, square, onPreview = onPreview, accountKey = effectiveAccount)
        } else {
            val item = localImages[index - remoteImages.size]
            key(item.id, item.sha256) { StagedAttachmentImage(item, modifier, square, onPreview) }
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (gallery.size == 1) image(0, Modifier.align(Alignment.Start).testTag("note_single_image"), false)
        if (gallery.size > 1) {
            val columns = if (gallery.size == 2) 2 else 3
            Column(Modifier.align(Alignment.Start).widthIn(max = 360.dp).fillMaxWidth().testTag("note_image_grid"),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                gallery.indices.chunked(columns).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (index in row) image(index, Modifier.weight(1f), true)
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
        if (note != null && core != null) for (item in remoteFiles) key(item["name"]) { OpenAttachmentButton(note, item, core, strings) }
        for (item in localFiles) key(item.id) { AttachmentLabel(item.filename) }
    }
    selection?.let { ImageGalleryDialog(gallery, it, strings) { selectedId = null; selectedBitmap = null } }
}

@Composable
internal fun ComposerAttachmentPreviews(note: Note?, core: CoreClient?, edits: AttachmentEdits, strings: Strings,
    enabled: Boolean, onRemove: (String) -> Unit, onToggleRemoval: (String) -> Unit, onLightbox: (Boolean) -> Unit) {
    val context = LocalContext.current.applicationContext
    val epoch by ProtectedImageCache.epoch.collectAsState()
    val remote = if (core != null) note?.attachments.orEmpty().filter { it.isImageAttachment() } else emptyList()
    val staged = edits.staged.filter { it.type.startsWith("image/") }
    val gallery = remember(core, note?.instanceId, note?.name, remote, staged, epoch, strings) {
        buildList {
            if (note != null && core != null) remote.forEach { add(protectedLightboxItem(context, core, note, it, epoch, strings)) }
            staged.forEach { add(stagedLightboxItem(context, it)) }
        }
    }
    var selection by remember(gallery) { mutableStateOf<GallerySelection?>(null) }
    val closeObserver by rememberUpdatedState(onLightbox)
    val open = selection
    if (open != null) {
        DisposableEffect(Unit) { onDispose { closeObserver(false) } }
        ImageGalleryDialog(gallery, open, strings) { selection = null }
    }
    if (gallery.isEmpty()) return
    LazyRow(Modifier.fillMaxWidth().testTag("composer_image_strip"), contentPadding = PaddingValues(bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        itemsIndexed(gallery, key = { index, item -> (if (index < remote.size) "remote:" else "staged:") + item.id }) { index, item ->
            val existing = remote.getOrNull(index)
            val removed = existing != null && item.id in edits.removed
            val onPreview: (ImageBitmap?) -> Unit = {
                onLightbox(true)
                selection = GallerySelection(index, it)
            }
            Box(Modifier.size(64.dp, 78.dp)) {
                val thumbnail = Modifier.align(Alignment.BottomCenter).size(64.dp).alpha(if (removed) .38f else 1f)
                if (existing != null && note != null && core != null) {
                    ProtectedAttachmentImage(note, existing, core, strings, thumbnail, square = true, onPreview = onPreview, compact = true)
                } else StagedAttachmentImage(staged[index - remote.size], thumbnail, square = true, onPreview = onPreview, compact = true)
                Box(Modifier.align(Alignment.TopEnd).size(44.dp).clickable(enabled = enabled, role = Role.Button) {
                    if (existing == null) onRemove(item.id) else onToggleRemoval(item.id)
                }.semantics { contentDescription = if (removed) strings.text("恢复附件 ", "Restore attachment ") + item.filename
                    else strings.text("移除附件 ", "Remove attachment ") + item.filename }) {
                    Box(Modifier.align(Alignment.TopEnd).padding(top = 16.dp, end = 2.dp).size(22.dp)
                        .background(Color.Black.copy(alpha = if (enabled) .76f else .45f), CircleShape), contentAlignment = Alignment.Center) {
                        WebIcon(if (removed) WebIcon.Check else WebIcon.Close, modifier = Modifier.size(14.dp), tint = MoeriseColors.OnImageOverlay)
                    }
                }
            }
        }
    }
}

@Composable
private fun AttachmentLabel(filename: String, modifier: Modifier = Modifier) {
    Text(filename, modifier.padding(horizontal = 6.dp, vertical = 4.dp), color = MoeriseColors.Muted,
        maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
}

@Composable
private fun StagedAttachmentImage(item: StagedAttachment, modifier: Modifier, square: Boolean,
    onPreview: (ImageBitmap?) -> Unit, compact: Boolean = false) {
    val context = LocalContext.current.applicationContext
    var bitmap by remember { mutableStateOf(cachedStagedImage(item)) }
    var loading by remember { mutableStateOf(bitmap == null) }
    LaunchedEffect(item) {
        if (bitmap == null) bitmap = loadStagedImage(context, item)
        loading = false
    }
    val image = bitmap
    when {
        image != null -> AttachmentThumbnail(image, item.filename, modifier, square, onPreview = onPreview)
        loading -> AttachmentPlaceholder(modifier, square)
        compact -> CompactImageFallback(item.filename, modifier, onPreview)
        else -> AttachmentLabel(item.filename, modifier)
    }
}

@Composable
private fun AttachmentPlaceholder(modifier: Modifier, square: Boolean, placement: Modifier = Modifier, ratio: Float? = null) {
    val shape = RoundedCornerShape(8.dp)
    if (square) {
        Box(modifier.widthIn(max = 320.dp).fillMaxWidth().aspectRatio(1f)
            .clip(shape).background(MoeriseColors.Paper).border(0.5.dp, MoeriseColors.ImageBorder, shape).then(placement))
    } else if (ratio != null && ratio.isFinite() && ratio > 0f) {
        BoxWithConstraints(modifier.widthIn(max = 320.dp).fillMaxWidth(), contentAlignment = Alignment.TopStart) {
            val imageWidth = minOf(maxWidth, (220 * ratio).dp)
            Box(Modifier.width(imageWidth).height((imageWidth / ratio).coerceIn(96.dp, 220.dp))
                .clip(shape).background(MoeriseColors.Paper).border(0.5.dp, MoeriseColors.ImageBorder, shape).then(placement))
        }
    } else {
        Box(modifier.widthIn(max = 320.dp).fillMaxWidth().height(112.dp)
            .clip(shape).background(MoeriseColors.Line).then(placement))
    }
}

@Composable
private fun CompactImageFallback(filename: String, modifier: Modifier, onPreview: (ImageBitmap?) -> Unit) {
    Box(modifier.clip(RoundedCornerShape(8.dp)).background(MoeriseColors.Line).clickable { onPreview(null) },
        contentAlignment = Alignment.Center) { AttachmentLabel(filename) }
}

@Composable
private fun AttachmentThumbnail(bitmap: ImageBitmap, filename: String, modifier: Modifier, square: Boolean,
    onRatio: ((Float) -> Unit)? = null, onPreview: (ImageBitmap) -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    BoxWithConstraints(modifier.widthIn(max = 320.dp).fillMaxWidth(), contentAlignment = Alignment.TopStart) {
        val ratio = bitmap.width.toFloat() / bitmap.height
        if (onRatio != null) SideEffect { onRatio(ratio) }
        val imageWidth = minOf(maxWidth, (220 * ratio).dp)
        val size = if (square) Modifier.fillMaxWidth().aspectRatio(1f)
            else Modifier.width(imageWidth).height((imageWidth / ratio).coerceIn(96.dp, 220.dp))
        Image(bitmap, filename, size.clip(shape).background(MoeriseColors.Paper)
            .border(0.5.dp, MoeriseColors.ImageBorder, shape)
            .clickable { onPreview(bitmap) }.testTag("decoded_attachment_image"),
            contentScale = if (square) ContentScale.Crop else ContentScale.Fit)
    }
}

@Composable
internal fun ProtectedAttachmentImage(note: Note, item: JsonObject, core: CoreClient?, strings: Strings,
    modifier: Modifier = Modifier, square: Boolean = false, onRatio: ((Float) -> Unit)? = null,
    onPreview: ((ImageBitmap?) -> Unit)? = null, compact: Boolean = false, accountKey: String? = null) {
    val context = LocalContext.current.applicationContext
    val epoch by ProtectedImageCache.epoch.collectAsState()
    val ratiosVersion by ProtectedImageCache.ratiosVersion.collectAsState()
    val effectiveAccount = core?.attachmentAccountKey ?: accountKey
    val canFetchRemote = core != null
    key(epoch, effectiveAccount, note.instanceId, note.name, item["name"], item["content_url"]) {
        var retry by remember { mutableIntStateOf(0) }
        var visible by remember { mutableStateOf(false) }
        val persistedRatio = remember(epoch, ratiosVersion, effectiveAccount, note.name, item["name"]) {
            ProtectedImageCache.peekRatio(context, effectiveAccount, note, item, epoch)
        }
        var result by remember {
            mutableStateOf<ProtectedImageResult?>(
                ProtectedImageCache.peek(core, note, item, epoch, effectiveAccount)?.let { ProtectedImageResult.Loaded(it) }
            )
        }
        LaunchedEffect(visible, retry, canFetchRemote) {
            if (visible && result !is ProtectedImageResult.Loaded) {
                result = when {
                    core != null -> ProtectedImageCache.load(context, core, note, item, epoch)
                    effectiveAccount != null -> ProtectedImageCache.loadCachedOnly(context, effectiveAccount, note, item, epoch)
                    else -> null
                }
            }
        }
        val shape = RoundedCornerShape(8.dp)
        val width = modifier.widthIn(max = 320.dp)
        val filename = item["filename"]?.jsonPrimitive?.content ?: strings.text("图片", "Image")
        val externalLabel = strings.text("外部打开", "Open externally")
        var selection by remember { mutableStateOf<GallerySelection?>(null) }
        val preview = onPreview ?: { bitmap: ImageBitmap? ->
            val index = note.attachments.filter(JsonObject::isImageAttachment).indexOf(item).coerceAtLeast(0)
            selection = GallerySelection(index, bitmap)
        }
        when (val image = result) {
            is ProtectedImageResult.Failed -> if (compact) CompactImageFallback(filename, modifier, preview)
            else Surface(width, shape = shape, color = MoeriseColors.Paper, border = BorderStroke(1.dp, MoeriseColors.Line)) {
                Column(Modifier.padding(6.dp)) {
                    Text(filename, Modifier.padding(horizontal = 6.dp), color = MoeriseColors.Muted,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
                    if (image.external && core != null) OpenAttachmentButton(note, item, core, strings, externalLabel)
                    if (image.retryable) TextButton(onClick = { result = null; retry++ }) { Text(strings.text("重试", "Retry")) }
                }
            }
            is ProtectedImageResult.Loaded -> AttachmentThumbnail(image.bitmap, filename, modifier, square, onRatio, preview)
            null, ProtectedImageResult.CacheMiss -> AttachmentPlaceholder(modifier, square, Modifier.onGloballyPositioned {
                val bounds = it.boundsInWindow()
                if (bounds.width > 0 && bounds.height > 0) visible = true
            }, ratio = persistedRatio)
        }
        selection?.let { selected ->
            val images = note.attachments.filter(JsonObject::isImageAttachment).ifEmpty { listOf(item) }
            val gallery = remember(images, strings, core != null, effectiveAccount) {
                images.map { protectedLightboxItem(context, core, note, it, epoch, strings, effectiveAccount) }
            }
            ImageGalleryDialog(gallery, selected, strings) { selection = null }
        }
    }
}

@Composable
internal fun ImageGalleryDialog(items: List<LightboxItem>, selection: GallerySelection, strings: Strings, close: () -> Unit) {
    val pager = rememberPagerState(initialPage = selection.index) { items.size }
    var menu by remember(pager.currentPage) { mutableStateOf(false) }
    Dialog({ if (menu) menu = false else close() }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val scope = rememberCoroutineScope()
        val haptic = rememberMoeriseHaptic()
        val saveLabel = strings.text("保存到相册", "Save to gallery")
        var saving by remember { mutableStateOf(false) }
        var feedback by remember { mutableStateOf<Boolean?>(null) }
        LaunchedEffect(feedback) { if (feedback != null) { delay(3_000); feedback = null } }
        fun save() {
            if (saving) return
            val item = items[pager.currentPage]
            if (!item.canSave) return
            saving = true
            menu = false
            feedback = null
            scope.launch {
                try {
                    item.saveToGallery()
                    feedback = true
                    haptic()
                } catch (failure: Exception) {
                    coroutineContext.ensureActive()
                    feedback = false
                } finally { saving = false }
            }
        }
        val page = pager.currentPage
        val currentCanSave = items.getOrNull(page)?.canSave == true
        val transform = remember(page) { ImageTransform() }
        val dismiss by rememberUpdatedState { if (menu) menu = false else close() }
        val openMenu by rememberUpdatedState { if (!saving) { haptic(); menu = true } }
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .94f)).safeDrawingPadding()) {
            HorizontalPager(state = pager, userScrollEnabled = transform.zoom <= 1.01f && !menu,
                key = { items[it].id }, modifier = Modifier.fillMaxSize().testTag("attachment_gallery")) { index ->
                val item = items[index]
                val thumbnail = remember(item) { (if (index == selection.index) selection.bitmap else null) ?: item.thumbnail() }
                var attempt by remember(item) { mutableIntStateOf(0) }
                var result by remember(item, attempt) { mutableStateOf<ProtectedImageResult?>(null) }
                LaunchedEffect(item, attempt) { result = item.loadFull() }
                val bitmap = (result as? ProtectedImageResult.Loaded)?.bitmap ?: thumbnail
                val failure = result as? ProtectedImageResult.Failed
                Box(Modifier.fillMaxSize()) {
                    GalleryImage(bitmap, item.filename, if (page == index) transform else null, dismiss, openMenu)
                    if (bitmap == null && result == null) CircularProgressIndicator(Modifier.align(Alignment.Center).size(24.dp),
                        color = MoeriseColors.OnImageOverlay, strokeWidth = 2.dp)
                    if (failure != null && (bitmap == null || failure.retryable)) {
                        Column(Modifier.align(if (bitmap == null) Alignment.Center else Alignment.BottomCenter)
                            .padding(start = 56.dp, end = 56.dp, bottom = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            if (bitmap == null) Text(item.filename, color = MoeriseColors.OnImageOverlay)
                            if (failure.retryable) Surface(color = MoeriseColors.Surface, shape = CircleShape) {
                                TextButton(onClick = { attempt++ }) { Text(strings.text("重试", "Retry")) }
                            }
                        }
                    }
                }
            }
            if (items.size > 1) Text("${page + 1} / ${items.size}", Modifier.align(Alignment.TopCenter)
                .padding(top = 12.dp).background(Color.Black.copy(alpha = .45f), CircleShape)
                .padding(horizontal = 12.dp, vertical = 6.dp).testTag("attachment_page"),
                color = MoeriseColors.OnImageOverlay, fontSize = 14.sp,
                style = TextStyle(fontFeatureSettings = "tnum"))
            IconButton(onClick = close, modifier = Modifier.align(Alignment.TopEnd).padding(8.dp)
                .background(Color.Black.copy(alpha = .45f), CircleShape)) {
                WebIcon(WebIcon.Close, strings.text("关闭图片", "Close image"), tint = MoeriseColors.OnImageOverlay)
            }
            if (currentCanSave) {
                IconButton(onClick = ::save, enabled = !saving, modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp)
                    .background(Color.Black.copy(alpha = .45f), CircleShape).testTag("attachment_save")) {
                    WebIcon(WebIcon.Download, saveLabel, tint = MoeriseColors.OnImageOverlay.copy(alpha = if (saving) .55f else 1f))
                }
            }
            if (saving) LinearProgressIndicator(Modifier.align(Alignment.BottomCenter).fillMaxWidth())
            feedback?.let { success ->
                Surface(Modifier.align(Alignment.BottomCenter).padding(bottom = 58.dp, start = 16.dp, end = 16.dp),
                    color = MoeriseColors.Surface, shape = RoundedCornerShape(12.dp)) {
                    Text(if (success) strings.text("已保存到相册", "Saved to gallery")
                        else strings.text("保存失败，请重试。", "Could not save. Try again."),
                        Modifier.padding(horizontal = 14.dp, vertical = 10.dp).testTag("attachment_save_feedback"))
                }
            }
            if (menu) Surface(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(8.dp),
                color = MoeriseColors.Surface, shape = RoundedCornerShape(12.dp)) {
                Column(Modifier.fillMaxWidth().padding(4.dp)) {
                    if (currentCanSave) TextButton(onClick = ::save, enabled = !saving, modifier = Modifier.fillMaxWidth()) { Text(saveLabel) }
                    TextButton(onClick = { menu = false }, modifier = Modifier.fillMaxWidth()) { Text(strings.text("取消", "Cancel")) }
                }
            }
        }
    }
}

private class ImageTransform {
    var zoom by mutableFloatStateOf(1f)
    var pan by mutableStateOf(Offset.Zero)
}

@Composable
private fun GalleryImage(bitmap: ImageBitmap?, filename: String, transform: ImageTransform?, dismiss: () -> Unit, menu: () -> Unit) {
    val onDismiss by rememberUpdatedState(dismiss)
    val onMenu by rememberUpdatedState(menu)
    BoxWithConstraints(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures(onTap = { onDismiss() }) },
        contentAlignment = Alignment.Center) {
        if (bitmap != null) {
            val ratio = bitmap.width.toFloat() / bitmap.height
            val imageWidth = minOf(maxWidth, maxHeight * ratio)
            val imageHeight = imageWidth / ratio
            val density = LocalDensity.current
            val gestures = if (transform == null) Modifier else {
                val transforms = rememberTransformableState { scale, move, _ ->
                    transform.zoom = (transform.zoom * scale).coerceIn(1f, 4f)
                    val horizontal = with(density) { imageWidth.toPx() } * (transform.zoom - 1f) / 2
                    val vertical = with(density) { imageHeight.toPx() } * (transform.zoom - 1f) / 2
                    val next = transform.pan + move
                    transform.pan = Offset(next.x.coerceIn(-horizontal, horizontal), next.y.coerceIn(-vertical, vertical))
                }
                Modifier.graphicsLayer {
                    scaleX = transform.zoom
                    scaleY = transform.zoom
                    translationX = transform.pan.x
                    translationY = transform.pan.y
                }.transformable(transforms, canPan = { transform.zoom > 1.01f })
                    .pointerInput(transform) {
                        detectTapGestures(onTap = { onDismiss() }, onLongPress = { onMenu() }, onDoubleTap = {
                            transform.zoom = if (transform.zoom <= 1.01f) 2.5f else 1f
                            transform.pan = Offset.Zero
                        })
                    }
            }
            Image(bitmap, filename, Modifier.size(imageWidth, imageHeight).then(gestures).testTag("attachment_preview"),
                contentScale = ContentScale.Fit)
        }
    }
}
