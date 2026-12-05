package io.github.danielpereod.opdshelf.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/** A block of a note written in Markdown, as the web shows it (static/app/markdown.js). */
sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock
    data class Paragraph(val text: String) : MdBlock

    /** A list item: `marker` is "•" or "3.", `task` whether a to-do is done (null if it is not one). */
    data class Item(val depth: Int, val marker: String, val task: Boolean?, val text: String) : MdBlock
    data class Quote(val blocks: List<MdBlock>) : MdBlock
    data class Code(val text: String) : MdBlock
    data object Rule : MdBlock
}

/** Reads the Markdown of notes: the same subset the web editor writes. */
object Markdown {
    private val list = Regex("""^(\s*)([-*+]|\d{1,9}[.)])\s+(.*)$""")
    private val heading = Regex("""^\s{0,3}(#{1,6})\s+(.*?)\s*#*\s*$""")
    private val rule = Regex("""^\s{0,3}([-*_])(\s*\1){2,}\s*$""")
    private val fence = Regex("""^\s{0,3}```.*$""")
    private val quote = Regex("""^\s{0,3}>""")
    private val task = Regex("""^\[([ xX])](?:\s+(.*))?$""")

    private fun indent(line: String) = line.takeWhile { it == ' ' || it == '\t' }.sumOf { if (it == '\t') 4 else 1 }

    private fun startsBlock(line: String) =
        heading.matches(line) || rule.matches(line) || fence.matches(line) || quote.containsMatchIn(line) || list.matches(line)

    fun blocks(md: String): List<MdBlock> {
        val lines = md.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val out = mutableListOf<MdBlock>()
        var i = 0
        // Indents of the lists open around the line, to know how deep an item is
        val depths = mutableListOf<Int>()
        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank()) { i++; continue }
            if (!list.matches(line)) depths.clear()
            when {
                fence.matches(line) -> {
                    val code = mutableListOf<String>()
                    i++
                    while (i < lines.size && !Regex("""^\s{0,3}```\s*$""").matches(lines[i])) code += lines[i++]
                    i++
                    out += MdBlock.Code(code.joinToString("\n"))
                }
                heading.matches(line) -> {
                    val m = heading.find(line)!!
                    out += MdBlock.Heading(minOf(m.groupValues[1].length, 3), m.groupValues[2])
                    i++
                }
                rule.matches(line) -> { out += MdBlock.Rule; i++ }
                quote.containsMatchIn(line) -> {
                    val inner = mutableListOf<String>()
                    while (i < lines.size && quote.containsMatchIn(lines[i])) inner += lines[i++].replace(Regex("""^\s{0,3}>\s?"""), "")
                    out += MdBlock.Quote(blocks(inner.joinToString("\n")))
                }
                list.matches(line) -> {
                    val m = list.find(line)!!
                    val at = indent(line)
                    while (depths.isNotEmpty() && depths.last() > at) depths.removeAt(depths.size - 1)
                    if (depths.isEmpty() || depths.last() < at) depths += at
                    var text = m.groupValues[3]
                    i++
                    // Lines that go on the item
                    while (i < lines.size && lines[i].isNotBlank() && !startsBlock(lines[i]) && indent(lines[i]) > at) text += "\n" + lines[i++].trim()
                    val t = task.find(text)
                    out += MdBlock.Item(
                        depth = depths.size - 1,
                        marker = m.groupValues[2].let { if (it[0].isDigit()) it.trimEnd(')', '.') + "." else "•" },
                        task = t?.let { it.groupValues[1] != " " },
                        text = t?.groupValues?.get(2) ?: text,
                    )
                }
                else -> {
                    val para = mutableListOf(line.trim())
                    i++
                    while (i < lines.size && lines[i].isNotBlank() && !startsBlock(lines[i])) para += lines[i++].trim()
                    out += MdBlock.Paragraph(para.joinToString("\n"))
                }
            }
        }
        return out
    }

    private class Rule(val regex: Regex, val style: (SpanStyle) -> SpanStyle?, val literal: Boolean = false)

    private fun rules(code: SpanStyle, link: SpanStyle) = listOf(
        Rule(Regex("""\\([!-/:-@\[-`{-~])"""), { null }, literal = true),
        Rule(Regex("""`([^`\n]+)`"""), { code }, literal = true),
        Rule(Regex("""\[([^\]\n]+)]\(([^)\s]+)\)"""), { link }),
        Rule(Regex("""\*\*(?=\S)(.*?\S)\*\*(?!\*)"""), { SpanStyle(fontWeight = FontWeight.Bold) }),
        Rule(Regex("""__(?=\S)(.*?\S)__"""), { SpanStyle(fontWeight = FontWeight.Bold) }),
        Rule(Regex("""~~(?=\S)(.*?\S)~~"""), { SpanStyle(textDecoration = TextDecoration.LineThrough) }),
        Rule(Regex("""(?<![*\w])\*(?=[^\s*])([^*\n]*?[^\s*])\*(?![*\w])"""), { SpanStyle(fontStyle = FontStyle.Italic) }),
        Rule(Regex("""(?<![_\w])_(?=[^\s_])([^_\n]*?[^\s_])_(?![_\w])"""), { SpanStyle(fontStyle = FontStyle.Italic) }),
    )

    /** Bold, italics, struck, code and links of a line, as styled text. */
    fun inline(
        text: String,
        code: SpanStyle = SpanStyle(fontFamily = FontFamily.Monospace),
        link: SpanStyle = SpanStyle(textDecoration = TextDecoration.Underline),
    ): AnnotatedString {
        val rules = rules(code, link)
        fun AnnotatedString.Builder.add(s: String) {
            var from = 0
            while (from < s.length) {
                // The rule that matches first (and, between equals, the one listed first)
                var best: Pair<Rule, MatchResult>? = null
                for (r in rules) {
                    val m = r.regex.find(s, from) ?: continue
                    if (best == null || m.range.first < best.second.range.first) best = r to m
                }
                if (best == null) { append(s.substring(from)); break }
                val (rule, m) = best
                append(s.substring(from, m.range.first))
                val inner = m.groupValues[1]
                val style = rule.style(SpanStyle())
                when {
                    style == null -> append(inner)
                    rule.literal -> withStyle(style) { append(inner) }
                    else -> withStyle(style) { add(inner) }
                }
                from = m.range.last + 1
            }
        }
        return buildAnnotatedString { add(text) }
    }

    /** A note as plain text, for searching and short previews. */
    fun plain(md: String): String = blocks(md).joinToString("\n") { block ->
        when (block) {
            is MdBlock.Heading -> inline(block.text).text
            is MdBlock.Paragraph -> inline(block.text).text
            is MdBlock.Item -> inline(block.text).text
            is MdBlock.Quote -> plain(block.blocks.joinToString("\n\n") { (it as? MdBlock.Paragraph)?.text ?: "" })
            is MdBlock.Code -> block.text
            MdBlock.Rule -> ""
        }
    }.trim()
}

/**
 * A note in Markdown, formatted: headings, lists, to-dos, quotes, code and
 * inline styles. `maxBlocks` shortens long notes in lists.
 */
@Composable
fun MarkdownText(
    md: String,
    color: Color,
    fontSize: TextUnit,
    modifier: Modifier = Modifier,
    maxBlocks: Int = Int.MAX_VALUE,
    muted: Color = shelf.muted,
    soft: Color = shelf.soft,
) {
    val blocks = remember(md) { Markdown.blocks(md) }
    val code = SpanStyle(fontFamily = FontFamily.Monospace, background = soft, fontSize = 0.9.em)
    val lineHeight = fontSize * 1.45f
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        blocks.take(maxBlocks).forEach { block -> MdBlockView(block, color, fontSize, lineHeight, code, muted, soft) }
        if (blocks.size > maxBlocks) Text("…", color = muted, fontSize = fontSize)
    }
}

@Composable
private fun MdBlockView(block: MdBlock, color: Color, fontSize: TextUnit, lineHeight: TextUnit, code: SpanStyle, muted: Color, soft: Color) {
    when (block) {
        is MdBlock.Heading -> Text(
            Markdown.inline(block.text, code), color = color, fontWeight = FontWeight.Bold,
            fontSize = fontSize * when (block.level) { 1 -> 1.35f; 2 -> 1.18f; else -> 1.05f },
            lineHeight = fontSize * 1.6f, modifier = Modifier.padding(top = 4.dp),
        )
        is MdBlock.Paragraph -> Text(Markdown.inline(block.text, code), color = color, fontSize = fontSize, lineHeight = lineHeight)
        is MdBlock.Item -> Row(Modifier.padding(start = (block.depth * 18).dp)) {
            val done = block.task == true
            if (block.task != null) {
                Box(
                    Modifier.padding(top = 3.dp, end = 8.dp).size(15.dp).clip(RoundedCornerShape(3.dp))
                        .then(if (done) Modifier.background(color) else Modifier.border(1.5.dp, muted, RoundedCornerShape(3.dp))),
                    contentAlignment = Alignment.Center,
                ) {
                    if (done) Text("✓", color = shelf.pane, fontSize = 11.sp, lineHeight = 11.sp, fontWeight = FontWeight.Bold)
                }
            } else {
                Text(block.marker, color = color, fontSize = fontSize, lineHeight = lineHeight, modifier = Modifier.widthIn(min = 16.dp).padding(end = 6.dp))
            }
            Text(
                Markdown.inline(block.text, code), color = if (done) muted else color, fontSize = fontSize, lineHeight = lineHeight,
                textDecoration = if (done) TextDecoration.LineThrough else null,
            )
        }
        is MdBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(muted.copy(alpha = 0.5f)))
            Column(Modifier.padding(start = 10.dp)) {
                block.blocks.forEach { MdBlockView(it, muted, fontSize, lineHeight, code, muted, soft) }
            }
        }
        is MdBlock.Code -> Text(
            block.text, color = color, fontFamily = FontFamily.Monospace, fontSize = fontSize * 0.88f, lineHeight = lineHeight,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(soft).padding(horizontal = 10.dp, vertical = 8.dp),
        )
        MdBlock.Rule -> HorizontalDivider(color = muted.copy(alpha = 0.4f), modifier = Modifier.padding(vertical = 6.dp))
    }
}
