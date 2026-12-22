package eu.clearrec.app.core

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TreeSet

private const val MAX_CHARS = 100

/** File systems allow 255 bytes per name, including the extension. */
private const val MAX_BYTES = 240

private const val FORBIDDEN = "/\\:*?\"<>|"

private val DEFAULT_NAME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm", Locale.ROOT)

fun defaultName(time: LocalDateTime): String = time.format(DEFAULT_NAME)

/** Turns user input into a file name without extension; null if nothing real is left. */
fun sanitizeName(input: String): String? {
    fun replaced(c: Char) = c in FORBIDDEN || c.isISOControl()

    if (input.all { replaced(it) || it.isWhitespace() || it == '.' }) return null
    return input.trim()
        .map { if (replaced(it)) '_' else it }
        .joinToString("")
        .trim(::isOuterJunk)
        .truncate(MAX_CHARS, MAX_BYTES)
        .trimEnd(::isOuterJunk)
}

/** [wanted], or [wanted] with the first free " (n)"; [taken] is compared ignoring case. */
fun uniqueName(wanted: String, taken: Set<String>): String {
    val used = TreeSet(String.CASE_INSENSITIVE_ORDER).apply { addAll(taken) }
    var name = wanted.truncate(MAX_CHARS, MAX_BYTES)
    var number = 2
    while (name in used) {
        name = suffixedName(wanted, " (${number++})")
    }
    return name
}

/** [name] and [suffix]; only [name] is shortened if both together are too long. */
fun suffixedName(name: String, suffix: String): String =
    name.truncate(MAX_CHARS - suffix.length, MAX_BYTES - suffix.toByteArray().size).trimEnd() + suffix

/** Hidden, and by [id] certainly the app's own, but [name] still tells people what it is. */
fun temporaryName(name: String, id: String): String = ".${name.truncate(40, 120).trim()} $id.tmp"

private fun isOuterJunk(c: Char) = c.isWhitespace() || c == '.'

/** The longest prefix within both limits that does not split a surrogate pair. */
private fun String.truncate(maxChars: Int, maxBytes: Int): String {
    var end = 0
    var bytes = 0
    while (end < length) {
        val codePoint = codePointAt(end)
        val chars = Character.charCount(codePoint)
        bytes += when {
            codePoint < 0x80 -> 1
            codePoint < 0x800 -> 2
            codePoint < 0x10000 -> 3
            else -> 4
        }
        if (end + chars > maxChars || bytes > maxBytes) break
        end += chars
    }
    return substring(0, end)
}
