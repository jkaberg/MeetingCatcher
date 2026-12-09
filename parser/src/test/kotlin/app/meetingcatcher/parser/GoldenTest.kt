package app.meetingcatcher.parser

import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Golden cases: anonymised appointment SMS from Norwegian senders, plus synthetic chat messages.
 * Expectations were labelled independently, not taken from this parser.
 */
class GoldenTest {

    private fun load(name: String) = Fixtures.load(name)

    /** One rule per sender, exactly what auto-suggest would propose: sender + grammar, no anchors. */
    private fun engineFor(cases: List<Fixtures.Case>) =
        Engine(cases.map { it.sender }.distinct().map { Rule(id = "r:$it", source = it) })

    @Test
    fun `templated senders - every labelled appointment is found with the right kind - time and subject`() {
        val cases = load("templated.txt")
        val engine = engineFor(cases)
        val failures = mutableListOf<String>()
        var checked = 0
        for (c in cases) {
            if (c.expect("known-miss") != null) continue
            checked++
            val out = engine.process(c.msg)
            val expKind = Kind.valueOf(c.expect("kind")!!)
            if (expKind == Kind.IGNORE) {
                if (out !is Outcome.Ignored) failures += "${c.id}: expected IGNORE, got $out"
                continue
            }
            if (out !is Outcome.Event) { failures += "${c.id}: expected event, got $out"; continue }
            val e = out.candidate
            if (e.kind != expKind) failures += "${c.id}: kind ${e.kind} != $expKind"
            if (e.start != LocalDateTime.parse(c.expect("start"))) failures += "${c.id}: start ${e.start} != ${c.expect("start")}"
            c.expect("end")?.let { if (e.end != LocalDateTime.parse(it)) failures += "${c.id}: end ${e.end} != $it" }
            c.expect("subject")?.let {
                val first = e.subject?.split(" ")?.first()
                if (first != it) failures += "${c.id}: subject '${e.subject}' != '$it'"
            }
        }
        println("templated: ${checked - failures.size}/$checked correct")
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun `templated senders - booking - reminders and reschedule collapse to one event each`() {
        val cases = load("templated.txt").filter { it.expect("start") != null }
        val engine = engineFor(cases)
        val ids = cases.mapNotNull { (engine.process(it.msg) as? Outcome.Event)?.candidate }
            .filter { it.kind != Kind.IGNORE }
            .map { it.identity }
        val expected = cases.filter { it.expect("kind") != "IGNORE" }
            .map { Triple(it.sender, it.expect("start"), it.expect("subject")) }.distinct().size
        println("templated: ${ids.size} messages -> ${ids.distinct().size} events (expected: $expected)")
        assertTrue(ids.distinct().size == expected, "identity should give $expected events, got ${ids.distinct().size}")
    }

    @Test
    fun `negatives from templated senders never become events`() {
        val all = load("negatives.txt")
        val engine = engineFor(all + load("templated.txt"))
        val failures = all.mapNotNull { c ->
            val out = engine.process(c.msg)
            when (c.expect("kind")) {
                "IGNORE" -> if (out is Outcome.Ignored) null else "${c.id} (${c.sender}): expected Ignored, got $out"
                else -> if (out is Outcome.Event) "${c.id} (${c.sender}): unexpected event ${out.candidate.start} '${out.candidate.title}'" else null
            }
        }
        println("negatives: ${all.size - failures.size}/${all.size} correct")
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun `chat messages - quick add finds the intended time`() {
        val cases = load("chat.txt")
        val failures = mutableListOf<String>()
        var checked = 0
        for (c in cases) {
            if (c.expect("known-miss") != null) continue
            checked++
            val m = QuickAdd.extract(c.body, c.msg.received).firstOrNull()
            if (m == null || !m.hasTime) { failures += "${c.id}: nothing found"; continue }
            if (m.start != LocalDateTime.parse(c.expect("start"))) failures += "${c.id}: start ${m.start} != ${c.expect("start")}"
            c.expect("end")?.let { if (m.end != LocalDateTime.parse(it)) failures += "${c.id}: end ${m.end} != $it" }
            c.expect("warning")?.let { w -> if (Warning.valueOf(w) !in m.warnings) failures += "${c.id}: missing warning $w" }
        }
        println("chat: ${checked - failures.size}/$checked correct")
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }
}
