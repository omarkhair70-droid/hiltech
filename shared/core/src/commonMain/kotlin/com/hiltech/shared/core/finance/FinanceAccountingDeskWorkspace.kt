package com.hiltech.shared.core.finance

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.NativeOperationalWorkspace
import com.hiltech.shared.core.design.*
import com.hiltech.shared.core.network.HiltechApiException
import kotlinx.coroutines.CancellationException

private suspend fun <T> deskAvailable(read:suspend ()->T):T? =
    try { read() } catch (cancelled:CancellationException) { throw cancelled }
    catch (failure:HiltechApiException) {
        if (failure.httpStatus in setOf(401,403,404)) null else throw failure
    }

fun financeAccountingDeskWorkspace(client:FinanceAccountingDeskApiClient,identityId:String,
    organizationId:String,installationId:String,ledgerEnabled:Boolean,stockFlowOperator:Boolean=false,
    newOperationId:(()->String)?=null,onReauthenticate:()->Unit={},
    valuationEvidence:com.hiltech.shared.core.evidence.EvidenceApiClient?=null,
    pickValuationDocument:(suspend()->com.hiltech.shared.core.procurement.ServiceSelectedFile?)?=null,
    supplierClaims:FinancePaymentPreflightApiClient?=null):NativeOperationalWorkspace =
    NativeOperationalWorkspace(id="finance-accounting-desk",label="الحسابات والدفتر",
        canReadSource={
            deskAvailable { client.exposure(organizationId,"AP",0,installationId) }!=null
        },
        content={ _ -> key(client,identityId,organizationId,installationId,ledgerEnabled) {
            FinanceAccountingDesk(client,organizationId,installationId,ledgerEnabled,stockFlowOperator,newOperationId,onReauthenticate,valuationEvidence,pickValuationDocument,supplierClaims)
        }})

private val supplierClaimDeskKinds = setOf(
    "SUPPLIER_CLAIM_RECOGNITION","SUPPLIER_COMMERCIAL_REFUND","SUPPLIER_CLAIM_WRITE_OFF","SUPPLIER_COMMERCIAL_REFUND_VOID",
    "SUPPLIER_DISPATCH_LOSS","SUPPLIER_DISPATCH_LOSS_REVERSAL",
)

@Composable
private fun SupplierClaimJournalSource(
    api: FinancePaymentPreflightApiClient, org: String, device: String, proposal: String, journal: String,
) {
    var open by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var source by remember { mutableStateOf<SupplierClaimRowDto?>(null) }
    var unavailable by remember { mutableStateOf(false) }
    LaunchedEffect(open,revision,proposal) {
        if (!open) return@LaunchedEffect
        source=null
        unavailable=false
        try {
            source=api.postedSupplierClaim(org,proposal,device).also { check(it.journalId==journal) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            unavailable=true
        }
    }
    OutlinedButton(onClick={open=!open}) {
        Text(if(open) hiltechText("إخفاء سجل المطالبة","Hide supplier claim") else hiltechText("فتح سجل المطالبة","Open supplier claim"))
    }
    if (open) {
        source?.let { ClaimTerms(it) }
        if (unavailable) {
            Text(hiltechText("سجل المطالبة غير متاح لهذا الحساب حالياً.","Supplier claim source is currently unavailable."),
                color=MaterialTheme.colorScheme.error)
            TextButton(onClick={revision++}) { Text(hiltechText("إعادة المحاولة","Retry")) }
        } else if (source==null) {
            Text(hiltechText("جارٍ تحميل المطالبة…","Loading supplier claim…"))
        }
    }
}

@Composable
private fun deskKind(kind:String):String=when(kind) {
    "FIXED_ASSETS" -> hiltechText("الأصول الثابتة","Fixed assets")
    "FIXED_ASSET_DEPRECIATION" -> hiltechText("إهلاك أصل ثابت","Fixed asset depreciation")
    "FIXED_ASSET_DEPRECIATION_REVERSAL" -> hiltechText("عكس إهلاك أصل ثابت","Fixed asset depreciation reversal")
    "FIXED_ASSET_DERECOGNITION" -> hiltechText("استبعاد أصل ثابت","Fixed asset derecognition")
    "AP" -> hiltechText("الموردون","Suppliers")
    "AR" -> hiltechText("العملاء","Customers")
    "SUPPLIER_PAYMENT_RETURN" -> hiltechText("رد البنك لدفعة مورد","Returned supplier bank payment")
    "SUPPLIER_CLAIM_RECOGNITION" -> hiltechText("إثبات مستحق من مورد", "Supplier receivable recognition")
    "SUPPLIER_COMMERCIAL_REFUND_VOID" -> hiltechText("تصحيح مطابقة رد المورد", "Supplier refund match correction")
    "SUPPLIER_COMMERCIAL_REFUND" -> hiltechText("رد مبلغ من مورد", "Commercial supplier refund")
    "SERVICE_AP" -> hiltechText("إثبات فاتورة خدمة مشتراة", "Purchased service payable")
    "SERVICE_AP_REVERSAL" -> hiltechText("عكس قيد خدمة مشتراة", "Purchased service payable reversal")
    "SUPPLIER_DISPATCH_LOSS" -> hiltechText("خسارة مرتجع مورد", "Supplier dispatch loss")
    "SUPPLIER_DISPATCH_LOSS_REVERSAL" -> hiltechText("عكس خسارة مرتجع مورد", "Supplier dispatch loss reversal")
    "SUPPLIER_CLAIM_WRITE_OFF" -> hiltechText("شطب مبلغ مستحق من مورد", "Supplier receivable write-off")
    "SUPPLIER_CREDIT_REVERSAL" -> hiltechText("عكس إشعار دائن لمورد", "Supplier credit reversal")
    "SUPPLIER_DISPATCH_CLEAR_EXPENSE" -> hiltechText("تسوية تكلفة المرتجع إلى المصروف", "Clear supplier dispatch to expense")
    "SUPPLIER_PAYMENT_RETURN_CORRECTION" -> hiltechText("تصحيح مطابقة دفعة مورد مرتدة","Supplier bank return match correction")
    "SUPPLIER_CREDIT" -> hiltechText("ترحيل إشعار دائن للمورد","Posted supplier credit")
    "AP_REVERSAL" -> hiltechText("عكس قيد مورد","Supplier reversal")
    "BALANCES" -> hiltechText("أرصدة الحسابات","Account balances")
    "PERIOD_READINESS" -> hiltechText("فحوصات إقفال الفترة","Period close checks")
    "STOCK_COST" -> hiltechText("تكلفة المخزون","Stock cost")
    "STOCK_VALUATION" -> hiltechText("تقييم ومطابقة المخزون","Inventory valuation")
    "OPENING_BALANCE" -> hiltechText("قيد افتتاح","Opening journal")
    "BANK_ALLOCATION","CASH_VOUCHER","BANK_VOID","FINANCING_RECEIPT","FINANCING_REPAYMENT","STOCK_CONSUMPTION","STOCKTAKE_ADJUSTMENT","EMPLOYEE_FUNDING","EMPLOYEE_RETURN","IMPREST_EXPENSE","EXPENSE_REIMBURSEMENT","PAYROLL_RECOVERY","PAYROLL_OPENING_PAYMENT" -> settlementLedgerTitle(kind)
    in payrollDeskSources -> payrollGlTitle(kind)
    else -> hiltechText("القيود","Journal entries")
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun FinanceAccountingDesk(client:FinanceAccountingDeskApiClient,org:String,installation:String,ledgerEnabled:Boolean,
    stockFlowOperator:Boolean,newOperationId:(()->String)?,onReauthenticate:()->Unit,
    valuationEvidence:com.hiltech.shared.core.evidence.EvidenceApiClient?,
    pickValuationDocument:(suspend()->com.hiltech.shared.core.procurement.ServiceSelectedFile?)?,
    supplierClaims:FinancePaymentPreflightApiClient?) {
    var tab by remember { mutableStateOf("AP") }
    var periods by remember { mutableStateOf<FinanceDeskPeriodsDto?>(null) }
    var periodId by remember { mutableStateOf("") }
    var exposure by remember { mutableStateOf<FinanceDeskExposureDto?>(null) }
    var ledger by remember { mutableStateOf<FinanceDeskLedgerDto?>(null) }
    var balances by remember { mutableStateOf<FinanceDeskBalancesDto?>(null) }
    var readiness by remember { mutableStateOf<FinancePeriodReadinessDto?>(null) }
    var stockCost by remember { mutableStateOf<FinanceStockCostCoveragePageDto?>(null) }
    var stockValuation by remember { mutableStateOf<FinanceStockCurrentValuationDto?>(null) }
    var offset by remember { mutableIntStateOf(0) }
    var revision by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf(false) }
    var selectedJournal by remember { mutableStateOf<Pair<String,String>?>(null) }
    var companyCertificationWriteLocked by remember { mutableStateOf(false) }
    var assetCertificationOpen by remember { mutableStateOf(false) }
    val selectedPeriod = periods?.records?.singleOrNull { it.id == periodId }

    LaunchedEffect(client,org,installation,ledgerEnabled,revision) {
        periods=null
        if (ledgerEnabled) {
            try {
                val source=deskAvailable { client.periods(org,installation) }
                periods=source
                if (source!=null && source.records.none { it.id==periodId }) {
                    periodId=source.records.firstOrNull()?.id.orEmpty()
                    offset=0
                }
            } catch (cancelled:CancellationException) { throw cancelled }
            catch (_:Exception) { periods=null }
        }
    }
    LaunchedEffect(client,org,installation,tab,periodId,offset,revision,periods?.records) {
        loading=true; error=false; exposure=null; ledger=null; balances=null; readiness=null; stockCost=null; stockValuation=null; selectedJournal=null
        try {
            if (tab=="LEDGER") {
                if (periods?.records?.any { it.id==periodId }==true)
                    ledger=client.ledger(org,periodId,offset,installation)
            } else if(tab=="BALANCES") {
                if(periods?.records?.any{it.id==periodId}==true) balances=client.balances(org,periodId,installation)
            } else if (tab == "PERIOD_READINESS") {
                selectedPeriod?.let { readiness = client.periodReadiness(org, it, installation) }
            } else if(tab=="STOCK_COST") {
                if(periods!=null)stockCost=client.stockCostCoverage(org,offset,installation)
            } else if(tab=="STOCK_VALUATION") {
                if(periods!=null)stockValuation=client.currentStockValuation(org,offset,installation)
            } else if(tab!="FIXED_ASSETS") exposure=client.exposure(org,tab,offset,installation)
        } catch (cancelled:CancellationException) { throw cancelled }
        catch (_:Exception) { error=true }
        finally { loading=false }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp)) {
        HiltechSectionHeading("FINANCE",hiltechText("الحسابات والدفتر","Accounts & ledger"),
            hiltechText("من القيود المسجلة إلى المستحقات الفعلية، دون خلط العملات أو افتراض حركة نقدية.",
                "From posted journals to recorded obligations, without mixing currencies or inferring cash movement."))
        FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            val tabs=listOf("AP","AR")+(if(periods!=null) listOf("BALANCES","LEDGER","PERIOD_READINESS","STOCK_COST","STOCK_VALUATION") else emptyList())+
                (if(periods!=null && supplierClaims!=null && newOperationId!=null) listOf("FIXED_ASSETS") else emptyList())
            tabs.forEach { item ->
                FilterChip(selected=tab==item,enabled=!companyCertificationWriteLocked,onClick={
                    if(tab!=item) { tab=item; offset=0; exposure=null; ledger=null; balances=null; stockCost=null; stockValuation=null; loading=true }
                },label={Text(deskKind(item))})
            }
        }
        if(tab!="FIXED_ASSETS") TextButton(onClick={offset=0;exposure=null;ledger=null;balances=null;stockCost=null;stockValuation=null;loading=true;revision++},enabled=!loading && !companyCertificationWriteLocked) {
            Text(hiltechText("تحديث من المصدر","Refresh from source"))
        }
        if(tab=="FIXED_ASSETS" && supplierClaims!=null && newOperationId!=null) {
            OutlinedButton(onClick={assetCertificationOpen=!assetCertificationOpen}) {
                Text(if(assetCertificationOpen) hiltechText("إخفاء مطابقة الأصول","Hide asset reconciliation")
                    else hiltechText("مطابقة الأصول مع الدفتر","Reconcile assets to ledger"))
            }
            if(assetCertificationOpen) AssetCertificationRegister(supplierClaims,org,installation,
                periods?.records.orEmpty(),newOperationId,onReauthenticate)
            FixedAssetAccountingSection(supplierClaims,org,installation,newOperationId,onReauthenticate)
        }
        if(tab=="LEDGER"||tab=="BALANCES"||tab=="PERIOD_READINESS") {
            periods?.let { list ->
                HiltechRecordPicker(hiltechText("الفترة المحاسبية","Accounting period"),periodId,
                    list.records.map { HiltechRecordChoice(it.id,financePeriodDateRange(it.dateStart,it.dateEnd),
                        if(it.state=="CLOSED") hiltechText("مقفلة","Closed") else hiltechText("مفتوحة","Open")) },
                    onChange={ if(periodId!=it || offset!=0) {periodId=it;offset=0;ledger=null;balances=null;loading=true} },
                    allowKnownReference=false,allowClear=false,enabled=!loading && !companyCertificationWriteLocked)
                if(list.hasMore) Text(hiltechText("تظهر أحدث 100 فترة فقط.","Showing the latest 100 periods only."))
            }
            if(periods==null) Text(hiltechText("لم يتأكد الوصول إلى الدفتر الحالي.","Current ledger access was not confirmed."))
            else if(periodId.isBlank()) Text(hiltechText("لا توجد فترة محاسبية مسجلة.","No recorded accounting period."))
            readiness?.takeIf {
                tab == "PERIOD_READINESS" && selectedPeriod != null && it.periodId.equals(selectedPeriod.id, true) && !loading
            }?.let { report ->
                if(report.fullPostedScope && newOperationId!=null) CompanyPeriodCertificationPanel(client,org,report.periodId,installation,
                    newOperationId,onReauthenticate) {companyCertificationWriteLocked=it}
                FinancePeriodReadinessPanel(report)
            }
            balances?.takeIf { tab == "BALANCES" && it.periodId == periodId && !loading }?.let { data ->
                DeskBalances(data)
                if (data.includedSources.containsAll(payrollDeskSources))
                    FinanceProjectExpenseCoveragePanel(client, org, periodId, installation)
            }
            ledger?.takeIf { tab=="LEDGER"&&it.periodId==periodId && it.offset==offset && !loading }?.let { data ->
                HiltechPanel(Modifier.fillMaxWidth()) {
                    Text(hiltechText("حركة الحسابات خلال الفترة","Account movements for the period"),style=MaterialTheme.typography.titleLarge)
                    Text(if("OPENING_BALANCE" in data.includedSources)
                        hiltechText("قيود المصادر المتاحة تشمل قيود الافتتاح المسجلة؛ لا تعني اكتمال أرصدة الدفاتر الفرعية أو الحركات غير المرحلة.","Available posted sources include recorded opening journals; unposted movements and complete subledger openings are not implied.")
                    else if(data.includedSources.containsAll(payrollDeskSources))
                        hiltechText("تشمل القيود المرحلة ضمن المصادر المتاحة، ومنها قيود الرواتب الموزعة. لا تشمل أرصدة الافتتاح أو الرواتب غير المرحلة أو حركات لم ترحل؛ ليست ميزان مراجعة شاملًا.",
                            "Includes posted journals from available sources, including allocated payroll. Excludes opening balances, unposted payroll, and unposted movements; not a complete trial balance.")
                    else if(data.includedSources.containsAll(financeEmployeeSettlementTypes))
                        hiltechText("تشمل القيود المرحلة للموردين والعملاء والسداد والتحصيل والسلف والعهد والمصروفات. لا تشمل أرصدة الافتتاح والرواتب والحركات غير المرحلة؛ ليست ميزان مراجعة شاملًا.",
                            "Includes posted AP/AR, settlement, custody and paid-cost journals. Excludes opening balances, payroll and unposted movements; not a complete trial balance.")
                    else if(data.includedSources.containsAll(financeSettlementTypes))
                        hiltechText("قيود الموردين والعملاء وعكس الموردين وقيود السداد والتحصيل المرحلة. لا يشمل أرصدة الافتتاح أو الرواتب والنقد غير المرحل؛ ليس ميزان مراجعة شاملًا.",
                            "Posted supplier/customer journals, supplier reversals and posted settlement journals. Excludes opening balances, payroll and unposted cash; not a complete trial balance.")
                    else hiltechText("قيود الموردين والعملاء وعكس الموردين فقط. لا يشمل أرصدة الافتتاح أو قيود الرواتب والنقد غير المرحلة؛ ليس ميزان مراجعة شاملًا.",
                        "Posted supplier/customer journals and supplier reversals only. Excludes opening balances and unposted payroll/cash entries; not a complete trial balance."),
                        style=MaterialTheme.typography.bodySmall)
                    data.movements.groupBy { it.currency }.forEach { (currency,rows) ->
                        Text(currency,style=MaterialTheme.typography.titleMedium)
                        data.currencyTotals.singleOrNull { it.currency==currency }?.let { total ->
                            HiltechKeyValue(hiltechText("إجمالي الحركة المدينة","Total debit movement"),total.debit+" "+currency)
                            HiltechKeyValue(hiltechText("إجمالي الحركة الدائنة","Total credit movement"),total.credit+" "+currency)
                            Text(if(total.balanced) hiltechText("الحركة المسجلة متوازنة","Posted movement balances")
                                else hiltechText("حركة غير متوازنة؛ يلزم فحص المصدر","Unbalanced movement; source review required"),
                                color=if(total.balanced) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                        }
                        HiltechRecordTable(listOf(HiltechTableColumn(hiltechText("الحساب","Account"),2f),
                            HiltechTableColumn(hiltechText("مدين","Debit"),numeric=true),
                            HiltechTableColumn(hiltechText("دائن","Credit"),numeric=true)),
                            rows.map { HiltechTableRecord(listOf(it.accountName+" · "+it.accountCode,it.debit,it.credit)) },"")
                    }
                    if(data.movements.isEmpty()) Text(hiltechText("لا توجد قيود من هذه المصادر في الفترة.","No journals from these sources in this period."))
                }
                Text(hiltechText("سجل القيود","Journal register"),style=MaterialTheme.typography.titleLarge)
                data.journals.forEach { journal ->
                    val id=journal.kind to journal.id
                    HiltechPanel(Modifier.fillMaxWidth()) {
                        Text(deskKind(journal.kind)+" · "+journal.currency,style=MaterialTheme.typography.titleMedium)
                        Text(journal.postedAt.replace('T',' '),style=MaterialTheme.typography.bodySmall)
                        TextButton(onClick={selectedJournal=if(selectedJournal==id)null else id}) {
                            Text(if(selectedJournal==id) hiltechText("إخفاء القيد","Hide journal") else hiltechText("عرض تفاصيل القيد","View journal"))
                        }
                        if(selectedJournal==id) {
                            journal.lines.forEach { line ->
                                HiltechKeyValue(line.accountName+" · "+line.accountCode,
                                    (if(line.side=="DEBIT") hiltechText("مدين: ","Debit: ") else hiltechText("دائن: ","Credit: "))+line.amount+" "+journal.currency)
                            }
                            HiltechKeyValue(hiltechText("رقم القيد", "Journal ID"), journal.id)
                            journal.sourceId?.let { HiltechKeyValue(hiltechText("مرجع سجل المصدر", "Source record ID"), it) }
                            journal.relatedAccountingRecordId?.let { HiltechKeyValue(hiltechText("معرّف السجل المحاسبي المرتبط", "Linked accounting record ID"), it) }
                            journal.approvalId?.let { HiltechKeyValue(hiltechText("مرجع الاعتماد", "Approval ID"), it) }
                            if (supplierClaims!=null && journal.sourceId!=null && journal.kind in supplierClaimDeskKinds) {
                                key(journal.id) { SupplierClaimJournalSource(supplierClaims,org,installation,journal.sourceId,journal.id) }
                            }
                            if (supplierClaims != null && journal.sourceId != null && journal.kind in setOf("SERVICE_AP", "SERVICE_AP_REVERSAL")) {
                                key(journal.id) {
                                    ServicePayableJournalSource(supplierClaims, org, installation, journal.id,
                                        journal.sourceId, reversal = journal.kind == "SERVICE_AP_REVERSAL")
                                }
                            }
                            if (supplierClaims!=null && journal.sourceId!=null &&
                                journal.kind in setOf("FIXED_ASSET_DEPRECIATION","FIXED_ASSET_DERECOGNITION","FIXED_ASSET_DEPRECIATION_REVERSAL")) {
                                key(journal.id) { FixedAssetJournalSource(supplierClaims,org,installation,journal.sourceId,journal.id) }
                            }
                        }
                    }
                }
                DeskPage(offset,data.hasMore){offset=it;ledger=null;loading=true}
            }
        } else if(tab=="STOCK_COST"){
            if(periods==null)Text(hiltechText("لم يتأكد الوصول إلى تقارير الدفتر.","Ledger reporting access could not be confirmed."))
            stockCost?.takeIf{it.offset==offset&&!loading}?.let{data->
                DeskStockCostCoverage(data,client,org,installation,if(stockFlowOperator)newOperationId else null,onReauthenticate,valuationEvidence,pickValuationDocument){stockCost=null;revision++}
                DeskPage(offset,data.hasMore){offset=it;stockCost=null;loading=true}
            }
        } else if(tab=="STOCK_VALUATION"){
            if(periods==null)Text(hiltechText("لم يتأكد الوصول إلى تقارير الدفتر.","Ledger reporting access could not be confirmed."))
            stockValuation?.takeIf{it.offset==offset&&!loading}?.let{data->
                DeskStockCurrentValuation(data)
                DeskPage(offset,data.hasMore){offset=it;stockValuation=null;loading=true}
            }
        } else exposure?.takeIf { it.kind==tab && it.offset==offset && !loading }?.let { data ->
            Text(hiltechText("حتى تاريخ المصدر: ","Source as of: ")+data.asOfDate,style=MaterialTheme.typography.bodySmall)
            Text(hiltechText("المستحقات حسب القيود والتخصيصات المسجلة، وليست أرصدة بنكية أو إثبات مطابقة بنكية.",
                "Obligations from posted journals and recorded allocations, not bank balances or proof of reconciliation."),
                style=MaterialTheme.typography.bodySmall)
            data.totals.forEach { total ->
                HiltechPanel(Modifier.fillMaxWidth()) {
                    Text(total.knownOutstanding+" "+total.currency,style=MaterialTheme.typography.headlineMedium)
                    Text(hiltechText("المتبقي المعروف في السجلات","Known outstanding in source records"))
                    HiltechKeyValue(hiltechText("متأخر وفق مواعيد موثقة","Overdue with documented dates"),total.knownOverdue+" "+total.currency)
                    if(total.openWithoutDueDate>0) Text(hiltechText("سجلات مفتوحة بلا موعد استحقاق: ","Open records without due dates: ")+total.openWithoutDueDate)
                    if(total.exceptionCount>0) Text(hiltechText("استثناءات تحتاج تصحيحًا ولا تدخل في المبلغ المعروف: ","Exceptions excluded from known amount: ")+total.exceptionCount,
                        color=MaterialTheme.colorScheme.error)
                }
            }
            if(data.totals.isEmpty()) Text(hiltechText("لا توجد قيود مستحقات مسجلة في هذا المصدر.","No posted obligations in this source."))
            data.records.forEach { row ->
                HiltechPanel(Modifier.fillMaxWidth()) {
                    Text(row.counterpartyName,style=MaterialTheme.typography.titleMedium)
                    row.openingDocumentReference?.let{ref->Text(hiltechText("مستحق افتتاحي: ","Opening obligation: ")+ref+(row.openingDocumentDate?.let{" · "+it}.orEmpty()),style=MaterialTheme.typography.bodySmall)}
                    HiltechKeyValue(hiltechText("القيمة الأصلية","Original amount"),row.gross+" "+row.currency)
                    HiltechKeyValue(hiltechText("المخصص محاسبيًا","Recorded allocation"),row.allocated+" "+row.currency)
                    HiltechKeyValue(hiltechText("المتبقي","Outstanding"),if(row.reversed || row.outstanding==null || row.outstanding.startsWith("-"))
                        hiltechText("راجع حالة السجل","Review record state") else row.outstanding+" "+row.currency)
                    HiltechKeyValue(hiltechText("موعد الاستحقاق","Due date"),row.dueDate ?: hiltechText("غير موثق","Not documented"))
                    Text(when(row.state) {
                        "UNALLOCATED" -> hiltechText("لم يُخصص تحصيل أو سداد","No allocation recorded")
                        "PARTIALLY_ALLOCATED" -> hiltechText("تخصيص جزئي","Partly allocated")
                        "ALLOCATED_NOT_BANK_RECONCILED" -> hiltechText("مخصص بالكامل؛ لا يثبت المطابقة البنكية","Fully allocated; not proof of bank reconciliation")
                        "REVERSED_NO_OUTSTANDING" -> hiltechText("قيد معكوس","Reversed journal")
                        else -> hiltechText("استثناء للمراجعة","Exception to review")
                    },style=MaterialTheme.typography.bodySmall)
                }
            }
            DeskPage(offset,data.hasMore){offset=it;exposure=null;loading=true}
        }
        if(loading) Text(hiltechText("جارٍ قراءة الحسابات من المصدر…","Reading accounting sources…"))
        if(error) Text(hiltechText("تعذر تأكيد المصدر الحالي. حدّث السجل؛ لا يُعرض مبلغ تقديري.",
            "Current source could not be confirmed. Refresh; no estimated amount is displayed."),color=MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun DeskBalances(data:FinanceDeskBalancesDto) {
    var report by remember {mutableStateOf("BALANCES")}
    HiltechPanel(Modifier.fillMaxWidth()) {
        Text(hiltechText("الأرصدة من القيود المرحلة","Balances from posted journals"),style=MaterialTheme.typography.titleLarge)
        Text(if(data.recordedOpeningCurrencies.isNotEmpty()) hiltechText("يشمل الرصيد المرحّل قيود الافتتاح المسجلة وصافي القيود السابقة. لا يعني اكتمال افتتاح الدفاتر الفرعية أو كل الحركات؛ ليس ميزان مراجعة شاملًا.","Carried balances include recorded opening journals and net prior entries. Subledger openings and all movements are not necessarily complete; not a complete trial balance.")
            else hiltechText("الرصيد المرحّل هو صافي القيود السابقة المتاحة، وليس رصيد افتتاح معتمدًا. التقرير لا يشمل الحركات غير المرحلة أو مصادر غير متاحة؛ ليس ميزان مراجعة أو قائمة دخل كاملة.",
            "Carried balances are net prior posted entries, not verified opening balances. Unposted or unavailable sources are excluded; this is not a complete trial balance or income statement."),
            style=MaterialTheme.typography.bodySmall)
        Text(hiltechText("أقدم فترة مشمولة: ","Earliest included period: ")+data.firstIncludedDate)
        if(data.recordedOpeningCurrencies.isNotEmpty())Text(hiltechText("عملات لها قيد افتتاح مسجل: ","Currencies with recorded opening: ")+data.recordedOpeningCurrencies.joinToString(", "))
        if(data.priorCoverageHasGaps) Text(hiltechText("توجد فجوات أو تداخلات في الفترات السابقة. راجع التقويم المحاسبي.","Earlier periods have gaps or overlaps. Review the accounting calendar."),color=MaterialTheme.colorScheme.error)
        if(!data.includedSources.containsAll(payrollDeskSources)) Text(hiltechText("قيود الرواتب غير مشمولة في صلاحيتك الحالية.","Payroll journals are outside your current reporting scope."))
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        listOf("BALANCES" to hiltechText("ميزان الأرصدة","Trial balances"),
            "POSITION" to hiltechText("المركز المسجل","Recorded position"),
            "TREASURY" to hiltechText("حركة النقد والبنوك","Cash & bank movement")).forEach{(id,label)->
            FilterChip(selected=report==id,onClick={report=id},label={Text(label)})
        }
    }
    if(report=="POSITION") {
        DeskRecordedPosition(data)
        return
    }
    if(report=="TREASURY") {
        DeskTreasury(data)
        return
    }
    data.totals.forEach { total ->
        HiltechPanel(Modifier.fillMaxWidth()) {
            Text(total.currency,style=MaterialTheme.typography.titleLarge)
            HiltechKeyValue(hiltechText("الختامي — مدين","Closing debit"),total.closingDebit+" "+total.currency)
            HiltechKeyValue(hiltechText("الختامي — دائن","Closing credit"),total.closingCredit+" "+total.currency)
            Text(if(total.balanced)hiltechText("الأرصدة والحركة المسجلة متوازنة","Recorded balances and movement balance")
                else hiltechText("الأرصدة غير متوازنة؛ راجع المصدر","Balances are not balanced; review the source"),
                color=if(total.balanced)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            Text(hiltechText("نتيجة الفترة من المصادر المتاحة","Period result from available sources"),style=MaterialTheme.typography.titleMedium)
            HiltechKeyValue(hiltechText("الإيرادات المثبتة","Recognized revenue"),total.recognizedRevenue+" "+total.currency)
            HiltechKeyValue(hiltechText("المصروفات المثبتة","Recognized expense"),total.recognizedExpense+" "+total.currency)
            Text(total.recognizedResult+" "+total.currency,style=MaterialTheme.typography.headlineSmall)
        }
        data.rows.filter{it.currency==total.currency}.forEach { account ->
            HiltechPanel(Modifier.fillMaxWidth()) {
                Text(account.accountName+" · "+account.accountCode,style=MaterialTheme.typography.titleMedium)
                HiltechRecordTable(listOf(HiltechTableColumn(hiltechText("الرصيد / الحركة","Balance / movement"),2f),
                    HiltechTableColumn(hiltechText("مدين","Debit"),numeric=true),HiltechTableColumn(hiltechText("دائن","Credit"),numeric=true)),
                    listOf(HiltechTableRecord(listOf(hiltechText("مرحّل من السابق","Carried forward"),account.openingDebit,account.openingCredit)),
                        HiltechTableRecord(listOf(hiltechText("حركة الفترة","Period movement"),account.periodDebit,account.periodCredit)),
                        HiltechTableRecord(listOf(hiltechText("ختامي","Closing"),account.closingDebit,account.closingCredit))),"")
            }
        }
    }
    if(data.rows.isEmpty()) Text(hiltechText("لا توجد قيود مرحلة في نطاق التقرير.","No posted entries in this report scope."))
}

@Composable
private fun DeskRecordedPosition(data:FinanceDeskBalancesDto) {
    Text(hiltechText("المركز المالي من القيود المتاحة","Financial position from available journals"),style=MaterialTheme.typography.titleLarge)
    Text(hiltechText("الأصول والالتزامات وحقوق الملكية بحسب تصنيف دليل الحسابات. نتيجة القيود التراكمية منفصلة عن حقوق الملكية؛ لا تفترض إقفال الأرباح أو اكتمال قائمة المركز المالي.",
        "Assets, liabilities and equity use chart classifications. Cumulative journal result stays separate from equity; neither profit closing nor a complete balance sheet is assumed."),style=MaterialTheme.typography.bodySmall)
    data.positions.forEach{p->
        HiltechPanel(Modifier.fillMaxWidth()){
            Text(p.currency,style=MaterialTheme.typography.titleMedium)
            HiltechKeyValue(hiltechText("صافي الأصول المسجلة","Recorded net assets"),p.assets)
            HiltechKeyValue(hiltechText("الالتزامات المسجلة","Recorded liabilities"),p.liabilities)
            HiltechKeyValue(hiltechText("حقوق الملكية المسجلة","Recorded equity"),p.equity)
            HiltechKeyValue(hiltechText("النتيجة التراكمية غير المقفلة","Cumulative nominal-account result"),p.cumulativeRecognizedResult)
            HiltechKeyValue(hiltechText("صافي حسابات غير مصنفة","Unclassified debit net"),p.unclassifiedDebitNet)
            Text(if(p.equationBalances)hiltechText("المعادلة المحاسبية للمصادر متوازنة","Recorded-source accounting equation balances")
                else hiltechText("راجع التصنيف أو عدم التوازن","Review classification or imbalance"),
                color=if(p.equationBalances)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
        }
    }
    if(data.positions.isEmpty())Text(hiltechText("لا توجد أرصدة مسجلة.","No recorded balances."))
}

@Composable
private fun cashFlowCategoryLabel(category:String):String=when(category){
    "OPERATING"->hiltechText("تشغيلية","Operating")
    "INVESTING"->hiltechText("استثمارية","Investing")
    "FINANCING"->hiltechText("تمويلية","Financing")
    "ACCOUNTING_ADJUSTMENT"->hiltechText("تصحيح محاسبي — ليس تحويلًا","Accounting adjustment — not a transfer")
    else->hiltechText("تحتاج تصنيفًا","Needs classification")
}

@Composable
private fun DeskTreasury(data:FinanceDeskBalancesDto) {
    Text(hiltechText("حركة النقد والبنوك المرحلة","Posted cash & bank movement"),style=MaterialTheme.typography.titleLarge)
    Text(hiltechText("حركة حسابات الخزائن والبنوك في الدفتر، لا رصيد كشف البنك أو دليل حركة نقدية فعلية. تشمل تصحيحات القيود؛ لا تمثل قائمة تدفقات نقدية مصنفة مكتملة.",
        "Ledger movements of cashboxes and banks, not statement balances or proof of actual cash transfer. Includes accounting adjustments; not a complete classified cash flow statement."),style=MaterialTheme.typography.bodySmall)
    data.cashFlow.forEach{flow->
        HiltechPanel(Modifier.fillMaxWidth()){
            Text(hiltechText("تصنيف حركة الفترة","Period movement classification")+" · "+flow.currency,style=MaterialTheme.typography.titleMedium)
            if(flow.categories.isNotEmpty())HiltechRecordTable(listOf(
                HiltechTableColumn(hiltechText("التصنيف","Category"),2f),
                HiltechTableColumn(hiltechText("مدين","Debit"),numeric=true),
                HiltechTableColumn(hiltechText("دائن","Credit"),numeric=true),
                HiltechTableColumn(hiltechText("صافي","Net"),numeric=true)),
                flow.categories.map{HiltechTableRecord(listOf(cashFlowCategoryLabel(it.category),it.debit,it.credit,it.net))},"")
            HiltechKeyValue(hiltechText("صافي الحركة المصنفة","Classified net movement"),flow.netClassifiedMovement)
            HiltechKeyValue(hiltechText("صافي تصحيحات القيود","Accounting adjustments net"),flow.accountingAdjustmentNet)
            HiltechKeyValue(hiltechText("صافي الحركة التي تحتاج تصنيفًا","Unclassified net movement"),flow.unclassifiedNet)
            HiltechKeyValue(hiltechText("صافي حركة الدفتر بالكامل","Total ledger movement"),flow.totalMovement)
            if(flow.categories.any{it.category=="UNCLASSIFIED"})Text(hiltechText("حركات السلف والعهد والمشتريات المختلطة وغيرها تحتاج أساس تصنيف معتمد؛ لا تُوزع تقديريًا.","Staff advances, custody, mixed purchases and other movements need an approved classification basis; no estimated split is made."),color=MaterialTheme.colorScheme.error)
            Text(hiltechText("مصادر التمويل ليست مكتملة في هذا التقرير؛ عدم وجود بند لا يعني عدم وجود حركة تمويل.","Financing sources are not complete in this report; an absent category does not prove no financing movement."),style=MaterialTheme.typography.bodySmall)
            Text(if(flow.reconcilesToLedger)hiltechText("التصنيفات تتطابق مع حركة حسابات النقد والبنوك","Categories reconcile to posted cash and bank movement")
                else hiltechText("التصنيفات لا تتطابق مع حركة الدفتر","Categories do not reconcile to ledger movement"),
                color=if(flow.reconcilesToLedger)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
        }
    }
    data.treasury.forEach{t->
        HiltechPanel(Modifier.fillMaxWidth()){
            Text((if(t.accountKind=="BANK_ASSET")hiltechText("البنوك","Banks")else hiltechText("الخزائن","Cashboxes"))+" · "+t.currency,style=MaterialTheme.typography.titleMedium)
            HiltechKeyValue(hiltechText("صافي المرحّل","Carried net"),t.carriedNet)
            HiltechKeyValue(hiltechText("الزيادة المدينة","Debit increases"),t.debits)
            HiltechKeyValue(hiltechText("النقص الدائن","Credit decreases"),t.credits)
            HiltechKeyValue(hiltechText("صافي الحركة","Net movement"),t.netMovement)
            HiltechKeyValue(hiltechText("صافي الختامي","Closing net"),t.closingNet)
            if(!t.movementBalances)Text(hiltechText("حركة غير متطابقة مع الرصيد؛ راجع المصدر.","Movement does not reconcile to balance; review source."),color=MaterialTheme.colorScheme.error)
            val sources=data.treasurySources.filter{it.currency==t.currency&&it.accountKind==t.accountKind}
            if(sources.isNotEmpty())HiltechRecordTable(listOf(HiltechTableColumn(hiltechText("مصدر القيد","Journal source"),2f),
                HiltechTableColumn(hiltechText("مدين","Debit"),numeric=true),HiltechTableColumn(hiltechText("دائن","Credit"),numeric=true)),
                sources.map{HiltechTableRecord(listOf(deskKind(it.sourceKind)+" · "+cashFlowCategoryLabel(it.category),it.debits,it.credits))},"")
        }
    }
    if(data.treasury.isEmpty())Text(hiltechText("لا توجد قيود خزائن أو بنوك في النطاق الحالي.","No cashbox or bank journals in the current scope."))
}

@Composable
private fun DeskPage(offset:Int,hasMore:Boolean,onPage:(Int)->Unit) {
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled=offset>0,onClick={onPage((offset-50).coerceAtLeast(0))}) { Text(hiltechText("السابق","Previous")) }
        Text((offset/50+1).toString(),style=MaterialTheme.typography.titleMedium)
        OutlinedButton(enabled=hasMore && offset<1_000_000,onClick={onPage(offset+50)}) { Text(hiltechText("التالي","Next")) }
    }
}

@Composable
private fun stockCostStateLabel(state:String):String=when(state){
    "OPENING_VALUED"->hiltechText("افتتاح بقيمة مثبتة","Verified opening value")
    "PURCHASE_VALUED"->hiltechText("استلام مرتبط بقيد شراء","Receipt tied to posted purchase")
    "OPENING_COST_REQUIRED"->hiltechText("قيمة افتتاح مطلوبة","Opening cost required")
    "PURCHASE_COST_REQUIRED"->hiltechText("قيد شراء أو مطابقة تكلفة مطلوبة","Purchase cost or match required")
    "OTHER_RECEIPT_COST_REQUIRED"->hiltechText("مصدر تكلفة الاستلام مطلوب","Receipt cost source required")
    "CARRYING_ALLOCATION_REQUIRED"->hiltechText("توزيع قيمة المخزون مطلوب","Carrying allocation required")
    "CONSUMPTION_COST_REQUIRED"->hiltechText("تكلفة الاستهلاك مطلوبة","Consumption cost required")
    "COST_FLOW_ALLOCATED"->hiltechText("قيمة منقولة ومثبتة","Carrying cost allocated")
    "CONSUMPTION_COST_ALLOCATED"->hiltechText("تكلفة استهلاك مثبتة — غير مرحلة","Consumption cost allocated — not posted")
    "CONSUMPTION_COST_POSTED"->hiltechText("تكلفة المشروع مرحلة","Project consumption cost posted")
    "COST_FLOW_SOURCE_CHANGED"->hiltechText("تغير مصدر التكلفة — يلزم تصحيح","Cost source changed — correction required")
    "ADJUSTMENT_COST_REQUIRED"->hiltechText("تقييم تسوية الجرد مطلوب","Adjustment value required")
    "SHORTAGE_COST_REQUIRED"->hiltechText("نقص جرد — يلزم تحديد التكلفة","Stocktake shortage — cost required")
    "SHORTAGE_COST_ALLOCATED"->hiltechText("تكلفة النقص مثبتة — غير مرحلة","Shortage cost allocated — not posted")
    "SUPPLIER_RETURN_CREDIT_POSTED"->hiltechText("تكلفة المرتجع مرحلة بقيد الإشعار","Return cost posted with credit note")
    "SUPPLIER_DISPATCH_LOSS_POSTED"->hiltechText("تم ترحيل خسارة المرتجع","Dispatch loss posted")
    "SUPPLIER_RETURN_COST_SETTLED"->hiltechText("تكلفة المرتجع مغطاة بالتسوية","Return carrying cost settled")
    "SUPPLIER_REPLACEMENT_COST_REQUIRED"->hiltechText("يلزم نقل تكلفة الأصناف البديلة","Replacement carrying cost required")
    "SUPPLIER_REPLACEMENT_COST_TRANSFERRED"->hiltechText("تم نقل تكلفة الأصناف البديلة","Replacement carrying cost transferred")
    "SHORTAGE_COST_POSTED"->hiltechText("قيد نقص الجرد مرحّل","Stocktake shortage posted")
    "SURPLUS_COST_POSTED"->hiltechText("قيمة زيادة الجرد مرحلة","Stocktake surplus posted")
    "SURPLUS_VALUATION_REQUIRED"->hiltechText("زيادة جرد — يلزم تقييم مالي موثق","Stocktake surplus — documented valuation required")
    "ADJUSTMENT_SOURCE_UNVERIFIED"->hiltechText("لم يتأكد مصدر تسوية الجرد","Stocktake adjustment source unverified")
    else->hiltechText("حركة تحتاج مراجعة","Movement needs review")
}

@Composable
private fun DeskStockCostCoverage(data:FinanceStockCostCoveragePageDto,client:FinanceAccountingDeskApiClient,org:String,installation:String,
    newOperationId:(()->String)?,onReauthenticate:()->Unit,
    valuationEvidence:com.hiltech.shared.core.evidence.EvidenceApiClient?,
    pickValuationDocument:(suspend()->com.hiltech.shared.core.procurement.ServiceSelectedFile?)?,onRecorded:()->Unit){
    HiltechPanel(Modifier.fillMaxWidth()){
        Text(hiltechText("تغطية تكلفة حركات المخزون","Stock movement cost coverage"),style=MaterialTheme.typography.titleLarge)
        Text(hiltechText("القيم المثبتة هنا هي قيم افتتاح أو تكلفة شراء مرتبطة بقيود مرحلة، وليست قيمة المخزون المتبقي. الحركات التي لا توجد لها تكلفة مؤكدة تظل غير محسومة.",
            "Verified values here are opening or purchase carrying inputs tied to posted journals, not closing inventory. Unresolved costs remain unknown."),style=MaterialTheme.typography.bodySmall)
        HiltechKeyValue(hiltechText("الحركات بقيمة مصدر مثبتة","Movements with verified source cost"),
            data.counts.filter{it.costState in knownStockCostStates}.sumOf{it.movementCount}.toString())
        HiltechKeyValue(hiltechText("الحركات التي تحتاج إكمال التكلفة","Movements requiring cost work"),
            data.counts.filter{it.costState !in knownStockCostStates}.sumOf{it.movementCount}.toString())
        data.counts.forEach{count->HiltechKeyValue(stockCostStateLabel(count.costState),count.movementCount.toString())}
    }
    if(data.records.isEmpty())Text(hiltechText("لا توجد حركات في الصفحة الحالية.","No movements in this page."))
    data.records.forEach{r->
        HiltechPanel(Modifier.fillMaxWidth()){
            Text(r.itemName,style=MaterialTheme.typography.titleMedium)
            HiltechKeyValue(hiltechText("الصنف","Item"),r.itemCode)
            HiltechKeyValue(hiltechText("التاريخ والكمية","Date and quantity"),r.occurredOn+" · "+r.quantity+" "+r.unit)
            val movement=when(r.movementType){
                "INITIALIZE_OPENING"->hiltechText("افتتاح","Opening")
                "RECEIVE"->hiltechText("استلام","Receive")
                "TRANSFER"->hiltechText("نقل","Transfer")
                "ISSUE"->hiltechText("صرف للعهدة","Issue to custody")
                "RETURN"->hiltechText("مرتجع من العهدة","Custody return")
                "SUPPLIER_RETURN"->hiltechText("مرتجع إلى المورد","Supplier return")
                "CONSUME"->hiltechText("استهلاك","Consume")
                "ADJUSTMENT"->hiltechText("تسوية جرد","Stocktake adjustment")
                else->r.movementType
            }
            HiltechKeyValue(hiltechText("الحركة","Movement"),movement)
            r.fromLocationCode?.let{HiltechKeyValue(hiltechText("من الموقع المخزني","From location"),it)}
            r.toLocationCode?.let{HiltechKeyValue(hiltechText("إلى الموقع المخزني","To location"),it)}
            r.adjustmentId?.let{id->
                HiltechKeyValue(hiltechText("مرجع تسوية الجرد","Stocktake adjustment"),id)
                HiltechKeyValue(hiltechText("الكمية الدفترية","Expected quantity"),r.adjustmentExpectedQuantity.orEmpty()+" "+r.unit)
                HiltechKeyValue(hiltechText("الكمية المعدودة","Counted quantity"),r.adjustmentCountedQuantity.orEmpty()+" "+r.unit)
                HiltechKeyValue(hiltechText("الفرق المعتمد","Approved variance"),r.adjustmentDelta.orEmpty()+" "+r.unit)
                r.adjustmentApprovalId?.let{HiltechKeyValue(hiltechText("مرجع اعتماد الجرد","Stocktake approval"),it)}
            }
            HiltechKeyValue(hiltechText("حالة التكلفة","Cost state"),stockCostStateLabel(r.costState))
            if(r.costState=="SURPLUS_VALUATION_REQUIRED")Text(hiltechText("تم إثبات الزيادة في الكمية فقط. يلزم مصدر قيمة ومعالجة محاسبية معتمدة؛ لا يتم افتراض سعر.",
                "The physical surplus is recorded. A documented value and approved accounting treatment are required; no price is assumed."))
            if(r.costState=="SURPLUS_VALUATION_REQUIRED"&&r.adjustmentId!=null&&newOperationId!=null&&valuationEvidence!=null&&pickValuationDocument!=null){
                key(org,r.movementId,r.adjustmentId,r.adjustmentApprovalId,r.adjustmentDelta,r.adjustmentCountedQuantity,r.adjustmentExpectedQuantity){
                    StocktakeSurplusPreparation(client,org,installation,r,valuationEvidence,pickValuationDocument,newOperationId,onReauthenticate)
                }
            }
            if(r.costState=="SHORTAGE_COST_ALLOCATED"){
                Text(hiltechText("تم تخصيص قيمة النقص، ولم يُرحّل قيد تسوية الجرد بعد.",
                    "Shortage carrying value is allocated; the adjustment journal is not yet posted."))
                if(newOperationId!=null&&r.adjustmentId!=null&&r.flowId!=null)key(org,r.movementId,r.adjustmentId,r.flowId,r.sourceReference,r.carryingAmount){
                    StocktakeShortagePreparation(client,org,installation,r,newOperationId,onReauthenticate)
                }
            }
            if(r.carryingAmount!=null) {
                HiltechKeyValue(hiltechText("قيمة المصدر","Source carrying value"),r.carryingAmount+" "+r.currency.orEmpty())
                r.sourceReference?.let{HiltechKeyValue(hiltechText("مرجع المصدر","Source reference"),it)}
            }else Text(hiltechText("التكلفة غير محسومة — لا يتم عرض صفر بدلًا منها.","Cost unresolved — no zero substituted."),style=MaterialTheme.typography.bodySmall)
            if(r.costState=="CONSUMPTION_COST_ALLOCATED"){
                Text(hiltechText("تكلفة مرتبطة بأمر العمل، وليست مصروفًا مرحّلًا بعد.","Work-order cost allocation, not a posted expense."))
                if(newOperationId!=null&&r.flowId!=null)key(r.movementId){
                    StockConsumptionPreparation(client,org,installation,r,newOperationId,onReauthenticate)
                }
            }
            r.adjustmentJournalId?.let{journal->
                HiltechKeyValue(hiltechText("قيد تسوية الجرد","Stocktake adjustment journal"),journal)
                if(r.costState=="COST_FLOW_SOURCE_CHANGED")Text(hiltechText("القيد محفوظ؛ يلزم تصحيح مصدر التكلفة.","Journal retained; cost source correction required."),color=MaterialTheme.colorScheme.error)
            }
            r.consumptionJournalId?.let{journal->
                HiltechKeyValue(hiltechText("قيد استهلاك المشروع","Project consumption journal"),journal)
                if(r.costState=="COST_FLOW_SOURCE_CHANGED")Text(hiltechText("القيد السابق موجود؛ يلزم تصحيح المصدر محاسبيًا.","Previous journal remains; reviewed source correction required."),
                    color=MaterialTheme.colorScheme.error)
            }
            if(newOperationId!=null&&r.costState in setOf("CARRYING_ALLOCATION_REQUIRED","CONSUMPTION_COST_REQUIRED","SHORTAGE_COST_REQUIRED","SUPPLIER_REPLACEMENT_COST_REQUIRED")){
                key(r.movementId){StockCostFlowControl(client,org,installation,r,newOperationId,onReauthenticate,onRecorded)}
            }
        }
    }
}

@Composable
private fun StockCostFlowControl(client:FinanceAccountingDeskApiClient,org:String,installation:String,
    row:FinanceStockCostCoverageRowDto,newOperationId:()->String,onReauthenticate:()->Unit,onRecorded:()->Unit){
    val scope=rememberCoroutineScope()
    var candidate by remember{mutableStateOf<FinanceStockFlowCandidateDto?>(null)}
    var reference by remember{mutableStateOf("")}
    var pending by remember{mutableStateOf<FinanceStockFlowInputDto?>(null)}
    var busy by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf(false)}
    fun act(block:suspend()->Unit){
        if(busy)return
        busy=true;error=false
        scope.launch{try{block()}catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){error=true}finally{busy=false}}
    }
    fun submit(input:FinanceStockFlowInputDto){
        pending=input
        act{client.recordStockFlow(org,input,installation);pending=null;candidate=null;onRecorded()}
    }
    if(candidate==null&&pending==null){
        OutlinedButton(enabled=!busy,onClick={act{candidate=client.stockFlowCandidate(org,row,installation)}}){
            Text(hiltechText("فحص مصدر التكلفة","Check cost source"))
        }
    }
    candidate?.let{s->
        HiltechKeyValue(hiltechText("الكمية المحددة","Exact movement quantity"),s.quantity+" "+s.unit)
        HiltechKeyValue(hiltechText("القيمة المنقولة أو المستهلكة","Carrying or consumed cost"),s.amount+" "+s.currency)
        HiltechKeyValue(hiltechText("مرجع حركة المصدر","Source movement"),s.sourceMovementId)
        HiltechKeyValue(hiltechText("مرجع القيد الأصلي","Original journal"),s.rootJournalId)
        val confirmation = if (row.costState == "SUPPLIER_REPLACEMENT_COST_REQUIRED")
            hiltechText("تنقل نفس تكلفة الشراء إلى البديل المستلم خلال الفترة المفتوحة.", "Transfers the original purchase cost to the replacement received in the open period.")
        else hiltechText("يسجل التخصيص فقط، ولا ينشئ حركة مخزون أو قيدًا ماليًا.","Records an allocation only; no warehouse movement or GL journal.")
        Text(confirmation,
            style=MaterialTheme.typography.bodySmall)
        OutlinedTextField(reference,{reference=it.take(160)},Modifier.fillMaxWidth(),enabled=!busy&&pending==null,
            label={Text(hiltechText("مرجع اعتماد الشركة","Company authorization reference"))})
        if(pending==null){
            OutlinedButton(enabled=!busy&&stockFlowReferenceValid(reference.trim()),onClick={
                submit(FinanceStockFlowInputDto(newOperationId(),s,reference.trim()))
            }){Text(hiltechText("تثبيت التكلفة","Record cost allocation"))}
        }
    }
    pending?.let{input->
        Text(hiltechText("لم تتأكد نتيجة الطلب. أعد نفس العملية دون إنشاء طلب جديد.","Outcome unconfirmed. Retry the same operation."))
        OutlinedButton(enabled=!busy,onClick={submit(input)}){Text(hiltechText("إعادة نفس الطلب","Retry same request"))}
    }
    if(busy)Text(hiltechText("جارٍ التحقق من المصدر…","Checking source…"))
    if(error){
        Text(hiltechText("المصدر غير مؤكد أو توجد أكثر من طبقة تكلفة أو لم تتأكد الصلاحية. لم يتم افتراض قيمة.",
            "Source, unique cost layer or authority could not be confirmed. No value was assumed."),color=MaterialTheme.colorScheme.error)
        TextButton(enabled=!busy,onClick=onReauthenticate){Text(hiltechText("تأكيد تسجيل الدخول","Confirm sign-in"))}
        if(pending==null)TextButton(enabled=!busy,onClick={candidate=null;error=false}){Text(hiltechText("إعادة الفحص","Check again"))}
    }
}
