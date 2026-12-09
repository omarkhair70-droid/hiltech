package com.hiltech.shared.core.finance

import com.hiltech.shared.core.design.parseHiltechDate
import com.hiltech.shared.core.network.HiltechApiClient
import com.hiltech.shared.core.network.HiltechRequestOptions
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Instant

@Serializable
data class FinanceProjectChoiceDto(val id: String, val code: String, val name: String)

@Serializable
data class FinanceProjectChoicesDto(
    val organizationId: String,
    val projects: List<FinanceProjectChoiceDto>,
    val offset: Int,
    val hasMore: Boolean,
)

@Serializable
data class FinanceProjectObligationDto(
    val outstandingAmount: String? = null,
    val dueDate: String? = null,
    val reviewRequired: Boolean,
)

@Serializable
data class FinanceProjectEventDto(
    val sourceKind: String,
    val sourceId: String,
    val currency: String,
    val originalAmount: String,
    val sourceRecordedAt: String,
    val glRecognized: Boolean,
    val observedBankAllocation: Boolean,
    val reversed: Boolean,
    val status: String,
    val journalId: String? = null,
    val sourceRecordId: String? = null,
    val reversalJournalId: String? = null,
    val fiscalPeriodStart: String? = null,
    val fiscalPeriodEnd: String? = null,
    val obligation: FinanceProjectObligationDto? = null,
)

@Serializable
data class FinanceProjectPostedContributionDto(
    val periodId: String,
    val periodStart: String,
    val periodEnd: String,
    val currency: String,
    val revenue: String,
    val directCost: String,
    val contribution: String,
    val journalCount: Long,
    val journalsNeedingReview: Long,
    val allocatedCost: String? = null,
    val afterAllocatedCosts: String? = null,
)

@Serializable
data class FinanceProjectEventsDto(
    val organizationId: String,
    val projectId: String,
    val records: List<FinanceProjectEventDto>,
    val hasMore: Boolean,
    val observedAt: String,
    val offset: Int,
    val isAProfitAndLossStatement: Boolean,
    val isBankReconciliation: Boolean,
    val mixesDifferentCurrencies: Boolean,
    val postedContribution: List<FinanceProjectPostedContributionDto>? = null,
    val canReadBilling: Boolean = false,
)

class FinanceProjectSourceApiClient(internal val api: HiltechApiClient) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun choices(org: String, text: String, offset: Int, installation: String): FinanceProjectChoicesDto {
        require(projectUuid.matches(org) && offset in 0..100_000 && text.length <= 100)
        return api.request(
            HttpMethod.Get, "/v1/finance/organizations/$org/project-source-choices?search=${text.encodeURLParameter()}&offset=$offset",
            HiltechRequestOptions(installationId = installation),
        ) { body ->
            json.decodeFromString<FinanceProjectChoicesDto>(body).also { page ->
                check(page.organizationId == org && page.offset == offset && page.projects.size <= PROJECT_PAGE_SIZE)
                check(page.projects.map { it.id }.distinct().size == page.projects.size)
                check(page.projects.all { projectUuid.matches(it.id) && it.code.isNotBlank() && it.name.isNotBlank() })
            }
        }
    }

    suspend fun events(
        org: String, project: String, offset: Int, installation: String, limit: Int = EVENT_PAGE_SIZE,
    ): FinanceProjectEventsDto {
        require(projectUuid.matches(org) && projectUuid.matches(project) && offset in 0..100_000)
        require(limit in 1..EVENT_PAGE_SIZE)
        return api.request(
            HttpMethod.Get,
            "/v1/finance/organizations/$org/projects/$project/source-events?limit=$limit&offset=$offset&includeContribution=${offset == 0}",
            HiltechRequestOptions(installationId = installation),
        ) { body ->
            json.decodeFromString<FinanceProjectEventsDto>(body).also { page ->
                check(page.organizationId == org && page.projectId == project && page.offset == offset)
                check(!page.isAProfitAndLossStatement && !page.isBankReconciliation && !page.mixesDifferentCurrencies)
                check(page.records.size <= limit)
                Instant.parse(page.observedAt)
                page.postedContribution?.let { rows ->
                    check(offset == 0 && rows.map { it.periodId }.distinct().size <= 12)
                    check(rows.map { it.periodId to it.currency }.distinct().size == rows.size)
                    rows.forEach { row ->
                        check(projectUuid.matches(row.periodId) && currencyPattern.matches(row.currency))
                        check(parseHiltechDate(row.periodStart) != null && parseHiltechDate(row.periodEnd) != null)
                        check(row.periodStart <= row.periodEnd && row.journalCount > 0 && row.journalsNeedingReview in 0..row.journalCount)
                        check(listOfNotNull(row.revenue,row.directCost,row.contribution,row.allocatedCost,row.afterAllocatedCosts).all(signedAmountPattern::matches))
                        check((row.allocatedCost==null)==(row.afterAllocatedCosts==null))
                    }
                }
                page.records.forEach { event ->
                    check(projectUuid.matches(event.sourceId) && currencyPattern.matches(event.currency))
                    check(amountPattern.matches(event.originalAmount))
                    check(listOfNotNull(event.journalId, event.sourceRecordId, event.reversalJournalId).all(projectUuid::matches))
                    event.obligation?.let { obligation ->
                        check(event.sourceKind in setOf("AP_PAYABLE", "AR_RECEIVABLE") && event.journalId != null)
                        check(!event.reversed || obligation.outstandingAmount == null)
                        obligation.outstandingAmount?.let { check(amountPattern.matches(it)) }
                        obligation.dueDate?.let { check(parseHiltechDate(it) != null) }
                    }
                    Instant.parse(event.sourceRecordedAt)
                }
            }
        }
    }

    suspend fun billing(org: String, project: String, offset: Int, installation: String): FinanceProjectBillingDto {
        require(projectUuid.matches(org) && projectUuid.matches(project) && offset in 0..100_000)
        return api.request(
            HttpMethod.Get,"/v1/finance/organizations/$org/projects/$project/billing?offset=$offset",
            HiltechRequestOptions(installationId=installation),
        ) { body ->
            json.decodeFromString<FinanceProjectBillingDto>(body).also { page ->
                check(page.organizationId==org && page.projectId==project && page.offset==offset)
                check(page.contracts.size<=PROJECT_PAGE_SIZE && page.certificates.size<=PROJECT_PAGE_SIZE)
                check(page.contracts.distinctBy { it.contractId }.size==page.contracts.size)
                check(page.certificates.distinctBy { it.id }.size==page.certificates.size)
                page.contracts.forEach { row ->
                    check(projectUuid.matches(row.contractId) && currencyPattern.matches(row.currency))
                    check(row.invoiceCount>=0 && row.invoiceExceptions in 0..row.invoiceCount)
                    check(listOfNotNull(row.effectiveDate,row.endDate,row.priorEndDate).all { parseHiltechDate(it)!=null })
                    check(listOfNotNull(row.awardedAmount,row.signedVariations,row.certifiedAmount,row.issuedAmount,
                        row.postedAmount,row.allocatedAmount,row.outstandingAmount).all(signedAmountPattern::matches))
                }
                page.certificates.forEach { row ->
                    check(projectUuid.matches(row.id) && currencyPattern.matches(row.currency))
                    check(parseHiltechDate(row.publishedOn)!=null)
                    check(row.journalId?.let(projectUuid::matches)!=false)
                    check(listOfNotNull(row.grossValue,row.deduction,row.tax,row.billableAmount,row.issuedAmount,
                        row.allocatedAmount,row.outstandingAmount).all(amountPattern::matches))
                }
            }
        }
    }

    internal companion object {
        const val PROJECT_PAGE_SIZE = 25
        const val EVENT_PAGE_SIZE = 25
        private val projectUuid = Regex("[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}")
        private val currencyPattern = Regex("[A-Z]{3}")
        private val signedAmountPattern = Regex("-?[0-9]+(\\.[0-9]+)?")
        private val amountPattern = Regex("[0-9]+(\\.[0-9]+)?")
    }
}
