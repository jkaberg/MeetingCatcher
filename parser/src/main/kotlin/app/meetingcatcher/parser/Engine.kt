package app.meetingcatcher.parser

import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * A per-sender template. Slot-first: the sender plus the date/time grammar is usually enough;
 * [mustContain] separates several kinds of message from one sender (e.g. only "Husk").
 */
data class Rule(
    val id: String,
    val source: String,
    val mustContain: List<String> = emptyList(),
    /** Learned from Undo -> "not an appointment": messages containing any of these are ignored. */
    val ignoreIf: List<String> = emptyList(),
    /** `{subject}` and `{sender}` are replaced; a dangling ": " is dropped when there is no subject. */
    val title: String = "{sender}: {subject}",
    val durationMinutes: Long = 60,
    /** Learned by Adjust: use the first date/time after this cue text (e.g. "hentetidspunkt er:"). */
    val whenAfter: String? = null,
    /** Learned by Adjust: subject is up to [whoWords] words after this cue (e.g. "Regnr:"). */
    val whoAfter: String? = null,
    val whoWords: Int = 3,
    /** Learned by Adjust: location runs from this cue up to [whereUntil] (or end of sentence). */
    val whereAfter: String? = null,
    val whereUntil: String? = null,
    /**
     * Advanced escape hatch. The message must match; optional named groups `when`, `who`,
     * `where` override the defaults. Matched against the normalised (single-spaced) text.
     */
    val customRegex: String? = null,
    /** A dated message without a time becomes an all-day event (waste pickup, outage day) instead of "Almost". */
    val allDayIfNoTime: Boolean = false,
)

object Identity {
    private val FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")

    /**
     * One event per (sender, local start, first word of subject). Booking and reminder share it
     * whatever order they arrive in, and whether they use the full name or only the first name.
     */
    fun of(source: String, start: LocalDateTime, subject: String?): String {
        val token = subject?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.lowercase().orEmpty()
        val key = "${normalizeSender(source)}|${start.format(FMT)}|$token"
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }

    fun firstName(subject: String?): String =
        subject?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.lowercase().orEmpty()
}

fun normalizeSender(s: String): String = s.trim().replace(" ", "").lowercase()

class Engine(private val rules: List<Rule>) {

    fun process(msg: SmsMessage): Outcome {
        val sender = normalizeSender(msg.sender)
        val candidates = rules.filter { normalizeSender(it.source) == sender }
        if (candidates.isEmpty()) return Outcome.NoMatch

        val text = NormalizedText.of(msg.body).text
        val ref = msg.received.withZoneSameInstant(OSLO).toLocalDate()
        val cue = Cues.classify(text)
        val matches = DateTimeGrammar.find(text, ref, Pairing.STRICT)

        for (rule in candidates) {
            if (!rule.mustContain.all { text.contains(it, ignoreCase = true) }) continue
            val custom = rule.customRegex?.let { customPattern(it).matcher(text) }
            if (custom != null && !custom.find()) continue
            if (cue.kind == Kind.IGNORE) return Outcome.Ignored(rule.id, "cue: ${cue.cue}")
            rule.ignoreIf.firstOrNull { text.contains(it, ignoreCase = true) }
                ?.let { return Outcome.Ignored(rule.id, "template ignores \"$it\"") }

            // Narrow where the date may come from: custom `when` group, else the learned cue.
            val whenRange: IntRange? = custom?.groupRange("when")
                ?: rule.whenAfter?.let { a -> text.indexOf(a, ignoreCase = true).takeIf { it >= 0 }?.let { (it + a.length)..text.length } }
            val pool = if (whenRange == null) matches else matches.filter { it.range.first >= whenRange.first && it.range.first <= whenRange.last }
            // Templates always carry a concrete date; a bare weekday or alternatives is too vague to add.
            val usable = { it: DateTimeMatch -> Warning.ALTERNATIVES !in it.warnings && Warning.WEEKDAY_ONLY !in it.warnings }
            val timed = pool.firstOrNull { it.hasTime && usable(it) }
            val m = timed ?: if (rule.allDayIfNoTime) pool.firstOrNull(usable) else null
            if (m == null) {
                return pool.firstOrNull()
                    ?.let { Outcome.Almost(rule.id, if (Warning.ALTERNATIVES in it.warnings) "alternative dates" else "date without time", it) }
                    ?: Outcome.NoMatch
            }
            val subject = custom?.groupText("who")
                ?: rule.whoAfter?.let { FieldAnchors.after(text, it, rule.whoWords) }
                ?: Extractors.subject(text)
            val location = custom?.groupText("where")
                ?: rule.whereAfter?.let { FieldAnchors.between(text, it, rule.whereUntil) }
                ?: Extractors.location(text)
            val allDay = !m.hasTime
            val start = m.start
            val end = if (allDay) start.plusDays(1) else m.end ?: start.plusMinutes(rule.durationMinutes)
            return Outcome.Event(
                Candidate(
                    kind = cue.kind,
                    start = start,
                    end = end,
                    title = renderTitle(rule.title, msg.sender, subject),
                    subject = subject,
                    location = location,
                    identity = Identity.of(rule.source, start, subject),
                    ruleId = rule.id,
                    warnings = m.warnings,
                    match = m,
                    source = rule.source,
                    allDay = allDay,
                ),
            )
        }
        return Outcome.NoMatch
    }

    private val compiled = HashMap<String, Pattern>()

    private fun customPattern(src: String): Pattern = compiled.getOrPut(src) { CustomRegex.compile(src) }

    private fun Matcher.groupRange(name: String): IntRange? =
        runCatching { if (start(name) >= 0) start(name)..<end(name) else null }.getOrNull()

    private fun Matcher.groupText(name: String): String? =
        runCatching { group(name)?.trim()?.takeIf { it.isNotEmpty() } }.getOrNull()

    companion object {
        fun renderTitle(template: String, sender: String, subject: String?): String =
            template.replace("{sender}", sender).replace("{subject}", subject.orEmpty())
                .trim().removeSuffix(":").removeSuffix(" -").trim()
    }
}

object CustomRegex {
    val FLAGS = Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE or UNICODE_CLASSES

    /** Throws [java.util.regex.PatternSyntaxException] with a readable message for the editor. */
    fun compile(src: String): Pattern = Pattern.compile(src, FLAGS)

    /** null when valid, otherwise a short error for the editor. */
    fun validate(src: String): String? = try {
        compile(src); null
    } catch (e: java.util.regex.PatternSyntaxException) {
        e.description + " at position " + e.index
    }
}

/** Quick add (chats, shared text): loose pairing, never automatic. */
object QuickAdd {
    fun extract(text: String, received: java.time.ZonedDateTime): List<DateTimeMatch> {
        val ref = received.withZoneSameInstant(OSLO).toLocalDate()
        return DateTimeGrammar.find(NormalizedText.of(text).text, ref, Pairing.LOOSE)
            .sortedByDescending { it.hasTime }
    }
}
