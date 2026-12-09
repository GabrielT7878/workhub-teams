// Copiado para gen/android pelo scripts/patch-android.mjs (a linha "package" é trocada).
// Leitor de iCalendar (.ics) para o widget de agenda: só o que o Outlook publica.
// Sem dependências do Android, para poder ser testado na JVM.
package com.workhub.app

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters

/** Um compromisso já expandido (uma ocorrência). Horários em milissegundos desde 1970. */
data class AgendaEvent(
  val title: String,
  val location: String,
  val start: Long,
  val end: Long,
  val allDay: Boolean,
)

object IcsParser {

  private class Prop(val params: Map<String, String>, val value: String)

  private class Component(val name: String) {
    val props = LinkedHashMap<String, MutableList<Prop>>()
    val children = ArrayList<Component>()
    fun first(name: String): Prop? = props[name]?.firstOrNull()
    fun all(name: String): List<Prop> = props[name] ?: emptyList()
  }

  /** Data/hora de uma propriedade: com data e hora (instante) ou só data (dia inteiro). */
  private class When(val dateTime: LocalDateTime, val zone: ZoneId, val dateOnly: Boolean) {
    val instant: Instant get() = dateTime.atZone(zone).toInstant()
  }

  /**
   * Lê [ics] e devolve as ocorrências que se sobrepõem a [from, to), ordenadas pelo início.
   * Eventos com hora flutuante e de dia inteiro usam [localZone].
   */
  fun parse(ics: String, from: Instant, to: Instant, localZone: ZoneId = ZoneId.systemDefault()): List<AgendaEvent> {
    val root = readComponents(ics)
    val calendars = root.children.filter { it.name == "VCALENDAR" }.ifEmpty { listOf(root) }
    val out = ArrayList<AgendaEvent>()
    for (cal in calendars) {
      val tzOffsets = HashMap<String, ZoneOffset>()
      for (tz in cal.children.filter { it.name == "VTIMEZONE" }) {
        val id = tz.first("TZID")?.value ?: continue
        val std = tz.children.firstOrNull { it.name == "STANDARD" } ?: tz.children.firstOrNull()
        val off = std?.first("TZOFFSETTO")?.value?.let(::parseOffset) ?: continue
        tzOffsets[id] = off
      }
      val ctx = Ctx(localZone, tzOffsets)
      val events = cal.children.filter { it.name == "VEVENT" }

      // Ocorrências alteradas de uma série (RECURRENCE-ID) substituem a original.
      val overridden = HashMap<String, MutableSet<Instant>>()
      for (ev in events) {
        val uid = ev.first("UID")?.value ?: continue
        val rid = ev.first("RECURRENCE-ID")?.let { ctx.parseWhen(it) } ?: continue
        overridden.getOrPut(uid) { HashSet() }.add(rid.instant)
      }

      for (ev in events) {
        try {
          val skip = ev.first("UID")?.value?.let { overridden[it] }.orEmpty()
          expand(ev, ctx, skip, from, to, out)
        } catch (e: Exception) {
          // Um evento malformado não derruba a agenda inteira.
        }
      }
    }
    out.sortWith(compareBy<AgendaEvent> { it.start }.thenBy { !it.allDay }.thenBy { it.title })
    return out
  }

  private class Ctx(val localZone: ZoneId, val tzOffsets: Map<String, ZoneOffset>) {
    private val cache = HashMap<String, ZoneId>()

    fun zone(tzid: String?): ZoneId {
      if (tzid.isNullOrBlank()) return localZone
      return cache.getOrPut(tzid) { resolveZone(tzid, tzOffsets) ?: localZone }
    }

    fun parseWhen(p: Prop): When? = parseWhen(p.value.trim(), p.params)

    fun parseWhen(raw: String, params: Map<String, String>): When? {
      val v = raw.trim()
      if (params["VALUE"].equals("DATE", true) || (v.length == 8 && v.all(Char::isDigit))) {
        val d = parseDate(v) ?: return null
        return When(d.atStartOfDay(), localZone, true)
      }
      if (v.length < 15 || v[8] != 'T') return null
      val d = parseDate(v.substring(0, 8)) ?: return null
      val t = LocalTime.of(v.substring(9, 11).toInt(), v.substring(11, 13).toInt(), v.substring(13, 15).toInt())
      val zone = if (v.endsWith("Z")) ZoneOffset.UTC else zone(params["TZID"])
      return When(LocalDateTime.of(d, t), zone, false)
    }
  }

  // ---------------------------------------------------------------- expansão

  private fun expand(
    ev: Component, ctx: Ctx, overridden: Set<Instant>,
    from: Instant, to: Instant, out: MutableList<AgendaEvent>,
  ) {
    if (ev.first("STATUS")?.value.equals("CANCELLED", true)) return
    val start = ev.first("DTSTART")?.let { ctx.parseWhen(it) } ?: return
    val title = ev.first("SUMMARY")?.value?.let(::unescape)?.trim().orEmpty().ifEmpty { "(sem título)" }
    val location = ev.first("LOCATION")?.value?.let(::unescape)?.trim().orEmpty()

    // Duração: DTEND, DURATION ou o padrão (1 dia para dia inteiro, 0 para horário).
    val endWhen = ev.first("DTEND")?.let { ctx.parseWhen(it) }
    val allDayDays: Long
    val timedLength: Duration
    if (start.dateOnly) {
      val days = when {
        endWhen != null -> java.time.temporal.ChronoUnit.DAYS.between(start.dateTime.toLocalDate(), endWhen.dateTime.toLocalDate())
        ev.first("DURATION") != null -> parseDuration(ev.first("DURATION")!!.value).toDays()
        else -> 1L
      }
      allDayDays = days.coerceAtLeast(1)
      timedLength = Duration.ZERO
    } else {
      allDayDays = 0
      timedLength = when {
        endWhen != null -> Duration.between(start.instant, endWhen.instant)
        ev.first("DURATION") != null -> parseDuration(ev.first("DURATION")!!.value)
        else -> Duration.ZERO
      }.let { if (it.isNegative) Duration.ZERO else it }
    }

    fun emit(occ: LocalDateTime) {
      val s: Instant
      val e: Instant
      if (start.dateOnly) {
        val d = occ.toLocalDate()
        s = d.atStartOfDay(ctx.localZone).toInstant()
        e = d.plusDays(allDayDays).atStartOfDay(ctx.localZone).toInstant()
      } else {
        s = occ.atZone(start.zone).toInstant()
        e = s.plus(timedLength)
      }
      val overlaps = s < to && (e > from || (e == s && s >= from))
      if (overlaps) out.add(AgendaEvent(title, location, s.toEpochMilli(), e.toEpochMilli(), start.dateOnly))
    }

    val rrule = ev.first("RRULE")?.value
    // Uma ocorrência alterada (tem RECURRENCE-ID) é um evento simples.
    if (rrule == null || ev.first("RECURRENCE-ID") != null) {
      emit(start.dateTime)
      return
    }

    val excluded = HashSet<Instant>(overridden)
    for (p in ev.all("EXDATE")) {
      for (raw in p.value.split(',')) ctx.parseWhen(raw, p.params)?.let { excluded.add(it.instant) }
    }
    val extra = ev.all("RDATE").flatMap { p -> p.value.split(',').mapNotNull { ctx.parseWhen(it, p.params) } }

    val toLocal = to.atZone(start.zone).toLocalDateTime()
    val occurrences = Recurrence(parseRule(rrule), start, ctx).occurrences(toLocal) +
      extra.map { it.dateTime }
    for (occ in occurrences.distinct()) {
      val instant = occ.atZone(start.zone).toInstant()
      if (instant in excluded) continue
      emit(occ)
    }
  }

  private class Rule(
    val freq: String,
    val interval: Int,
    val count: Int?,
    val until: String?,
    val byDay: List<Pair<Int?, DayOfWeek>>,
    val byMonthDay: List<Int>,
    val byMonth: List<Int>,
    val bySetPos: List<Int>,
    val wkst: DayOfWeek,
  )

  private fun parseRule(s: String): Rule {
    val m = s.split(';').mapNotNull {
      val i = it.indexOf('=')
      if (i <= 0) null else it.substring(0, i).uppercase() to it.substring(i + 1)
    }.toMap()
    fun ints(k: String) = m[k]?.split(',')?.mapNotNull { it.trim().toIntOrNull() }.orEmpty()
    val byDay = m["BYDAY"]?.split(',')?.mapNotNull { tok ->
      val t = tok.trim().uppercase()
      if (t.length < 2) return@mapNotNull null
      val day = dayOf(t.takeLast(2)) ?: return@mapNotNull null
      val n = t.dropLast(2).takeIf { it.isNotEmpty() }?.toIntOrNull()
      n to day
    }.orEmpty()
    return Rule(
      freq = m["FREQ"]?.uppercase() ?: "DAILY",
      interval = m["INTERVAL"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
      count = m["COUNT"]?.toIntOrNull(),
      until = m["UNTIL"],
      byDay = byDay,
      byMonthDay = ints("BYMONTHDAY"),
      byMonth = ints("BYMONTH"),
      bySetPos = ints("BYSETPOS"),
      wkst = m["WKST"]?.let { dayOf(it.uppercase()) } ?: DayOfWeek.MONDAY,
    )
  }

  /** Expande uma RRULE (DAILY, WEEKLY, MONTHLY, YEARLY) no horário local do evento. */
  private class Recurrence(val r: Rule, val start: When, val ctx: Ctx) {
    private val startDate = start.dateTime.toLocalDate()
    private val time = start.dateTime.toLocalTime()

    // UNTIL com data e hora é um instante (normalmente em UTC); só com data, um dia.
    private val untilWhen = r.until?.let { ctx.parseWhen(it, emptyMap()) }

    private fun beforeUntil(occ: LocalDateTime): Boolean {
      val u = untilWhen ?: return true
      return if (u.dateOnly || start.dateOnly) !occ.toLocalDate().isAfter(u.dateTime.toLocalDate())
      else !occ.atZone(start.zone).toInstant().isAfter(u.instant)
    }

    /** Ocorrências desde o início da série até [limit] (exclusivo). */
    fun occurrences(limit: LocalDateTime): List<LocalDateTime> {
      val out = ArrayList<LocalDateTime>()
      var emitted = 0
      var period = 0L
      while (period < MAX_PERIODS) {
        val candidates = periodDates(period)
        if (candidates == null) break
        for (d in applySetPos(candidates.filter(::matchesFilters).distinct().sorted())) {
          if (d.isBefore(startDate)) continue
          val occ = LocalDateTime.of(d, time)
          if (!beforeUntil(occ)) return out
          if (r.count != null && emitted >= r.count) return out
          if (!occ.isBefore(limit)) return out
          emitted++
          out.add(occ)
        }
        period++
      }
      return out
    }

    /** Datas candidatas do n-ésimo período (dia, semana, mês ou ano), ou null para parar. */
    private fun periodDates(n: Long): List<LocalDate>? {
      val step = n * r.interval
      return when (r.freq) {
        "DAILY" -> listOf(startDate.plusDays(step))
        "WEEKLY" -> {
          val weekStart = startDate.with(TemporalAdjusters.previousOrSame(r.wkst)).plusWeeks(step)
          val days = r.byDay.map { it.second }.ifEmpty { listOf(startDate.dayOfWeek) }
          days.map { d -> weekStart.with(TemporalAdjusters.nextOrSame(d)) }
        }
        "MONTHLY" -> monthDates(YearMonth.from(startDate).plusMonths(step))
        "YEARLY" -> {
          val year = startDate.year + step
          if (year > 9999) return null
          val months = r.byMonth.ifEmpty { listOf(startDate.monthValue) }
          months.flatMap { monthDates(YearMonth.of(year.toInt(), it)) }
        }
        else -> null
      }
    }

    private fun monthDates(ym: YearMonth): List<LocalDate> {
      val byDayDates = r.byDay.flatMap { (n, day) ->
        val all = generateSequence(ym.atDay(1).with(TemporalAdjusters.nextOrSame(day))) { it.plusWeeks(1) }
          .takeWhile { YearMonth.from(it) == ym }.toList()
        when {
          n == null -> all
          n > 0 -> listOfNotNull(all.getOrNull(n - 1))
          else -> listOfNotNull(all.getOrNull(all.size + n))
        }
      }
      val byMonthDayDates = r.byMonthDay.mapNotNull { d ->
        val day = if (d > 0) d else ym.lengthOfMonth() + d + 1
        if (day in 1..ym.lengthOfMonth()) ym.atDay(day) else null
      }
      return when {
        r.byDay.isNotEmpty() && r.byMonthDay.isNotEmpty() -> byDayDates.filter { it in byMonthDayDates }
        r.byDay.isNotEmpty() -> byDayDates
        r.byMonthDay.isNotEmpty() -> byMonthDayDates
        startDate.dayOfMonth <= ym.lengthOfMonth() -> listOf(ym.atDay(startDate.dayOfMonth))
        else -> emptyList()
      }
    }

    private fun matchesFilters(d: LocalDate): Boolean {
      if (r.byMonth.isNotEmpty() && d.monthValue !in r.byMonth) return false
      if (r.freq == "DAILY") {
        if (r.byDay.isNotEmpty() && r.byDay.none { it.second == d.dayOfWeek }) return false
        if (r.byMonthDay.isNotEmpty() && r.byMonthDay.none { md ->
            md == d.dayOfMonth || md == d.dayOfMonth - d.lengthOfMonth() - 1 }) return false
      }
      return true
    }

    private fun applySetPos(sorted: List<LocalDate>): List<LocalDate> {
      if (r.bySetPos.isEmpty()) return sorted
      return r.bySetPos.mapNotNull { p ->
        if (p > 0) sorted.getOrNull(p - 1) else sorted.getOrNull(sorted.size + p)
      }.distinct().sorted()
    }
  }

  private const val MAX_PERIODS = 50_000L

  // ---------------------------------------------------------------- leitura do texto

  private fun readComponents(ics: String): Component {
    val root = Component("ROOT")
    val stack = ArrayDeque<Component>().apply { addLast(root) }
    for (line in unfold(ics)) {
      val (name, params, value) = splitLine(line) ?: continue
      when (name) {
        "BEGIN" -> {
          val c = Component(value.trim().uppercase())
          stack.last().children.add(c)
          stack.addLast(c)
        }
        "END" -> if (stack.size > 1) stack.removeLast()
        else -> stack.last().props.getOrPut(name) { ArrayList() }.add(Prop(params, value))
      }
    }
    return root
  }

  /** Junta as linhas continuadas (que começam com espaço ou tab). */
  private fun unfold(ics: String): List<String> {
    val out = ArrayList<String>()
    val sb = StringBuilder()
    for (raw in ics.removePrefix("﻿").split('\n')) {
      val line = raw.removeSuffix("\r")
      if ((line.startsWith(' ') || line.startsWith('\t')) && sb.isNotEmpty()) {
        sb.append(line, 1, line.length)
      } else {
        if (sb.isNotEmpty()) out.add(sb.toString())
        sb.setLength(0)
        sb.append(line)
      }
    }
    if (sb.isNotEmpty()) out.add(sb.toString())
    return out
  }

  /** "NOME;P1=a;P2="b:c":valor" -> (NOME, {P1=a, P2=b:c}, valor). */
  private fun splitLine(line: String): Triple<String, Map<String, String>, String>? {
    var quoted = false
    var colon = -1
    for (i in line.indices) {
      val c = line[i]
      if (c == '"') quoted = !quoted
      else if (c == ':' && !quoted) { colon = i; break }
    }
    if (colon <= 0) return null
    val head = line.substring(0, colon)
    val parts = ArrayList<String>()
    quoted = false
    var last = 0
    for (i in head.indices) {
      val c = head[i]
      if (c == '"') quoted = !quoted
      else if (c == ';' && !quoted) { parts.add(head.substring(last, i)); last = i + 1 }
    }
    parts.add(head.substring(last))
    val params = HashMap<String, String>()
    for (p in parts.drop(1)) {
      val eq = p.indexOf('=')
      if (eq > 0) params[p.substring(0, eq).uppercase()] = p.substring(eq + 1).trim('"')
    }
    return Triple(parts[0].trim().uppercase(), params, line.substring(colon + 1))
  }

  private fun unescape(s: String): String {
    val sb = StringBuilder(s.length)
    var i = 0
    while (i < s.length) {
      val c = s[i]
      if (c == '\\' && i + 1 < s.length) {
        val n = s[i + 1]
        sb.append(if (n == 'n' || n == 'N') '\n' else n)
        i += 2
      } else {
        sb.append(c)
        i++
      }
    }
    return sb.toString()
  }

  private fun parseDate(s: String): LocalDate? = try {
    LocalDate.of(s.substring(0, 4).toInt(), s.substring(4, 6).toInt(), s.substring(6, 8).toInt())
  } catch (e: Exception) { null }

  private fun parseOffset(s: String): ZoneOffset? = try {
    val t = s.trim()
    ZoneOffset.of(if (t.length == 5) t.substring(0, 3) + ":" + t.substring(3) else t)
  } catch (e: Exception) { null }

  /** DURATION do iCalendar: P1W, P1D, PT1H30M, P1DT2H, -PT15M. */
  private fun parseDuration(s: String): Duration {
    val t = s.trim().uppercase()
    val neg = t.startsWith("-")
    val body = t.trimStart('+', '-')
    val weeks = Regex("""^P(\d+)W$""").find(body)
    val d = if (weeks != null) Duration.ofDays(weeks.groupValues[1].toLong() * 7)
    else try { Duration.parse(body) } catch (e: Exception) { Duration.ZERO }
    return if (neg) d.negated() else d
  }

  private fun dayOf(s: String): DayOfWeek? = when (s) {
    "MO" -> DayOfWeek.MONDAY; "TU" -> DayOfWeek.TUESDAY; "WE" -> DayOfWeek.WEDNESDAY
    "TH" -> DayOfWeek.THURSDAY; "FR" -> DayOfWeek.FRIDAY; "SA" -> DayOfWeek.SATURDAY
    "SU" -> DayOfWeek.SUNDAY; else -> null
  }

  // ---------------------------------------------------------------- fusos horários

  /**
   * O Outlook usa nomes de fuso do Windows ("E. South America Standard Time").
   * Tenta: nome IANA; tabela Windows -> IANA; sufixo "Região/Cidade"; deslocamento fixo do VTIMEZONE.
   */
  private fun resolveZone(tzid: String, tzOffsets: Map<String, ZoneOffset>): ZoneId? {
    val id = tzid.trim().trim('"')
    try { return ZoneId.of(id) } catch (e: Exception) {}
    WINDOWS_ZONES[id]?.let { return ZoneId.of(it) }
    Regex("""([A-Za-z]+/[A-Za-z_\-+0-9]+(?:/[A-Za-z_\-]+)?)$""").find(id)?.let {
      try { return ZoneId.of(it.groupValues[1]) } catch (e: Exception) {}
    }
    return tzOffsets[tzid] ?: tzOffsets[id]
  }

  /** Principais fusos do Windows (tabela windowsZones do CLDR, território 001). */
  private val WINDOWS_ZONES = mapOf(
    "E. South America Standard Time" to "America/Sao_Paulo",
    "SA Eastern Standard Time" to "America/Cayenne",
    "Bahia Standard Time" to "America/Bahia",
    "Tocantins Standard Time" to "America/Araguaina",
    "Central Brazilian Standard Time" to "America/Cuiaba",
    "SA Western Standard Time" to "America/La_Paz",
    "SA Pacific Standard Time" to "America/Bogota",
    "Argentina Standard Time" to "America/Buenos_Aires",
    "Montevideo Standard Time" to "America/Montevideo",
    "Pacific SA Standard Time" to "America/Santiago",
    "Paraguay Standard Time" to "America/Asuncion",
    "Venezuela Standard Time" to "America/Caracas",
    "UTC-02" to "Etc/GMT+2",
    "Mid-Atlantic Standard Time" to "Etc/GMT+2",
    "Greenland Standard Time" to "America/Godthab",
    "Newfoundland Standard Time" to "America/St_Johns",
    "Atlantic Standard Time" to "America/Halifax",
    "Eastern Standard Time" to "America/New_York",
    "US Eastern Standard Time" to "America/Indianapolis",
    "Central Standard Time" to "America/Chicago",
    "Central Standard Time (Mexico)" to "America/Mexico_City",
    "Central America Standard Time" to "America/Guatemala",
    "Canada Central Standard Time" to "America/Regina",
    "Mountain Standard Time" to "America/Denver",
    "US Mountain Standard Time" to "America/Phoenix",
    "Mountain Standard Time (Mexico)" to "America/Mazatlan",
    "Pacific Standard Time" to "America/Los_Angeles",
    "Pacific Standard Time (Mexico)" to "America/Tijuana",
    "Alaskan Standard Time" to "America/Anchorage",
    "Hawaiian Standard Time" to "Pacific/Honolulu",
    "UTC" to "Etc/UTC",
    "Coordinated Universal Time" to "Etc/UTC",
    "GMT Standard Time" to "Europe/London",
    "Greenwich Standard Time" to "Atlantic/Reykjavik",
    "W. Europe Standard Time" to "Europe/Berlin",
    "Romance Standard Time" to "Europe/Paris",
    "Central Europe Standard Time" to "Europe/Budapest",
    "Central European Standard Time" to "Europe/Warsaw",
    "GTB Standard Time" to "Europe/Bucharest",
    "E. Europe Standard Time" to "Europe/Chisinau",
    "FLE Standard Time" to "Europe/Kiev",
    "Russian Standard Time" to "Europe/Moscow",
    "Turkey Standard Time" to "Europe/Istanbul",
    "Israel Standard Time" to "Asia/Jerusalem",
    "South Africa Standard Time" to "Africa/Johannesburg",
    "W. Central Africa Standard Time" to "Africa/Lagos",
    "Egypt Standard Time" to "Africa/Cairo",
    "Morocco Standard Time" to "Africa/Casablanca",
    "Arabian Standard Time" to "Asia/Dubai",
    "Arab Standard Time" to "Asia/Riyadh",
    "India Standard Time" to "Asia/Calcutta",
    "SE Asia Standard Time" to "Asia/Bangkok",
    "China Standard Time" to "Asia/Shanghai",
    "Singapore Standard Time" to "Asia/Singapore",
    "Taipei Standard Time" to "Asia/Taipei",
    "Tokyo Standard Time" to "Asia/Tokyo",
    "Korea Standard Time" to "Asia/Seoul",
    "AUS Eastern Standard Time" to "Australia/Sydney",
    "E. Australia Standard Time" to "Australia/Brisbane",
    "W. Australia Standard Time" to "Australia/Perth",
    "New Zealand Standard Time" to "Pacific/Auckland",
    "Azores Standard Time" to "Atlantic/Azores",
    "Cape Verde Standard Time" to "Atlantic/Cape_Verde",
  )
}
