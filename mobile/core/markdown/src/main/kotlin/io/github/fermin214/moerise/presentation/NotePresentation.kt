package io.github.fermin214.moerise.presentation

import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser

data class NotePresentation(val body: String, val tags: List<String>, val inlineTags: List<String> = emptyList(),
    val sourceLineStarts: List<Int>? = null)

data class NoteTagSpan(val start: Int, val end: Int, val tag: String)

fun notePresentation(content: String, tags: List<String>): NotePresentation =
    presentTags(content, tags.distinct(), noteTagSpans(content, tags))

internal fun trailingTagPresentation(content: String, tags: List<String>, tree: ASTNode?): NotePresentation =
    presentTags(content, tags.distinct(),
        if (tree != null && tags.isNotEmpty() && '#' in content) NoteTagScanner(content, tree).spans(tags) else emptyList(),
        trailingOnly = true)

fun localNotePresentation(content: String): NotePresentation {
    val spans = noteTagSpans(content)
    return presentTags(content, spans.map { it.tag }.distinct(), spans)
}

private fun presentTags(content: String, tags: List<String>, spans: List<NoteTagSpan>, trailingOnly: Boolean = false): NotePresentation {
    if (spans.isEmpty()) return NotePresentation(content, tags)
    val removed = BooleanArray(content.length)
    spans.forEach { removed.fill(true, it.start, it.end) }
    val inline = mutableSetOf<String>()
    var index = 0
    val sourceLineStarts = mutableListOf<Int>()
    val body = withoutTagLines(content, removed, trailingOnly, sourceLineStarts) { start, end ->
        while (index < spans.size && spans[index].start < start) index++
        while (index < spans.size && spans[index].start < end) inline += spans[index++].tag
    }
    return NotePresentation(body, tags.filterNot { it in inline }, inline.toList(), sourceLineStarts.takeIf { body != content })
}

class NoteTagScanner private constructor(private val content: String, lightweight: Boolean, tree: ASTNode?) {
    constructor(content: String, lightweight: Boolean = markdownIsLong(content)) : this(content, lightweight, null)
    internal constructor(content: String, tree: ASTNode) : this(content, false, tree)

    private val protected = if ('#' !in content) BooleanArray(content.length) else protectedTagOffsets(content, lightweight, tree)

    private fun validStart(offset: Int, confirmed: Boolean = false) =
        offset in content.indices && content[offset] == '#' && !protected[offset] &&
            (offset == 0 || if (confirmed) confirmedTagBoundary(content.codePointBefore(offset), before = true)
            else tagLeftBoundary(content.codePointBefore(offset))) && !adjacentTag(offset)

    private fun wordChar(point: Int) = point == '/'.code || tagCharacter.matches(String(Character.toChars(point)))

    private fun adjacentTag(offset: Int): Boolean {
        if (offset == 0 || !isHan(content.codePointBefore(offset))) return false
        var start = offset
        while (start > 0) {
            val point = content.codePointBefore(start)
            if (!wordChar(point)) break
            start -= Character.charCount(point)
        }
        return start > 0 && content[start - 1] == '#' && tagName.matches(content.substring(start, offset))
    }

    fun prefixAt(cursor: Int): NoteTagSpan? {
        if (cursor !in 1..content.length) return null
        var start = cursor
        while (start > 0) {
            val point = content.codePointBefore(start)
            if (!wordChar(point)) break
            start -= Character.charCount(point)
        }
        val marker = start - 1
        if (!validStart(marker)) return null
        var end = cursor
        while (end < content.length) {
            val point = content.codePointAt(end)
            if (!wordChar(point)) break
            end += Character.charCount(point)
        }
        if (!terminatingAt(end) || (start until end).any { protected[it] }) return null
        if (end > start && !tagName.matches(content.substring(start, end).removeSuffix("/"))) return null
        return NoteTagSpan(marker, end, content.substring(start, cursor))
    }

    fun spans(tags: List<String>? = null): List<NoteTagSpan> {
        val candidates = tags?.filter { it.isNotEmpty() && !it.startsWith('#') && it.none(Char::isWhitespace) }
            ?.distinct()?.sortedByDescending(String::length)
        if (candidates?.isEmpty() == true) return emptyList()
        val spans = mutableListOf<NoteTagSpan>()
        var marker = content.indexOf('#')
        while (marker >= 0) {
            val start = marker + 1
            var next = start
            if (validStart(marker, confirmed = candidates != null)) {
                val tag = if (candidates == null) {
                    tagName.matchAt(content, start)?.value?.takeIf { tag ->
                        val end = start + tag.length
                        terminatingAt(end) && (start until end).none { protected[it] }
                    }
                } else {
                    candidates.firstOrNull { tag ->
                        val end = start + tag.length
                        content.startsWith(tag, start) && terminatingAt(end, confirmed = true) &&
                            (start until end).none { protected[it] }
                    }
                }
                if (tag != null) {
                    next = start + tag.length
                    spans += NoteTagSpan(marker, next, tag)
                }
            }
            marker = content.indexOf('#', next)
        }
        return spans
    }

    private fun terminatingAt(end: Int, confirmed: Boolean = false) = end == content.length ||
        if (confirmed) confirmedTagBoundary(content.codePointAt(end)) else tagBoundary(content.codePointAt(end))
}

fun noteTagSpans(content: String, tags: List<String>? = null): List<NoteTagSpan> =
    if ('#' !in content || tags?.isEmpty() == true) emptyList() else NoteTagScanner(content, lightweight = false).spans(tags)

fun tagMarkerAt(content: String, start: Int, end: Int = start): String {
    val before = if (start == 0 || tagBoundary(content.codePointBefore(start))) "" else " "
    val after = if (end == content.length || tagBoundary(content.codePointAt(end))) "" else " "
    return "$before#$after"
}

fun initialEditorSelection(content: String): Int {
    if ('#' !in content) return content.length
    val spans = NoteTagScanner(content).spans()
    if (spans.isEmpty()) return content.length
    var cursor = content.length
    while (cursor > 0 && content[cursor - 1].isWhitespace()) cursor--
    var trailing = false
    for (span in spans.asReversed()) {
        if (span.end != cursor) break
        trailing = true
        cursor = span.start
        while (cursor > 0 && content[cursor - 1].isWhitespace()) cursor--
    }
    return if (trailing && cursor > 0) cursor else content.length
}

private fun protectedTagOffsets(content: String, lightweight: Boolean, tree: ASTNode?): BooleanArray {
    val protected = BooleanArray(content.length)
    fun protect(node: ASTNode) {
        if (node.type in protectedTagNodes) protected.fill(true, node.startOffset, node.endOffset)
        else node.children.forEach(::protect)
    }
    if (lightweight) protectTagLines(content, protected)
    else protect(tree ?: MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(content))
    bareTagURLs.findAll(content).forEach { protected.fill(true, it.range.first, it.range.last + 1) }
    return protected
}

internal val fencePattern = Regex("""^ {0,3}(`{3,}|~{3,})""")
private val protectedLine = Regex("""^(?: {4}|\t| {0,3}(?:#{1,6}(?:\s|$)|\[[^\]]+]:))""")
private val protectedInline = Regex("""<[^<>\r\n]*>|!?\[[^\[\]\r\n]*](?:\([^()\r\n]*\)|\[[^\[\]\r\n]*])?""")
private val backtickRun = Regex("`+")
internal val quotePrefix = Regex("""^(?: {0,3}>[ \t]?)+""")
private val listPrefix = Regex("""^ {0,3}(?:[-+*]|\d+[.)])[ \t]+""")
private val escape = Regex("""\\[^\r\n]""")

private data class Backticks(val start: Int, val end: Int, val escaped: Boolean)

internal fun escapedDelimiter(text: String, start: Int): Boolean {
    var slash = start
    while (slash > 0 && text[slash - 1] == '\\') slash--
    return (start - slash) % 2 != 0
}

internal data class InlineCodeSpan(val opening: Int, val start: Int, val stop: Int, val end: Int)

internal fun inlineCodeSpans(text: String): List<InlineCodeSpan> {
    if ('`' !in text) return emptyList()
    val runs = backtickRun.findAll(text).map { run ->
        Backticks(run.range.first, run.range.last + 1, escapedDelimiter(text, run.range.first))
    }.toList()
    return buildList {
        forEachBacktickSpan(runs) { open, close ->
            add(InlineCodeSpan(open.start + if (open.escaped) 1 else 0, open.end, close.start, close.end))
            true
        }
    }
}

private fun forEachBacktickSpan(ticks: List<Backticks>, accept: (Backticks, Backticks) -> Boolean) {
    val next = mutableMapOf<Int, Int>()
    val closing = IntArray(ticks.size) { -1 }
    for (index in ticks.indices.reversed()) {
        val run = ticks[index]
        val size = run.end - run.start
        closing[index] = next[size - if (run.escaped) 1 else 0] ?: -1
        next[size] = index
    }
    var index = 0
    while (index < ticks.size) {
        val stop = closing[index]
        index = if (stop >= 0 && accept(ticks[index], ticks[stop])) stop + 1 else index + 1
    }
}

private fun protectTagLines(content: String, protected: BooleanArray) {
    val ticks = mutableListOf<Backticks>()
    fun finishBlock() {
        forEachBacktickSpan(ticks) { open, close ->
            val start = open.start + if (open.escaped) 1 else 0
            if (protected[start]) false else {
                protected.fill(true, start, close.end)
                true
            }
        }
        ticks.clear()
    }
    var offset = 0
    var fence: String? = null
    var quoteDepth = 0
    for (line in content.split('\n')) {
        val quote = quotePrefix.find(line)?.value.orEmpty()
        val depth = quote.count { it == '>' }
        val prefix = quote.length
        val body = line.substring(prefix).trimEnd('\r')
        val marker = fencePattern.find(body)?.groupValues?.get(1)
        val open = fence
        if (depth != quoteDepth || body.isBlank() || marker != null ||
            protectedLine.containsMatchIn(body) || listPrefix.containsMatchIn(body)) finishBlock()
        quoteDepth = depth
        when {
            open != null -> {
                protected.fill(true, offset, offset + line.length)
                if (marker != null && marker.first() == open.first() && marker.length >= open.length &&
                    body.trim().drop(marker.length).isBlank()) fence = null
            }
            marker != null || protectedLine.containsMatchIn(body) -> {
                fence = marker
                protected.fill(true, offset, offset + line.length)
            }
            else -> {
                val start = offset + prefix
                protectedInline.findAll(body).forEach { protected.fill(true, start + it.range.first, start + it.range.last + 1) }
                escape.findAll(body).forEach { protected[start + it.range.last] = true }
                backtickRun.findAll(body).forEach { run ->
                    val at = start + run.range.first
                    ticks += Backticks(at, start + run.range.last + 1, escapedDelimiter(body, run.range.first))
                }
            }
        }
        offset += line.length + 1
    }
    finishBlock()
}

private val protectedTagNodes = setOf(
    MarkdownElementTypes.CODE_FENCE,
    MarkdownElementTypes.CODE_BLOCK,
    MarkdownElementTypes.CODE_SPAN,
    MarkdownElementTypes.INLINE_LINK,
    MarkdownElementTypes.FULL_REFERENCE_LINK,
    MarkdownElementTypes.SHORT_REFERENCE_LINK,
    MarkdownElementTypes.LINK_DEFINITION,
    MarkdownElementTypes.IMAGE,
    MarkdownElementTypes.AUTOLINK,
    MarkdownElementTypes.HTML_BLOCK,
    MarkdownElementTypes.ATX_1,
    MarkdownElementTypes.ATX_2,
    MarkdownElementTypes.ATX_3,
    MarkdownElementTypes.ATX_4,
    MarkdownElementTypes.ATX_5,
    MarkdownElementTypes.ATX_6,
    MarkdownTokenTypes.AUTOLINK,
    MarkdownTokenTypes.EMAIL_AUTOLINK,
    MarkdownTokenTypes.URL,
    MarkdownTokenTypes.HTML_TAG,
    MarkdownTokenTypes.ATX_HEADER,
)
private val bareTagURLs = Regex("""(?:(?<![A-Za-z0-9+.-])[A-Za-z][A-Za-z0-9+.-]*://|www\.)[^\s<>]+""")
private const val tagCharacterClass = """[\p{L}\p{N}\p{M}\p{So}_+&\u200D-]"""
private val tagCharacter = Regex(tagCharacterClass)
private val tagName = Regex("$tagCharacterClass+(?:/$tagCharacterClass+)*")
private val tagSeparator = Regex("""[\p{Z}\p{P}\u0009-\u000D\u0085]""")
private const val confirmedTagPunctuation = ".,!?;:()[]{}<>\"'，。！？；：、（）【】《》「」『』“”‘’…*~`|"

private fun confirmedTagBoundary(point: Int, before: Boolean = false): Boolean =
    Character.isWhitespace(point) || confirmedTagPunctuation.indexOf(String(Character.toChars(point))) >= 0 ||
        (before && (point == '-'.code || isHan(point)))

private fun isHan(point: Int) = Character.UnicodeScript.of(point) == Character.UnicodeScript.HAN

private fun tagLeftBoundary(point: Int) = tagBoundary(point) || isHan(point)

private fun tagBoundary(point: Int): Boolean =
    point != '#'.code && point != '/'.code && point != '\\'.code && point != '_'.code &&
        tagSeparator.matches(String(Character.toChars(point)))

private data class TagDisplayLine(val text: String, val ending: String, val tagOnly: Boolean, val start: Int)

private fun withoutTagLines(content: String, removed: BooleanArray, trailingOnly: Boolean, sourceLineStarts: MutableList<Int>,
    onInlineLine: (Int, Int) -> Unit): String {
    val lines = mutableListOf<TagDisplayLine>()
    var start = 0
    while (start < content.length) {
        var end = start
        while (end < content.length && content[end] != '\r' && content[end] != '\n') end++
        var next = end
        if (next < content.length && content[next] == '\r') next++
        if (next < content.length && content[next] == '\n') next++
        val tagOnly = (start until end).all { removed[it] || content[it].isWhitespace() } && (start until end).any { removed[it] }
        val text = if (tagOnly && !trailingOnly) "" else content.substring(start, end)
        if (!tagOnly) onInlineLine(start, end)
        lines += TagDisplayLine(text, content.substring(end, next), tagOnly, start)
        start = next
    }
    if (trailingOnly) {
        val lastBody = lines.indexOfLast { !it.tagOnly && it.text.isNotBlank() }
        return lines.withIndex().joinToString("") { (index, line) ->
            if (index <= lastBody || !line.tagOnly) {
                sourceLineStarts += line.start
                line.text + line.ending
            } else ""
        }
    }
    return buildString {
        fun appendLine(line: TagDisplayLine) {
            sourceLineStarts += line.start
            append(line.text)
            append(line.ending)
        }
        var index = 0
        while (index < lines.size) {
            if (lines[index].text.isNotBlank()) {
                appendLine(lines[index])
                index++
                continue
            }
            val startOfBlanks = index
            while (index < lines.size && lines[index].text.isBlank()) index++
            val blanks = lines.subList(startOfBlanks, index)
            if (blanks.none { it.tagOnly }) {
                blanks.forEach(::appendLine)
            } else if (isNotEmpty() && index < lines.size) {
                blanks.firstOrNull { !it.tagOnly }?.let(::appendLine)
            }
        }
    }
}
