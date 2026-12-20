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

internal enum class WritingFormat(val syntax: String, val line: Boolean) {
    Quote("> ", true), Task("- [ ] ", true), List("- ", true), Bold("**", false), Highlight("==", false), Code("`", false),
}

internal fun applyWritingFormat(field: TextFieldValue, format: WritingFormat): TextFieldValue {
    if (field.composition != null) return field
    val text = field.text
    val start = field.selection.min
    val end = field.selection.max
    val syntax = format.syntax
    if (!format.line) {
        val value = text.substring(start, end)
        return field.copy(text = text.replaceRange(start, end, syntax + value + syntax),
            selection = TextRange(if (start == end) start + syntax.length else end + 2 * syntax.length))
    }
    val lineStart = text.lastIndexOf('\n', start - 1) + 1
    val lineEnd = text.indexOf('\n', start).takeIf { it >= 0 } ?: text.length
    val line = text.substring(lineStart, lineEnd)
    val indent = line.takeWhile { it == ' ' || it == '\t' }.length
    val markerStart = lineStart + indent
    val marker = continuation.find(line)?.groups?.get(2)?.value.orEmpty()
    val toggleOff = when (format) {
        WritingFormat.Task -> marker.startsWith("- [") || marker.startsWith("* [")
        WritingFormat.List -> marker == "- " || marker == "* "
        else -> marker == syntax
    }
    val replacement = if (toggleOff) "" else syntax
    fun shift(offset: Int) = if (offset < markerStart) offset else
        maxOf(markerStart + replacement.length, offset - marker.length + replacement.length)
    return field.copy(text = text.replaceRange(markerStart, markerStart + marker.length, replacement),
        selection = TextRange(shift(field.selection.start), shift(field.selection.end)))
}
