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
    fun formatButtonsWrapSelectionsAndToggleLinePrefixes() {
        for (format in listOf(WritingFormat.Quote, WritingFormat.Task, WritingFormat.List)) {
            val source = field("前文\n  正文")
            val formatted = applyWritingFormat(source, format)
            assertEquals(field("前文\n  ${format.syntax}正文"), formatted)
            assertEquals(source, applyWritingFormat(formatted, format))
        }
        assertEquals(field("甲\n乙", 3), applyWritingFormat(field("甲\n- [X] 乙"), WritingFormat.Task))
        assertEquals(field("- 条目"), applyWritingFormat(field("* [ ] 条目"), WritingFormat.List))
        for (format in listOf(WritingFormat.Bold, WritingFormat.Highlight, WritingFormat.Code)) {
            val syntax = format.syntax
            assertEquals(field("甲$syntax$syntax", 1 + syntax.length), applyWritingFormat(field("甲"), format))
            assertEquals(field("甲${syntax}乙${syntax}丙", 2 + 2 * syntax.length),
                applyWritingFormat(TextFieldValue("甲乙丙", TextRange(2, 1)), format))
        }
        val composing = field("文").copy(composition = TextRange(0, 1))
        assertEquals(composing, applyWritingFormat(composing, WritingFormat.Bold))
    }
}
