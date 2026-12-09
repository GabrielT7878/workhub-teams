// Copiado para gen/android/app/src/test pelo scripts/patch-android.mjs.
package com.workhub.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class IcsParserTest {
  private val sp = ZoneId.of("America/Sao_Paulo")

  private fun cal(vararg events: String) = """
BEGIN:VCALENDAR
METHOD:PUBLISH
PRODID:Microsoft Exchange Server 2010
VERSION:2.0
X-WR-CALNAME:Calendário
BEGIN:VTIMEZONE
TZID:E. South America Standard Time
BEGIN:STANDARD
DTSTART:16010101T000000
TZOFFSETFROM:-0300
TZOFFSETTO:-0300
END:STANDARD
BEGIN:DAYLIGHT
DTSTART:16010101T000000
TZOFFSETFROM:-0300
TZOFFSETTO:-0300
END:DAYLIGHT
END:VTIMEZONE
${events.joinToString("\n")}
END:VCALENDAR
""".trimIndent().replace("\n", "\r\n")

  private fun at(y: Int, m: Int, d: Int, h: Int = 0, min: Int = 0) =
    LocalDateTime.of(y, m, d, h, min).atZone(sp).toInstant()

  private fun parse(ics: String, fromDay: Int, toDay: Int) =
    IcsParser.parse(ics, at(2026, 12, fromDay), at(2026, 12, toDay), sp)

  private fun local(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(sp).toLocalDateTime()

  @Test fun simpleEventWithWindowsZoneAndFolding() {
    val ics = cal("""
BEGIN:VEVENT
UID:1
SUMMARY:Reunião de planejamento\, Q1 com um título bem compr
 ido
LOCATION:Sala 3\; prédio B
DTSTART;TZID=E. South America Standard Time:20261210T090000
DTEND;TZID=E. South America Standard Time:20261210T103000
END:VEVENT""")
    val ev = parse(ics, 9, 16)
    assertEquals(1, ev.size)
    assertEquals("Reunião de planejamento, Q1 com um título bem comprido", ev[0].title)
    assertEquals("Sala 3; prédio B", ev[0].location)
    assertEquals(LocalDateTime.of(2026, 12, 10, 9, 0), local(ev[0].start))
    assertEquals(LocalDateTime.of(2026, 12, 10, 10, 30), local(ev[0].end))
  }

  @Test fun utcTimes() {
    val ics = cal("""
BEGIN:VEVENT
UID:2
SUMMARY:UTC
DTSTART:20261210T150000Z
DTEND:20261210T160000Z
END:VEVENT""")
    assertEquals(LocalDateTime.of(2026, 12, 10, 12, 0), local(parse(ics, 9, 16)[0].start))
  }

  @Test fun weeklyWithExdateAndOverride() {
    val ics = cal("""
BEGIN:VEVENT
UID:daily
SUMMARY:Daily
RRULE:FREQ=WEEKLY;UNTIL=20261231T120000Z;INTERVAL=1;BYDAY=MO,WE,FR;WKST=SU
EXDATE;TZID=E. South America Standard Time:20261211T093000
DTSTART;TZID=E. South America Standard Time:20261102T093000
DTEND;TZID=E. South America Standard Time:20261102T094500
END:VEVENT
BEGIN:VEVENT
UID:daily
RECURRENCE-ID;TZID=E. South America Standard Time:20261214T093000
SUMMARY:Daily (remarcada)
DTSTART;TZID=E. South America Standard Time:20261214T140000
DTEND;TZID=E. South America Standard Time:20261214T141500
END:VEVENT""")
    val ev = parse(ics, 9, 17)
    // 9 (qua), 11 (sex, excluída), 14 (seg, remarcada para 14h), 16 (qua)
    assertEquals(
      listOf(
        "Daily" to LocalDateTime.of(2026, 12, 9, 9, 30),
        "Daily (remarcada)" to LocalDateTime.of(2026, 12, 14, 14, 0),
        "Daily" to LocalDateTime.of(2026, 12, 16, 9, 30),
      ),
      ev.map { it.title to local(it.start) })
  }

  @Test fun untilEndsSeries() {
    val ics = cal("""
BEGIN:VEVENT
UID:u
SUMMARY:Acabou
RRULE:FREQ=DAILY;UNTIL=20261210T120000Z
DTSTART;TZID=E. South America Standard Time:20261201T080000
DTEND;TZID=E. South America Standard Time:20261201T083000
END:VEVENT""")
    assertEquals(2, parse(ics, 9, 20).size) // dias 9 e 10
  }

  @Test fun countLimitsOccurrences() {
    val ics = cal("""
BEGIN:VEVENT
UID:c
SUMMARY:Cinco
RRULE:FREQ=DAILY;COUNT=5
DTSTART;TZID=E. South America Standard Time:20261207T080000
DTEND;TZID=E. South America Standard Time:20261207T083000
END:VEVENT""")
    assertEquals(3, parse(ics, 9, 20).size) // 7..11, janela a partir do dia 9
  }

  @Test fun monthlyNthWeekdayAndLastWeekday() {
    val ics = cal("""
BEGIN:VEVENT
UID:m1
SUMMARY:Segunda terça
RRULE:FREQ=MONTHLY;BYDAY=2TU;INTERVAL=1
DTSTART;TZID=E. South America Standard Time:20260113T100000
DTEND;TZID=E. South America Standard Time:20260113T110000
END:VEVENT
BEGIN:VEVENT
UID:m2
SUMMARY:Último dia útil
RRULE:FREQ=MONTHLY;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=-1
DTSTART;TZID=E. South America Standard Time:20260130T170000
DTEND;TZID=E. South America Standard Time:20260130T173000
END:VEVENT""")
    val ev = IcsParser.parse(ics, at(2026, 12, 1), at(2027, 1, 1), sp)
    assertEquals(
      listOf(
        "Segunda terça" to LocalDate.of(2026, 12, 8),
        "Último dia útil" to LocalDate.of(2026, 12, 31),
      ),
      ev.map { it.title to local(it.start).toLocalDate() })
  }

  @Test fun yearlyAndAllDay() {
    val ics = cal("""
BEGIN:VEVENT
UID:y
SUMMARY:Aniversário
RRULE:FREQ=YEARLY;BYMONTHDAY=12;BYMONTH=12
DTSTART;VALUE=DATE:20201212
DTEND;VALUE=DATE:20201213
END:VEVENT
BEGIN:VEVENT
UID:ferias
SUMMARY:Férias
DTSTART;VALUE=DATE:20261205
DTEND;VALUE=DATE:20261215
END:VEVENT""")
    val ev = parse(ics, 9, 16)
    assertEquals(listOf("Férias", "Aniversário"), ev.map { it.title })
    assertTrue(ev.all { it.allDay })
    assertEquals(LocalDateTime.of(2026, 12, 12, 0, 0), local(ev[1].start))
    assertEquals(LocalDateTime.of(2026, 12, 13, 0, 0), local(ev[1].end))
  }

  @Test fun cancelledAndOutsideWindowAreSkipped() {
    val ics = cal("""
BEGIN:VEVENT
UID:x
SUMMARY:Cancelada
STATUS:CANCELLED
DTSTART:20261210T150000Z
DTEND:20261210T160000Z
END:VEVENT
BEGIN:VEVENT
UID:z
SUMMARY:Passada
DTSTART:20261201T150000Z
DTEND:20261201T160000Z
END:VEVENT""")
    assertTrue(parse(ics, 9, 16).isEmpty())
  }

  @Test fun ongoingEventStartedBeforeWindowIsIncluded() {
    val ics = cal("""
BEGIN:VEVENT
UID:o
SUMMARY:Em andamento
DTSTART;TZID=America/Sao_Paulo:20261208T230000
DURATION:PT3H
END:VEVENT""")
    assertEquals(1, parse(ics, 9, 10).size)
  }
}
