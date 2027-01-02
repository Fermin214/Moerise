package io.github.fermin214.moerise.presentation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.LastBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import com.mikepenz.markdown.annotator.DefaultAnnotatorSettings
import com.mikepenz.markdown.annotator.annotatorSettings
import com.mikepenz.markdown.annotator.buildMarkdownAnnotatedString
import com.mikepenz.markdown.compose.LocalOrderedListHandler
import com.mikepenz.markdown.compose.LocalMarkdownComponents
import com.mikepenz.markdown.compose.MarkdownElement
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownText
import com.mikepenz.markdown.compose.components.CurrentComponentsBridge
import com.mikepenz.markdown.compose.elements.MarkdownListItems
import com.mikepenz.markdown.compose.elements.listDepth
import com.mikepenz.markdown.compose.LocalBulletListHandler
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.model.markdownPadding
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.*
import com.mikepenz.markdown.model.State as MdState
import com.mikepenz.markdown.utils.getUnescapedTextInNode
import io.github.fermin214.moerise.data.CoreClient
import io.github.fermin214.moerise.domain.Note
import io.ktor.http.Url
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.IElementType
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.html.entities.EntityConverter
import org.intellij.markdown.parser.MarkdownParser

private fun ASTNode.findChildOfTypeRecursive(type: IElementType): ASTNode? =
    children.firstOrNull { it.type == type } ?: children.firstNotNullOfOrNull { it.findChildOfTypeRecursive(type) }

internal val LocalParseMarkdownTail = staticCompositionLocalOf<suspend (String, MarkdownParser, ReferenceLinkHandler) -> MdState.Success?> {
    { content, parser, references ->
        parseMarkdownFlow(content, parser = parser, referenceLinkHandler = references)
            .first { it !is MdState.Loading } as? MdState.Success
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NoteTags(tags: List<String>, modifier: Modifier = Modifier, plain: Boolean = false, onTag: ((String) -> Unit)? = null) {
    if (tags.isEmpty()) return
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(if (plain) 10.dp else 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        tags.distinct().forEach { tag ->
            if (plain) {
                val interactions = remember { MutableInteractionSource() }
                val active = actionHighlighted(interactions)
                Text("#${tag.removePrefix("#")}", style = MaterialTheme.typography.bodySmall, fontSize = 14.sp,
                    color = if (active) MoeriseColors.Accent else MoeriseColors.InkTag,
                    modifier = if (onTag == null) Modifier else Modifier.clickable(interactions, indication = null, role = Role.Button) { onTag(tag) })
            } else if (onTag != null) WebTag(tag, { onTag(tag) })
            else Surface(color = MoeriseColors.AccentSurface, shape = RoundedCornerShape(6.dp)) {
                Text("#${tag.removePrefix("#")}", style = MaterialTheme.typography.bodySmall,
                    color = MoeriseColors.Accent, modifier = Modifier.padding(horizontal = 8.dp, vertical = 1.dp))
            }
        }
    }
}

fun externalLink(link: String): Boolean = runCatching {
    link.none { it.code <= 32 || it == '\\' } && when {
        link.startsWith("mailto:", ignoreCase = true) -> link.length > 7
        Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(link) -> Url(link).host.isNotBlank()
        else -> false
    }
}.getOrDefault(false)

fun managedAttachment(note: Note?, link: String): JsonObject? {
    if (note == null) return null
    val native = Regex("^/file/(attachments/[A-Za-z0-9_-]+)(?:/[^/?#]+)?$").matchEntire(link)?.groupValues?.get(1)
    return note.attachments.firstOrNull { item ->
        val name = item["name"]?.jsonPrimitive?.content
        name != null && (name == native || item["content_url"]?.jsonPrimitive?.content == link)
    }
}

private val referenceDefRegex = Regex("""^\s{0,3}\[[^\]\n]+\]:""", RegexOption.MULTILINE)
private fun inlineAttachmentId(item: JsonObject) = "moerise-attachment:${item["name"]?.jsonPrimitive?.content}"

@Composable
internal fun rememberNotePresentation(content: String, tags: List<String>?): NotePresentation {
    val format = { if (tags == null) localNotePresentation(content) else notePresentation(content, tags) }
    if (content.length <= 4096 || '#' !in content || tags?.isEmpty() == true) return remember(content, tags) { format() }
    return key(content, tags) {
        val presentation by produceState(NotePresentation(content, tags.orEmpty())) {
            value = withContext(Dispatchers.Default) { format() }
        }
        presentation
    }
}

internal fun extractReferenceDefinitions(content: String, parser: MarkdownParser = MarkdownParser(GFMFlavourDescriptor())): Map<String, String?> {
    if (content.isBlank()) return emptyMap()
    val result = linkedMapOf<String, String?>()
    fun walk(node: ASTNode) {
        if (node.type == MarkdownElementTypes.LINK_DEFINITION) {
            val label = node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_LABEL }?.getUnescapedTextInNode(content)
            val destination = node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_DESTINATION }?.getUnescapedTextInNode(content)
            if (label != null) result[label] = destination
        } else {
            node.children.forEach(::walk)
        }
    }
    walk(parser.buildMarkdownTreeFromString(content))
    return result
}

private val LocalTaskOffset = compositionLocalOf<(Int) -> Int?> { { null } }

@Composable
fun MarkdownBody(content: String, modifier: Modifier = Modifier, note: Note? = null, core: CoreClient? = null,
    tags: List<String> = emptyList(), onTag: ((String) -> Unit)? = null, originalContent: String = content,
    strings: Strings = Strings(UiLanguage.SYSTEM), selectionHeight: Int? = null,
    sourceLineStarts: List<Int>? = null, onToggleTask: ((Int) -> Unit)? = null, accountKey: String? = null) {
    val blocksWithLines = remember(content) { splitMarkdownBlocksWithLines(content) }
    val blocks = remember(blocksWithLines) { blocksWithLines.map { it.first } }
    if (blocks.isEmpty()) return
    val originalLines = remember(originalContent, sourceLineStarts) {
        sourceLineStarts ?: (listOf(0) + Regex("\\r\\n?|\\n").findAll(originalContent).map { it.range.last + 1 })
    }
    fun taskOffset(block: Int, offset: Int): Int? {
        val (text, firstLine) = blocksWithLines[block]
        val line = firstLine + (0 until offset).count { text[it] == '\n' }
        val column = offset - text.lastIndexOf('\n', offset - 1) - 1
        return originalLines.getOrNull(line)?.plus(column)
    }
    val taskAction by rememberUpdatedState(onToggleTask)
    val flavour = remember { GFMFlavourDescriptor() }
    val parser = remember(flavour) { MarkdownParser(flavour) }
    val defBlocks = remember(blocks) { blocks.filter { referenceDefRegex.containsMatchIn(it) }.joinToString("\n\n") }
    val refHandler = remember(defBlocks, parser) {
        ReferenceLinkHandlerImpl().apply {
            if (defBlocks.isNotEmpty()) {
                extractReferenceDefinitions(defBlocks, parser).forEach { (label, destination) -> store(label, destination) }
            }
        }
    }
    val platformUri = LocalUriHandler.current
    val safeUri = remember(platformUri) { object : UriHandler {
        override fun openUri(uri: String) { if (externalLink(uri)) runCatching { platformUri.openUri(uri) } }
    } }
    val latestNote by rememberUpdatedState(note)
    val latestCore by rememberUpdatedState(core)
    val effectiveAccount = core?.attachmentAccountKey ?: accountKey
    val latestAccount by rememberUpdatedState(effectiveAccount)
    val latestStrings by rememberUpdatedState(strings)
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val attachments = note?.attachments.orEmpty()
    val epoch = if (attachments.isNotEmpty()) ProtectedImageCache.epoch.collectAsState().value else 0L
    val ratiosVersion = if (attachments.isNotEmpty()) ProtectedImageCache.ratiosVersion.collectAsState().value else 0L
    var markdownWidth by remember { mutableIntStateOf(0) }
    val inlineRatios = remember(effectiveAccount, note?.name, attachments, epoch, ratiosVersion) { mutableStateMapOf<String, Float>() }
    val density = LocalDensity.current
    val inlineMaxWidth = with(density) {
        if (markdownWidth == 0) 120.dp else (markdownWidth.toDp() * .8f).coerceIn(1.dp, 220.dp)
    }
    val inlineContent = markdownInlineContent(attachments.associate { item ->
        val id = inlineAttachmentId(item)
        val ratio = inlineRatios[id] ?: note?.let { ProtectedImageCache.peekRatio(context, effectiveAccount, it, item, epoch) }
        val width = if (ratio == null) inlineMaxWidth else minOf(inlineMaxWidth, (220 * ratio).dp)
        val height = if (ratio == null) 148.dp else (width / ratio).coerceIn(96.dp, 220.dp)
        id to InlineTextContent(with(density) { Placeholder(width.toSp(), height.toSp(), PlaceholderVerticalAlign.Bottom) }) { link ->
            val parent = latestNote
            val client = latestCore
            val account = latestAccount
            val attachment = managedAttachment(parent, link)
            if (attachment != null && parent != null && (client != null || account != null)) {
                if (attachment.isImageAttachment()) ProtectedAttachmentImage(parent, attachment, client, latestStrings,
                    Modifier.widthIn(max = inlineMaxWidth), onRatio = { inlineRatios[id] = it }, accountKey = account)
                else if (client != null) OpenAttachmentButton(parent, attachment, client, latestStrings)
            }
        }
    })
    val latestTagAction by rememberUpdatedState(onTag)
    fun mapSpans(): Map<String, List<NoteTagSpan>> {
        if (tags.isEmpty()) return emptyMap()
        val normalized = content.replace("\r\n", "\n").replace('\r', '\n')
        val spans = noteTagSpans(normalized, tags)
        val byBlock = mutableMapOf<String, List<NoteTagSpan>>()
        var offset = 0
        var index = 0
        for (block in blocks) {
            val start = normalized.indexOf(block, offset)
            if (start < 0) continue
            val end = start + block.length
            while (index < spans.size && spans[index].start < start) index++
            val entries = mutableListOf<NoteTagSpan>()
            while (index < spans.size && spans[index].end <= end) {
                val span = spans[index++]
                entries += span.copy(start = span.start - start, end = span.end - start)
            }
            byBlock[block] = entries
            offset = end
        }
        return byBlock
    }
    val immediateSpans = remember(content, tags) { if (content.length <= 4096) mapSpans() else emptyMap() }
    val asynchronousSpans = if (content.length > 4096 && tags.isNotEmpty()) key(content, tags) {
        produceState<Map<String, List<NoteTagSpan>>>(emptyMap()) {
            value = withContext(Dispatchers.Default) { mapSpans() }
        }
    } else null
    val renderedSpans = asynchronousSpans?.value ?: immediateSpans
    val marks = remember(blocks) { blocks.filter { "==" in it }.associateWith(::markdownMarkSpans) }
    val accent = MoeriseColors.Accent
    val dark = MoeriseColors.dark
    val highlight = MoeriseColors.HighlightBg
    val inkTag = MoeriseColors.InkTag
    val surfaceMuted = MoeriseColors.SurfaceMuted
    val annotator = remember(note, renderedSpans, marks, onTag != null, accent, inkTag, surfaceMuted, dark, highlight, refHandler, safeUri) {
        val tagStyle = SpanStyle(color = inkTag)
        lateinit var settings: DefaultAnnotatorSettings
        val renderer = markdownAnnotator(markdownAnnotatorConfig(eolAsNewLine = true)) { text, child ->
            when {
                child.type == MarkdownTokenTypes.TEXT || child.type == MarkdownTokenTypes.WHITE_SPACE -> {
                    appendNoteInline(text, child, renderedSpans[text].orEmpty(), marks[text].orEmpty(),
                        tagStyle, SpanStyle(background = highlight),
                        if (onTag == null) null else { tag: String -> latestTagAction?.invoke(tag) })
                }
                child.type == MarkdownTokenTypes.HTML_TAG -> { append(child.getUnescapedTextInNode(text)); true }
                child.type == MarkdownElementTypes.STRONG && dark -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.Medium)) {
                        buildMarkdownAnnotatedString(text, child, settings)
                    }
                    true
                }
                child.type == MarkdownElementTypes.IMAGE -> {
                    val link = child.findChildOfTypeRecursive(MarkdownElementTypes.LINK_DESTINATION)?.getUnescapedTextInNode(text)
                    val item = link?.let { managedAttachment(note, it) }
                    when {
                        item != null -> appendInlineContent(inlineAttachmentId(item), requireNotNull(link))
                        link != null && externalLink(link) -> withLink(LinkAnnotation.Url(link)) { append(link) }
                        else -> append(child.getUnescapedTextInNode(text))
                    }
                    true
                }
                else -> false
            }
        }
        settings = DefaultAnnotatorSettings(
            TextLinkStyles(style = SpanStyle(color = accent, textDecoration = TextDecoration.Underline)),
            SpanStyle(color = accent, background = surfaceMuted, fontFamily = FontFamily.Monospace, fontSize = 13.sp), renderer, refHandler,
            LinkInteractionListener { link ->
                (link as? LinkAnnotation.Url)?.url?.let { safeUri.openUri(refHandler.find(it)?.takeIf(String::isNotEmpty) ?: it) }
            },
        )
        renderer
    }
    val body = MaterialTheme.typography.bodyLarge.copy(letterSpacing = if (dark) 0.3.sp else 0.2.sp)
    val heading = body.copy(fontSize = 16.sp, lineHeight = 23.5.sp, fontWeight = MoeriseColors.HeadingWeight)
    val minorHeading = body.copy(fontWeight = MoeriseColors.HeadingWeight)
    val colors = markdownColor(inlineCodeBackground = surfaceMuted, codeBackground = surfaceMuted)
    val padding = markdownPadding(block = 2.dp, list = 0.dp, listItemTop = 2.dp, listItemBottom = 2.dp)
    val typography = markdownTypography(
        h1 = heading.copy(fontSize = 18.sp, lineHeight = 26.sp),
        h2 = heading, h3 = heading, h4 = minorHeading,
        h5 = minorHeading,
        h6 = minorHeading,
        text = body, paragraph = body, quote = body.copy(color = MoeriseColors.Muted,
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both)),
        list = body, ordered = body, bullet = body,
        code = body.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 19.5.sp),
        inlineCode = body.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = MoeriseColors.Accent),
        table = body,
    )
    val animations = markdownAnimations(animateTextSize = { this })
    var bodyCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val components = remember(safeUri, selectionHeight) {
        markdownComponents(
            blockQuote = { model ->
                val palette = MoeriseColors
                val components = LocalMarkdownComponents.current
                var barBounds by remember { mutableStateOf(0f..0f) }
                Layout(
                    modifier = Modifier.fillMaxWidth().drawBehind {
                        val top = barBounds.start
                        val height = barBounds.endInclusive - top
                        if (height > 0f) drawRoundRect(palette.QuoteBar, Offset(0f, top),
                            Size(2.dp.toPx(), height), CornerRadius(1.dp.toPx()))
                    }.padding(start = 14.dp),
                    content = {
                        val typography = model.typography
                        CompositionLocalProvider(com.mikepenz.markdown.compose.LocalMarkdownTypography provides
                            markdownTypography(text = typography.quote, paragraph = typography.quote, quote = typography.quote,
                                list = typography.quote, bullet = typography.quote, ordered = typography.quote)) {
                            model.node.children.filter { it.type != MarkdownTokenTypes.BLOCK_QUOTE }.forEach { child ->
                                MarkdownElement(child, components, model.content, includeSpacer = false)
                            }
                        }
                    },
                ) { measurables, constraints ->
                    val spacing = 8.dp.roundToPx()
                    val loose = constraints.copy(minWidth = 0, minHeight = 0)
                    val positions = IntArray(measurables.size)
                    var height = 0
                    val children = measurables.mapIndexed { index, measurable ->
                        if (index > 0) height = (height + spacing).coerceAtMost(constraints.maxHeight)
                        positions[index] = height
                        measurable.measure(loose.offset(vertical = -height)).also { height += it.height }
                    }
                    val first = children.indexOfFirst { it.height > 0 }
                    val last = children.indexOfLast { it.height > 0 }
                    barBounds = if (first < 0) 0f..0f else {
                        val fontSize = model.typography.quote.fontSize.toPx()
                        val firstBaseline = children[first][FirstBaseline]
                        val lastBaseline = children[last][LastBaseline]
                        val top = if (firstBaseline == AlignmentLine.Unspecified) 0f
                            else (firstBaseline - .85f * fontSize).coerceIn(0f, children[first].height.toFloat())
                        val bottom = if (lastBaseline == AlignmentLine.Unspecified) children[last].height.toFloat()
                            else (lastBaseline + .15f * fontSize).coerceIn(0f, children[last].height.toFloat())
                        (positions[first] + top)..(positions[last] + bottom)
                    }
                    layout(constraints.constrainWidth(children.maxOfOrNull { it.width } ?: 0), constraints.constrainHeight(height)) {
                        children.forEachIndexed { index, child -> child.placeRelative(0, positions[index]) }
                    }
                }
            },
            checkbox = { model ->
                val marker = model.node.startOffset + model.node.getUnescapedTextInNode(model.content).indexOf('[') + 1
                val checked = model.content.getOrNull(marker)?.equals('x', ignoreCase = true) == true
                val offset = LocalTaskOffset.current(marker)
                val action = taskAction
                val haptic = rememberMoeriseHaptic()
                val palette = MoeriseColors
                val shape = RoundedCornerShape(3.dp)
                DisableSelection {
                    Box(Modifier.then(if (action == null || offset == null) Modifier.semantics { disabled() }
                        else Modifier.clickable(role = Role.Checkbox) { haptic(); action(offset) })
                        .semantics { toggleableState = ToggleableState(checked) }
                        .padding(5.dp), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(14.dp).background(if (checked) palette.AccentSurface else Color.Transparent, shape)
                            .border(1.dp, if (checked) palette.Accent else palette.FieldBorder, shape)
                            .drawBehind {
                                if (checked) {
                                    val joint = Offset(size.width * .43f, size.height * .68f)
                                    drawLine(palette.Accent, Offset(size.width * .23f, size.height * .48f), joint, 1.25.dp.toPx(), StrokeCap.Round)
                                    drawLine(palette.Accent, joint, Offset(size.width * .77f, size.height * .32f), 1.25.dp.toPx(), StrokeCap.Round)
                                }
                            })
                    }
                }
            },
            horizontalRule = { HorizontalDivider(thickness = 1.dp, color = MoeriseColors.Line) },
            paragraph = { model ->
                val image = model.node.children.singleOrNull { it.type != MarkdownTokenTypes.WHITE_SPACE }
                    ?.takeIf { it.type == MarkdownElementTypes.IMAGE }
                val parent = latestNote
                val client = latestCore
                val account = latestAccount
                val link = image?.findChildOfTypeRecursive(MarkdownElementTypes.LINK_DESTINATION)?.getUnescapedTextInNode(model.content)
                val item = link?.let { managedAttachment(parent, it) }
                if (item?.isImageAttachment() == true && parent != null && (client != null || account != null)) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopStart) {
                        ProtectedAttachmentImage(parent, item, client, latestStrings, accountKey = account)
                    }
                } else {
                    val style = model.typography.paragraph
                    val settings = annotatorSettings()
                    val text = buildAnnotatedString {
                        withStyle(style.toSpanStyle()) { buildMarkdownAnnotatedString(model.content, model.node, settings) }
                    }
                    SelectableMarkdownText(text, style, bodyCoordinates, selectionHeight)
                }
            },
            orderedList = { model ->
                if (selectionHeight == null) CurrentComponentsBridge.orderedList(model) else {
                    val handler = LocalOrderedListHandler.current
                    MarkdownListItems(model.content, model.node, model.listDepth) { index, number, marker ->
                        DisableSelection { MarkdownText(handler.transform(MarkdownTokenTypes.LIST_NUMBER,
                            marker?.getUnescapedTextInNode(model.content), index, number, model.listDepth), style = model.typography.ordered) }
                    }
                }
            },
            unorderedList = { model ->
                if (selectionHeight == null) CurrentComponentsBridge.unorderedList(model) else {
                    val handler = LocalBulletListHandler.current
                    val padding = com.mikepenz.markdown.compose.LocalMarkdownPadding.current.listItemBottom
                    MarkdownListItems(model.content, model.node, model.listDepth) { index, number, marker ->
                        DisableSelection { MarkdownText(handler.transform(MarkdownTokenTypes.LIST_BULLET,
                            marker?.getUnescapedTextInNode(model.content), index, number, model.listDepth),
                            Modifier.padding(bottom = padding), model.typography.bullet) }
                    }
                }
            },
            codeFence = { model -> FoldedMarkdownBlock(selectionHeight, bodyCoordinates) { CurrentComponentsBridge.codeFence(model) } },
            codeBlock = { model -> FoldedMarkdownBlock(selectionHeight, bodyCoordinates) { CurrentComponentsBridge.codeBlock(model) } },
            image = { model ->
                val link = model.node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_DESTINATION)?.getUnescapedTextInNode(model.content)
                val parent = latestNote
                val client = latestCore
                val item = link?.let { managedAttachment(parent, it) }
                if (item != null && parent != null && client != null) {
                    if (item.isImageAttachment()) Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopStart) {
                        ProtectedAttachmentImage(parent, item, client, latestStrings)
                    }
                    else OpenAttachmentButton(parent, item, client, latestStrings)
                }
                else if (link != null && externalLink(link)) TextButton(onClick = { safeUri.openUri(link) }) { Text(link) }
                else Text(model.node.getUnescapedTextInNode(model.content))
            },
            custom = { type, model ->
                if ("HTML" in type.name) Text(model.node.getUnescapedTextInNode(model.content), Modifier.fillMaxWidth())
            },
        )
    }
    val retainedBlocks = remember(originalContent, defBlocks) { mutableMapOf<String, MdState.Success>() }
    var retainedTail by remember(originalContent) { mutableStateOf<MdState.Success?>(null) }
    CompositionLocalProvider(LocalUriHandler provides safeUri) {
        Column(modifier.then(if (selectionHeight == null) Modifier else Modifier.onGloballyPositioned { bodyCoordinates = it })
            .then(if (attachments.isEmpty()) Modifier else Modifier.onSizeChanged { markdownWidth = it.width }),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (index in 0 until blocks.lastIndex) {
                val block = blocks[index]
                key(defBlocks, index) {
                    val rendered = retainedBlocks[block] ?: key(block) {
                        rememberMarkdownState(block, flavour = flavour, parser = parser, referenceLinkHandler = refHandler,
                            immediate = true).state.collectAsState().value as? MdState.Success
                    }
                    if (rendered != null) {
                        SideEffect { retainedBlocks[block] = rendered }
                        CompositionLocalProvider(LocalTaskOffset provides { taskOffset(index, it) }) { Markdown(
                            state = rendered,
                            modifier = Modifier.fillMaxWidth(),
                            inlineContent = inlineContent,
                            annotator = annotator,
                            typography = typography,
                            colors = colors,
                            padding = padding,
                            components = components,
                            animations = animations,
                        ) }
                    }
                }
            }
            val tail = blocks.last()
            key(defBlocks, blocks.lastIndex) {
                val rendered = retainedBlocks[tail] ?: if (tail.length <= 4096) {
                    key(tail) {
                        rememberMarkdownState(tail, flavour = flavour, parser = parser, referenceLinkHandler = refHandler,
                            immediate = true).state.collectAsState().value as? MdState.Success
                    }
                } else {
                    val parse = LocalParseMarkdownTail.current
                    val parsed by produceState<MdState.Success?>(null, tail, refHandler, parse) {
                        value = parse(tail, parser, refHandler)
                    }
                    parsed?.takeIf { it.content == tail }
                }
                if (rendered == null) {
                    val previous = retainedTail
                    val hasImageAccess = core != null || effectiveAccount != null
                    val images = if (previous != null && hasImageAccess && note != null) {
                        remember(previous, tail, note?.attachments) { retainedImages(previous, tail, note) }
                    } else emptyList()
                    var offset = 0
                    if (note != null && hasImageAccess) {
                        for (image in images) {
                            if (image.start > offset) SelectableMarkdownText(AnnotatedString(tail.substring(offset, image.start)), body,
                                bodyCoordinates, selectionHeight, Modifier.fillMaxWidth(), plainText = true)
                            ProtectedAttachmentImage(note, image.item, core, strings,
                                Modifier.align(Alignment.Start).widthIn(max = inlineMaxWidth), accountKey = effectiveAccount)
                            offset = image.end
                        }
                    }
                    if (offset < tail.length) SelectableMarkdownText(AnnotatedString(tail.substring(offset)), body,
                        bodyCoordinates, selectionHeight, Modifier.fillMaxWidth(), plainText = true)
                }
                else {
                    SideEffect {
                        retainedBlocks[tail] = rendered
                        if (retainedTail != rendered) retainedTail = rendered
                    }
                    CompositionLocalProvider(LocalTaskOffset provides { taskOffset(blocks.lastIndex, it) }) { Markdown(
                        state = rendered,
                        modifier = Modifier.fillMaxWidth(),
                        inlineContent = inlineContent,
                        annotator = annotator,
                        typography = typography,
                        colors = colors,
                        padding = padding,
                        components = components,
                        animations = animations,
                    ) }
                }
            }
        }
    }
}

@Composable
private fun FoldedMarkdownBlock(selectionHeight: Int?, body: LayoutCoordinates?, content: @Composable () -> Unit) {
    if (selectionHeight == null) {
        content()
        return
    }
    var bottom by remember { mutableIntStateOf(Int.MAX_VALUE) }
    Box(Modifier.onGloballyPositioned { coordinates ->
        if (body?.isAttached == true) bottom = (body.localPositionOf(coordinates, Offset.Zero).y + coordinates.size.height).toInt()
    }) {
        if (bottom <= selectionHeight) content() else DisableSelection(content)
    }
}

@Composable
private fun SelectableMarkdownText(text: AnnotatedString, style: TextStyle, body: LayoutCoordinates?,
    selectionHeight: Int?, modifier: Modifier = Modifier, plainText: Boolean = false) {
    val renderText: @Composable (AnnotatedString, Modifier, (TextLayoutResult) -> Unit) -> Unit = { value, position, onLayout ->
        if (plainText) Text(value, position, style = style, onTextLayout = onLayout)
        else MarkdownText(value, position, style, onTextLayout = { result, _ -> onLayout(result) })
    }
    if (selectionHeight == null) {
        renderText(text, modifier) {}
        return
    }
    var top by remember { mutableFloatStateOf(Float.POSITIVE_INFINITY) }
    var layout by remember(text, style) { mutableStateOf<TextLayoutResult?>(null) }
    val measured = layout
    val height = selectionHeight - top
    val lines = if (measured == null || height <= 0) 0 else {
        val line = measured.getLineForVerticalPosition(height)
        if (measured.getLineBottom(line) <= height) line + 1 else line
    }
    val end = when {
        lines == 0 -> 0
        lines == measured?.lineCount -> text.length
        else -> requireNotNull(measured).getLineEnd(lines - 1, visibleEnd = true)
    }
    val positioned = modifier.onGloballyPositioned { coordinates ->
        if (body?.isAttached == true) top = body.localPositionOf(coordinates, Offset.Zero).y
    }
    val onTextLayout: (TextLayoutResult) -> Unit = { layout = it }
    when (end) {
        0 -> DisableSelection { renderText(text, positioned, onTextLayout) }
        text.length -> renderText(text, positioned, onTextLayout)
        else -> Box(positioned) {
            val split = requireNotNull(measured).getLineBottom(lines - 1)
            DisableSelection {
                renderText(text, Modifier.clearAndSetSemantics {}.drawWithContent {
                    clipRect(top = split) { this@drawWithContent.drawContent() }
                }, onTextLayout)
            }
            renderText(text.subSequence(0, end), Modifier) {}
        }
    }
}

private fun AnnotatedString.Builder.appendNoteInline(
    text: String, node: ASTNode, tags: List<NoteTagSpan>, marks: List<IntRange>,
    tagStyle: SpanStyle, markStyle: SpanStyle, onTag: ((String) -> Unit)?,
): Boolean {
    fun appendText(start: Int, end: Int) {
        if (start < end) append(EntityConverter.replaceEntities(text.substring(start, end),
            processEntities = false, processEscapes = true))
    }
    val start = node.startOffset
    val end = node.endOffset
    var tagIndex = tags.binarySearchBy(start) { it.start }.let { if (it < 0) -it - 1 else it }
    fun appendTags(from: Int, to: Int) {
        var offset = from
        while (tagIndex < tags.size && tags[tagIndex].start < to) {
            val tag = tags[tagIndex]
            if (tag.end > to) break
            tagIndex++
            if (tag.start < from) continue
            appendText(offset, tag.start)
            val label = text.substring(tag.start, tag.end)
            if (onTag == null) withStyle(tagStyle) { append(label) }
            else withLink(LinkAnnotation.Clickable(tag.tag, TextLinkStyles(style = tagStyle)) { onTag(tag.tag) }) { append(label) }
            offset = tag.end
        }
        appendText(offset, to)
    }
    var offset = start
    for (mark in marks) {
        if (mark.last < start) continue
        if (mark.first >= end) break
        appendTags(offset, mark.first.coerceAtMost(end))
        withStyle(markStyle) { appendTags(maxOf(start, mark.first + 2), minOf(end, mark.last - 1)) }
        offset = maxOf(offset, (mark.last + 1).coerceAtMost(end))
    }
    if (offset == start && tags.getOrNull(tagIndex)?.let { it.end <= end } != true) return false
    appendTags(offset, end)
    return true
}

private data class RetainedImage(val start: Int, val end: Int, val item: JsonObject)

private fun retainedImages(previous: MdState.Success, content: String, note: Note?): List<RetainedImage> = buildList {
    var offset = 0
    fun findImages(node: ASTNode) {
        if (node.type != MarkdownElementTypes.IMAGE) {
            node.children.forEach(::findImages)
            return
        }
        val link = node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_DESTINATION)
            ?.getUnescapedTextInNode(previous.content) ?: return
        val item = managedAttachment(note, link)?.takeIf(JsonObject::isImageAttachment) ?: return
        val markup = previous.content.substring(node.startOffset, node.endOffset)
        val start = content.indexOf(markup, offset)
        if (start < 0) return
        offset = start + markup.length
        add(RetainedImage(start, offset, item))
    }
    findImages(previous.node)
}
