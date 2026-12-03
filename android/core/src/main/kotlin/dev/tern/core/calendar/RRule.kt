package dev.tern.core.calendar

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

// RFC 5545 recurrence expansion, a port of what the Rust app uses (the `rrule` crate
// 0.14, itself a port of python-dateutil): the same year/month masks, the same
// filters, counters and limits, so the same instances come out. Only what Tern needs:
// RRULEs (several merged), no EXRULE (the crate's `exrule` feature is off in Tern),
// RDATE or EXDATE (Tern handles overrides itself), no BYEASTER.

internal enum class Freq { YEARLY, MONTHLY, WEEKLY, DAILY, HOURLY, MINUTELY, SECONDLY }

/** A BYDAY entry: weekday 0 = Monday … 6 = Sunday, `n` null = every. */
internal data class NWeekday(val n: Int?, val weekday: Int)

internal class RecurrenceRule(
    val freq: Freq,
    val interval: Int,
    val count: Int?,
    /** UNTIL as an instant (always UTC in Tern's rules). */
    val until: Instant?,
    val weekStart: Int,
    val bySetPos: List<Int>,
    val byMonth: List<Int>,
    val byMonthDay: List<Int>,
    val byNMonthDay: List<Int>,
    val byYearDay: List<Int>,
    val byWeekNo: List<Int>,
    val byWeekday: List<NWeekday>,
    val byHour: List<Int>,
    val byMinute: List<Int>,
    val bySecond: List<Int>,
)

/** Thrown for a rule the crate would refuse (Tern then shows the first instance only). */
internal class RRuleException(message: String) : Exception(message)

private val WEEKDAYS = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")

private const val MAX_ITER_LOOP = 100_000
private val YEAR_RANGE = -10_000..10_000

/** An unvalidated rule as parsed from its parts. */
internal class RuleParts(
    val freq: String,
    val interval: Long? = null,
    val count: Long? = null,
    val until: Instant? = null,
    val wkst: String? = null,
    val byDay: List<Pair<Long?, String>>? = null,
    val byMonthDay: List<Long>? = null,
    val byYearDay: List<Long>? = null,
    val byWeekNo: List<Long>? = null,
    val byHour: List<Long>? = null,
    val byMinute: List<Long>? = null,
    val bySecond: List<Long>? = null,
    val bySetPos: List<Long>? = null,
    val byMonth: List<Long>? = null,
)

private fun fail(msg: String): Nothing = throw RRuleException(msg)

private fun List<Long>?.checked(range: IntRange, name: String): List<Int> {
    if (this == null) return emptyList()
    if (isEmpty()) fail("empty $name")
    return map { if (it in range.first.toLong()..range.last.toLong()) it.toInt() else fail("bad $name") }
}

/** Parse (as the crate's text parser would) and validate against `dtStart`, filling the
 * defaults from it (`finalize_parsed_rrule` + `validate`). */
internal fun buildRule(p: RuleParts, dtStart: ZonedDateTime): RecurrenceRule {
    val freq = runCatching { Freq.valueOf(p.freq) }.getOrNull() ?: fail("bad FREQ")
    val interval = p.interval?.let { if (it in 0..65535) it.toInt() else fail("bad INTERVAL") } ?: 1
    val count = p.count?.let { if (it in 0..0xFFFF_FFFFL) it.toInt() else fail("bad COUNT") }
    val wkst = p.wkst?.let { w -> WEEKDAYS.indexOf(w.uppercase()).takeIf { it >= 0 } ?: fail("bad WKST") } ?: 0
    // Parser ranges and integer types.
    val bySetPos = p.bySetPos.checked(Int.MIN_VALUE..Int.MAX_VALUE, "BYSETPOS")
    val byMonth = p.byMonth.checked(1..12, "BYMONTH")
    val byMonthDayAll = p.byMonthDay.checked(-31..31, "BYMONTHDAY")
    val byYearDay = p.byYearDay.checked(-366..366, "BYYEARDAY")
    val byWeekNo = p.byWeekNo.checked(-53..53, "BYWEEKNO")
    var byHour = p.byHour.checked(0..23, "BYHOUR")
    var byMinute = p.byMinute.checked(0..59, "BYMINUTE")
    var bySecond = p.bySecond.checked(0..59, "BYSECOND")
    var byWeekday = p.byDay?.let { list ->
        if (list.isEmpty()) fail("empty BYDAY")
        list.map { (n, d) ->
            val wd = WEEKDAYS.indexOf(d).takeIf { it >= 0 } ?: fail("bad BYDAY")
            if (n != null && (n == 0L || n !in -366L..366L)) fail("bad BYDAY")
            NWeekday(n?.toInt(), wd)
        }
    } ?: emptyList()

    // finalize_parsed_rrule
    var byMonthDay = byMonthDayAll.filter { it > 0 }
    val byNMonthDay = byMonthDayAll.filter { it < 0 }
    var byMonthF = byMonth
    if (byWeekNo.isEmpty() && byYearDay.isEmpty() && byMonthDay.isEmpty() && byNMonthDay.isEmpty() && byWeekday.isEmpty()) {
        when (freq) {
            Freq.YEARLY -> {
                if (byMonthF.isEmpty()) byMonthF = listOf(dtStart.monthValue)
                byMonthDay = listOf(dtStart.dayOfMonth)
            }
            Freq.MONTHLY -> byMonthDay = listOf(dtStart.dayOfMonth)
            Freq.WEEKLY -> byWeekday = listOf(NWeekday(null, dtStart.dayOfWeek.value - 1))
            else -> {}
        }
    }
    if (byHour.isEmpty() && freq < Freq.HOURLY) byHour = listOf(dtStart.hour)
    if (byMinute.isEmpty() && freq < Freq.MINUTELY) byMinute = listOf(dtStart.minute)
    if (bySecond.isEmpty() && freq < Freq.SECONDLY) bySecond = listOf(dtStart.second)

    val rule = RecurrenceRule(
        freq = freq,
        interval = interval,
        count = count,
        until = p.until,
        weekStart = wkst,
        bySetPos = bySetPos.distinct().sorted(),
        byMonth = byMonthF.distinct().sorted(),
        byMonthDay = byMonthDay.distinct().sorted(),
        byNMonthDay = byNMonthDay.distinct().sorted(),
        byYearDay = byYearDay.distinct().sorted(),
        byWeekNo = byWeekNo.distinct().sorted(),
        byWeekday = byWeekday.distinct(),
        byHour = byHour.distinct().sorted(),
        byMinute = byMinute.distinct().sorted(),
        bySecond = bySecond.distinct().sorted(),
    )
    validate(rule, dtStart)
    return rule
}

private fun validate(r: RecurrenceRule, dtStart: ZonedDateTime) {
    if (r.until != null && r.until < dtStart.toInstant()) fail("UNTIL before DTSTART")
    if (r.bySetPos.contains(0)) fail("BYSETPOS 0")
    val setPosRange = when (r.freq) {
        Freq.YEARLY, Freq.DAILY -> -366..366
        Freq.MONTHLY -> -31..31
        Freq.WEEKLY -> -53..53
        Freq.HOURLY -> -24..24
        Freq.MINUTELY, Freq.SECONDLY -> -60..60
    }
    if (r.bySetPos.any { it !in setPosRange }) fail("BYSETPOS range")
    if (r.bySetPos.isNotEmpty() && r.byHour.isEmpty() && r.byMinute.isEmpty() && r.bySecond.isEmpty() &&
        r.byMonthDay.isEmpty() && r.byMonth.isEmpty() && r.byYearDay.isEmpty() && r.byWeekNo.isEmpty() &&
        r.byWeekday.isEmpty()
    ) fail("BYSETPOS without another BY rule")
    if (r.byMonthDay.isNotEmpty() && r.freq == Freq.WEEKLY) fail("BYMONTHDAY with WEEKLY")
    if (r.byYearDay.isNotEmpty() && r.freq in setOf(Freq.MONTHLY, Freq.WEEKLY, Freq.DAILY)) fail("BYYEARDAY")
    if (r.byWeekNo.isNotEmpty() && r.freq != Freq.YEARLY) fail("BYWEEKNO")
    val nthRange = when (r.freq) {
        Freq.YEARLY, Freq.DAILY -> (-366 / 7)..(366 / 7 + 1)
        Freq.MONTHLY -> (-31 / 7)..(31 / 7 + 1)
        Freq.WEEKLY -> (-53 / 7)..(53 / 7 + 1)
        Freq.HOURLY -> (-24 / 7)..(24 / 7 + 1)
        Freq.MINUTELY, Freq.SECONDLY -> (-60 / 7)..(60 / 7 + 1)
    }
    if (r.byWeekday.any { it.n != null && it.n !in nthRange }) fail("BYDAY range")
    when (r.freq) {
        Freq.HOURLY -> if (r.byMinute.isEmpty() && r.bySecond.isEmpty()) fail("no timeset")
        Freq.MINUTELY -> if (r.bySecond.isEmpty()) fail("no timeset")
        Freq.SECONDLY -> {}
        else -> if (r.byHour.isEmpty() && r.byMinute.isEmpty() && r.bySecond.isEmpty()) fail("no timeset")
    }
}

/** The crate's `from_local_datetime` for DTSTART: only an unambiguous local time. */
internal fun strictLocal(ldt: LocalDateTime, zone: ZoneId): ZonedDateTime? {
    val offsets = zone.rules.getValidOffsets(ldt)
    return if (offsets.size == 1) ZonedDateTime.ofStrict(ldt, offsets[0], zone) else null
}

/** `add_time_to_date`: the local time, or (on a DST day) midnight plus the time as a duration. */
private fun addTimeToDate(zone: ZoneId, date: LocalDate, time: LocalTime): ZonedDateTime? {
    strictLocal(date.atTime(time), zone)?.let { return it }
    val midnight = strictLocal(date.atStartOfDay(), zone) ?: return null
    return ZonedDateTime.ofInstant(midnight.toInstant().plusSeconds(time.toSecondOfDay().toLong()), zone)
}

private fun pymod(a: Int, b: Int): Int {
    val r = a % b
    return if ((r > 0 && b < 0) || (r < 0 && b > 0)) r + b else r
}

private fun isLeap(y: Int) = (y % 4 == 0) && (y % 100 != 0 || y % 400 == 0)
private fun yearLen(y: Int) = if (isLeap(y)) 366 else 365
private val MONTH_365_RANGE = intArrayOf(0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334, 365)
private val MONTH_366_RANGE = intArrayOf(0, 31, 60, 91, 121, 152, 182, 213, 244, 274, 305, 335, 366)

private class YearInfo(val year: Int, rule: RecurrenceRule) {
    val yearLen = yearLen(year)
    val nextYearLen = yearLen(year + 1)
    val yearOrdinal = LocalDate.of(year, 1, 1).toEpochDay()
    private val yearWeekday = LocalDate.of(year, 1, 1).dayOfWeek.value - 1
    val monthRange: IntArray = if (yearLen == 365) MONTH_365_RANGE else MONTH_366_RANGE
    val monthMask = IntArray(yearLen + 7)
    val monthDayMask = IntArray(yearLen + 7)
    val negMonthDayMask = IntArray(yearLen + 7)
    val weekdayMask = IntArray(7 * 55 - yearWeekday) { (yearWeekday + it) % 7 }
    var weekNoMask: IntArray? = null

    init {
        for (m in 1..12) {
            val first = monthRange[m - 1]
            val len = monthRange[m] - first
            for (d in 0 until len) {
                monthMask[first + d] = m
                monthDayMask[first + d] = d + 1
                negMonthDayMask[first + d] = d - len
            }
        }
        for (i in 0 until 7) {
            monthMask[yearLen + i] = 1
            monthDayMask[yearLen + i] = i + 1
            negMonthDayMask[yearLen + i] = -31 + i
        }
        if (rule.byWeekNo.isNotEmpty()) buildWeekNo(rule)
    }

    private fun buildWeekNo(rule: RecurrenceRule) {
        val mask = IntArray(yearLen + 7)
        val ws = rule.weekStart
        var no1WeekStart = pymod(7 - yearWeekday + ws, 7)
        val firstWeekStart = no1WeekStart
        val yearLenExt = if (no1WeekStart >= 4) {
            no1WeekStart = 0
            yearLen + pymod(yearWeekday - ws, 7)
        } else {
            yearLen - no1WeekStart
        }
        val div = yearLenExt / 7
        val yearMod = pymod(yearLenExt, 7)
        val numWeeks = div + yearMod / 4
        for (n0 in rule.byWeekNo) {
            var n = n0
            if (n < 0) n += numWeeks + 1
            if (!(n > 0 && n <= numWeeks)) continue
            val i = if (n > 1) {
                var x = no1WeekStart + (n - 1) * 7
                if (no1WeekStart != firstWeekStart) x -= 7 - firstWeekStart
                x
            } else {
                no1WeekStart
            }
            for (j in i until i + 7) {
                mask[j] = 1
                if (weekdayMask[j + 1] == ws) break
            }
        }
        if (rule.byWeekNo.contains(1)) {
            var i = no1WeekStart + numWeeks * 7
            if (no1WeekStart != firstWeekStart) i -= 7 - firstWeekStart
            if (i < yearLen) {
                for (j in i until i + 7) {
                    mask[j] = 1
                    if (weekdayMask[j + 1] == ws) break
                }
            }
        }
        if (no1WeekStart > 0) {
            val lNumWeeks = if (rule.byWeekNo.contains(-1)) {
                -1
            } else {
                val lYearWeekday = LocalDate.of(year - 1, 1, 1).dayOfWeek.value - 1
                val lnNo1WeekStart = pymod(7 - lYearWeekday + ws, 7)
                val lYearLen = yearLen(year - 1)
                val weekStart = if (lnNo1WeekStart >= 4) {
                    lYearLen + pymod(lYearWeekday - ws, 7)
                } else {
                    yearLen - no1WeekStart
                }
                52 + pymod(weekStart, 7) / 4
            }
            if (rule.byWeekNo.contains(lNumWeeks)) {
                for (i in 0 until no1WeekStart) mask[i] = 1
            }
        }
        weekNoMask = mask
    }
}

/** Days of the period that hold the n-th weekdays (`MonthInfo`). */
private fun negWeekdayMask(yi: YearInfo, month: Int, rule: RecurrenceRule): IntArray {
    val ranges = mutableListOf<Pair<Int, Int>>()
    if (rule.freq == Freq.YEARLY) {
        if (rule.byMonth.isEmpty()) {
            ranges += 0 to yi.yearLen - 1
        } else {
            for (m in rule.byMonth) ranges += yi.monthRange[m - 1] to yi.monthRange[m] - 1
        }
    } else if (rule.freq == Freq.MONTHLY) {
        ranges += yi.monthRange[month - 1] to yi.monthRange[month] - 1
    }
    if (ranges.isEmpty()) return IntArray(0)
    val mask = IntArray(yi.yearLen)
    for ((first, last) in ranges) {
        for (wd in rule.byWeekday) {
            val number = wd.n ?: continue
            val weekday = wd.weekday
            val nth: Int = if (number < 0) {
                val nthLastWeek = last - (-number - 1) * 7
                if (nthLastWeek < 0) continue
                val nthLastWeekday = yi.weekdayMask.getOrNull(nthLastWeek) ?: continue
                val x = nthLastWeek - pymod(nthLastWeekday - weekday, 7)
                if (x < 0) continue
                x
            } else {
                if (number - 1 < 0) continue
                val nthFirstDay = first + (number - 1) * 7
                val wdFirst = yi.weekdayMask.getOrNull(nthFirstDay) ?: continue
                nthFirstDay + pymod(7 - wdFirst + weekday, 7)
            }
            if (nth in first..last) mask[nth] = 1
        }
    }
    return mask
}

private class Counter(var year: Int, var month: Int, var day: Int, var hour: Int, var minute: Int, var second: Int) {
    private fun daysInMonth(): Int {
        if (month == 0) return 31
        val r = if (isLeap(year)) MONTH_366_RANGE else MONTH_365_RANGE
        return r[month] - r[month - 1]
    }

    private fun checkYear() {
        if (year !in YEAR_RANGE) fail("year out of range")
    }

    private fun fixDay() {
        if (day <= 28) return
        var dim = daysInMonth()
        if (day <= dim) return
        while (day > dim) {
            day -= dim
            incrementMonthly(1)
            dim = daysInMonth()
        }
    }

    private fun incrementMonthly(interval: Int) {
        month += interval
        if (month > 12) {
            var yearDiv = month / 12
            month %= 12
            if (month == 0) {
                month = 12
                yearDiv -= 1
            }
            year += yearDiv
            checkYear()
        }
    }

    private fun weekday(): Int {
        val r = if (isLeap(year)) MONTH_366_RANGE else MONTH_365_RANGE
        val yearDay = r[month - 1] + day - 1
        val start = LocalDate.of(year, 1, 1).dayOfWeek.value - 1
        return (yearDay % 7 + start) % 7
    }

    private fun incrementDaily(interval: Int) {
        day += interval
        fixDay()
    }

    private fun incrementHourly(interval: Int, byHour: List<Int>, incrementDay: Boolean) {
        if (incrementDay) hour += (23 - hour) / interval * interval
        val prev = HashSet<Int>()
        while (true) {
            hour += interval
            val h = hour % 24
            if (byHour.isEmpty() || h in byHour) break
            if (!prev.add(h)) fail("infinite loop")
        }
        val newDays = hour / 24
        hour %= 24
        if (newDays > 0) incrementDaily(newDays)
    }

    private fun incrementMinutely(interval: Int, byHour: List<Int>, byMinute: List<Int>, incrementDay: Boolean) {
        if (incrementDay) minute += (24 * 60 - 1 - (hour * 60 + minute)) / interval * interval
        val prev = HashSet<Pair<Int, Int>>()
        while (true) {
            minute += interval
            val hoursDiv = minute / 60
            if (hoursDiv > 0) {
                minute %= 60
                incrementHourly(hoursDiv, byHour, incrementDay)
            }
            val h = hour % 24
            val m = minute % 60
            if ((byHour.isEmpty() || h in byHour) && (byMinute.isEmpty() || m in byMinute)) break
            if (!prev.add(h to m)) fail("infinite loop")
        }
    }

    private fun incrementSecondly(interval: Int, byHour: List<Int>, byMinute: List<Int>, bySecond: List<Int>, incrementDay: Boolean) {
        if (incrementDay) second += (86_400 - 1 - (hour * 3600 + minute * 60 + second)) / interval * interval
        val prev = HashSet<Triple<Int, Int, Int>>()
        while (true) {
            second += interval
            val minutesDiv = second / 60
            if (minutesDiv > 0) {
                second %= 60
                incrementMinutely(minutesDiv, byHour, byMinute, incrementDay)
            }
            val h = hour % 24
            val m = minute % 60
            val s = second % 60
            if ((byHour.isEmpty() || h in byHour) && (byMinute.isEmpty() || m in byMinute) &&
                (bySecond.isEmpty() || s in bySecond)
            ) break
            if (!prev.add(Triple(h, m, s))) fail("infinite loop")
        }
    }

    fun increment(r: RecurrenceRule, incrementDay: Boolean) {
        when (r.freq) {
            Freq.YEARLY -> {
                year += r.interval
                checkYear()
                fixDay()
            }
            Freq.MONTHLY -> incrementMonthly(r.interval)
            Freq.WEEKLY -> {
                val wd = weekday()
                val delta = if (r.weekStart > wd) r.interval * 7 - (wd + 7 - r.weekStart) else r.interval * 7 - (wd - r.weekStart)
                day += delta
                fixDay()
            }
            Freq.DAILY -> incrementDaily(r.interval)
            Freq.HOURLY -> incrementHourly(r.interval, r.byHour, incrementDay)
            Freq.MINUTELY -> incrementMinutely(r.interval, r.byHour, r.byMinute, incrementDay)
            Freq.SECONDLY -> incrementSecondly(r.interval, r.byHour, r.byMinute, r.bySecond, incrementDay)
        }
    }
}

/** One rule's instances in order (`RRuleIter`). */
private class RuleIter(private val rule: RecurrenceRule, private val dtStart: ZonedDateTime) : Iterator<ZonedDateTime> {
    private val zone = dtStart.zone
    private val counter = Counter(dtStart.year, dtStart.monthValue, dtStart.dayOfMonth, dtStart.hour, dtStart.minute, dtStart.second)
    private var yi = YearInfo(dtStart.year, rule)
    private val hasNth = rule.byWeekday.any { it.n != null }
    private val everyWeekday = rule.byWeekday.filter { it.n == null }.map { it.weekday }.toSet()
    private var monthInfoKey: Pair<Int, Int>? = null
    private var negMask: IntArray? = null
    private var timeset: List<LocalTime>
    private val buffer = ArrayDeque<ZonedDateTime>()
    private var finished = false
    private var count: Int? = rule.count

    init {
        rebuild(dtStart.year, dtStart.monthValue)
        timeset = timeset(dtStart.hour, dtStart.minute, dtStart.second)
    }

    private fun rebuild(year: Int, month: Int) {
        if (yi.year != year) yi = YearInfo(year, rule)
        if (hasNth && monthInfoKey != (year to month)) {
            negMask = negWeekdayMask(yi, month, rule)
            monthInfoKey = year to month
        }
    }

    private fun timesetUnchecked(h: Int, m: Int, s: Int): List<LocalTime> = when (rule.freq) {
        Freq.HOURLY -> rule.byMinute.flatMap { mm -> rule.bySecond.map { ss -> LocalTime.of(h, mm, ss) } }
        Freq.MINUTELY -> rule.bySecond.map { ss -> LocalTime.of(h, m, ss) }
        else -> listOf(LocalTime.of(h, m, s))
    }

    private fun timeset(h: Int, m: Int, s: Int): List<LocalTime> = when (rule.freq) {
        Freq.HOURLY, Freq.MINUTELY, Freq.SECONDLY -> {
            val badH = rule.byHour.isNotEmpty() && h !in rule.byHour
            val badM = rule.freq >= Freq.MINUTELY && rule.byMinute.isNotEmpty() && m !in rule.byMinute
            val badS = rule.freq >= Freq.SECONDLY && rule.bySecond.isNotEmpty() && s !in rule.bySecond
            if (badH || badM || badS) emptyList() else timesetUnchecked(h, m, s)
        }
        else -> rule.byHour.flatMap { hh -> rule.byMinute.flatMap { mm -> rule.bySecond.map { ss -> LocalTime.of(hh, mm, ss) } } }
    }

    private fun ordinal0(year: Int, month: Int, day: Int) = LocalDate.of(year, month, day).dayOfYear - 1

    private fun dayset(): List<Int> {
        val c = counter
        val set: List<Int> = when (rule.freq) {
            Freq.YEARLY -> (0 until yi.yearLen).toList()
            Freq.MONTHLY -> (yi.monthRange[c.month - 1] until yi.monthRange[c.month]).toList()
            Freq.WEEKLY -> {
                val setLen = yi.yearLen + 7
                var ord = ordinal0(c.year, c.month, c.day)
                val out = mutableListOf<Int>()
                for (i in 0 until 7) {
                    if (ord >= setLen) break
                    out += ord
                    ord += 1
                    if (yi.weekdayMask[ord] == rule.weekStart) break
                }
                out
            }
            else -> listOf(ordinal0(c.year, c.month, c.day))
        }
        return set.filter { !isFiltered(it) }
    }

    private fun isFiltered(day: Int): Boolean {
        val r = rule
        if (r.byMonth.isNotEmpty() && yi.monthMask[day] !in r.byMonth) return true
        if (r.byWeekNo.isNotEmpty()) {
            val m = yi.weekNoMask
            if (m != null && m[day] == 0) return true
        }
        if (everyWeekday.isNotEmpty() && yi.weekdayMask[day] !in everyWeekday) return true
        val neg = negMask
        if (hasNth && neg != null && neg.isNotEmpty() && neg[day] == 0) return true
        if (r.byMonthDay.isNotEmpty() || r.byNMonthDay.isNotEmpty()) {
            if (yi.monthDayMask[day] !in r.byMonthDay && yi.negMonthDayMask[day] !in r.byNMonthDay) return true
        }
        if (r.byYearDay.isNotEmpty()) {
            val yl = yi.yearLen
            val filtered = if (day < yl) {
                (day + 1) !in r.byYearDay && (day - yl) !in r.byYearDay
            } else {
                (day + 1 - yl) !in r.byYearDay && (day - yi.nextYearLen - yl) !in r.byYearDay
            }
            if (filtered) return true
        }
        return false
    }

    /** Adds a date; true when the iteration must end. */
    private fun tryAdd(dt: ZonedDateTime): Boolean {
        val until = rule.until
        if (until != null && dt.toInstant() > until) return true
        if (!dt.toInstant().isBefore(dtStart.toInstant())) {
            buffer.addLast(dt)
            val c = count
            if (c != null) {
                count = c - 1
                if (c - 1 == 0) return true
            }
        }
        return false
    }

    private fun posList(dayset: List<Int>): List<ZonedDateTime> {
        if (timeset.isEmpty()) return emptyList()
        val out = mutableListOf<ZonedDateTime>()
        val tl = timeset.size
        for (pos0 in rule.bySetPos) {
            val pos = if (pos0 > 0) pos0 - 1 else pos0
            val dayPos = Math.floorDiv(pos, tl)
            val timePos = pymod(pos, tl)
            val dayIdx = if (dayPos < 0) dayset.size + dayPos else dayPos
            if (dayIdx < 0) continue
            val day = dayset.getOrNull(dayIdx) ?: continue
            val date = LocalDate.ofEpochDay(yi.yearOrdinal + day)
            val res = addTimeToDate(zone, date, timeset[timePos]) ?: continue
            if (out.none { it.toInstant() == res.toInstant() }) out += res
        }
        return out.sortedBy { it.toInstant() }
    }

    /** True when finished. */
    private fun generate(): Boolean {
        if (finished) return true
        if (count == 0) return true
        if (rule.interval == 0) return true
        var loops = 0
        while (buffer.isEmpty()) {
            loops += 1
            if (loops >= MAX_ITER_LOOP) {
                finished = true
                return true
            }
            val ds = dayset()
            if (rule.bySetPos.isEmpty()) {
                for (d in ds) {
                    val date = LocalDate.ofEpochDay(yi.yearOrdinal + d)
                    for (t in timeset) {
                        val dt = addTimeToDate(zone, date, t) ?: continue
                        if (tryAdd(dt)) return true
                    }
                }
            } else {
                for (dt in posList(ds)) if (tryAdd(dt)) return true
            }
            try {
                counter.increment(rule, ds.isEmpty())
            } catch (e: RRuleException) {
                finished = true
                return true
            }
            if (rule.freq >= Freq.HOURLY) timeset = timesetUnchecked(counter.hour, counter.minute, counter.second)
            rebuild(counter.year, counter.month)
        }
        return false
    }

    override fun hasNext(): Boolean {
        if (buffer.isNotEmpty()) return true
        if (finished) return false
        finished = generate()
        if (buffer.isEmpty()) finished = true
        return buffer.isNotEmpty()
    }

    override fun next(): ZonedDateTime {
        if (!hasNext()) throw NoSuchElementException()
        return buffer.removeFirst()
    }
}

/**
 * The instances of `rules` (merged in order, like the crate's `RRuleSet`) from `dtStart`
 * within [after, before] (both inclusive), at most `limit`.
 */
internal fun expandRules(
    rules: List<RecurrenceRule>,
    dtStart: ZonedDateTime,
    after: Instant,
    before: Instant,
    limit: Int,
): List<ZonedDateTime> {
    val iters = rules.map { RuleIter(it, dtStart) }
    val heads = arrayOfNulls<ZonedDateTime>(iters.size)
    fun nextOfSet(): ZonedDateTime? {
        var best = -1
        for (i in iters.indices) {
            if (heads[i] == null && iters[i].hasNext()) heads[i] = iters[i].next()
            val h = heads[i] ?: continue
            // Ties go to the later rule (`date >= next_rrule_date`).
            if (best < 0 || !heads[best]!!.toInstant().isBefore(h.toInstant())) best = i
        }
        if (best < 0) return null
        val out = heads[best]
        heads[best] = null
        return out
    }
    val out = mutableListOf<ZonedDateTime>()
    while (out.size < limit) {
        val v = nextOfSet() ?: break
        val t = v.toInstant()
        if (!t.isBefore(after) && !t.isAfter(before)) out += v
        if (t.isAfter(before)) break
    }
    return out
}
