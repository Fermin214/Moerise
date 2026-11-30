package io.github.fermin214.moerise.presentation

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import kotlin.test.*

class MarkdownEditorStyleTest {
    @Test
    fun markerStylesResetFormattingAndFollowSelectionLines() {
        val text = "**~~删~~**\n*斜体* [链接](https://example.com)\n普通"
        val palette = LightMoerisePalette
        val active = markdownEditorActiveLines(text, TextRange(3, 2))
        assertEquals(0..text.indexOf('\n'), active)
        val styled = markdownEditorTransformation(text, palette, active).filter(AnnotatedString(text)).text
        val composing = markdownEditorTransformation(text, palette).filter(AnnotatedString(text)).text
        for (offset in listOf(0, 2, text.indexOf("*斜"), text.indexOf("https"))) {
            val marker = styled.spanStyles.last { offset in it.start until it.end }.item
            assertEquals(FontWeight.Normal, marker.fontWeight)
            assertEquals(FontStyle.Normal, marker.fontStyle)
            assertEquals(TextDecoration.None, marker.textDecoration)
            assertEquals(if (offset in active) palette.Muted else palette.Muted.copy(alpha = 0.42f), marker.color)
            assertEquals(palette.Muted, composing.spanStyles.last { offset in it.start until it.end }.item.color)
        }
        val selected = markdownEditorActiveLines(text, TextRange(text.indexOf("链接"), 2))
        assertEquals(0..text.lastIndexOf('\n'), selected)
    }

    @Test
    fun inlineAndFencedCodeUsePaperBackgroundInBothThemes() {
        val text = "写 `代码`\n~~~\n围栏\n~~~"
        for (palette in listOf(LightMoerisePalette, DarkMoerisePalette)) {
            val styled = markdownEditorTransformation(text, palette).filter(AnnotatedString(text)).text
            for (offset in listOf(text.indexOf("代码"), text.indexOf("围栏"))) {
                val code = styled.spanStyles.last { offset in it.start until it.end }.item
                assertEquals(palette.SurfaceMuted, code.background)
                assertEquals(FontFamily.Monospace, code.fontFamily)
            }
        }
    }

    @Test
    fun visualStylesKeepTextSelectionAndChineseCompositionOffsets() {
        val original = TextFieldValue("## 标题\n**你好**nihao #标签", TextRange(17, 15), TextRange(12, 17))
        val styled = markdownEditorTransformation(original.text).filter(original.annotatedString)
        assertEquals(original.text, styled.text.text)
        assertTrue(styled.text.spanStyles.isNotEmpty())
        assertSame(OffsetMapping.Identity, styled.offsetMapping)
        assertEquals(original.selection, TextRange(styled.offsetMapping.originalToTransformed(original.selection.start),
            styled.offsetMapping.originalToTransformed(original.selection.end)))
        val composing = assertNotNull(original.composition)
        assertEquals(composing, TextRange(styled.offsetMapping.transformedToOriginal(composing.start),
            styled.offsetMapping.transformedToOriginal(composing.end)))
    }
}
