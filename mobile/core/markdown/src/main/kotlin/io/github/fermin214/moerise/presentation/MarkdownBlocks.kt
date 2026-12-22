package io.github.fermin214.moerise.presentation

import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser

fun flipTaskAtOffset(content: String, sourceOffset: Int): String? {
    if (content.getOrNull(sourceOffset - 1) != '[' || content.getOrNull(sourceOffset + 1) != ']') return null
    val marker = when (content[sourceOffset]) {
        ' ' -> "x"
        'x', 'X' -> " "
        else -> return null
    }
    return content.replaceRange(sourceOffset, sourceOffset + 1, marker)
}

internal fun markdownTree(content: String, parseInlines: Boolean): ASTNode =
    MarkdownParser(GFMFlavourDescriptor()).parse(MarkdownElementTypes.MARKDOWN_FILE, content, parseInlines)

fun splitMarkdownBlocks(content: String): List<String> = splitMarkdownBlocksWithLines(content).map { it.first }

fun splitMarkdownBlocksWithLines(content: String): List<Pair<String, Int>> {
    if (content.isBlank()) return emptyList()
    val normalized = content.replace("\r\n", "\n").replace('\r', '\n')
    val blocks = mutableListOf<Pair<String, Int>>()
    var offset = 0
    var line = 0
    for (node in markdownTree(normalized, parseInlines = false).children) {
        if (node.type == MarkdownTokenTypes.EOL || node.type == MarkdownTokenTypes.WHITE_SPACE) continue
        while (offset < node.startOffset) {
            if (normalized[offset++] == '\n') line++
        }
        blocks += normalized.substring(node.startOffset, node.endOffset) to line
    }
    return blocks
}
