package com.hiltech.server.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

class ContractServiceCalendarTest {
    private val weekdays = ContractServiceCalendar(ZoneId.of("UTC"), 31, 9 * 60, 17 * 60, emptySet())

    @Test
    fun deadlineCarriesRemainingTimeIntoNextContractualDay() {
        val calendar = weekdays.copy(excludedDates = setOf(LocalDate.parse("2026-11-30")))
        assertEquals(at("2026-12-01T10:00:00Z"), calendar.deadline(at("2026-11-27T16:00:00Z"), 120, emptyList()))
    }

    @Test
    fun deadlineUsesLocalClockAcrossDaylightSavingGap() {
        val calendar = ContractServiceCalendar(ZoneId.of("Europe/Berlin"), 64, 60, 300, emptySet())
        assertEquals(at("2026-03-29T02:00:00Z"), calendar.deadline(at("2026-03-29T00:00:00Z"), 120, emptyList()))
    }

    @Test
    fun overlappingPauseIntervalsExcludeOnlyTheirUnion() {
        val from = at("2026-12-01T09:00:00Z")
        val pauses = listOf(
            ServicePause(at("2026-12-01T10:30:00Z"), at("2026-12-01T12:00:00Z")),
            ServicePause(at("2026-12-01T10:00:00Z"), at("2026-12-01T11:00:00Z")),
        )
        assertEquals(at("2026-12-01T13:00:00Z"), weekdays.deadline(from, 120, pauses))
    }

    @Test
    fun reopeningKeepsContractualDeadlineAndRetainsTheResponse() {
        val from = at("2026-12-01T09:00:00Z")
        val now = at("2026-12-01T12:00:00Z")
        val timing = measureContractSla(weekdays, from, now, 30, 60, listOf(
            event(1, "RESPONSE_CONFIRMED", "2026-12-01T09:20:00Z"),
            event(2, "RESOLUTION_CONFIRMED", "2026-12-01T09:40:00Z"),
            event(3, "SERVICE_REOPENED", "2026-12-01T11:00:00Z"),
        ))
        assertEquals("MET", timing.response.state)
        assertEquals("OVERDUE", timing.resolution.state)
        assertEquals("2026-12-01T10:00:00Z", timing.resolution.deadline)
    }

    @Test
    fun escalationAcknowledgmentDoesNotCloseBreachedTarget() {
        val timing = measureContractSla(weekdays, at("2026-12-01T09:00:00Z"), at("2026-12-01T13:00:00Z"), 30, 120, listOf(
            event(1, "RESPONSE_ESCALATED", "2026-12-01T10:00:00Z"),
            event(2, "ESCALATION_ACKNOWLEDGED", "2026-12-01T11:00:00Z"),
            event(3, "RESPONSE_CONFIRMED", "2026-12-01T09:45:00Z"),
        ))
        assertEquals(false, timing.escalated)
        assertEquals("BREACHED", timing.response.state)
        assertEquals("OVERDUE", timing.resolution.state)
    }

    @Test
    fun automaticEscalationWaitsForTheApprovedCalendarAndPause() {
        val opened = at("2026-11-27T16:00:00Z")
        val calendar = weekdays.copy(excludedDates = setOf(LocalDate.parse("2026-11-30")))
        val pause = event(1, "PAUSE_AUTHORIZED", "2026-11-27T16:30:00Z")
        val paused = listOf(pause)
        assertEquals(emptyList<Pair<String, Instant>>(),
            measureContractSla(calendar, opened, at("2026-12-01T12:00:00Z"), 90, 120, paused)
                .unescalatedMisses(paused))
        val resumed = paused + event(2, "PAUSE_ENDED", "2026-12-01T09:00:00Z")
        assertEquals(emptyList<Pair<String, Instant>>(),
            measureContractSla(calendar, opened, at("2026-12-01T10:00:00Z"), 90, 120, resumed)
                .unescalatedMisses(resumed))
        assertEquals(listOf("RESPONSE_ESCALATED" to at("2026-12-01T10:00:00Z")),
            measureContractSla(calendar, opened, at("2026-12-01T10:01:00Z"), 90, 120, resumed)
                .unescalatedMisses(resumed))
    }

    @Test
    fun automaticEscalationReportsAMissedTargetOnceAndLeavesAnOnTimeTargetAlone() {
        val from = at("2026-12-01T09:00:00Z")
        val now = at("2026-12-01T12:00:00Z")
        val completed = listOf(event(1, "RESPONSE_CONFIRMED", "2026-12-01T09:30:00Z"))
        val missed = measureContractSla(weekdays, from, now, 30, 60, completed).unescalatedMisses(completed)
        assertEquals(listOf("RESOLUTION_ESCALATED" to at("2026-12-01T10:00:00Z")), missed)
        val recorded = completed + SlaEvent(2, "RESOLUTION_ESCALATED", "CONTRACTUAL_TARGET_MISSED", now, null, missed.single().second)
        val acknowledged = recorded + event(3, "ESCALATION_ACKNOWLEDGED", "2026-12-01T12:01:00Z")
        assertEquals(emptyList<Pair<String, Instant>>(),
            measureContractSla(weekdays, from, at("2026-12-01T12:10:00Z"), 30, 60, acknowledged)
                .unescalatedMisses(acknowledged))
    }

    @Test
    fun acknowledgingOneEscalationKeepsTheOtherOpen() {
        val started = at("2026-12-01T09:00:00Z")
        val now = at("2026-12-01T12:00:00Z")
        val history = listOf(
            event(1, "RESPONSE_ESCALATED", "2026-12-01T10:00:00Z"),
            event(2, "RESOLUTION_ESCALATED", "2026-12-01T11:00:00Z"),
            event(3, "ESCALATION_ACKNOWLEDGED", "2026-12-01T11:05:00Z").copy(acknowledgedEscalationNumber = 1),
        )
        assertTrue(measureContractSla(weekdays, started, now, 30, 60, history).escalated)
        val second = event(4, "ESCALATION_ACKNOWLEDGED", "2026-12-01T11:10:00Z")
        assertFalse(measureContractSla(weekdays, started, now, 30, 60,
            history + second.copy(acknowledgedEscalationNumber = 2)).escalated)
        assertFalse(measureContractSla(weekdays, started, now, 30, 60, history + second).escalated)
    }

    private fun at(value: String) = Instant.parse(value)
    private fun event(number: Int, type: String, time: String) = SlaEvent(number, type, type, at(time), UUID(0, 1))
}
