package app.linkpoint.core.tools

import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime

/** Build an iCalendar (.ics) file for one event (RFC 5545), so a notice can go into any calendar app. */
data class IcsEvent(
    val uid: String,
    val summary: String,
    val start: Instant,
    val end: Instant,
    val description: String? = null,
    val location: String? = null,
    val stamp: Instant = Clock.System.now(),
    /** Minutes before the start for popup reminders. */
    val reminders: List<Int> = emptyList(),
)

object Ics {
    /**
     * UTC basic format, `yyyyMMdd'T'HHmmss'Z'` (seam #7, docs/DATETIME-SEAM-DESIGN.md
     * §4 rule 3): the kotlinx-datetime replacement for the java.time
     * DateTimeFormatter pattern. Field-formatted from the UTC local
     * date-time; the pattern had no fraction field, so sub-second data
     * is dropped exactly as before.
     */
    fun date(t: Instant): String {
        val d = t.toLocalDateTime(TimeZone.UTC)
        return buildString {
            append(d.year.toString().padStart(4, '0'))
            append(d.month.number.toString().padStart(2, '0'))
            append(d.day.toString().padStart(2, '0'))
            append('T')
            append(d.hour.toString().padStart(2, '0'))
            append(d.minute.toString().padStart(2, '0'))
            append(d.second.toString().padStart(2, '0'))
            append('Z')
        }
    }

    fun escape(text: String): String =
        text.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\r\n", "\\n").replace("\r", "\\n").replace("\n", "\\n")

    /**
     * UTF-8 byte length of the fold unit starting at [i], with its length
     * in chars. A surrogate pair is one unit (4 bytes); an unpaired
     * surrogate counts 1 byte — the JVM original measured
     * `String(Character.toChars(cp)).toByteArray(UTF_8).size`, and the
     * JDK's UTF-8 encoder replaces an unpaired surrogate with `?`.
     */
    private fun unitAt(line: String, i: Int): Pair<Int, Int> {
        val c = line[i]
        if (c.isHighSurrogate() && i + 1 < line.length && line[i + 1].isLowSurrogate()) return 2 to 4
        val bytes = when {
            c.code < 0x80 -> 1
            c.code < 0x800 -> 2
            c.isSurrogate() -> 1
            else -> 3
        }
        return 1 to bytes
    }

    /** Fold a content line to 75 octets (not characters); continuation lines start with a space. */
    fun fold(line: String): String {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var size = 0
        var i = 0
        while (i < line.length) {
            val (chars, bytes) = unitAt(line, i)
            if (size + bytes > 75) { out.add(cur.toString()); cur.clear(); cur.append(' '); size = 1 }
            cur.append(line, i, i + chars); size += bytes
            i += chars
        }
        out.add(cur.toString())
        return out.joinToString("\r\n")
    }

    fun build(e: IcsEvent): String {
        require(e.uid.isNotEmpty() && e.uid.none { it == '\r' || it == '\n' }) { "The event needs a plain-text id." }
        require(e.end > e.start) { "The event must end after it starts." }
        val lines = mutableListOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Linkpoint Viewer//Group notices//EN", "CALSCALE:GREGORIAN",
            "BEGIN:VEVENT", "UID:${e.uid}", "DTSTAMP:${date(e.stamp)}", "DTSTART:${date(e.start)}", "DTEND:${date(e.end)}",
            "SUMMARY:${escape(e.summary.ifEmpty { "Second Life notice" })}",
        )
        e.description?.takeIf { it.isNotEmpty() }?.let { lines += "DESCRIPTION:${escape(it)}" }
        e.location?.takeIf { it.isNotEmpty() }?.let { lines += "LOCATION:${escape(it)}" }
        for (m in e.reminders) if (m in 0..40320) lines += listOf("BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:Reminder", "TRIGGER:-PT${m}M", "END:VALARM")
        lines += listOf("END:VEVENT", "END:VCALENDAR")
        return lines.joinToString("\r\n") { fold(it) } + "\r\n"
    }

    fun fileName(summary: String): String {
        val base = summary.replace(Regex("[^A-Za-z0-9]+"), "-").trim('-').take(40)
        return "${base.ifEmpty { "notice" }}.ics"
    }
}
