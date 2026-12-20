package io.github.fermin214.moerise.presentation

private val markPattern = Regex("""(?<![=])==(?=[^\s=])([^\r\n]*?[^\s=\r\n])==(?!=)""")

fun markdownMarkSpans(text: String): List<IntRange> = markdownMarkSpans(text, inlineCodeSpans(text))

internal fun markdownMarkSpans(text: String, code: List<InlineCodeSpan>): List<IntRange> = buildList {
    var index = 0
    for (match in markPattern.findAll(text)) {
        val from = match.range.first
        val stop = match.range.last - 1
        while (index < code.size && code[index].end <= from) index++
        if (escapedDelimiter(text, from) || escapedDelimiter(text, stop) ||
            code.getOrNull(index)?.opening?.let { it <= from } == true) continue
        while (index < code.size && code[index].end <= stop) index++
        if (code.getOrNull(index)?.opening?.let { it <= match.range.last } != true) add(match.range)
    }
}
