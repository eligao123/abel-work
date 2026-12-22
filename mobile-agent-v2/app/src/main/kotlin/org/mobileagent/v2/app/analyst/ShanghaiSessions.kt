package org.mobileagent.v2.app.analyst

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.MonthDay
import java.time.ZoneId

internal object ShanghaiSessions {
    val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val close = LocalTime.of(15, 0)
    private val closures2026 = listOf(
        MonthDay.of(1, 1)..MonthDay.of(1, 3),
        MonthDay.of(2, 15)..MonthDay.of(2, 23),
        MonthDay.of(4, 4)..MonthDay.of(4, 6),
        MonthDay.of(5, 1)..MonthDay.of(5, 5),
        MonthDay.of(6, 19)..MonthDay.of(6, 21),
        MonthDay.of(9, 25)..MonthDay.of(9, 27),
        MonthDay.of(10, 1)..MonthDay.of(10, 7),
    )

    fun hasHolidayCalendar(date: LocalDate): Boolean = date.year == 2026

    fun isSession(date: LocalDate): Boolean = date.dayOfWeek.value <= 5 &&
        (!hasHolidayCalendar(date) || closures2026.none { MonthDay.from(date) in it })

    fun previousSession(date: LocalDate): LocalDate {
        var day = date.minusDays(1)
        while (!isSession(day)) day = day.minusDays(1)
        return day
    }

    fun latestComplete(now: Instant): LocalDate {
        val local = now.atZone(zone)
        val day = local.toLocalDate()
        return if (isSession(day) && local.toLocalTime() >= close) day else previousSession(day)
    }
}
