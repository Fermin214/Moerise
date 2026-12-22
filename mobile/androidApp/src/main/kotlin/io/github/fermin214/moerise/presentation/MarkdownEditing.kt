package io.github.fermin214.moerise.presentation

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

private val continuation = Regex("""^([ \t]*)(> |[-*] (?:\[[ xX]\] )?|\d{1,9}\. )""")

internal fun continueMarkdownInput(previous: TextFieldValue, next: TextFieldValue): TextFieldValue {
    if (next.composition != null || !previous.selection.collapsed ||
        !next.selection.collapsed) return next
    val caret = previous.selection.start
    if (next.selection.start != caret + 1 || next.text.length != previous.text.length + 1 ||
        next.text.removeRange(caret, caret + 1) != previous.text) return next
    val lineStart = previous.text.lastIndexOf('\n', caret - 1) + 1
    val prefixInput = next.text.substring(lineStart, caret + 1)
    val normalized = when (prefixInput) {
        "》 " -> "> "
        "- [] ", "- 【】", "- 【】 " -> "- [ ] "
        else -> null
    }
    if (normalized != null) {
        return next.copy(text = next.text.replaceRange(lineStart, caret + 1, normalized),
            selection = TextRange(lineStart + normalized.length))
    }
    if (next.text[caret] != '\n' || caret < previous.text.length && previous.text[caret] != '\n') return next
    val line = previous.text.substring(lineStart, caret)
    val prefix = continuation.find(line) ?: return next
    if (line.substring(prefix.value.length).isBlank()) {
        return next.copy(text = next.text.removeRange(lineStart, caret + 1), selection = TextRange(lineStart))
    }
    val (indent, marker) = prefix.destructured
    val following = indent + when {
        marker.startsWith("- [") || marker.startsWith("* [") -> "${marker.first()} [ ] "
        marker.first().isDigit() -> "${marker.substringBefore('.').toInt() + 1}. "
        else -> marker
    }
    val cursor = caret + 1
    return next.copy(text = next.text.replaceRange(cursor, cursor, following), selection = TextRange(cursor + following.length))
}

private val quoteLinePrefix = Regex("""^( {0,3})>[ \t]?""")

internal fun toggleQuoteSelection(field: TextFieldValue): TextFieldValue {
    if (field.composition != null) return field
    val text = field.text
    val selMin = field.selection.min
    val selMax = field.selection.max
    val blockStart = text.lastIndexOf('\n', selMin - 1) + 1
    val endProbe = if (selMax > selMin && text.getOrNull(selMax - 1) == '\n') selMax - 1 else selMax
    val blockEnd = text.indexOf('\n', endProbe).takeIf { it >= 0 } ?: text.length
    val block = text.substring(blockStart, blockEnd)
    val relStart = field.selection.start - blockStart
    val relEnd = field.selection.end - blockStart
    val lines = block.split('\n')
    val quoted = lines.map { quoteLinePrefix.find(it) }
    val remove = lines.any { it.isNotBlank() } && lines.indices.all { lines[it].isBlank() || quoted[it] != null }
    if (selMin == selMax && lines.size == 1 && lines[0].isBlank()) {
        return field.copy(text = text.replaceRange(blockStart, blockEnd, "> "), selection = TextRange(blockStart + 2))
    }
    var offset = 0
    var mappedStart = relStart
    var mappedEnd = relEnd
    val nextLines = lines.mapIndexed { index, line ->
        val match = quoted[index]
        val indent = line.takeWhile { it == ' ' || it == '\t' }
        var start = if (remove) match?.groupValues?.get(1)?.length ?: 0
            else if (indent.length <= 3 && '\t' !in indent) indent.length else 0
        var length = 0
        var prefix = ""
        if (remove && match != null) length = match.value.length - start
        else if (!remove && match == null) {
            if (line.isNotBlank()) prefix = "> "
            else { start = 0; length = line.length; prefix = ">" }
        }
        val at = offset + start
        fun shift(point: Int) = if (point < at) point else maxOf(at + prefix.length, point + prefix.length - length)
        mappedStart = shift(mappedStart)
        mappedEnd = shift(mappedEnd)
        val next = line.replaceRange(start, start + length, prefix)
        offset += next.length + 1
        next
    }
    return field.copy(
        text = text.replaceRange(blockStart, blockEnd, nextLines.joinToString("\n")),
        selection = TextRange(blockStart + mappedStart, blockStart + mappedEnd),
    )
}
