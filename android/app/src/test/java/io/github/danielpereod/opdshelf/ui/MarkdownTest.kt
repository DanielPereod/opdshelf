package io.github.danielpereod.opdshelf.ui

import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import org.junit.Assert.assertEquals
import org.junit.Test

/** Notes in Markdown read as the web shows them (static/app/markdown.js). */
class MarkdownTest {
    @Test
    fun blocks() {
        val md = "# Idea\n\nFirst line\nsecond line\n\n- one\n  - inner\n- [x] done\n3. third\n\n> quoted\n\n```\ncode *here*\n```\n\n---"
        assertEquals(
            listOf(
                MdBlock.Heading(1, "Idea"),
                MdBlock.Paragraph("First line\nsecond line"),
                MdBlock.Item(0, "•", null, "one"),
                MdBlock.Item(1, "•", null, "inner"),
                MdBlock.Item(0, "•", true, "done"),
                MdBlock.Item(0, "3.", null, "third"),
                MdBlock.Quote(listOf(MdBlock.Paragraph("quoted"))),
                MdBlock.Code("code *here*"),
                MdBlock.Rule,
            ),
            Markdown.blocks(md),
        )
    }

    @Test
    fun plainNotesStayAsTheyWere() {
        assertEquals(listOf(MdBlock.Paragraph("Just a note\nwith two lines")), Markdown.blocks("Just a note\nwith two lines"))
        assertEquals("snake_case and 2*3*4", Markdown.inline("snake_case and 2*3*4").text)
    }

    @Test
    fun inlineStyles() {
        val s = Markdown.inline("a **bold *both*** and ~~no~~ `x*y` [site](https://a.org) \\*star\\*")
        assertEquals("a bold both and no x*y site *star*", s.text)
        val at = { word: String -> s.spanStyles.filter { s.text.indexOf(word) in it.start until it.end }.map { it.item } }
        assertEquals(FontWeight.Bold, at("bold").single().fontWeight)
        assertEquals(listOf(FontWeight.Bold, null), at("both").map { it.fontWeight })
        assertEquals(FontStyle.Italic, at("both")[1].fontStyle)
        assertEquals(TextDecoration.LineThrough, at("no").single().textDecoration)
        assertEquals(TextDecoration.Underline, at("site").single().textDecoration)
        assertEquals(emptyList<Any>(), at("star"))
    }

    @Test
    fun plainText() {
        assertEquals("Idea\nbold and link\ndone", Markdown.plain("# Idea\n\n- **bold** and [link](https://a.org)\n- [x] done"))
    }
}
