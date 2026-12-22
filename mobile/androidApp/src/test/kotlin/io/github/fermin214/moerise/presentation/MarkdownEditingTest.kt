package io.github.fermin214.moerise.presentation

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownEditingTest {
    private fun field(text: String, cursor: Int = text.length) = TextFieldValue(text, TextRange(cursor))

    @Test
    fun continuesEachSupportedPrefixAndExitsEmptyItems() {
        for ((before, after) in listOf(
            "> 摘录" to "> 摘录\n> ", "- [x] 已完成" to "- [x] 已完成\n- [ ] ",
            "  - [ ] 待办" to "  - [ ] 待办\n  - [ ] ", "* 一项" to "* 一项\n* ",
            "- 一项" to "- 一项\n- ", "9. 一项" to "9. 一项\n10. ",
            "> " to "", "- [ ] " to "", "1. " to "",
        )) assertEquals(field(after), continueMarkdownInput(field(before), field("$before\n")))
        assertEquals(field("甲\n\n乙", 2), continueMarkdownInput(field("甲\n> \n乙", 4), field("甲\n> \n\n乙", 5)))
    }

    @Test
    fun convertsOnlySingleInputOutsideCompositionAndLeavesPasteAlone() {
        assertEquals(field("旧稿\n> "), continueMarkdownInput(field("旧稿\n》"), field("旧稿\n》 ")))
        assertEquals(field("> "), continueMarkdownInput(field("》").copy(composition = TextRange(0, 1)), field("》 ")))
        assertEquals(field("- 中文\n- "), continueMarkdownInput(field("- 中文").copy(composition = TextRange(2, 4)), field("- 中文\n")))
        for ((before, input) in listOf("- []" to " ", "- 【" to "】", "- 【】" to " ")) {
            assertEquals(field("- [ ] "), continueMarkdownInput(field(before), field(before + input)))
        }
        for ((before, next) in listOf(
            field("甲》") to field("甲》 "),
            field("- 甲") to field("- 甲\n乙\n丙"),
            field("- 甲乙", 3) to field("- 甲\n乙", 4),
            field("》") to field("》 ").copy(composition = TextRange(0, 2)),
        )) assertEquals(next, continueMarkdownInput(before, next))
    }

    @Test
    fun quoteButtonTogglesSingleAndMultilineSelectionsIncludingBlankLines() {
        assertEquals(field("> ", 2), toggleQuoteSelection(field("", 0)))
        val single = field("前文\n  正文")
        val quotedSingle = toggleQuoteSelection(single)
        assertEquals(field("前文\n  > 正文"), quotedSingle)
        assertEquals(single, toggleQuoteSelection(quotedSingle))

        val multi = TextFieldValue("第一段\n\n第二段", TextRange(0, 8))
        val quotedMulti = toggleQuoteSelection(multi)
        assertEquals(TextFieldValue("> 第一段\n>\n> 第二段", TextRange(2, 13)), quotedMulti)
        assertEquals(TextFieldValue("第一段\n\n第二段", TextRange(0, 8)), toggleQuoteSelection(quotedMulti))

        val partial = TextFieldValue("> 第一段\n\n第二段", TextRange(0, 10))
        val nested = toggleQuoteSelection(partial)
        assertEquals(TextFieldValue("> > 第一段\n>\n> 第二段", TextRange(2, 15)), nested)
        assertEquals(partial, toggleQuoteSelection(nested))

        val reversed = TextFieldValue("甲\n\n乙\n丙", TextRange(5, 0))
        val quotedReversed = TextFieldValue("> 甲\n>\n> 乙\n丙", TextRange(10, 2))
        assertEquals(quotedReversed, toggleQuoteSelection(reversed))
        assertEquals(reversed, toggleQuoteSelection(quotedReversed))
        assertEquals(field(">     代码"), toggleQuoteSelection(field("    代码")))
        assertEquals(field("    代码"), toggleQuoteSelection(field(">     代码")))
        val composing = field("文").copy(composition = TextRange(0, 1))
        assertEquals(composing, toggleQuoteSelection(composing))
    }
}
