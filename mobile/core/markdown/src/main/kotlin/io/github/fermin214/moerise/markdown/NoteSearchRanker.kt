package io.github.fermin214.moerise.markdown

import java.util.Locale

data class DirectSearchQuery(
    val norm: String,
    val tag: String,
    val tokens: List<String>,
)

data class DirectRankKey(
    val tier: Int,
    val sub1: Int,
    val sub2: Int,
)

object NoteSearchRanker {
    private val whitespace = Regex("[\\s\\p{Z}]+")
    private val lineSplit = Regex("\\r\\n|\\r|\\n")
    private val headingPrefix = Regex("^#{1,6}[ \\t]+")

    fun normalizeSearchText(input: String): String =
        input.lowercase(Locale.ROOT).replace(whitespace, " ").trim()

    fun extractSearchTitleLine(content: String): String {
        for (line in lineSplit.split(content)) {
            var trimmed = line.trimStart()
            if (trimmed.isEmpty()) continue
            trimmed = headingPrefix.replaceFirst(trimmed, "")
            val normalized = normalizeSearchText(trimmed)
            if (normalized.isNotEmpty()) return normalized
        }
        return ""
    }

    fun prepareQuery(raw: String): DirectSearchQuery {
        val norm = normalizeSearchText(raw)
        if (norm.isEmpty()) return DirectSearchQuery("", "", emptyList())
        val seen = LinkedHashSet<String>()
        for (tok in norm.split(' ')) {
            if (tok.isNotEmpty()) seen.add(tok)
        }
        val tag = if (norm.startsWith("#")) norm.substring(1) else norm
        return DirectSearchQuery(norm = norm, tag = tag, tokens = seen.toList())
    }

    private fun runeLength(text: String): Int = text.codePointCount(0, text.length)

    private fun runeIndexOf(haystack: String, needle: String): Int {
        if (needle.isEmpty()) return -1
        val idx = haystack.indexOf(needle)
        if (idx < 0) return -1
        return haystack.codePointCount(0, idx)
    }

    fun score(query: DirectSearchQuery, content: String, tags: List<String>): DirectRankKey? {
        if (query.norm.isEmpty()) return null
        val titleLine = extractSearchTitleLine(content)
        val bodyNorm = normalizeSearchText(content)
        val tagsNorm = tags.mapNotNull { tag ->
            val n = normalizeSearchText(tag).removePrefix("#")
            n.ifEmpty { null }
        }
        val exactTag = query.tag.isNotEmpty() && query.tag in tagsNorm
        val bodyPos = runeIndexOf(bodyNorm, query.norm)

        if (titleLine.isNotEmpty() && titleLine == query.norm) {
            return DirectRankKey(tier = 1, sub1 = 0, sub2 = 0)
        }
        val titlePos = runeIndexOf(titleLine, query.norm)
        if (titlePos >= 0) {
            return DirectRankKey(tier = 2, sub1 = titlePos, sub2 = runeLength(titleLine))
        }
        if (exactTag || bodyPos >= 0) {
            return DirectRankKey(
                tier = 3,
                sub1 = if (exactTag) 0 else 1,
                sub2 = if (bodyPos >= 0) bodyPos else (1 shl 30),
            )
        }
        if (query.tokens.size >= 2) {
            var titleHits = 0
            var firstPos = 1 shl 30
            for (tok in query.tokens) {
                val tTag = tok.removePrefix("#")
                val bPos = runeIndexOf(bodyNorm, tok)
                val tMatch = tTag.isNotEmpty() && tagsNorm.any { it.contains(tTag) }
                if (bPos < 0 && !tMatch) return null
                if (bPos >= 0 && bPos < firstPos) firstPos = bPos
                if (runeIndexOf(titleLine, tok) >= 0) titleHits++
            }
            return DirectRankKey(tier = 4, sub1 = -titleHits, sub2 = firstPos)
        }
        return null
    }

    fun matches(rawQuery: String, content: String, tags: List<String>): Boolean {
        val query = prepareQuery(rawQuery)
        if (query.norm.isEmpty()) return true
        return score(query, content, tags) != null
    }

    fun compareKeys(a: DirectRankKey, b: DirectRankKey): Int {
        if (a.tier != b.tier) return a.tier.compareTo(b.tier)
        if (a.sub1 != b.sub1) return a.sub1.compareTo(b.sub1)
        return a.sub2.compareTo(b.sub2)
    }
}
