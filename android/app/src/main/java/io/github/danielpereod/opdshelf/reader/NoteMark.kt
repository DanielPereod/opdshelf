package io.github.danielpereod.opdshelf.reader

import android.os.Parcel
import android.os.Parcelable
import org.readium.r2.navigator.Decoration
import org.readium.r2.navigator.html.HtmlDecorationTemplate

/**
 * The look of a note on words that are not highlighted: a thin dotted line under
 * them, in the colour of the text, as in the web reader. Highlights fill their
 * words with colour; a note only marks them.
 */
class NoteMarkStyle : Decoration.Style {
    override fun describeContents() = 0

    override fun writeToParcel(dest: Parcel, flags: Int) {}

    override fun equals(other: Any?) = other is NoteMarkStyle

    override fun hashCode() = javaClass.hashCode()

    companion object {
        private const val CLASS = "opdshelf-note-mark"

        @JvmField
        val CREATOR = object : Parcelable.Creator<NoteMarkStyle> {
            override fun createFromParcel(source: Parcel) = NoteMarkStyle()

            override fun newArray(size: Int) = arrayOfNulls<NoteMarkStyle>(size)
        }

        /** A box per line of the words, with dots along its bottom edge. */
        fun template() = HtmlDecorationTemplate(
            layout = HtmlDecorationTemplate.Layout.BOXES,
            width = HtmlDecorationTemplate.Width.WRAP,
            element = { """<div class="$CLASS" data-activable="1"></div>""" },
            stylesheet = """
                .$CLASS {
                    box-sizing: border-box;
                    border-bottom: 2.5px dotted var(--USER__textColor, var(--RS__textColor, #121212));
                    opacity: 0.8;
                    margin-top: 2px;
                }
            """.trimIndent(),
        )
    }
}
