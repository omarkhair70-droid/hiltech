package com.hiltech.shared.core.people

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OffboardingDateTest {
    @Test
    fun lastWorkingDateRespectsBothRecordedStartDates() {
        assertTrue(offboardingLastWorkingDateAllowed("2026-11-15", "2026-11-15", "2025-04-01"))
        assertTrue(offboardingLastWorkingDateAllowed("2026-11-30", "2026-11-15", null))
        assertFalse(offboardingLastWorkingDateAllowed("2026-11-14", "2026-11-15", "2025-04-01"))
        assertFalse(offboardingLastWorkingDateAllowed("2026-11-15", "2025-04-01", "2026-11-16"))
        assertFalse(offboardingLastWorkingDateAllowed("2026-11-30", null, "2025-04-01"))
        assertFalse(offboardingLastWorkingDateAllowed("2026-02-29", "2025-04-01", null))
        assertFalse(offboardingLastWorkingDateAllowed("2026-11-30", "2025-04-01", "2026-02-30"))
    }
}
