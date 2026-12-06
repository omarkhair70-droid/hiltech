package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.hiltechText
import kotlinx.coroutines.CancellationException

@Composable
fun FinancePaymentPreflightSection(
    api: FinancePaymentPreflightApiClient,
    organizationId: String,
    installationId: String,
    newOperationId: (() -> String)? = null,
    evidenceApi: com.hiltech.shared.core.evidence.EvidenceApiClient? = null,
    pickDocument: (suspend () -> com.hiltech.shared.core.procurement.ServiceSelectedFile?)? = null,
    servicePayableSession: ServicePayableCommandSession = remember(organizationId, installationId) { ServicePayableCommandSession() },
) {
    var revision by remember(organizationId, installationId) { mutableIntStateOf(0) }
    var loading by remember(organizationId, installationId) { mutableStateOf(true) }
    var result by remember(organizationId, installationId) { mutableStateOf<FinancePaymentPreflightReportDto?>(null) }
    var unavailable by remember(organizationId, installationId) { mutableStateOf(false) }
    LaunchedEffect(organizationId, installationId, revision) {
        loading = true
        result = null
        unavailable = false
        try {
            val report = api.readiness(organizationId, installationId)
            check(report.organizationId.equals(organizationId, true) &&
                report.sourceType == "P7_MATCHED_SUPPLIER_INVOICE_TO_P8A_REVIEW_CANDIDATE" &&
                report.rows.size <= 100)
            check(!report.bankExecutionEnabled && report.rows.none { it.paymentExecutionAvailable })
            check(report.rows.none { it.actionablePaymentInstruction && (!report.paymentInstructionEnabled || it.postedBalance == null || it.blockingReasons.isNotEmpty()) })
            result = report
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            unavailable = true
        } finally {
            loading = false
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(hiltechText("جاهزية صرف الموردين", "Supplier payment readiness"), style = MaterialTheme.typography.titleLarge)
        OutlinedButton(enabled = !loading, onClick = { revision += 1 }) {
            Text(if (loading) hiltechText("جارٍ قراءة المصدر…", "Reading source…") else hiltechText("تحديث", "Refresh"))
        }
        if (unavailable) Text(hiltechText("تعذّر قراءة تجهيزات الصرف لهذا الحساب.", "Payment readiness is unavailable for this account."),
            color = MaterialTheme.colorScheme.error)
        if (newOperationId != null) SupplierPaymentSection(api, organizationId, installationId,
            result?.rows.orEmpty(), newOperationId, refreshPreflight = { revision++ })
        if (newOperationId != null) ServicePayableSection(api, organizationId, installationId, newOperationId, servicePayableSession)
        if (newOperationId != null) SupplierClaimSection(api, organizationId, installationId, newOperationId)
        if (newOperationId != null) SupplierCreditAdjustmentSection(api, organizationId, installationId, newOperationId)
        if (newOperationId != null) SupplierBankReturnSection(api,organizationId,installationId,newOperationId)
        if (newOperationId != null) SupplierCreditNoteSection(api,organizationId,installationId,newOperationId,evidenceApi,pickDocument)
        result?.let { report ->
            Text(hiltechText("تعليمات الصرف تحتاج اعتماد الشركة والتحقق من المستفيد والمفوّض بالتوقيع.",
                "Payment instructions require company approval and verified beneficiary and signatory details."),
                style = MaterialTheme.typography.bodySmall)
            if (report.possibleUnreturnedSources) Text(hiltechText(
                "نافذة جزئية من فواتير الموردين.", "Partial view of supplier invoices.",
            ))
            if (report.rows.isEmpty()) Text(hiltechText(
                "لا توجد فواتير موردين في النافذة الحالية.", "No supplier invoices in this source window.",
            ))
            report.rows.forEach { row ->
                HiltechPanel(Modifier.fillMaxWidth()) {
                    Text(row.invoiceNumber, style = MaterialTheme.typography.titleSmall)
                    val posted = row.postedBalance?.takeIf {
                        it.payableCandidateId.equals(row.sourcePayableCandidateId, true) &&
                            it.currency == row.currency && financeLookupIdIsUuid(it.journalId)
                    }
                    if (posted != null) {
                        HiltechKeyValue(hiltechText("قيمة الذمة المرحلة", "Posted payable"), posted.grossAmount + " " + posted.currency)
                        HiltechKeyValue(hiltechText("التخصيص المسجل", "Recorded allocation"), posted.allocatedAmount + " " + posted.currency)
                        posted.outstandingAmount?.let {
                            HiltechKeyValue(hiltechText("الرصيد القائم", "Outstanding balance"), it + " " + posted.currency)
                        }
                        Text(posted.accountingState, style = MaterialTheme.typography.bodySmall)
                    } else {
                        HiltechKeyValue(hiltechText("قيمة مستند المورد", "Supplier invoice amount"), row.amount + " " + row.currency)
                        Text(if ("POSTED_PAYABLE_SCOPE_UNAVAILABLE" in row.blockingReasons) hiltechText(
                            "رصيد الذمة المرحلة غير متاح لهذا الحساب.", "The posted payable balance is unavailable for this account.",
                        ) else hiltechText("بانتظار الترحيل المحاسبي.", "Awaiting accounting posting."),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (!row.sourceCurrent) Text(hiltechText("مصدر الفاتورة تغيّر ويحتاج مراجعة.", "The source invoice changed and needs review."))
                    if ("PAYMENT_ALLOCATION_CORRECTION_REVIEW_REQUIRED" in row.blockingReasons) Text(hiltechText(
                        "الصرف معلّق لحين مراجعة تصحيح التخصيص السابق والتحقق من حركة البنك.",
                        "Payment is held pending review of the prior allocation correction and bank evidence.",
                    ), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
