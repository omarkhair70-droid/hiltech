package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.evidence.EvidenceApiClient
import com.hiltech.shared.core.design.HiltechDateField
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.network.HiltechApiException
import com.hiltech.shared.core.procurement.ServiceSelectedFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

data class FinanceInvoiceCandidateDraft(
    val opportunityId:String="",val evidenceId:String="",val amount:String="",
    val legalReference:String="",val contractReference:String="",val issueDate:String="",val dueDate:String="",
    val progressCertificateId:String?=null,
    val retentionReleaseId:String?=null,
    val variationId:String?=null,
)

fun financeValidCalendarDate(value:String):Boolean {
    if(!value.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")))return false
    val year=value.substring(0,4).toInt()
    val month=value.substring(5,7).toInt()
    val day=value.substring(8,10).toInt()
    if(year==0 || month !in 1..12)return false
    val leap=year%4==0 && (year%100!=0 || year%400==0)
    val days=when(month){2->if(leap)29 else 28;4,6,9,11->30;else->31}
    return day in 1..days
}


/**
 * A commercial award is NOT itself permission to issue an invoice.
 * Keep server ownership and source scope, never fabricate finance totals.
 */
suspend fun financeReadClientAwardChoices(apis:FinanceEvidenceReadApis,org:String,install:String):
    FinanceClientAwardSourcePageDto {
    val page=apis.clientAwards.list(org,install)
    check(page.organizationId.equals(org,true) &&
        page.reportedCompanyReceivableTotal==null &&
        page.reportedCompanyRevenueTotal==null &&
        page.reportedCustomerCollectionsTotal==null &&
        page.rows.all { it.organizationId.equals(org,true) &&
            financeLookupIdIsUuid(it.opportunityId) &&
            financeLookupIdIsUuid(it.projectId) &&
            financeLookupIdIsUuid(it.clientOrganizationId) }) {
        "FINANCE_AWARD_SOURCE_SCOPE_MISMATCH"
    }
    return page
}

fun financeInvoiceCandidateValid(d:FinanceInvoiceCandidateDraft):Boolean =
    financeLookupIdIsUuid(d.opportunityId) && financeLookupIdIsUuid(d.evidenceId) &&
    financeReviewIsAmount(d.amount,false) &&
    d.legalReference.isNotBlank() && d.contractReference.isNotBlank() &&
    financeValidCalendarDate(d.issueDate) && financeValidCalendarDate(d.dueDate) && d.dueDate>=d.issueDate

/** Exact decimal comparison, independent of platform floating point. */
private fun invoiceDecimalKey(value:String):String {
    val whole=value.substringBefore('.').trimStart('0').ifBlank {"0"}
    val fraction=value.substringAfter('.',"").trimEnd('0')
    return if(fraction.isEmpty())whole else "$whole.$fraction"
}

suspend fun financeCreateInvoiceCandidate(apis:FinanceEvidenceReadApis,org:String,install:String,
    d:FinanceInvoiceCandidateDraft,operation:String):FinanceArInvoiceCandidateReceiptDto {
    require(financeInvoiceCandidateValid(d) && financeLookupIdIsUuid(operation))
    val r=apis.arCandidate.create(org,d.opportunityId,operation,d.evidenceId,d.amount,
        d.legalReference.trim(),d.contractReference.trim(),d.issueDate,d.dueDate,install,d.progressCertificateId,d.retentionReleaseId,d.variationId)
    check(r.organizationId.equals(org,true) && r.opportunityId.equals(d.opportunityId,true) &&
        financeLookupIdIsUuid(r.candidateId) && financeLookupIdIsUuid(r.customerOrganizationId) &&
        r.state=="DRAFT_UNISSUED" && financeReviewIsAmount(r.requestedAmount,false) &&
        r.progressCertificateId==d.progressCertificateId && r.retentionReleaseId==d.retentionReleaseId && r.variationId==d.variationId &&
        invoiceDecimalKey(r.requestedAmount)==invoiceDecimalKey(d.amount) &&
        !r.invoiceIssued && !r.receivablePosted && !r.cashCollected && !r.bankReconciled) {
        "FINANCE_INVOICE_CANDIDATE_SOURCE_MISMATCH"
    }
    return r
}

@Composable
fun FinanceInvoiceCandidateSection(identityId:String,org:String,install:String,apis:FinanceEvidenceReadApis,
    newOperationId:()->String, evidenceApi: EvidenceApiClient? = null,
    pickDocument: (suspend () -> ServiceSelectedFile?)? = null, onUseCandidate:(String)->Unit) {
    key(identityId,org,install) {
        val scope=rememberCoroutineScope()
        var expanded by remember {mutableStateOf(false)}
        var draft by remember {mutableStateOf(FinanceInvoiceCandidateDraft())}
        var operation by remember {mutableStateOf<String?>(null)}
        var result by remember {mutableStateOf<FinanceArInvoiceCandidateReceiptDto?>(null)}
        var error by remember {mutableStateOf<String?>(null)}
        var busy by remember {mutableStateOf(false)}
        var awardsLoading by remember {mutableStateOf(false)}
        var awards by remember {mutableStateOf<FinanceClientAwardSourcePageDto?>(null)}
        var manualAwardEntry by remember {mutableStateOf(false)}
        var awardSearch by remember {mutableStateOf("")}
        var awardsError by remember {mutableStateOf<String?>(null)}
        var selectedAward by remember {mutableStateOf<FinanceClientAwardSourceRowDto?>(null)}
        var evidencePreview by remember {mutableStateOf<FinanceBillingEvidencePreview?>(null)}
        var evidenceLoading by remember {mutableStateOf(false)}
        var evidenceError by remember {mutableStateOf<String?>(null)}
        var certificates by remember {mutableStateOf<List<FinanceProgressCertificateDto>?>(null)}
        var variations by remember(draft.opportunityId) { mutableStateOf<List<FinanceBillableVariationDto>?>(null) }
        var variationsLoading by remember(draft.opportunityId) { mutableStateOf(false) }
        var certificateLoading by remember {mutableStateOf(false)}
        var renewal by remember(draft.opportunityId) { mutableStateOf<RenewalBillingPageDto?>(null) }
        var renewalWriteLocked by remember(draft.opportunityId) { mutableStateOf(false) }
        var terminationWriteLocked by remember(draft.opportunityId) { mutableStateOf(false) }
        var retentionWriteLocked by remember(draft.opportunityId) { mutableStateOf(false) }
        val contractLoadFailure=hiltechText("تعذر تحميل العقود لهذا الدور.","Could not load contracts for this role.")
        val evidenceLoadFailure=hiltechText("تعذر التحقق من جاهزية مستند الفوترة.","Could not verify the billing evidence.")
        val draftRejected=hiltechText("لم يقبل المصدر المسودة. راجع الاستحقاق والمستند والصلاحية.",
            "The draft was rejected. Review billing eligibility, evidence and access.")
        val draftUnknown=hiltechText("لم يتأكد الحفظ. أعد نفس العملية قبل تعديل المسودة.",
            "The save outcome is unknown. Retry this operation before editing the draft.")
        val certificateError=hiltechText("تعذّر تحميل المستخلصات المعتمدة.", "Could not load certified claims.")
        fun change(next:FinanceInvoiceCandidateDraft) {
            if(next.opportunityId!=draft.opportunityId) {
                selectedAward=null
                certificates=null
            }
            if(next.opportunityId!=draft.opportunityId || next.evidenceId!=draft.evidenceId) {
                evidencePreview=null;evidenceError=null
            }
            draft=if(next.opportunityId==draft.opportunityId) next else FinanceInvoiceCandidateDraft(opportunityId=next.opportunityId)
            operation=null;error=null;result=null
        }
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled=!busy && operation==null && !renewalWriteLocked && !terminationWriteLocked && !retentionWriteLocked,onClick={expanded=!expanded}) {
                Text(if(expanded) hiltechText("إخفاء مسودة الفاتورة","Hide invoice draft") else hiltechText("إنشاء مسودة فاتورة من عقد العميل","Draft an invoice from a customer contract"))
            }
            if(!expanded)return@Column
            Text(hiltechText("مسودة الفاتورة","Invoice draft"),style=MaterialTheme.typography.titleMedium)
            Text(hiltechText("اختر العقد ومستند الاستحقاق.","Choose the contract and billing evidence."))
            val editable=!busy && !awardsLoading && result==null && operation==null && !renewalWriteLocked && !terminationWriteLocked && !retentionWriteLocked
            Text(hiltechText("العقد المعتمد","Approved contract"),style=MaterialTheme.typography.titleSmall)
            OutlinedButton(enabled=!busy && !awardsLoading,onClick={
                awardsLoading=true;awardsError=null;awards=null
                scope.launch {
                    try {awards=financeReadClientAwardChoices(apis,org,install)}
                    catch(cancelled:CancellationException){throw cancelled}
                    catch(_:Exception){awardsError=contractLoadFailure}
                    finally{awardsLoading=false}
                }
            }) {Text(if(awardsLoading) hiltechText("جارٍ تحميل العقود…","Loading contracts…") else hiltechText("عرض العقود المتاحة","Show available contracts"))}
            awardsError?.let {Text(it,color=MaterialTheme.colorScheme.error)}
            awards?.let {page ->
                if(!page.sourceAvailable) {
                    Text(hiltechText("مصدر العقود غير متاح.","The contract source is unavailable."))
                } else {
                    if(page.hasMoreSources) Text(hiltechText("القائمة جزئية. يمكن إدخال معرّف عقد معروف.","The list is partial. Enter a known contract reference if needed."))
                    OutlinedTextField(value=awardSearch,onValueChange={awardSearch=it},
                        label={Text(hiltechText("بحث بالعقد أو المشروع أو العميل","Search contract, project or customer"))},enabled=editable,
                        modifier=Modifier.fillMaxWidth())
                    val matching=page.rows.filter {
                        awardSearch.isBlank() ||
                            it.projectId.contains(awardSearch.trim(),true) ||
                            it.opportunityId.contains(awardSearch.trim(),true) ||
                            it.clientOrganizationId.contains(awardSearch.trim(),true) ||
                            listOfNotNull(it.contractCode,it.projectCode,it.projectName,it.customerName)
                                .any {name->name.contains(awardSearch.trim(),true)}
                    }
                    if(matching.isEmpty())Text(hiltechText("لا توجد نتائج مطابقة في هذه الصفحة.","No matches on this page."))
                    matching.take(8).forEach {award ->
                        Card(modifier=Modifier.fillMaxWidth()) {
                            Column(verticalArrangement=Arrangement.spacedBy(6.dp),
                                modifier=Modifier.padding(12.dp).fillMaxWidth()) {
                                Text(award.contractCode ?: award.projectCode ?: award.projectId.take(8),
                                    style=MaterialTheme.typography.titleSmall)
                                award.projectName?.let {Text(it)}
                                Text(award.customerName ?: hiltechText("مرجع العميل","Customer reference")+" "+award.clientOrganizationId.take(8))
                                Text(hiltechText("قيمة التعاقد","Contract value")+" · "+award.sellAmount+" "+award.currency)
                                OutlinedButton(enabled=editable && draft.opportunityId!=award.opportunityId,
                                    onClick={
                                        change(draft.copy(opportunityId=award.opportunityId))
                                        selectedAward=award
                                        manualAwardEntry=false
                                    }) {Text(hiltechText("اختيار العقد","Select contract"))}
                            }
                        }
                    }
                    if(matching.size>8)Text(hiltechText("ضيّق البحث لعرض العقود الأخرى.","Narrow the search to find more contracts."))
                }
            }
            selectedAward?.let {award ->
                Text(hiltechText("العقد المختار","Selected contract")+" · "+
                    (award.contractCode ?: award.projectCode ?: award.projectId.take(8))+" · "+award.sellAmount+" "+award.currency)
            }
            TextButton(onClick={manualAwardEntry=!manualAwardEntry},enabled=editable) {
                Text(if(manualAwardEntry) hiltechText("إخفاء المرجع اليدوي","Hide manual reference")
                    else hiltechText("إدخال مرجع معروف","Enter a known reference"))
            }
            if(manualAwardEntry) {
                Text(hiltechText("معرّف الفرصة التجارية المعتمدة","Approved opportunity reference"),style=MaterialTheme.typography.labelLarge)
                OutlinedTextField(value=draft.opportunityId,onValueChange={change(draft.copy(opportunityId=it.trim().take(36)))},
                    singleLine=true,enabled=editable,modifier=Modifier.fillMaxWidth())
            }
            Text(hiltechText("مستند الاستحقاق وقيمة الفاتورة","Billing evidence and invoice value"),style=MaterialTheme.typography.titleSmall)
            ContractTerminationPanel(apis.contractTermination,org,draft.opportunityId,install,evidenceApi,pickDocument,newOperationId,
                locked=busy || operation!=null || result!=null || renewalWriteLocked || retentionWriteLocked,
                onRecorded={renewal=RenewalBillingPageDto(org,draft.opportunityId,"TERMINATED",false,emptyList())},
                onWriteLocked={terminationWriteLocked=it})
            ProjectRetentionPanel(apis.projectRetention,org,draft.opportunityId,install,evidenceApi,pickDocument,newOperationId,
                locked=busy || operation!=null || result!=null || renewalWriteLocked || terminationWriteLocked,
                onUseRelease={ row -> change(draft.copy(retentionReleaseId=row.id,progressCertificateId=null,variationId=null,amount=row.amount,
                    contractReference=row.reference,evidenceId=row.evidenceId,issueDate="",dueDate="")) },
                onWriteLocked={retentionWriteLocked=it})
            if(draft.retentionReleaseId!=null) OutlinedButton(enabled=editable,onClick={
                change(draft.copy(retentionReleaseId=null,amount="",contractReference="",evidenceId=""))
            }) {Text(hiltechText("إلغاء اختيار إفراج المحتجز","Clear selected retention release"))}
            val billingSource = draft.opportunityId
            FinanceArPdfUpload(evidenceApi, pickDocument, FinanceArPdfTarget.FINANCE_CLIENT_BILLING_MILESTONE,
                billingSource, install, editable && !evidenceLoading && draft.retentionReleaseId==null, newOperationId) { readyId ->
                if (draft.opportunityId == billingSource && !busy && result == null) {
                    change(draft.copy(evidenceId = readyId))
                }
            }
            Text(hiltechText("معرّف مستند استحقاق الفوترة","Billing evidence reference"),style=MaterialTheme.typography.labelLarge)
            OutlinedTextField(value=draft.evidenceId,onValueChange={change(draft.copy(evidenceId=it.trim().take(36)))},
                enabled=editable && draft.retentionReleaseId==null,singleLine=true,modifier=Modifier.fillMaxWidth())
            OutlinedButton(enabled=editable && !evidenceLoading &&
                financeLookupIdIsUuid(draft.opportunityId) &&
                financeLookupIdIsUuid(draft.evidenceId),onClick={
                    val frozen=draft
                    evidenceLoading=true;evidenceError=null;evidencePreview=null
                    scope.launch {
                        try {
                            evidencePreview=financeBillingEvidencePreview(
                                apis,frozen.opportunityId,frozen.evidenceId,install)
                        } catch(cancelled:CancellationException){throw cancelled}
                        catch(_:Exception) {
                            evidenceError=evidenceLoadFailure
                        } finally {evidenceLoading=false}
                    }
                }) {Text(if(evidenceLoading) hiltechText("جارٍ فحص المستند…","Checking document…") else hiltechText("فحص المستند من المصدر","Verify billing evidence"))}
            evidenceError?.let {Text(it,color=MaterialTheme.colorScheme.error)}
            evidencePreview?.let {preview ->
                Text(hiltechText("مستند جاهز","Document ready")+" · "+preview.contentType+" · "+preview.sizeBytes+" "+hiltechText("بايت","bytes"),
                    style=MaterialTheme.typography.bodySmall)
            }
            OutlinedButton(enabled=editable && !certificateLoading && financeLookupIdIsUuid(draft.opportunityId),onClick={
                val opportunity=draft.opportunityId
                certificateLoading=true
                scope.launch {
                    try {
                        val rows=apis.arCandidate.certificates(org,opportunity,install)
                        if(draft.opportunityId==opportunity) certificates=rows
                    } catch(cancelled:CancellationException){throw cancelled}
                    catch(_:Exception){if(draft.opportunityId==opportunity) error=certificateError}
                    finally {certificateLoading=false}
                }
            }) {Text(hiltechText("عرض المستخلصات المعتمدة", "Show certified claims"))}
            certificates?.takeIf { it.isEmpty() }?.let {Text(hiltechText("لا توجد مستخلصات متاحة للفوترة.", "No certified claims available for billing."))}
            certificates.orEmpty().forEach { row ->
                OutlinedButton(enabled=editable && draft.progressCertificateId!=row.id,onClick={
                    change(draft.copy(progressCertificateId=row.id,retentionReleaseId=null,variationId=null,amount=row.amount,contractReference=row.reference,
                        evidenceId=if(draft.retentionReleaseId==null && draft.variationId==null)draft.evidenceId else ""))
                }) {Text("${row.reference} · ${row.amount} ${row.currency}")}
            }
            if(draft.progressCertificateId!=null) OutlinedButton(enabled=editable,onClick={
                change(draft.copy(progressCertificateId=null,amount="",contractReference=""))
            }) {Text(hiltechText("إلغاء اختيار المستخلص", "Clear selected certificate"))}
            OutlinedButton(enabled=editable && !variationsLoading && financeLookupIdIsUuid(draft.opportunityId),onClick={
                val opportunity=draft.opportunityId
                variationsLoading=true
                scope.launch {
                    try {
                        val rows=apis.arCandidate.variations(org,opportunity,install)
                        if(draft.opportunityId==opportunity) variations=rows
                    } catch(e:CancellationException) {throw e}
                    catch(_:Exception) { if(draft.opportunityId==opportunity) error=contractLoadFailure }
                    finally { variationsLoading=false }
                }
            }) { Text(hiltechText("عرض التغييرات الموقعة القابلة للفوترة","Show billable signed variations")) }
            variations?.takeIf {it.isEmpty()}?.let { Text(hiltechText("لا توجد تغييرات موقعة قابلة للفوترة.","No billable signed variations.")) }
            variations.orEmpty().forEach { row ->
                OutlinedButton(enabled=editable && draft.variationId!=row.id,onClick={
                    change(draft.copy(variationId=row.id,progressCertificateId=null,retentionReleaseId=null,
                        amount=row.availableAmount,contractReference=row.reference,evidenceId=""))
                }) { Text("${row.reference} · ${row.availableAmount} ${row.currency}") }
            }
            if(draft.variationId!=null) OutlinedButton(enabled=editable,onClick={
                change(draft.copy(variationId=null,amount="",contractReference="",evidenceId=""))
            }) { Text(hiltechText("إلغاء اختيار التغيير","Clear selected variation")) }
            RenewalBillingPanel(apis.renewalBilling,org,install,draft,busy || operation!=null || result!=null || terminationWriteLocked || retentionWriteLocked,newOperationId,
                onPage={ if(renewal?.state!="TERMINATED") renewal=it },onWriteLocked={ renewalWriteLocked=it })
            OutlinedTextField(value=draft.amount,onValueChange={change(draft.copy(amount=it.trim()))},
                label={Text(hiltechText("قيمة الفاتورة","Invoice amount"))},enabled=editable && draft.progressCertificateId==null && draft.retentionReleaseId==null,modifier=Modifier.fillMaxWidth())
            OutlinedTextField(value=draft.legalReference,onValueChange={change(draft.copy(legalReference=it))},
                label={Text(hiltechText("مرجع المراجعة القانونية والضريبية","Legal and tax review reference"))},enabled=editable,modifier=Modifier.fillMaxWidth())
            OutlinedTextField(value=draft.contractReference,onValueChange={change(draft.copy(contractReference=it))},
                label={Text(hiltechText("مرجع الاستحقاق التعاقدي","Contractual billing reference"))},
                enabled=editable && draft.progressCertificateId==null && draft.retentionReleaseId==null && draft.variationId==null,modifier=Modifier.fillMaxWidth())
            HiltechDateField(hiltechText("تاريخ الإصدار","Invoice issue date"),draft.issueDate,
                {change(draft.copy(issueDate=it))},optional=false,enabled=editable)
            HiltechDateField(hiltechText("تاريخ الاستحقاق","Due date"),draft.dueDate,
                {change(draft.copy(dueDate=it))},optional=false,enabled=editable)
            if (draft.dueDate.isNotBlank() && draft.dueDate<draft.issueDate) Text(
                hiltechText("تاريخ الاستحقاق لا يمكن أن يسبق الإصدار.","The due date cannot precede the issue date."),
                color=MaterialTheme.colorScheme.error)
            val canRetry = operation!=null && !busy && result==null
            OutlinedButton(enabled=canRetry || (editable && renewal?.permits(draft)==true && financeInvoiceCandidateValid(draft)),onClick={
                val op=operation?:newOperationId().also {operation=it}
                val frozen=draft
                busy=true;error=null
                scope.launch {
                    try {
                        result=financeCreateInvoiceCandidate(apis,org,install,frozen,op)
                        operation=null
                    } catch(cancelled:CancellationException){throw cancelled}
                    catch(failure:HiltechApiException) {
                        val rejected=failure.httpStatus in setOf(400,403,404,409,422)
                        if(rejected) operation=null
                        error=if(rejected) draftRejected else draftUnknown
                    } catch(_:Exception){error=draftUnknown}
                    finally {busy=false}
                }
            }) {Text(when {
                busy -> hiltechText("جارٍ إنشاء المسودة…","Saving draft…")
                canRetry -> hiltechText("إعادة نفس المسودة","Retry this draft")
                else -> hiltechText("حفظ المسودة","Save draft")
            })}
            error?.let {Text(it,color=MaterialTheme.colorScheme.error)}
            result?.let {receipt->
                Text(hiltechText("مسودة محفوظة","Draft saved")+" · "+receipt.requestedAmount+" "+receipt.currency,style=MaterialTheme.typography.titleSmall)
                Text(hiltechText("مرجع المسودة","Draft reference")+" · "+receipt.candidateId)
                OutlinedButton(onClick={onUseCandidate(receipt.candidateId);expanded=false}) {Text(hiltechText("متابعة تجهيز إصدار الفاتورة","Prepare invoice issuance"))}
                OutlinedButton(onClick={change(FinanceInvoiceCandidateDraft())}) {Text(hiltechText("مسودة جديدة","New draft"))}
            }
        }
    }
}
