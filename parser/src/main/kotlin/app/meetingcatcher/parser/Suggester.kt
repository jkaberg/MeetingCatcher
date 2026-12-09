package app.meetingcatcher.parser

import java.time.LocalDateTime

/**
 * Slot-first auto-suggest: for one sender, propose a template (sender + date/time grammar),
 * a title and a duration, and prove it on that sender's history.
 */
object Suggester {

    data class Suggestion(
        val sender: String,
        val rule: Rule,
        val category: Category,
        val messages: Int,
        val events: List<Pair<SmsMessage, Candidate>>,
        val almost: List<Pair<SmsMessage, Outcome.Almost>>,
        val ignored: Int,
    ) {
        /** Distinct appointments (booking + reminders of one appointment count once). */
        val appointments: Int get() = events.map { it.second.identity }.distinct().size
        fun upcoming(now: LocalDateTime): List<Candidate> =
            events.map { it.second }.filter { it.start >= now && it.kind != Kind.CANCEL }
                .distinctBy { it.identity }.sortedBy { it.start }
        /** Safe to add automatically from the start: enough history and nothing ambiguous. */
        val autoEligible: Boolean get() = appointments >= 3 && almost.isEmpty()
        val explanation: String
            get() = buildString {
                append("Found $appointments appointment${if (appointments == 1) "" else "s"} in $messages message${if (messages == 1) "" else "s"}")
                if (almost.isNotEmpty()) append(". ${almost.size} looked close but had no usable time")
                if (ignored > 0) append(". $ignored ignored (codes, confirmations, pickups)")
            }
    }

    enum class Category(val label: String, val minutes: Long) {
        DENTIST("Tannlege", 30), HEALTH("Lege", 30), TAXI("Taxi", 15), WORKSHOP("Verksted", 60),
        TRAVEL("Reise", 60), WASTE("Henting", 15), OTHER("", 60),
    }

    /** Personal mobile numbers are never suggested; use quick add for chats. */
    fun isPersonal(sender: String): Boolean = Regex("\\+?47[49]\\d{7}|[49]\\d{7}").matches(normalizeSender(sender))

    fun suggestAll(messages: List<SmsMessage>): List<Suggestion> =
        messages.groupBy { normalizeSender(it.sender) }.values
            .mapNotNull { suggest(it) }
            .sortedWith(compareByDescending<Suggestion> { it.appointments }.thenBy { it.sender })

    fun suggest(messages: List<SmsMessage>): Suggestion? {
        if (messages.isEmpty()) return null
        val sender = messages.first().sender
        if (isPersonal(sender)) return null
        val all = messages.joinToString(" ") { it.body }
        val category = categorize(sender, all)
        // All-day only for pickups: other date-only senders (bills, parcel deadlines) are not appointments.
        // Anyone else can still switch it on in Adjust.
        val draft = Rule(id = "s:" + normalizeSender(sender), source = sender, allDayIfNoTime = category == Category.WASTE)
        val first = evaluate(draft, messages)
        if (first.events.none { it.second.kind != Kind.IGNORE }) return null

        val withSubject = first.events.count { it.second.subject != null }
        val name = category.label.ifEmpty { prettySender(sender) }
        val title = if (withSubject * 2 >= first.events.size) "$name: {subject}" else name
        return evaluate(draft.copy(title = title, durationMinutes = category.minutes), messages).copy(category = category)
    }

    fun evaluate(rule: Rule, messages: List<SmsMessage>): Suggestion {
        val engine = Engine(listOf(rule))
        val events = mutableListOf<Pair<SmsMessage, Candidate>>()
        val almost = mutableListOf<Pair<SmsMessage, Outcome.Almost>>()
        var ignored = 0
        for (m in messages) when (val o = engine.process(m)) {
            is Outcome.Event -> events += m to o.candidate
            is Outcome.Almost -> almost += m to o
            is Outcome.Ignored -> ignored++
            Outcome.NoMatch -> {}
        }
        return Suggestion(rule.source, rule, Category.OTHER, messages.size, events, almost, ignored)
    }

    fun categorize(sender: String, text: String): Category {
        val s = (sender + " " + text).lowercase()
        return when {
            "tann" in s -> Category.DENTIST
            Regex("helse|lege|sykehus|hospital|klinikk|legesenter").containsMatchIn(s) -> Category.HEALTH
            "taxi" in s -> Category.TAXI
            Regex("regnr|reg\\.nr|verksted|bilen").containsMatchIn(s) -> Category.WORKSHOP
            Regex("rødboks|avfall|tømming|henter").containsMatchIn(s) -> Category.WASTE
            Regex("billett|reise|fly|avgang|leiebil").containsMatchIn(s) -> Category.TRAVEL
            else -> Category.OTHER
        }
    }

    private fun prettySender(s: String): String =
        if (s.any(Char::isLetter)) s.lowercase().replaceFirstChar { it.uppercase() } else s
}
