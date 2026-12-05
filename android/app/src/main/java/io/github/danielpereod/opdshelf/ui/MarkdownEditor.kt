package io.github.danielpereod.opdshelf.ui

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.FormatListBulleted
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.FormatBold
import androidx.compose.material.icons.outlined.FormatItalic
import androidx.compose.material.icons.outlined.FormatListNumbered
import androidx.compose.material.icons.outlined.FormatQuote
import androidx.compose.material.icons.outlined.FormatStrikethrough
import androidx.compose.material.icons.outlined.Title
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.danielpereod.opdshelf.R
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

private fun Color.css() = String.format("#%06X", 0xFFFFFF and toArgb())

/**
 * Writes a note in Markdown, formatting it as it is typed, like Notion and like
 * the web: the web's own editor (static/app/markdown.js) in a WebView, so both
 * write the same Markdown. "# " makes a heading, "- " a list, "[] " a to-do,
 * "/" opens a menu of blocks; the bar below does the same with a tap.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MarkdownEditor(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    height: Dp = 200.dp,
    focus: Boolean = false,
) {
    val latest by rememberUpdatedState(onChange)
    val start = remember { value }
    var web by remember { mutableStateOf<WebView?>(null) }
    val texts = mapOf(
        "Text" to stringResource(R.string.md_text), "Heading 1" to stringResource(R.string.md_heading1),
        "Heading 2" to stringResource(R.string.md_heading2), "Heading 3" to stringResource(R.string.md_heading3),
        "Bulleted list" to stringResource(R.string.md_bullets), "Numbered list" to stringResource(R.string.md_numbers),
        "To-do list" to stringResource(R.string.md_todo), "Quote" to stringResource(R.string.md_quote),
        "Code" to stringResource(R.string.md_code), "Divider" to stringResource(R.string.md_divider),
        "Bold" to stringResource(R.string.md_bold), "Italics" to stringResource(R.string.md_italics),
        "Strikethrough" to stringResource(R.string.md_strike), "Link" to stringResource(R.string.md_link),
        "Blocks" to stringResource(R.string.md_blocks), "Format" to stringResource(R.string.md_format),
    )
    val palette = mapOf(
        "fg" to shelf.fg.css(), "muted" to shelf.muted.css(), "soft" to shelf.soft.css(),
        "pane" to shelf.pane.css(), "line-strong" to shelf.lineStrong.css(),
    )
    val label = stringResource(R.string.note)
    val options = buildJsonObject {
        put("placeholder", placeholder)
        put("label", label)
        put("focus", focus)
        putJsonObject("colors") { palette.forEach { (k, v) -> put(k, v) } }
        putJsonObject("texts") { texts.forEach { (k, v) -> put(k, v) } }
    }.toString()
    fun run(call: String) = web?.evaluateJavascript("OPDShelfEditor.$call", null)

    Column(modifier) {
        Box(Modifier.fillMaxWidth().height(height).clip(RoundedCornerShape(8.dp)).border(1.dp, shelf.lineStrong, RoundedCornerShape(8.dp))) {
            // Previews and screenshot tests cannot run a WebView
            if (!LocalInspectionMode.current) {
                AndroidView(
                    factory = { context ->
                        WebView(context).apply {
                            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                            setBackgroundColor(android.graphics.Color.TRANSPARENT)
                            settings.javaScriptEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            addJavascriptInterface(
                                object {
                                    @JavascriptInterface
                                    fun changed(markdown: String) { post { latest(markdown) } }
                                },
                                "NoteEditor",
                            )
                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView, url: String?) {
                                    view.evaluateJavascript("OPDShelfEditor.start(${JsonPrimitive(start)}, $options)", null)
                                    if (focus) view.requestFocus()
                                }

                                // Links in a note are not opened inside the editor
                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                            }
                            loadUrl("file:///android_asset/editor/editor.html")
                            web = this
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            EditorButton(Icons.Outlined.Title, stringResource(R.string.md_heading2)) { run("block('h2')") }
            EditorButton(Icons.Outlined.FormatBold, stringResource(R.string.md_bold)) { run("format('bold')") }
            EditorButton(Icons.Outlined.FormatItalic, stringResource(R.string.md_italics)) { run("format('italic')") }
            EditorButton(Icons.Outlined.FormatStrikethrough, stringResource(R.string.md_strike)) { run("format('strikeThrough')") }
            EditorButton(Icons.AutoMirrored.Outlined.FormatListBulleted, stringResource(R.string.md_bullets)) { run("block('ul')") }
            EditorButton(Icons.Outlined.FormatListNumbered, stringResource(R.string.md_numbers)) { run("block('ol')") }
            EditorButton(Icons.Outlined.CheckBox, stringResource(R.string.md_todo)) { run("block('task')") }
            EditorButton(Icons.Outlined.FormatQuote, stringResource(R.string.md_quote)) { run("block('quote')") }
            EditorButton(Icons.Outlined.Code, stringResource(R.string.md_code)) { run("block('code')") }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            web?.apply {
                removeJavascriptInterface("NoteEditor")
                destroy()
            }
            web = null
        }
    }
}

@Composable
private fun EditorButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(icon, label, tint = shelf.muted, modifier = Modifier.size(22.dp)) }
}
