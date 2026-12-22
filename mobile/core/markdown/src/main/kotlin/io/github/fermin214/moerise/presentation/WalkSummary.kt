package io.github.fermin214.moerise.presentation

import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.html.entities.EntityConverter
import org.intellij.markdown.parser.LinkMap

internal const val markdownDivider = """ {0,3}(?:(?:-[ \t]*){3,}|(?:\*[ \t]*){3,}|(?:_[ \t]*){3,})"""
private val summaryDivider = Regex(markdownDivider)
private val summaryPrefix = Regex("""^ {0,3}(?:#{1,6}[ \t]+|>[ \t]?)""")
private val summaryListPrefix = Regex("""^[ \t]*(?:([-+*])|\d+[.)])[ \t]+""")
private val summaryTaskPrefix = Regex("""^\[[ xX]\][ \t]+""")
private val summaryRuns = Regex("""\*+|_+|~+|\n""")

internal data class WalkSummarySource(val body: String, val tree: ASTNode?)

internal fun walkSummarySource(content: String, tags: List<String>): WalkSummarySource {
    val normalized = content.replace("\r\n", "\n").replace('\r', '\n')
    val tagTree = if (tags.isNotEmpty() && '#' in normalized) markdownTree(normalized, parseInlines = true) else null
    val body = trailingTagPresentation(normalized, tags, tagTree).body
    val tree = if ("```" !in body && "~~~" !in body) null
        else if (body == normalized && tagTree != null) tagTree else markdownTree(body, parseInlines = false)
    return WalkSummarySource(body, tree)
}

fun walkSummaryBody(content: String, tags: List<String>): String {
    val (body, tree) = walkSummarySource(content, tags)
    val parts = mutableListOf<String>()
    var offset = 0
    fun visit(node: ASTNode) {
        if (node.type == MarkdownElementTypes.CODE_FENCE) {
            val lineStart = body.lastIndexOf('\n', node.startOffset - 1) + 1
            val start = maxOf(lineStart, offset)
            if (start > offset) parts += summarizeProse(body.substring(offset, start))
            for (child in node.children) {
                if (child.type == MarkdownTokenTypes.CODE_FENCE_CONTENT) {
                    parts += body.substring(child.startOffset, child.endOffset)
                }
            }
            offset = node.endOffset
        } else {
            node.children.forEach(::visit)
        }
    }
    tree?.let(::visit)
    parts += summarizeProse(body.substring(offset))
    return foldSummaryWhitespace(parts.joinToString(" "))
}

private fun foldSummaryWhitespace(text: String): String = buildString(text.length) {
    var offset = 0
    var pendingSpace = false
    while (offset < text.length) {
        val codePoint = text.codePointAt(offset)
        if (Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) {
            pendingSpace = isNotEmpty()
        } else {
            if (pendingSpace) append(' ')
            appendCodePoint(codePoint)
            pendingSpace = false
        }
        offset += Character.charCount(codePoint)
    }
}

private fun summarizeProse(text: String): String {
    val parts = mutableListOf<String>()
    val prose = mutableListOf<String>()
    fun finishProse() {
        if (prose.isNotEmpty()) parts += cleanSummaryProse(prose.joinToString("\n"))
        prose.clear()
    }
    for (line in text.lineSequence()) {
        if (line.isBlank()) finishProse()
        else if (prose.isEmpty() && (line.startsWith("    ") || line.startsWith('\t'))) parts += line
        else prose += line
    }
    finishProse()
    return parts.joinToString(" ")
}

private fun cleanSummaryProse(text: String): String {
    val removed = BooleanArray(text.length)
    val code = inlineCodeSpans(text)
    for (span in code) {
        removed.fill(true, span.opening, span.start)
        removed.fill(true, span.stop, span.end)
    }
    var codeIndex = 0
    fun insideCode(offset: Int): Boolean {
        while (codeIndex < code.size && code[codeIndex].end <= offset) codeIndex++
        return codeIndex < code.size && code[codeIndex].opening <= offset
    }
    val listIndents = mutableListOf<Int>()
    var offset = 0
    for (line in text.lineSequence()) {
        val start = offset
        offset += line.length + 1
        if (insideCode(start)) continue
        val indent = line.takeWhile { it == ' ' || it == '\t' }.replace("\t", "  ").length
        while ((listIndents.lastOrNull() ?: 0) > indent) listIndents.removeAt(listIndents.lastIndex)
        val item = summaryListPrefix.find(line)
        if (summaryDivider.matches(line)) {
            removed.fill(true, start, start + line.length)
            listIndents.clear()
        } else if (item != null && indent - (listIndents.lastOrNull() ?: 0) <= 3) {
            val task = if (item.groups[1] == null) null else summaryTaskPrefix.find(line.substring(item.value.length))
            removed.fill(true, start, start + item.value.length + (task?.value?.length ?: 0))
            listIndents += item.value.replace("\t", "  ").length
        } else {
            summaryPrefix.find(line)?.let { removed.fill(true, start, start + it.value.length) }
        }
    }
    for (mark in markdownMarkSpans(text, code)) {
        removed.fill(true, mark.first, mark.first + 2)
        removed.fill(true, mark.last - 1, mark.last + 1)
    }
    codeIndex = 0
    val openers = listOf("*", "**", "__", "~~").associateWith { mutableListOf<Int>() }
    for (run in summaryRuns.findAll(text)) {
        val raw = run.value
        if (raw == "\n") {
            openers.values.forEach { it.clear() }
            continue
        }
        val escaped = escapedDelimiter(text, run.range.first)
        val marker = if (escaped) raw.drop(1) else raw
        val stack = openers[marker] ?: continue
        val start = run.range.first + if (escaped) 1 else 0
        val end = run.range.last + 1
        if (removed[start] || insideCode(start)) continue
        val before = if (start > 0) text.codePointBefore(start) else ' '.code
        val after = if (end < text.length) text.codePointAt(end) else ' '.code
        val beforeSpace = Character.isWhitespace(before) || Character.isSpaceChar(before)
        val afterSpace = Character.isWhitespace(after) || Character.isSpaceChar(after)
        val punctuation = Character.DASH_PUNCTUATION.toInt()..Character.FINAL_QUOTE_PUNCTUATION.toInt()
        val beforePunctuation = Character.getType(before) in punctuation
        val afterPunctuation = Character.getType(after) in punctuation
        val left = !afterSpace && (!afterPunctuation || beforeSpace || beforePunctuation)
        val right = !beforeSpace && (!beforePunctuation || afterSpace || afterPunctuation)
        if (stack.isNotEmpty() && right && (marker != "__" || !left || afterPunctuation)) {
            val opening = stack.removeAt(stack.lastIndex)
            removed.fill(true, opening, opening + marker.length)
            removed.fill(true, start, end)
            for (other in openers.values) {
                while (other.isNotEmpty() && other.last() > opening) other.removeAt(other.lastIndex)
            }
        } else if (left && (marker != "__" || !right || beforePunctuation)) stack += start
    }
    return buildString(text.length) {
        for (index in text.indices) if (!removed[index]) append(text[index])
    }
}

fun walkStartPriority(body: String, hasAttachment: Boolean): Int? = when {
    body.codePointCount(0, body.length) >= 12 -> 0
    body.isNotEmpty() -> 1
    hasAttachment -> 2
    else -> null
}

fun limitWalkSummary(text: String): String = if (text.codePointCount(0, text.length) > 64) {
    text.substring(0, text.offsetByCodePoints(0, 64)) + "…"
} else text

fun plainReadableBody(content: String, tags: List<String>? = null): String {
    val presentation = if (tags == null) localNotePresentation(content) else notePresentation(content, tags)
    val body = presentation.body.replace("\r\n", "\n").replace('\r', '\n')
    if (body.isBlank()) return content
    val tree = markdownTree(body, parseInlines = true)
    val references = LinkMap.buildLinkMap(tree, body)
    val removed = BooleanArray(body.length)
    val literal = BooleanArray(body.length)
    fun remove(start: Int, end: Int) = removed.fill(true, start, end)
    fun raw(node: ASTNode) = body.substring(node.startOffset, node.endOffset)
    fun linkText(node: ASTNode): ASTNode? {
        val label = node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_LABEL }
        if (node.type != MarkdownElementTypes.INLINE_LINK &&
            (label == null || references.getLinkInfo(raw(label)) == null)) return null
        return node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_TEXT } ?: label
    }
    fun visit(node: ASTNode) {
        val children = node.children
        when (node.type) {
            MarkdownElementTypes.CODE_FENCE -> {
                literal.fill(true, node.startOffset, node.endOffset)
                remove(node.startOffset, node.endOffset)
                val first = children.indexOfFirst { it.type == MarkdownTokenTypes.CODE_FENCE_CONTENT }
                val last = children.indexOfLast { it.type == MarkdownTokenTypes.CODE_FENCE_CONTENT }
                if (first >= 0) for (child in children.subList(first, last + 1)) {
                    if (child.type == MarkdownTokenTypes.CODE_FENCE_CONTENT || child.type == MarkdownTokenTypes.EOL) {
                        removed.fill(false, child.startOffset, child.endOffset)
                    }
                }
                return
            }
            MarkdownElementTypes.CODE_SPAN -> {
                literal.fill(true, node.startOffset, node.endOffset)
                remove(node.startOffset, children.first().endOffset)
                remove(children.last().startOffset, node.endOffset)
                return
            }
            MarkdownElementTypes.CODE_BLOCK -> {
                literal.fill(true, node.startOffset, node.endOffset)
                return
            }
            MarkdownElementTypes.EMPH -> {
                remove(node.startOffset, node.startOffset + 1)
                remove(node.endOffset - 1, node.endOffset)
            }
            MarkdownElementTypes.STRONG, GFMElementTypes.STRIKETHROUGH -> {
                remove(node.startOffset, node.startOffset + 2)
                remove(node.endOffset - 2, node.endOffset)
            }
            MarkdownElementTypes.INLINE_LINK, MarkdownElementTypes.FULL_REFERENCE_LINK,
            MarkdownElementTypes.SHORT_REFERENCE_LINK -> {
                val label = linkText(node)
                if (label != null) {
                    remove(node.startOffset, label.startOffset + 1)
                    remove(label.endOffset - 1, node.endOffset)
                    visit(label)
                    return
                }
            }
            MarkdownElementTypes.IMAGE -> {
                val link = children.firstOrNull { it.type == MarkdownElementTypes.INLINE_LINK ||
                    it.type == MarkdownElementTypes.FULL_REFERENCE_LINK || it.type == MarkdownElementTypes.SHORT_REFERENCE_LINK }
                if (link != null && linkText(link) != null) remove(node.startOffset, node.startOffset + 1)
            }
            MarkdownElementTypes.AUTOLINK -> {
                literal.fill(true, node.startOffset, node.endOffset)
                remove(node.startOffset, node.startOffset + 1)
                remove(node.endOffset - 1, node.endOffset)
                return
            }
            MarkdownTokenTypes.EMAIL_AUTOLINK -> {
                literal.fill(true, node.startOffset, node.endOffset)
                if (body.getOrNull(node.startOffset - 1) == '<' && body.getOrNull(node.endOffset) == '>') {
                    remove(node.startOffset - 1, node.startOffset)
                    remove(node.endOffset, node.endOffset + 1)
                }
                return
            }
            MarkdownElementTypes.LINK_DEFINITION, MarkdownTokenTypes.BLOCK_QUOTE,
            MarkdownTokenTypes.LIST_BULLET, MarkdownTokenTypes.LIST_NUMBER, GFMTokenTypes.CHECK_BOX,
            MarkdownTokenTypes.ATX_HEADER, MarkdownTokenTypes.SETEXT_1, MarkdownTokenTypes.SETEXT_2,
            MarkdownTokenTypes.HORIZONTAL_RULE -> {
                remove(node.startOffset, node.endOffset)
                return
            }
            MarkdownTokenTypes.WHITE_SPACE -> {
                quotePrefix.find(raw(node))?.let { remove(node.startOffset, node.startOffset + it.value.length) }
            }
            MarkdownTokenTypes.ATX_CONTENT -> {
                val text = raw(node)
                remove(node.startOffset, node.startOffset + text.length - text.trimStart().length)
                remove(node.startOffset + text.trimEnd().length, node.endOffset)
            }
        }
        if (node.type == MarkdownElementTypes.PARAGRAPH || node.type == MarkdownTokenTypes.ATX_CONTENT ||
            node.type == MarkdownTokenTypes.SETEXT_CONTENT) {
            for (mark in markdownMarkSpans(raw(node))) {
                remove(node.startOffset + mark.first, node.startOffset + mark.first + 2)
                remove(node.startOffset + mark.last - 1, node.startOffset + mark.last + 1)
            }
        }
        children.forEach(::visit)
    }
    visit(tree)
    val result = buildString(body.length) {
        var index = 0
        while (index < body.length) {
            if (removed[index]) {
                index++
                continue
            }
            val start = index++
            while (index < body.length && !removed[index] && literal[index] == literal[start]) index++
            val text = body.substring(start, index)
            append(if (literal[start] || ('&' !in text && '\\' !in text)) text else
                EntityConverter.replaceEntities(text, processEntities = true, processEscapes = true)
                    .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&"))
        }
    }.trim()
    return result.ifBlank { content }
}
