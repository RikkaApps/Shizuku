package moe.shizuku.manager.ktx

import android.text.TextUtils

/** Past this a name is not a name any more but a sentence, and it is somebody else's. */
private const val MAX_LABEL_LENGTH = 60

/** The marks that turn the direction text runs in, which can make a line read as another one. */
private const val DIRECTION_MARKS =
    "\u061C\u200E\u200F\u202A\u202B\u202C\u202D\u202E\u2066\u2067\u2068\u2069"

/**
 * An app's name as it may appear in a sentence of ours.
 *
 * The name is whatever the app's author typed, and it is shown in a question about what that app may
 * do. So it gets one line of a sensible length and nothing that moves the words around it, and
 * [fallback] - the package name - stands in for one with nothing left to read.
 */
internal fun CharSequence?.asAppLabel(fallback: String): String {
    val line = this?.toString().orEmpty()
        .map { if (it.isISOControl() || it == '\u2028' || it == '\u2029') ' ' else it }
        .filter { it !in DIRECTION_MARKS }
        .joinToString("")
        .trim()
        .replace(Regex("\\s+"), " ")
    if (line.isEmpty()) return fallback
    if (line.codePointCount(0, line.length) <= MAX_LABEL_LENGTH) return line
    return line.substring(0, line.offsetByCodePoints(0, MAX_LABEL_LENGTH)).trimEnd() + "\u2026"
}

/** The same, for a string that is then read as HTML. */
internal fun CharSequence?.asHtmlAppLabel(fallback: String): String =
    TextUtils.htmlEncode(asAppLabel(fallback))
