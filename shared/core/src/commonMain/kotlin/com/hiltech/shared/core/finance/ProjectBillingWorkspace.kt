package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.hiltech.shared.core.design.HiltechStateTag
import com.hiltech.shared.core.design.HiltechStateTone
import com.hiltech.shared.core.design.hiltechDateText
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.network.HiltechApiException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable

@Serializable
data class FinanceProjectBillingDto(
    val organizationId: String, val projectId: String, val offset: Int,
    val contracts: List<FinanceProjectBillingContractDto>, val contractsHaveMore: Boolean,
    val certificates: List<FinanceProjectBillingCertificateDto>, val certificatesHaveMore: Boolean,
)

@Serializable
data class FinanceProjectBillingContractDto(
    val contractId: String, val contractCode: String, val contractState: String, val currency: String,
    val effectiveDate: String? = null, val endDate: String? = null, val priorContractCode: String? = null,
    val priorEndDate: String? = null, val renewalDates: String, val awardedAmount: String, val signedVariations: String,
    val certifiedAmount: String, val invoiceCount: Long, val issuedAmount: String, val postedAmount: String,
    val allocatedAmount: String? = null, val outstandingAmount: String? = null, val invoiceExceptions: Long,
)

@Serializable
data class FinanceProjectBillingCertificateDto(
    val id: String, val reference: String, val currency: String, val publishedOn: String, val grossValue: String,
    val deduction: String, val tax: String, val billableAmount: String, val billingState: String,
    val invoiceNumber: String? = null, val issuedAmount: String? = null, val journalId: String? = null,
    val allocatedAmount: String? = null, val outstandingAmount: String? = null,
)

@Composable
internal fun ProjectBillingWorkspace(
    client: FinanceProjectSourceApiClient, org: String, project: FinanceProjectChoiceDto, installation: String,
    onReauthenticate: () -> Unit, back: () -> Unit,
) {
    var offset by remember(client,org,project.id,installation) { mutableIntStateOf(0) }
    var revision by remember(client,org,project.id,installation) { mutableIntStateOf(0) }
    var page by remember(client,org,project.id,installation) { mutableStateOf<FinanceProjectBillingDto?>(null) }
    var error by remember(client,org,project.id,installation) { mutableStateOf<Exception?>(null) }
    LaunchedEffect(client,org,project.id,installation,offset,revision) {
        page=null
        error=null
        try {
            page=client.billing(org,project.id,offset,installation)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error=failure
        }
    }
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        item {
            TextButton(onClick=back) { Text(hiltechText("الرجوع إلى السجلات المالية","Back to finance records")) }
            Text(hiltechText("العقود والفوترة","Contracts and billing"),style=MaterialTheme.typography.titleLarge)
            Text("${project.code} · ${project.name}",style=MaterialTheme.typography.bodyMedium)
        }
        val failure = error
        val current = page?.takeIf { it.organizationId==org && it.projectId==project.id && it.offset==offset }
        when {
            failure!=null -> item {
                val response = failure as? HiltechApiException
                val signIn = response?.httpStatus==401 || response?.code=="REAUTH_REQUIRED"
                val denied = response?.httpStatus in setOf(403,404)
                Text(when {
                    signIn -> hiltechText("يلزم تسجيل الدخول.","Sign in to continue.")
                    denied -> hiltechText("صلاحية الفوترة غير متاحة لهذا المشروع.","Billing access is unavailable for this project.")
                    else -> hiltechText("تعذر تحميل الفوترة.","Billing records could not be loaded.")
                },color=MaterialTheme.colorScheme.error)
                if (!denied || signIn) OutlinedButton(onClick={ if(signIn) onReauthenticate() else revision++ }) {
                    Text(if(signIn) hiltechText("تسجيل الدخول","Sign in") else hiltechText("إعادة المحاولة","Try again"))
                }
            }
            current==null -> item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            else -> {
                if (current.contracts.isEmpty() && current.certificates.isEmpty()) item {
                    Text(hiltechText("لا توجد عقود مُسلّمة أو مستخلصات معتمدة في هذه الصفحة.",
                        "There are no handed-over contracts or released certificates on this page."))
                }
                items(current.contracts,key={ "contract:${it.contractId}" }) { ContractBillingCard(it) }
                if (current.certificates.isNotEmpty()) item {
                    Text(hiltechText("المستخلصات المعتمدة","Released progress certificates"),style=MaterialTheme.typography.titleMedium)
                    Text(hiltechText("شروط المحتجزات تُثبت في سجل مستقل عن خصومات المستخلص.",
                        "Retention terms require a separate record from certificate deductions."),style=MaterialTheme.typography.bodySmall)
                }
                items(current.certificates,key={ "certificate:${it.id}" }) { CertificateBillingCard(it) }
                item {
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        if (offset>0) OutlinedButton(onClick={offset-=25}) { Text(hiltechText("السابق","Previous")) }
                        if (current.contractsHaveMore || current.certificatesHaveMore) OutlinedButton(onClick={offset+=25}) {
                            Text(hiltechText("التالي","Next"))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ContractBillingCard(row: FinanceProjectBillingContractDto) {
    HiltechPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement=Arrangement.spacedBy(9.dp)) {
            Text(row.contractCode,style=MaterialTheme.typography.titleMedium)
            val state = when(row.contractState) {
                "SIGNED" -> hiltechText("عقد موقّع","Signed contract")
                "TERMINATED" -> hiltechText("عقد منتهٍ بالتصفية التعاقدية","Terminated contract")
                else -> hiltechText("مسودة عقد","Draft contract")
            }
            HiltechStateTag(state, if (row.contractState=="SIGNED") HiltechStateTone.CURRENT else HiltechStateTone.NEUTRAL)
            BillingFacts(listOf(
                hiltechText("بداية المدة","Effective date") to row.effectiveDate?.let { hiltechDateText(it) },
                hiltechText("نهاية المدة","End date") to row.endDate?.let { hiltechDateText(it) },
                hiltechText("العقد السابق للتجديد","Prior contract") to row.priorContractCode,
                hiltechText("نهاية العقد السابق","Prior contract end") to row.priorEndDate?.let { hiltechDateText(it) },
            ))
            val renewalWarning = when (row.renewalDates) {
                "OVERLAP" -> hiltechText("مدد العقود متداخلة","Contract dates overlap")
                "GAP" -> hiltechText("فجوة بين مدتي العقدين","Gap between contract terms")
                "DATES_MISSING" -> hiltechText("مدة التجديد تحتاج تأكيد","Renewal dates require confirmation")
                else -> null
            }
            renewalWarning?.let { HiltechStateTag(it,HiltechStateTone.ATTENTION) }
            HorizontalDivider()
            BillingFacts(listOf(
                hiltechText("قيمة الإسناد","Awarded value") to row.awardedAmount,
                hiltechText("قيمة التغييرات الموقّعة","Signed changes") to row.signedVariations,
                hiltechText("قيمة المستخلصات المعتمدة","Certified amount") to row.certifiedAmount,
                hiltechText("الفواتير الصادرة","Issued invoices") to row.issuedAmount,
                hiltechText("الذمم المرحّلة","Posted receivables") to row.postedAmount,
                hiltechText("التحصيل الموزّع","Allocated receipts") to row.allocatedAmount,
                hiltechText("المستحق من القيود السليمة","Outstanding on valid entries") to row.outstandingAmount,
            ),row.currency)
            if(row.invoiceExceptions>0) HiltechStateTag(
                hiltechText("فواتير تحتاج مطابقة: ${row.invoiceExceptions}","Invoices requiring reconciliation: ${row.invoiceExceptions}"),
                HiltechStateTone.ATTENTION,
            )
        }
    }
}

@Composable
private fun CertificateBillingCard(row: FinanceProjectBillingCertificateDto) {
    HiltechPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement=Arrangement.spacedBy(9.dp)) {
            Text(row.reference,style=MaterialTheme.typography.titleMedium)
            Text(hiltechDateText(row.publishedOn),style=MaterialTheme.typography.bodySmall)
            val status = when(row.billingState) {
                "RECEIVABLE_POSTED" -> hiltechText("ذمة مرحّلة","Receivable posted")
                "INVOICE_ISSUED" -> hiltechText("فاتورة صادرة","Invoice issued")
                "CANDIDATE_DRAFT" -> hiltechText("مسودة فوترة","Billing draft")
                "REVIEW_REQUIRED" -> hiltechText("المطابقة تحتاج مراجعة","Reconciliation required")
                else -> hiltechText("مستخلص معتمد","Certificate released")
            }
            HiltechStateTag(status,if(row.billingState=="REVIEW_REQUIRED") HiltechStateTone.ATTENTION else HiltechStateTone.CURRENT)
            row.invoiceNumber?.let { HiltechKeyValue(hiltechText("رقم الفاتورة","Invoice number"),it) }
            BillingFacts(listOf(
                hiltechText("إجمالي الأعمال","Gross work value") to row.grossValue,
                hiltechText("الخصومات المعتمدة","Approved deductions") to row.deduction,
                hiltechText("الضريبة في المستخلص","Certified tax") to row.tax,
                hiltechText("قيمة المستخلص للفوترة","Certified billable amount") to row.billableAmount,
                hiltechText("قيمة الفاتورة الصادرة","Issued amount") to row.issuedAmount,
                hiltechText("التحصيل الموزّع","Allocated receipts") to row.allocatedAmount,
                hiltechText("المستحق","Outstanding") to row.outstandingAmount,
            ),row.currency)
        }
    }
}

@Composable
private fun BillingFacts(facts: List<Pair<String,String?>>, currency: String? = null) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if(maxWidth>=560.dp) 3 else 2
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            facts.filter { it.second!=null }.chunked(columns).forEach { group ->
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    group.forEach { (name,value) ->
                        val formatted = if (currency==null) value.orEmpty() else "$value $currency"
                        HiltechKeyValue(name,formatted,Modifier.weight(1f))
                    }
                }
            }
        }
    }
}
