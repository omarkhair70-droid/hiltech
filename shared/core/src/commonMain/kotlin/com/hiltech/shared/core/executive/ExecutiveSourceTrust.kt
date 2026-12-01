package com.hiltech.shared.core.executive

/**
 * Fail-closed presentation contract. An unknown status or misidentified
 * producer is not a trustworthy executive window, even when items are present.
 * This is a client consistency check, not a replacement for source/server ACL.
 */
const val EXECUTIVE_INBOX_SOURCE = "INBOX_WORK_QUEUE"
const val EXECUTIVE_PROJECT_SOURCE = "PROJECTS_AND_PROJECT_HEALTH"
const val EXECUTIVE_ASSET_SOURCE = "ASSET_SERVICE_QUEUE"
const val EXECUTIVE_FINANCE_SOURCE = "FINANCE_RECORDED_OBLIGATIONS"
const val EXECUTIVE_SUPPORT_SOURCE = "INTERNAL_SUPPORT_TICKETS"
const val EXECUTIVE_MAINTENANCE_SOURCE = "INTERNAL_MAINTENANCE_AGENDA"
const val EXECUTIVE_HANDOVER_SOURCE = "PROJECT_SERVICE_DELIVERY"
const val EXECUTIVE_ACTOR_SCOPE = "CURRENT_ACTOR_ACROSS_AUTHORIZED_MEMBERSHIPS"

fun executiveSectionTrusted(section: ExecutiveSectionDto<*>, expectedSource: String): Boolean =
    section.source == expectedSource &&
        (section.status == "CURRENT" || section.status == "PARTIAL")

fun executiveDecisionsTrusted(home: ExecutiveHomeDto): Boolean =
    home.needsYouScope == EXECUTIVE_ACTOR_SCOPE &&
        executiveSectionTrusted(home.needsYou, EXECUTIVE_INBOX_SOURCE)

internal fun executiveServiceWindowTrusted(
    section: ExecutiveSectionDto<ExecutiveServiceWorkItemDto>, expectedSource: String,
): Boolean {
    val handover = expectedSource == EXECUTIVE_HANDOVER_SOURCE
    val destination = if (handover) ExecutiveDestinationKind.HANDOVER_PROJECT else ExecutiveDestinationKind.PROJECT_DETAIL
    return executiveSectionTrusted(section, expectedSource) &&
        section.status == "PARTIAL" && section.partial && section.items.size <= 12 &&
        section.items.all {
            canonicalExecutiveUuid(it.id) != null && it.title.isNotBlank() && it.state.isNotBlank() &&
                it.projectReference.sourceId == it.projectId &&
                (!handover || (it.id == it.projectId && it.state in executiveHandoverStates)) &&
                resolveExecutiveDestination(it.projectReference)?.kind == destination
        }
}

internal val executiveHandoverStates = setOf(
    "NOT_ISSUED", "ISSUED", "WITHDRAWN", "CLIENT_ACCEPTED", "CLIENT_REJECTED", "CLIENT_ACCEPTED_WITH_RESERVATIONS",
)

private val recordedCurrency = Regex("[A-Z]{3}")
private val recordedAmount = Regex("[0-9]+(\\.[0-9]+)?")

internal fun executiveObligationsTrusted(section: ExecutiveSectionDto<ExecutiveFinanceObligationDto>): Boolean =
    executiveSectionTrusted(section, EXECUTIVE_FINANCE_SOURCE) &&
        section.sourceAsOf?.length == 10 &&
        section.items.distinctBy { it.kind to it.currency }.size == section.items.size &&
        section.items.all {
            it.kind in setOf("AP", "AR") && recordedCurrency.matches(it.currency) &&
                recordedAmount.matches(it.knownOutstanding) && recordedAmount.matches(it.knownOverdue) &&
                it.exceptionCount >= 0 && it.openWithoutDueDate >= 0
        }
