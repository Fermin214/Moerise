package io.github.fermin214.moerise.presentation

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.sp
import io.github.fermin214.moerise.presentation.MarkdownHighlightStyle.*

internal fun markdownEditorActiveLines(text: String, selection: TextRange): IntRange {
    val start = text.lastIndexOf('\n', selection.min - 1) + 1
    val end = text.indexOf('\n', selection.max).takeIf { it >= 0 } ?: text.length
    return start..end
}

internal fun markdownEditorTransformation(
    text: String,
    palette: MoerisePalette = LightMoerisePalette,
    activeLineRange: IntRange? = null,
    spans: List<MarkdownHighlightSpan> = markdownHighlightSpans(text),
): VisualTransformation {
    return VisualTransformation { original ->
        val highlighted = if (original.text == text && spans.isNotEmpty()) buildAnnotatedString {
            append(original)
            for ((start, end, style) in spans) {
                addStyle(when (style) {
                    Heading1 -> SpanStyle(fontWeight = palette.HeadingWeight, fontSize = 20.sp)
                    Heading2, Heading3, Heading4 -> SpanStyle(fontWeight = palette.HeadingWeight, fontSize = 17.sp)
                    Heading5, Heading6 -> SpanStyle(fontWeight = palette.HeadingWeight, fontSize = 15.sp)
                    SyntaxMarker, LinkMeta -> continue
                    ListPrefix, QuotePrefix, QuoteBody, TaskPrefix, Divider -> SpanStyle(color = palette.Muted)
                    Highlight -> SpanStyle(background = palette.HighlightBg)
                    Bold -> SpanStyle(fontWeight = if (palette.dark) FontWeight.Medium else FontWeight.Bold)
                    Italic -> SpanStyle(fontStyle = FontStyle.Italic)
                    Strike -> SpanStyle(textDecoration = TextDecoration.LineThrough)
                    InlineCode, CodeFence -> SpanStyle(fontFamily = FontFamily.Monospace, color = palette.Muted,
                        background = palette.SurfaceMuted)
                    LinkLabel -> SpanStyle(color = palette.Accent, textDecoration = TextDecoration.Underline)
                    Tag -> SpanStyle(color = palette.Accent)
                }, start, end)
            }
            for ((start, end, style) in spans) {
                if (style != SyntaxMarker && style != LinkMeta) continue
                val active = activeLineRange == null || start <= activeLineRange.last && end > activeLineRange.first
                addStyle(SpanStyle(
                    color = if (active) palette.Muted else palette.Muted.copy(alpha = 0.42f),
                    fontWeight = FontWeight.Normal,
                    fontStyle = FontStyle.Normal,
                    textDecoration = TextDecoration.None,
                ), start, end)
            }
        } else original
        TransformedText(highlighted, OffsetMapping.Identity)
    }
}
