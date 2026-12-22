package com.hiltech.server.service

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal data class ServicePause(val from: Instant, val until: Instant)

internal data class ContractServiceCalendar(
    val zone: ZoneId, val weekdays: Int, val openingMinute: Int, val closingMinute: Int, val excludedDates: Set<LocalDate>,
) {
    /**
     * Add contractual service time in the declared local calendar, allowing the
     * zone rules to resolve civil times across daylight-saving transitions.
     */
    fun deadline(from: Instant, minutes: Int, pauses: List<ServicePause>): Instant {
        var outstanding = Duration.ofMinutes(minutes.toLong())
        var day = from.atZone(zone).toLocalDate()
        val ordered = pauses.sortedBy { it.from }
        while (true) {
            if ((weekdays and (1 shl (day.dayOfWeek.value - 1))) != 0 && day !in excludedDates) {
                val start = day.atStartOfDay().plusMinutes(openingMinute.toLong()).atZone(zone).toInstant()
                val end = day.atStartOfDay().plusMinutes(closingMinute.toLong()).atZone(zone).toInstant()
                var cursor = maxOf(from,start)
                for (pause in ordered) {
                    if (pause.until <= cursor) continue
                    if (pause.from >= end || cursor >= end) break
                    val stop = minOf(end,maxOf(cursor,pause.from))
                    val usable = Duration.between(cursor,stop)
                    if (outstanding <= usable) return cursor.plus(outstanding)
                    outstanding -= usable
                    cursor = maxOf(stop,pause.until)
                }
                if (cursor < end) {
                    val usable = Duration.between(cursor,end)
                    if (outstanding <= usable) return cursor.plus(outstanding)
                    outstanding -= usable
                }
                val active = ordered.lastOrNull { it.from <= maxOf(cursor,end) && it.until > end }
                if (active != null) day = maxOf(day,active.until.atZone(zone).toLocalDate().minusDays(1))
            }
            day = day.plusDays(1)
        }
    }
}
