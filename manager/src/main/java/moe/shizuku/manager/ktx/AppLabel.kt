package moe.shizuku.manager.ktx

import android.text.TextUtils

/** Past this a name is not a name any more but a sentence, and it is somebody else's. */
private const val MAX_LABEL_LENGTH = 60

/** The marks that turn the direction text runs in, which can make a line read as another one. */
private const val DIRECTION_MARKS =
    "\u061C\u200E\u200F\u202A\u202B\u202C\u202D\u202E\u2066\u2067\u2068\u2069"

/**
 * Characters drawn as nothing that are not spaces: Hangul fillers, the blank braille pattern. A
 * name of these alone showed as no name at all.
 */
private const val BLANK_GLYPHS = "\u115F\u1160\u2800\u3164\uFFA0"

/** Made once: names are cleaned for each row drawn, on the main thread. */
private val WHITESPACE = Regex("\\s+")

/** The joiner that makes one emoji of several: kept, the only invisible character that is. */
private const val ZERO_WIDTH_JOINER = 0x200D

/**
 * An app's name as it may appear in a sentence of ours.
 *
 * The name is whatever the app's author typed, and it is shown in a question about what that app may
 * do. So it gets one line of a sensible length and nothing that moves the words around it, and
 * [fallback] - the package name - stands in for one with nothing left to read.
 */
internal fun CharSequence?.asAppLabel(fallback: String): String {
    val text = this?.toString().orEmpty()
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        i += Character.charCount(cp)
        when {
            Character.isISOControl(cp) || cp == 0x2028 || cp == 0x2029 -> out.append(' ')
            cp < 0x10000 && cp.toChar() in BLANK_GLYPHS -> out.append(' ')
            // Format characters: the direction marks, and the zero-width ones (spaces, joiners,
            // the byte order mark) that made a name look empty or like another one.
            Character.getType(cp) == Character.FORMAT.toInt() && cp != ZERO_WIDTH_JOINER -> {}
            cp < 0x10000 && cp.toChar() in DIRECTION_MARKS -> {}
            else -> out.appendCodePoint(cp)
        }
    }
    val line = out.toString().trim().replace(WHITESPACE, " ")
    if (!line.hasVisibleCharacter()) return fallback
    if (line.codePointCount(0, line.length) <= MAX_LABEL_LENGTH) return line
    return line.substring(0, line.offsetByCodePoints(0, MAX_LABEL_LENGTH)).trimEnd() + "\u2026"
}

/** Whether something is drawn: a letter, digit, mark of punctuation or symbol, not only spaces and marks. */
private fun String.hasVisibleCharacter(): Boolean {
    var i = 0
    while (i < length) {
        val cp = codePointAt(i)
        i += Character.charCount(cp)
        if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == ZERO_WIDTH_JOINER) continue
        when (Character.getType(cp)) {
            Character.NON_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt(),
            Character.FORMAT.toInt(), Character.UNASSIGNED.toInt(),
            Character.PRIVATE_USE.toInt(), Character.SURROGATE.toInt() -> continue
        }
        return true
    }
    return false
}

/** The same, for a string that is then read as HTML. */
internal fun CharSequence?.asHtmlAppLabel(fallback: String): String =
    TextUtils.htmlEncode(asAppLabel(fallback))
