package app.meetingcatcher.parser

import java.time.OffsetDateTime

object Fixtures {
    data class Case(val id: String, val headers: Map<String, String>, val body: String) {
        val sender get() = headers.getValue("sender")
        val msg get() = SmsMessage(sender, body, OffsetDateTime.parse(headers.getValue("received")).atZoneSameInstant(OSLO))
        fun expect(k: String) = headers["expect.$k"]
    }

    fun load(name: String): List<Case> {
        val raw = Fixtures::class.java.getResource("/golden/$name")?.readText() ?: error("missing fixture $name")
        return raw.split(Regex("(?m)^=== ")).filter { it.isNotBlank() }.map { block ->
            val (head, body) = block.split("\n---\n", limit = 2)
            val lines = head.lines()
            val headers = lines.drop(1).filter { ": " in it }.associate { it.substringBefore(": ") to it.substringAfter(": ") }
            Case(lines.first().trim(), headers, body.trimEnd('\n'))
        }
    }
}
