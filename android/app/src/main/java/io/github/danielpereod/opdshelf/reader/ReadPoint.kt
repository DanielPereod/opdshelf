package io.github.danielpereod.opdshelf.reader

import android.os.Parcel
import android.os.Parcelable
import io.github.danielpereod.opdshelf.data.Position
import org.readium.r2.navigator.Decoration
import org.readium.r2.navigator.html.HtmlDecorationTemplate

/**
 * The look of the last point set by hand ("Set as last position"): a pin with a bar before its
 * first word, in the colour of the text, so it never looks like a highlight. As in the web reader.
 */
class ReadPointStyle : Decoration.Style {
    override fun describeContents() = 0

    override fun writeToParcel(dest: Parcel, flags: Int) {}

    override fun equals(other: Any?) = other is ReadPointStyle

    override fun hashCode() = javaClass.hashCode()

    companion object {
        private const val CLASS = "opdshelf-read-point"

        @JvmField
        val CREATOR = object : Parcelable.Creator<ReadPointStyle> {
            override fun createFromParcel(source: Parcel) = ReadPointStyle()

            override fun newArray(size: Int) = arrayOfNulls<ReadPointStyle>(size)
        }

        /** Drawn over the first word: the bar just before it and the pin's head above the bar. */
        fun template() = HtmlDecorationTemplate(
            layout = HtmlDecorationTemplate.Layout.BOUNDS,
            width = HtmlDecorationTemplate.Width.WRAP,
            element = { """<div><div class="$CLASS" data-activable="1"></div></div>""" },
            stylesheet = """
                .$CLASS {
                    position: absolute;
                    left: -6px;
                    top: 0;
                    bottom: 0;
                    width: 3px;
                    border-radius: 2px;
                    background: var(--USER__textColor, var(--RS__textColor, #121212));
                }
                .$CLASS::before {
                    content: "";
                    position: absolute;
                    left: -5.5px;
                    top: -11px;
                    width: 14px;
                    height: 14px;
                    border-radius: 50%;
                    background: inherit;
                }
            """.trimIndent(),
        )
    }
}

/**
 * The words Readium looks for to place the point: its first word, with the text around it
 * (`before`, `highlight`, `after`). Null when the point carries no text to find.
 */
fun readPointText(point: Position): Triple<String?, String, String?>? {
    val context = point.context ?: return null
    // The text after the point starts with the words selected to set it
    val words = context.after.ifBlank { context.selected }.trim()
    if (words.isEmpty()) return null
    val first = words.substringBefore(' ')
    val rest = words.substring(first.length)
    return Triple(context.before.ifBlank { null }, first, rest.ifBlank { null })
}
