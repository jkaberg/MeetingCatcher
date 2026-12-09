package app.meetingcatcher.parser

import java.util.regex.Pattern

/**
 * Decides what a message wants from its wording. Order matters: IGNORE beats CANCEL beats
 * UPDATE beats REMINDER; anything else with a date+time is CREATE. Boilerplate like
 * "avbestilling senere enn 24 timer" must not trigger CANCEL, so cues are whole words/phrases.
 */
object Cues {
    private val FLAGS = Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE or UNICODE_CLASSES

    private val RULES: List<Pair<Kind, Pattern>> = listOf(
        Kind.IGNORE to listOf(
            "takk for tilbakemelding", "logget du nettopp inn", "logget inn", "ny enhet", "har aktivert",
            "koden? (?:din )?er:? ?\\d", "code:? ?\\d", "engangskode", "klar (?:for|til) henting",
            "åpningstid(?:er)?", "vi har åpent", "send stopp", "svar stopp", "^likte [«\"]",
        ),
        Kind.CANCEL to listOf("avlyst", "avbestilt", "kansellert", "er slettet"),
        Kind.UPDATE to listOf("flyttet", "ny tid", "nytt tidspunkt", "endret (?:tid|time)", "ny timeavtale", "ny avgangstid"),
        // Bare "husk" is too broad ("Husk førerkort"); only its appointment forms count.
        Kind.REMINDER to listOf(
            "minner om", "påminnelse", "husk at", "husk time(?:n|avtalen)?", "husk \\p{Lu}[\\p{L}-]* sin",
        ),
    ).map { (kind, cues) -> kind to Pattern.compile("(?:^|\\b)(?:${cues.joinToString("|")})\\b", FLAGS) }

    data class Result(val kind: Kind, val cue: String?)

    fun classify(normalizedText: String): Result {
        for ((kind, p) in RULES) {
            val m = p.matcher(normalizedText)
            if (m.find()) return Result(kind, m.group())
        }
        return Result(Kind.CREATE, null)
    }
}
