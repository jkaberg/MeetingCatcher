package app.meetingcatcher.parser

import java.util.regex.Pattern

/**
 * Desktop Java needs UNICODE_CHARACTER_CLASS for \w and \b to cover æøå; Android's ICU regex
 * does that by default and throws on the flag. Use it only where it is accepted.
 */
val UNICODE_CLASSES: Int = runCatching {
    Pattern.compile("a", Pattern.UNICODE_CHARACTER_CLASS); Pattern.UNICODE_CHARACTER_CLASS
}.getOrDefault(0)
