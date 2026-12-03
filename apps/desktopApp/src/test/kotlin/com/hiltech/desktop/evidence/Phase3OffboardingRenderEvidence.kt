package com.hiltech.desktop.evidence

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.OffboardingAdminSection
import com.hiltech.shared.core.design.HiltechLanguage
import com.hiltech.shared.core.design.HiltechLanguageProvider
import com.hiltech.shared.core.design.HiltechOperationalTheme
import com.hiltech.shared.core.people.EmployeeDetailDto
import com.hiltech.shared.core.people.OffboardingAccessFactsDto
import com.hiltech.shared.core.people.OffboardingCaseDto
import com.hiltech.shared.core.people.OffboardingClearanceDto
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import java.nio.file.Files
import java.nio.file.Path

@OptIn(ExperimentalComposeUiApi::class)
fun main() = runBlocking {
    val directory = Path.of(System.getenv("HILTECH_PHASE3_OFFBOARDING_EVIDENCE_DIR") ?: "build/reports/phase3-offboarding")
    Files.createDirectories(directory)
    val pending = offboarding(accessClear = false, completed = false)
    val open = offboarding(accessClear = true, completed = false)
    val completed = offboarding(accessClear = true, completed = true)
    val views = listOf(
        Triple("desktop-offboarding-access-pending", HiltechLanguage.English, pending),
        Triple("desktop-offboarding-access-clear", HiltechLanguage.English, open),
        Triple("desktop-offboarding-completed", HiltechLanguage.English, completed),
        Triple("desktop-ar-offboarding-access-clear", HiltechLanguage.Arabic, open),
        Triple("narrow-ar-offboarding-access-clear", HiltechLanguage.Arabic, open),
        Triple("narrow-en-offboarding-access-clear", HiltechLanguage.English, open),
    )
    for ((name, language, case) in views) {
        val narrow = name.startsWith("narrow")
        val scroll = ScrollState(0)
        val scene = ImageComposeScene(width = if (narrow) 420 else 980, height = if (narrow) 840 else 1120,
            coroutineContext = coroutineContext) {
            HiltechLanguageProvider(language) {
                HiltechOperationalTheme(dark = false) {
                    Surface(Modifier.fillMaxSize()) {
                        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            OffboardingAdminSection(
                                employee = employee(case.employeeState, case.employeeVersion),
                                offboarding = case,
                                onStart = { _, _, _, _, _ -> error("Render fixture must not start offboarding") },
                                onRevokeAccess = { _, _ -> error("Render fixture must not revoke access") },
                                onResolveClearance = { _, _, _, _, _ -> error("Render fixture must not record a clearance") },
                                onComplete = { _, _, _, _ -> error("Render fixture must not complete offboarding") },
                            )
                        }
                    }
                }
            }
        }
        try {
            val top = directory.resolve("$name.png")
            capture(scene, top)
            if (narrow) {
                check(scroll.maxValue in 1 until Int.MAX_VALUE)
                scroll.scrollTo(scroll.maxValue)
                val lower = directory.resolve("$name-payroll.png")
                for (attempt in 1..8) {
                    delay(20)
                    capture(scene, lower)
                    if (Files.mismatch(top, lower) != -1L) break
                }
                check(Files.mismatch(top, lower) != -1L) { "Offboarding viewport did not scroll for ${language.code}" }
            }
        } finally {
            scene.close()
        }
    }
    println("HILTECH_PHASE3_OFFBOARDING_RENDER_PASS Arabic and English, desktop and phone widths, synthetic cases")
}

@OptIn(ExperimentalComposeUiApi::class)
private fun capture(scene: ImageComposeScene, output: Path) {
    scene.render().use { image ->
        requireNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { encoded ->
            Files.write(output, encoded.bytes)
        }
    }
    check(Files.size(output) > 0)
}

private fun employee(
    state: String,
    version: Long,
): EmployeeDetailDto =
    EmployeeDetailDto(
        employeeId =
            EMPLOYEE_ID,
        organizationId =
            ORGANIZATION_ID,
        employeeCode =
            "EMP-014",
        employeeState =
            state,
        displayName =
            "Ahmed Mohamed",
        employmentTypeCode =
            "FULL_TIME",
        version = version,
        personVersion = 2,
    )

private fun offboarding(
    accessClear: Boolean,
    completed: Boolean,
): OffboardingCaseDto {
    val externalState =
        if (completed) {
            "CLEAR"
        } else {
            "PENDING"
        }
    val hrState =
        if (accessClear || completed) {
            "CLEAR"
        } else {
            "PENDING"
        }

    return OffboardingCaseDto(
        caseId =
            CASE_ID,
        organizationId =
            ORGANIZATION_ID,
        employeeId =
            EMPLOYEE_ID,
        employeeCode =
            "EMP-014",
        employeeDisplayName =
            "Ahmed Mohamed",
        employeeState =
            if (completed) {
                "FORMER"
            } else {
                "OFFBOARDING"
            },
        employeeVersion =
            if (completed) 6 else 5,
        activeEmploymentId =
            if (completed) {
                null
            } else {
                EMPLOYMENT_ID
            },
        employmentStartDate =
            if (completed) {
                null
            } else {
                "2025-11-01"
            },
        employmentVersion =
            if (completed) {
                null
            } else {
                2
            },
        state =
            if (completed) {
                "COMPLETED"
            } else {
                "OPEN"
            },
        lastWorkingDate =
            "2026-09-20",
        reasonCategoryCode =
            "RESIGNATION",
        note =
            "Handover coordinated with People.",
        clearances =
            listOf(
                clearance(
                    "HR",
                    hrState,
                    "PEOPLE",
                ),
                clearance(
                    "ACCESS",
                    if (accessClear) {
                        "CLEAR"
                    } else {
                        "PENDING"
                    },
                    "IDENTITY",
                ),
                clearance(
                    "PROJECT",
                    externalState,
                    "PEOPLE",
                ),
                clearance(
                    "ASSET",
                    externalState,
                    "PEOPLE",
                ),
                clearance(
                    "FINANCE",
                    externalState,
                    "PEOPLE",
                ),
                clearance(
                    "PAYROLL",
                    externalState,
                    "PEOPLE",
                ),
            ),
        accessFacts =
            OffboardingAccessFactsDto(
                linkedIdentityPresent = true,
                activeOrganizationMemberships =
                    if (accessClear) 0 else 1,
                activeSessions =
                    if (accessClear) 0 else 2,
                currentWorkforceAssignmentPresent =
                    !accessClear,
                clear =
                    accessClear,
            ),
        canComplete = false,
        blockers =
            when {
                completed ->
                    emptyList()
                !accessClear ->
                    listOf(
                        "ACCESS_NOT_CLEAR",
                        "CLEARANCE_HR_UNRESOLVED",
                        "CLEARANCE_PROJECT_UNRESOLVED",
                        "CLEARANCE_ASSET_UNRESOLVED",
                        "CLEARANCE_FINANCE_UNRESOLVED",
                        "CLEARANCE_PAYROLL_UNRESOLVED",
                        "SOURCE_PAYROLL_OBLIGATIONS_REMAIN",
                    )
                else ->
                    listOf(
                        "CLEARANCE_PROJECT_UNRESOLVED",
                        "CLEARANCE_ASSET_UNRESOLVED",
                        "CLEARANCE_FINANCE_UNRESOLVED",
                        "CLEARANCE_PAYROLL_UNRESOLVED",
                        "SOURCE_PAYROLL_OBLIGATIONS_REMAIN",
                    )
            },
        caseVersion =
            if (completed) 8 else 3,
        startedAt =
            "2026-09-19T09:00:00Z",
        completedAt =
            if (completed) {
                "2026-09-20T15:00:00Z"
            } else {
                null
            },
    )
}

private fun clearance(
    type: String,
    state: String,
    source: String,
): OffboardingClearanceDto =
    OffboardingClearanceDto(
        type = type,
        state = state,
        source = source,
        reason = null,
        resolvedAt =
            if (state == "PENDING") {
                null
            } else {
                "2026-09-20T12:00:00Z"
            },
        version =
            if (state == "PENDING") 1 else 2,
    )

private const val ORGANIZATION_ID =
    "22222222-2222-2222-2222-222222222222"
private const val EMPLOYEE_ID =
    "55555555-5555-5555-5555-555555555555"
private const val EMPLOYMENT_ID =
    "66666666-6666-6666-6666-666666666666"
private const val CASE_ID =
    "77777777-7777-7777-7777-777777777777"
