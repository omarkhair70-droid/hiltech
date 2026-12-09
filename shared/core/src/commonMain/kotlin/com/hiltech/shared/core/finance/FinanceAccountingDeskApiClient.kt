package com.hiltech.shared.core.finance

import com.hiltech.shared.core.network.HiltechApiClient
import com.hiltech.shared.core.network.HiltechRequestOptions
import io.ktor.http.HttpMethod
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable data class FinanceDeskPeriodDto(val id:String,val dateStart:String,val dateEnd:String,val state:String)
@Serializable data class FinanceDeskPeriodsDto(val organizationId:String,val records:List<FinanceDeskPeriodDto>,val hasMore:Boolean)
@Serializable data class FinanceDeskMovementDto(val accountId:String,val accountCode:String,val accountName:String,
    val accountKind:String,val currency:String,val debit:String,val credit:String)
@Serializable data class FinanceDeskCurrencyTotalDto(val currency:String,val debit:String,val credit:String,val balanced:Boolean)
@Serializable data class FinanceDeskJournalLineDto(val number:Int,val accountCode:String,val accountName:String,
    val side:String,val amount:String)
@Serializable data class FinanceDeskJournalDto(val id:String,val kind:String,val postedAt:String,val currency:String,
    val lines:List<FinanceDeskJournalLineDto>,val sourceId:String?=null,val relatedAccountingRecordId:String?=null,val approvalId:String?=null)
@Serializable data class FinanceDeskLedgerDto(val organizationId:String,val periodId:String,val offset:Int,val hasMore:Boolean,
    val movements:List<FinanceDeskMovementDto>,val journals:List<FinanceDeskJournalDto>,
    val includedSources:List<String>,val isCompanyWideTrialBalance:Boolean,
    val currencyTotals:List<FinanceDeskCurrencyTotalDto>)
@Serializable data class FinanceDeskAccountBalanceDto(
    val accountId:String,val accountCode:String,val accountName:String,val accountKind:String,val currency:String,
    val openingDebit:String,val openingCredit:String,val periodDebit:String,val periodCredit:String,
    val closingDebit:String,val closingCredit:String,
)
@Serializable data class FinanceDeskBalanceTotalDto(
    val currency:String,val openingDebit:String,val openingCredit:String,val periodDebit:String,val periodCredit:String,
    val closingDebit:String,val closingCredit:String,val balanced:Boolean,
    val recognizedRevenue:String,val recognizedExpense:String,val recognizedResult:String,
)
@Serializable data class FinanceDeskPositionDto(
    val currency:String,val assets:String,val liabilities:String,val equity:String,
    val cumulativeRecognizedResult:String,val unclassifiedDebitNet:String,val equationBalances:Boolean,
)
@Serializable data class FinanceDeskTreasuryDto(
    val currency:String,val accountKind:String,val carriedNet:String,val debits:String,val credits:String,
    val netMovement:String,val closingNet:String,val movementBalances:Boolean,
)
@Serializable data class FinanceDeskTreasurySourceDto(
    val currency:String,val accountKind:String,val sourceKind:String,val debits:String,val credits:String,
    val category:String="UNCLASSIFIED",
)
@Serializable data class FinanceDeskCashFlowCategoryDto(val category:String,val debit:String,val credit:String,val net:String)
@Serializable data class FinanceDeskCashFlowDto(
    val currency:String,val carriedNet:String,val closingNet:String,val netClassifiedMovement:String,
    val accountingAdjustmentNet:String,val unclassifiedNet:String,val totalMovement:String,
    val reconcilesToLedger:Boolean,val categories:List<FinanceDeskCashFlowCategoryDto>,
)
@Serializable data class FinanceDeskBalancesDto(
    val organizationId:String,val periodId:String,val dateStart:String,val dateEnd:String,
    val includedSources:List<String>,val priorPeriodCount:Int,val firstIncludedDate:String,
    val priorCoverageHasGaps:Boolean,val openingBasis:String,val isCompanyWideTrialBalance:Boolean,
    val isCompleteIncomeStatement:Boolean,val rows:List<FinanceDeskAccountBalanceDto>,val totals:List<FinanceDeskBalanceTotalDto>,
    val recordedOpeningCurrencies:List<String> = emptyList(),
    val positions:List<FinanceDeskPositionDto> = emptyList(),
    val treasury:List<FinanceDeskTreasuryDto> = emptyList(),
    val treasurySources:List<FinanceDeskTreasurySourceDto> = emptyList(),
    val isCompleteBalanceSheet:Boolean=false,val isCompleteCashFlowStatement:Boolean=false,
    val cashFlow:List<FinanceDeskCashFlowDto> = emptyList(),
)
@Serializable data class FinanceDeskExposureTotalDto(val currency:String,val knownOutstanding:String,val knownOverdue:String,
    val openWithoutDueDate:Long,val exceptionCount:Long,val recordCount:Long)
@Serializable data class FinanceDeskExposureRowDto(val journalId:String,val counterpartyName:String,val currency:String,
    val gross:String,val allocated:String,val outstanding:String?=null,val dueDate:String?=null,val state:String,val reversed:Boolean,
    val openingDocumentReference:String?=null,val openingDocumentDate:String?=null)
@Serializable data class FinanceDeskExposureDto(val organizationId:String,val kind:String,val asOfDate:String,val offset:Int,
    val hasMore:Boolean,val totals:List<FinanceDeskExposureTotalDto>,val records:List<FinanceDeskExposureRowDto>,
    val isBankBalance:Boolean)

private val deskSources=setOf("AP","AR","AP_REVERSAL")
private val additiveDeskSources=setOf("SUPPLIER_CREDIT","SUPPLIER_PAYMENT_RETURN","SUPPLIER_PAYMENT_RETURN_CORRECTION",
    "SUPPLIER_CREDIT_REVERSAL","SUPPLIER_DISPATCH_CLEAR_EXPENSE","SUPPLIER_CLAIM_RECOGNITION","SUPPLIER_COMMERCIAL_REFUND",
    "SUPPLIER_CLAIM_WRITE_OFF", "SUPPLIER_COMMERCIAL_REFUND_VOID","SUPPLIER_DISPATCH_LOSS","SUPPLIER_DISPATCH_LOSS_REVERSAL","SERVICE_AP","SERVICE_AP_REVERSAL",
    "OPENING_BALANCE","FIXED_ASSET_DEPRECIATION","FIXED_ASSET_DERECOGNITION","FIXED_ASSET_DEPRECIATION_REVERSAL")
private val expandedDeskSources=deskSources+financeSettlementTypes
private val employeeDeskSources=expandedDeskSources+financeEmployeeSettlementTypes
internal val payrollDeskSources=setOf("PAYROLL_ACCRUAL","PAYROLL_PAYMENT","PAYROLL_RETURN","PAYROLL_VOID")
private fun currency(value:String)=value.matches(Regex("[A-Z]{3}"))
private fun amount(value:String)=value.matches(Regex("[0-9]+([.][0-9]+)?"))
private fun signedAmount(value:String)=amount(value.removePrefix("-"))
private fun nonzero(value:String)=value.any{it in '1'..'9'}
private val treasuryAccountKinds=setOf("BANK_ASSET","CASH_ASSET")
private val cashFlowCategories=setOf("OPERATING","INVESTING","FINANCING","UNCLASSIFIED","ACCOUNTING_ADJUSTMENT")

internal fun financeDeskLedgerMatches(report:FinanceDeskLedgerDto,org:String,period:String,offset:Int):Boolean =
    report.organizationId.equals(org,true) && report.periodId.equals(period,true) && report.offset==offset &&
        !report.isCompanyWideTrialBalance && (report.includedSources.toSet()-additiveDeskSources) in setOf(deskSources,expandedDeskSources,employeeDeskSources,deskSources+payrollDeskSources,expandedDeskSources+payrollDeskSources,employeeDeskSources+payrollDeskSources) &&
        report.includedSources.distinct().size==report.includedSources.size &&
        report.movements.all { financeLookupIdIsUuid(it.accountId) && currency(it.currency) && amount(it.debit) && amount(it.credit) } &&
        report.movements.map { it.accountId.lowercase() to it.currency }.distinct().size==report.movements.size &&
        report.currencyTotals.map { it.currency }.toSet()==report.movements.map { it.currency }.toSet() &&
        report.currencyTotals.map { it.currency }.distinct().size==report.currencyTotals.size &&
        report.currencyTotals.all { currency(it.currency) && amount(it.debit) && amount(it.credit) } &&
        report.journals.size<=50 && report.journals.map { it.kind to it.id.lowercase() }.distinct().size==report.journals.size &&
        report.journals.all { j -> financeLookupIdIsUuid(j.id) && j.kind in report.includedSources && currency(j.currency) &&
            listOfNotNull(j.sourceId,j.relatedAccountingRecordId,j.approvalId).all(::financeLookupIdIsUuid) &&
            j.lines.isNotEmpty() && j.lines.size<=when(j.kind) {
                "PAYROLL_ACCRUAL" -> 66
                "FIXED_ASSET_DERECOGNITION" -> 34
                else -> 32
            } && j.lines.map { it.number }.distinct().size==j.lines.size &&
            j.lines.all { it.number in 1..(if(j.kind=="PAYROLL_ACCRUAL")66 else 32) && it.side in setOf("DEBIT","CREDIT") && amount(it.amount) } }

internal fun financeDeskBalancesMatches(data:FinanceDeskBalancesDto,org:String,period:String):Boolean =
    data.organizationId.equals(org,true) && data.periodId.equals(period,true) &&
        financeValidCalendarDate(data.dateStart) && financeValidCalendarDate(data.dateEnd) &&
        financeValidCalendarDate(data.firstIncludedDate) && data.firstIncludedDate<=data.dateStart && data.dateStart<=data.dateEnd &&
        data.priorPeriodCount>=0 && data.openingBasis in setOf("PRIOR_POSTED_MOVEMENTS_ONLY","RECORDED_OPENING_PLUS_PRIOR_MOVEMENTS") &&
        (data.openingBasis=="PRIOR_POSTED_MOVEMENTS_ONLY")==data.recordedOpeningCurrencies.isEmpty() &&
        data.recordedOpeningCurrencies.distinct().size==data.recordedOpeningCurrencies.size && data.recordedOpeningCurrencies.all(::currency) &&
        !data.isCompanyWideTrialBalance && !data.isCompleteIncomeStatement && !data.isCompleteBalanceSheet && !data.isCompleteCashFlowStatement &&
        (data.includedSources.toSet()-additiveDeskSources) in setOf(employeeDeskSources,employeeDeskSources+payrollDeskSources) &&
        (data.recordedOpeningCurrencies.isEmpty() || "OPENING_BALANCE" in data.includedSources) &&
        data.includedSources.distinct().size==data.includedSources.size &&
        data.rows.map{it.accountId.lowercase() to it.currency}.distinct().size==data.rows.size &&
        data.rows.all{r->financeLookupIdIsUuid(r.accountId)&&r.accountCode.isNotBlank()&&r.accountName.isNotBlank()&&currency(r.currency)&&
            listOf(r.openingDebit,r.openingCredit,r.periodDebit,r.periodCredit,r.closingDebit,r.closingCredit).all(::amount)&&
            (!nonzero(r.openingDebit)||!nonzero(r.openingCredit))&&
            (!nonzero(r.closingDebit)||!nonzero(r.closingCredit))} &&
        data.totals.map{it.currency}.distinct().size==data.totals.size &&
        data.totals.map{it.currency}.toSet()==data.rows.map{it.currency}.toSet() &&
        data.totals.all{r->currency(r.currency)&&listOf(r.openingDebit,r.openingCredit,r.periodDebit,r.periodCredit,r.closingDebit,r.closingCredit).all(::amount)&&
            listOf(r.recognizedRevenue,r.recognizedExpense,r.recognizedResult).all(::signedAmount)} &&
        data.positions.map{it.currency}.distinct().size==data.positions.size &&
        data.positions.map{it.currency}.toSet()==data.totals.map{it.currency}.toSet() &&
        data.positions.all{currency(it.currency)&&listOf(it.assets,it.liabilities,it.equity,it.cumulativeRecognizedResult,it.unclassifiedDebitNet).all(::signedAmount)} &&
        data.treasury.map{it.currency to it.accountKind}.distinct().size==data.treasury.size &&
        data.treasury.map{it.currency to it.accountKind}.toSet()==data.rows.filter{it.accountKind in treasuryAccountKinds}.map{it.currency to it.accountKind}.toSet() &&
        data.treasury.all{currency(it.currency)&&it.accountKind in treasuryAccountKinds&&amount(it.debits)&&amount(it.credits)&&
            listOf(it.carriedNet,it.netMovement,it.closingNet).all(::signedAmount)} &&
        data.treasurySources.map{listOf(it.currency,it.accountKind,it.sourceKind,it.category)}.distinct().size==data.treasurySources.size &&
        data.treasurySources.all{s->s.sourceKind in data.includedSources&&s.sourceKind!="OPENING_BALANCE"&&
            s.category in cashFlowCategories && ((s.sourceKind in setOf("FINANCING_RECEIPT","FINANCING_REPAYMENT"))==(s.category=="FINANCING")) &&
            ((s.sourceKind in setOf("BANK_VOID","PAYROLL_VOID","SUPPLIER_PAYMENT_RETURN_CORRECTION","SUPPLIER_COMMERCIAL_REFUND_VOID"))==(s.category=="ACCOUNTING_ADJUSTMENT")) &&
            amount(s.debits)&&amount(s.credits)&&data.treasury.any{it.currency==s.currency&&it.accountKind==s.accountKind}} &&
        data.cashFlow.map{it.currency}.distinct().size==data.cashFlow.size &&
        data.cashFlow.map{it.currency}.toSet()==data.treasury.map{it.currency}.toSet() &&
        data.cashFlow.all{f->currency(f.currency)&&
            listOf(f.carriedNet,f.closingNet,f.netClassifiedMovement,f.accountingAdjustmentNet,f.unclassifiedNet,f.totalMovement).all(::signedAmount) &&
            f.categories.map{it.category}.distinct().size==f.categories.size &&
            f.categories.map{it.category}.toSet()==data.treasurySources.filter{it.currency==f.currency}.map{it.category}.toSet() &&
            f.categories.all{it.category in cashFlowCategories && amount(it.debit)&&amount(it.credit)&&signedAmount(it.net)}}

@Serializable data class FinanceStockCostCoverageRowDto(val movementId:String,val stockItemId:String,val itemCode:String,val itemName:String,
    val movementType:String,val quantity:String,val unit:String,val occurredOn:String,val costState:String,
    val fromLocationCode:String?=null,val toLocationCode:String?=null,val projectId:String?=null,val siteId:String?=null,val workOrderId:String?=null,
    val purchaseOrderId:String?=null,val currency:String?=null,val carryingAmount:String?=null,val inventoryAccountId:String?=null,
    val journalId:String?=null,val sourceReference:String?=null,val sourceMovementId:String?=null,val flowId:String?=null,val consumptionJournalId:String?=null,
    val adjustmentId:String?=null,val adjustmentApprovalId:String?=null,val adjustmentDelta:String?=null,
    val adjustmentExpectedQuantity:String?=null,val adjustmentCountedQuantity:String?=null,val adjustmentJournalId:String?=null)
@Serializable data class FinanceStockCostCoverageCountDto(val costState:String,val movementCount:Long)
@Serializable data class FinanceStockCostCoveragePageDto(val organizationId:String,val offset:Int,val hasMore:Boolean,
    val counts:List<FinanceStockCostCoverageCountDto>,val records:List<FinanceStockCostCoverageRowDto>,val isClosingValuation:Boolean=false)
internal val knownStockCostStates=setOf("OPENING_VALUED","PURCHASE_VALUED","COST_FLOW_ALLOCATED","CONSUMPTION_COST_ALLOCATED","CONSUMPTION_COST_POSTED","SHORTAGE_COST_ALLOCATED","SHORTAGE_COST_POSTED","SURPLUS_COST_POSTED","SUPPLIER_RETURN_CREDIT_POSTED",
    "SUPPLIER_RETURN_COST_SETTLED","SUPPLIER_REPLACEMENT_COST_TRANSFERRED","SUPPLIER_DISPATCH_LOSS_POSTED")
internal val stockCostStates=knownStockCostStates+setOf("OPENING_COST_REQUIRED","PURCHASE_COST_REQUIRED","OTHER_RECEIPT_COST_REQUIRED",
    "CARRYING_ALLOCATION_REQUIRED","CONSUMPTION_COST_REQUIRED","ADJUSTMENT_COST_REQUIRED","UNSUPPORTED_MOVEMENT","COST_FLOW_SOURCE_CHANGED","SHORTAGE_COST_REQUIRED","SURPLUS_VALUATION_REQUIRED","ADJUSTMENT_SOURCE_UNVERIFIED",
    "SUPPLIER_REPLACEMENT_COST_REQUIRED")
internal fun stocktakeCoverageSourceValid(r:FinanceStockCostCoverageRowDto):Boolean{
    val sourceFields=listOf(r.adjustmentId,r.adjustmentApprovalId,r.adjustmentDelta,r.adjustmentExpectedQuantity,r.adjustmentCountedQuantity)
    val needsSource=r.costState in setOf("SHORTAGE_COST_REQUIRED","SHORTAGE_COST_ALLOCATED","SHORTAGE_COST_POSTED","SURPLUS_VALUATION_REQUIRED","SURPLUS_COST_POSTED")||
        (r.movementType=="ADJUSTMENT"&&r.costState=="COST_FLOW_SOURCE_CHANGED")
    if(!needsSource)return sourceFields.all{it==null}
    if(r.movementType!="ADJUSTMENT"||r.adjustmentId?.let(::financeLookupIdIsUuid)!=true||
        r.adjustmentApprovalId?.let(::financeLookupIdIsUuid)!=true)return false
    val delta=r.adjustmentDelta?:return false
    val expected=r.adjustmentExpectedQuantity?:return false
    val counted=r.adjustmentCountedQuantity?:return false
    val unsigned=delta.removePrefix("-")
    val amount=settlementCanonicalAmount(unsigned)?:return false
    if(amount!=settlementCanonicalAmount(r.quantity))return false
    val number=Regex("[0-9]{1,14}([.][0-9]{1,6})?")
    if(!expected.matches(number)||!counted.matches(number))return false
    // Exact six-decimal quantities, never floating-point. 20-digit scaled
    // quantities can exceed Long; compare normalized digit strings.
    fun scaled(v:String):String{
        val parts=v.split('.')
        return (parts[0]+parts.getOrElse(1){""}.padEnd(6,'0')).trimStart('0').ifEmpty{"0"}
    }
    fun add(a:String,b:String):String{
        val len=maxOf(a.length,b.length)
        val x=a.padStart(len,'0');val y=b.padStart(len,'0')
        var carry=0
        val result=StringBuilder()
        for(i in len-1 downTo 0){
            val sum=x[i].digitToInt()+y[i].digitToInt()+carry
            result.append(sum%10);carry=sum/10
        }
        if(carry!=0)result.append(carry)
        return result.reverse().toString().trimStart('0').ifEmpty{"0"}
    }
    return if(delta.startsWith("-"))r.costState !in setOf("SURPLUS_VALUATION_REQUIRED","SURPLUS_COST_POSTED")&&
        r.fromLocationCode!=null&&r.toLocationCode==null&&add(scaled(counted),scaled(unsigned))==scaled(expected)
    else r.costState in setOf("SURPLUS_VALUATION_REQUIRED","SURPLUS_COST_POSTED")&&r.fromLocationCode==null&&r.toLocationCode!=null&&
        add(scaled(expected),scaled(unsigned))==scaled(counted)
}

internal fun financeStockCoverageMatches(page:FinanceStockCostCoveragePageDto,org:String,offset:Int):Boolean {
    if(!page.organizationId.equals(org,true)||page.offset!=offset||page.isClosingValuation||page.records.size>50||
        page.counts.size>stockCostStates.size||page.counts.map{it.costState}.distinct().size!=page.counts.size||
        page.counts.any{it.costState !in stockCostStates||it.movementCount<=0}||
        page.records.map{it.movementId.lowercase()}.distinct().size!=page.records.size)return false
    if(page.records.groupBy{it.costState}.any{(state,rows)->(page.counts.singleOrNull{it.costState==state}?.movementCount?:0)<rows.size})return false
    return page.records.all{r->
        val valued=r.costState in knownStockCostStates
        if(!stocktakeCoverageSourceValid(r))return@all false
        financeLookupIdIsUuid(r.movementId)&&financeLookupIdIsUuid(r.stockItemId)&&r.itemCode.isNotBlank()&&r.itemName.isNotBlank()&&
        r.movementType.isNotBlank()&&r.costState in stockCostStates&&r.unit.isNotBlank()&&financeValidCalendarDate(r.occurredOn)&&
        r.quantity.matches(Regex("[0-9]{1,14}([.][0-9]{1,6})?"))&&r.quantity.any{it in '1'..'9'}&&
        listOfNotNull(r.projectId,r.siteId,r.workOrderId,r.purchaseOrderId,r.consumptionJournalId,r.adjustmentJournalId).all(::financeLookupIdIsUuid)&&
        (if(r.costState in setOf("SHORTAGE_COST_POSTED","SURPLUS_COST_POSTED"))r.adjustmentJournalId!=null else if(r.costState=="COST_FLOW_SOURCE_CHANGED")r.adjustmentJournalId==null||r.movementType=="ADJUSTMENT" else r.adjustmentJournalId==null)&&
        (if(r.costState=="CONSUMPTION_COST_POSTED")r.consumptionJournalId!=null else if(r.costState=="COST_FLOW_SOURCE_CHANGED")r.consumptionJournalId==null||r.movementType=="CONSUME" else r.consumptionJournalId==null)&&
        (if(valued)r.currency?.matches(Regex("[A-Z]{3}"))==true&&
            r.carryingAmount?.let{settlementCanonicalAmount(it)!=null}==true&&
            r.inventoryAccountId?.let(::financeLookupIdIsUuid)==true&&r.journalId?.let(::financeLookupIdIsUuid)==true&&
            !r.sourceReference.isNullOrBlank()&&
            (when(r.costState){
                "OPENING_VALUED"->r.movementType=="INITIALIZE_OPENING"&&r.flowId==null&&r.sourceMovementId==null
                "SUPPLIER_RETURN_CREDIT_POSTED","SUPPLIER_RETURN_COST_SETTLED","SUPPLIER_DISPATCH_LOSS_POSTED"->r.movementType=="SUPPLIER_RETURN"&&r.flowId==null&&r.sourceMovementId?.let(::financeLookupIdIsUuid)==true
                "SUPPLIER_REPLACEMENT_COST_TRANSFERRED"->r.movementType=="RECEIVE"&&r.purchaseOrderId==null&&
                    r.flowId?.let(::financeLookupIdIsUuid)==true&&r.sourceMovementId?.let(::financeLookupIdIsUuid)==true&&r.sourceMovementId!=r.movementId
                "PURCHASE_VALUED"->r.movementType=="RECEIVE"&&r.purchaseOrderId!=null&&r.flowId==null&&r.sourceMovementId==null
                "SURPLUS_COST_POSTED"->r.movementType=="ADJUSTMENT"&&r.flowId==null&&r.sourceMovementId==null&&r.adjustmentDelta?.startsWith("-")==false&&r.journalId==r.adjustmentJournalId
                "COST_FLOW_ALLOCATED","CONSUMPTION_COST_ALLOCATED","CONSUMPTION_COST_POSTED","SHORTAGE_COST_ALLOCATED","SHORTAGE_COST_POSTED"->r.flowId?.let(::financeLookupIdIsUuid)==true&&
                    r.sourceMovementId?.let(::financeLookupIdIsUuid)==true&&r.sourceMovementId!=r.movementId&&
                    (if(r.costState in setOf("CONSUMPTION_COST_ALLOCATED","CONSUMPTION_COST_POSTED"))r.movementType=="CONSUME"&&r.projectId!=null&&r.workOrderId!=null
                     else if(r.costState in setOf("SHORTAGE_COST_ALLOCATED","SHORTAGE_COST_POSTED"))r.movementType=="ADJUSTMENT"&&r.adjustmentDelta?.startsWith("-")==true
                     else r.movementType in setOf("TRANSFER","ISSUE","RETURN"))
                else->false
            })
        else r.currency==null&&r.carryingAmount==null&&r.inventoryAccountId==null&&r.journalId==null&&r.sourceReference==null&&r.sourceMovementId==null&&
            (r.costState!="SUPPLIER_REPLACEMENT_COST_REQUIRED"||(r.movementType=="RECEIVE"&&r.purchaseOrderId==null))&&
            (if(r.costState=="COST_FLOW_SOURCE_CHANGED")r.flowId?.let(::financeLookupIdIsUuid)==true else r.flowId==null))
    }
}

@Serializable data class FinanceStockFlowCandidateDto(val organizationId:String,val movementId:String,val sourceMovementId:String,
    val rootMovementId:String,val rootJournalId:String,val stockItemId:String,val movementType:String,val unit:String,
    val quantity:String,val amount:String,val currency:String,val inventoryAccountId:String,
    val rootQuantity:String,val rootAmount:String,val sourceQuantity:String,val sourceAmount:String)
@Serializable data class FinanceStockFlowInputDto(val operationId:String,val source:FinanceStockFlowCandidateDto,val authorizationReference:String)
@Serializable data class FinanceStockFlowReceiptDto(val organizationId:String,val operationId:String,val flowId:String,val movementId:String,
    val sourceMovementId:String,val amount:String,val currency:String,val replayed:Boolean,val journalPosted:Boolean=false)
internal fun stockFlowCandidateMatches(s:FinanceStockFlowCandidateDto,org:String,r:FinanceStockCostCoverageRowDto):Boolean=
    s.organizationId==org&&s.movementId==r.movementId&&s.stockItemId==r.stockItemId&&s.movementType==r.movementType&&s.unit==r.unit&&
    (s.movementType in setOf("TRANSFER","ISSUE","RETURN","CONSUME")||
        (s.movementType=="RECEIVE"&&r.costState=="SUPPLIER_REPLACEMENT_COST_REQUIRED"&&r.purchaseOrderId==null)||
        (s.movementType=="ADJUSTMENT"&&r.costState=="SHORTAGE_COST_REQUIRED"&&stocktakeCoverageSourceValid(r)))&&s.sourceMovementId!=s.movementId&&
    listOf(s.movementId,s.sourceMovementId,s.rootMovementId,s.rootJournalId,s.stockItemId,s.inventoryAccountId).all(::financeLookupIdIsUuid)&&
    s.currency.matches(Regex("[A-Z]{3}"))&&
    listOf(s.quantity,s.amount,s.rootQuantity,s.rootAmount,s.sourceQuantity,s.sourceAmount).all{settlementCanonicalAmount(it)!=null}&&
    settlementCanonicalAmount(s.quantity)==settlementCanonicalAmount(r.quantity)
internal fun stockFlowReceiptMatches(input:FinanceStockFlowInputDto,r:FinanceStockFlowReceiptDto):Boolean=
    !r.journalPosted&&r.organizationId==input.source.organizationId&&r.operationId==input.operationId&&
    r.movementId==input.source.movementId&&r.sourceMovementId==input.source.sourceMovementId&&financeLookupIdIsUuid(r.flowId)&&
    r.currency==input.source.currency&&settlementCanonicalAmount(r.amount)==settlementCanonicalAmount(input.source.amount)
internal fun stockFlowReferenceValid(ref:String)=ref.length in 8..160&&ref==ref.trim()&&ref.none{it.code<32||it.code==127}

@Serializable data class StockConsumptionBasisDto(val organizationId:String,val flowId:String,val movementId:String,val rootJournalId:String,
    val projectId:String,val siteId:String,val workOrderId:String,val itemCode:String,val itemName:String,
    val quantity:String,val unit:String,val amount:String,val currency:String,val inventoryAccountId:String,val inventoryAccountName:String,
    val occurredOn:String,val sourceReference:String)
@Serializable data class StockConsumptionProposalDto(val id:String,val basis:StockConsumptionBasisDto,val periodId:String,
    val expenseAccountId:String,val expenseAccountName:String,val treatmentReference:String,val preparedBy:String,
    val subjectVersion:Long,val policyKey:String,val policyVersion:Int)
@Serializable data class StockConsumptionPrepareDto(val operationId:String,val basis:StockConsumptionBasisDto,val periodId:String,
    val expenseAccountId:String,val treatmentReference:String)
@Serializable data class StockConsumptionReviewCommandDto(val operationId:String)
@Serializable data class StockConsumptionWorkDto(val basis:StockConsumptionBasisDto,val period:FinanceDeskPeriodDto?=null,
    val expenseChoices:List<FinanceSettlementAccountChoiceDto>,val hasMoreExpenseChoices:Boolean,
    val proposal:StockConsumptionProposalDto?=null,val state:String,val approvalRequestId:String?=null,val journalId:String?=null)
@Serializable data class StockConsumptionReviewDetailDto(val approvalRequestId:String,val proposal:StockConsumptionProposalDto)
internal fun stockConsumptionReferenceValid(ref:String)=ref.length in 8..240&&ref==ref.trim()&&ref.none{it.code<32||it.code==127}
internal fun stockConsumptionBasisValid(b:StockConsumptionBasisDto):Boolean=
    listOf(b.organizationId,b.flowId,b.movementId,b.rootJournalId,b.projectId,b.siteId,b.workOrderId,b.inventoryAccountId).all(::financeLookupIdIsUuid)&&
    b.itemCode.isNotBlank()&&b.itemName.isNotBlank()&&b.unit.isNotBlank()&&b.inventoryAccountName.isNotBlank()&&b.sourceReference.isNotBlank()&&
    settlementCanonicalAmount(b.quantity)!=null&&settlementCanonicalAmount(b.amount)!=null&&b.currency.matches(Regex("[A-Z]{3}"))&&financeValidCalendarDate(b.occurredOn)
internal fun stockConsumptionProposalValid(p:StockConsumptionProposalDto)=stockConsumptionBasisValid(p.basis)&&
    listOf(p.id,p.periodId,p.expenseAccountId,p.preparedBy).all(::financeLookupIdIsUuid)&&p.expenseAccountId!=p.basis.inventoryAccountId&&
    p.expenseAccountName.isNotBlank()&&stockConsumptionReferenceValid(p.treatmentReference)&&p.subjectVersion>0&&p.policyVersion>0&&
    p.policyKey.matches(Regex("[A-Z][A-Z0-9_]{2,79}"))
internal fun stockConsumptionWorkMatches(w:StockConsumptionWorkDto,org:String,flow:String):Boolean{
    if(!stockConsumptionBasisValid(w.basis)||w.basis.organizationId!=org||w.basis.flowId!=flow||
        w.state !in setOf("AVAILABLE","BLOCKED","PREPARED","PENDING","APPROVED","REJECTED","CHANGE_REQUESTED","SUPERSEDED","STALE","POSTED"))return false
    if(w.proposal!=null&&(!stockConsumptionProposalValid(w.proposal)||w.proposal.basis!=w.basis))return false
    if(w.period!=null&&(!financeLookupIdIsUuid(w.period.id)||w.period.state!="OPEN"||
        !financeValidCalendarDate(w.period.dateStart)||!financeValidCalendarDate(w.period.dateEnd)||
        w.basis.occurredOn !in w.period.dateStart..w.period.dateEnd))return false
    if(w.expenseChoices.size>100||w.expenseChoices.map{it.id}.distinct().size!=w.expenseChoices.size||
        w.expenseChoices.any{!financeLookupIdIsUuid(it.id)||it.accountKind!="EXPENSE"||it.id==w.basis.inventoryAccountId||it.code.isBlank()||it.name.isBlank()})return false
    if(w.state!="AVAILABLE"&&(w.expenseChoices.isNotEmpty()||w.hasMoreExpenseChoices))return false
    if(w.state=="AVAILABLE"&&(w.period==null||w.proposal!=null))return false
    if(w.state in setOf("PREPARED","PENDING","APPROVED","REJECTED","CHANGE_REQUESTED","SUPERSEDED")&&w.proposal==null)return false
    if((w.state=="POSTED")!=(w.journalId!=null)||w.journalId?.let{!financeLookupIdIsUuid(it)}==true)return false
    if(w.state in setOf("PENDING","APPROVED","REJECTED","CHANGE_REQUESTED","SUPERSEDED")&&w.approvalRequestId?.let(::financeLookupIdIsUuid)!=true)return false
    return w.approvalRequestId==null||financeLookupIdIsUuid(w.approvalRequestId)
}
internal fun stockConsumptionReviewMatches(r:StockConsumptionReviewDetailDto,a:com.hiltech.shared.core.approval.ApprovalRequestDto)=
    a.subjectType=="FINANCE_STOCK_CONSUMPTION"&&a.state=="PENDING"&&r.approvalRequestId==a.approvalRequestId&&
    stockConsumptionProposalValid(r.proposal)&&r.proposal.id==a.subjectId&&r.proposal.subjectVersion==a.subjectVersion&&
    r.proposal.policyKey==a.policyKey&&r.proposal.policyVersion==a.policyVersion

@Serializable data class StocktakeShortageBasisDto(val organizationId:String,val adjustmentId:String,val movementId:String,val flowId:String,
    val physicalApprovalId:String,val stockItemId:String,val storageLocationId:String,val appliedBy:String,
    val rootJournalId:String,val itemCode:String,val itemName:String,val expectedQuantity:String,val countedQuantity:String,
    val deltaQuantity:String,val unit:String,val amount:String,val currency:String,val inventoryAccountId:String,
    val inventoryAccountName:String,val occurredOn:String,val sourceReference:String)
@Serializable data class StocktakeShortageProposalDto(val id:String,val basis:StocktakeShortageBasisDto,val periodId:String,
    val expenseAccountId:String,val expenseAccountName:String,val treatmentReference:String,val preparedBy:String,
    val subjectVersion:Long,val policyKey:String,val policyVersion:Int)
@Serializable data class StocktakeShortagePrepareDto(val operationId:String,val basis:StocktakeShortageBasisDto,val periodId:String,
    val expenseAccountId:String,val treatmentReference:String)
@Serializable data class StocktakeShortageReviewCommandDto(val operationId:String)
@Serializable data class StocktakeShortageWorkDto(val basis:StocktakeShortageBasisDto,val period:FinanceDeskPeriodDto?=null,
    val expenseChoices:List<FinanceSettlementAccountChoiceDto>,val hasMoreExpenseChoices:Boolean,
    val proposal:StocktakeShortageProposalDto?=null,val state:String,val approvalRequestId:String?=null,val journalId:String?=null)
@Serializable data class StocktakeShortageReviewDetailDto(val approvalRequestId:String,val proposal:StocktakeShortageProposalDto)
internal fun stocktakeShortageReferenceValid(ref:String)=ref.length in 8..240&&ref==ref.trim()&&ref.none{it.code<32||it.code==127}
private fun stocktakeShortageQuantity(v:String?):String? {
    if(v==null||!v.matches(Regex("[0-9]{1,14}([.][0-9]{1,6})?")))return null
    val parts=v.split('.')
    return (parts[0]+parts.getOrElse(1){""}.padEnd(6,'0')).trimStart('0').ifEmpty{"0"}
}
internal fun stocktakeShortageBasisValid(b:StocktakeShortageBasisDto):Boolean=
    listOf(b.organizationId,b.adjustmentId,b.movementId,b.flowId,b.physicalApprovalId,b.stockItemId,b.storageLocationId,
        b.appliedBy,b.rootJournalId,b.inventoryAccountId).all(::financeLookupIdIsUuid)&&
    b.itemCode.isNotBlank()&&b.itemName.isNotBlank()&&b.unit.isNotBlank()&&b.inventoryAccountName.isNotBlank()&&
    stocktakeShortageReferenceValid(b.sourceReference)&&settlementCanonicalAmount(b.amount)!=null&&
    b.currency.matches(Regex("[A-Z]{3}"))&&financeValidCalendarDate(b.occurredOn)&&b.deltaQuantity.startsWith("-")&&
    stocktakeCoverageSourceValid(FinanceStockCostCoverageRowDto(b.movementId,b.stockItemId,b.itemCode,b.itemName,
        "ADJUSTMENT",b.deltaQuantity.removePrefix("-"),b.unit,b.occurredOn,"SHORTAGE_COST_ALLOCATED",
        fromLocationCode=b.storageLocationId,adjustmentId=b.adjustmentId,adjustmentApprovalId=b.physicalApprovalId,
        adjustmentDelta=b.deltaQuantity,adjustmentExpectedQuantity=b.expectedQuantity,adjustmentCountedQuantity=b.countedQuantity))
internal fun stocktakeShortageRowMatches(b:StocktakeShortageBasisDto,org:String,r:FinanceStockCostCoverageRowDto):Boolean=
    stocktakeShortageBasisValid(b)&&stocktakeCoverageSourceValid(r)&&r.costState=="SHORTAGE_COST_ALLOCATED"&&
    b.organizationId==org&&b.adjustmentId==r.adjustmentId&&b.physicalApprovalId==r.adjustmentApprovalId&&
    b.movementId==r.movementId&&b.flowId==r.flowId&&b.stockItemId==r.stockItemId&&b.itemCode==r.itemCode&&
    b.itemName==r.itemName&&b.unit==r.unit&&b.occurredOn==r.occurredOn&&b.rootJournalId==r.journalId&&
    b.inventoryAccountId==r.inventoryAccountId&&b.sourceReference==r.sourceReference&&b.currency==r.currency&&
    r.adjustmentDelta?.startsWith("-")==true&&
    settlementCanonicalAmount(b.deltaQuantity.removePrefix("-"))==r.adjustmentDelta?.removePrefix("-")?.let(::settlementCanonicalAmount)&&
    stocktakeShortageQuantity(b.expectedQuantity)==stocktakeShortageQuantity(r.adjustmentExpectedQuantity)&&
    stocktakeShortageQuantity(b.countedQuantity)==stocktakeShortageQuantity(r.adjustmentCountedQuantity)&&
    settlementCanonicalAmount(b.amount)==r.carryingAmount?.let(::settlementCanonicalAmount)
internal fun stocktakeShortageProposalValid(p:StocktakeShortageProposalDto)=stocktakeShortageBasisValid(p.basis)&&
    listOf(p.id,p.periodId,p.expenseAccountId,p.preparedBy).all(::financeLookupIdIsUuid)&&p.expenseAccountId!=p.basis.inventoryAccountId&&p.preparedBy!=p.basis.appliedBy&&
    p.expenseAccountName.isNotBlank()&&stocktakeShortageReferenceValid(p.treatmentReference)&&p.subjectVersion>0&&p.policyVersion>0&&
    p.policyKey.matches(Regex("[A-Z][A-Z0-9_]{2,79}"))
internal fun stocktakeShortageWorkMatches(w:StocktakeShortageWorkDto,org:String,adjustment:String):Boolean{
    if(!stocktakeShortageBasisValid(w.basis)||w.basis.organizationId!=org||w.basis.adjustmentId!=adjustment||
        w.state !in setOf("AVAILABLE","BLOCKED","PREPARED","PENDING","APPROVED","REJECTED","CHANGE_REQUESTED","SUPERSEDED","STALE","POSTED"))return false
    if(w.proposal!=null&&(!stocktakeShortageProposalValid(w.proposal)||w.proposal.basis!=w.basis))return false
    if(w.period!=null&&(!financeLookupIdIsUuid(w.period.id)||w.period.state!="OPEN"||
        !financeValidCalendarDate(w.period.dateStart)||!financeValidCalendarDate(w.period.dateEnd)||
        w.basis.occurredOn !in w.period.dateStart..w.period.dateEnd))return false
    if(w.expenseChoices.size>100||w.expenseChoices.map{it.id}.distinct().size!=w.expenseChoices.size||
        w.expenseChoices.any{!financeLookupIdIsUuid(it.id)||it.accountKind!="EXPENSE"||it.id==w.basis.inventoryAccountId||it.code.isBlank()||it.name.isBlank()})return false
    if(w.state!="AVAILABLE"&&(w.expenseChoices.isNotEmpty()||w.hasMoreExpenseChoices))return false
    if(w.state=="AVAILABLE"&&(w.period==null||w.proposal!=null))return false
    if(w.state in setOf("PREPARED","PENDING","APPROVED","REJECTED","CHANGE_REQUESTED","SUPERSEDED")&&w.proposal==null)return false
    if((w.state=="POSTED")!=(w.journalId!=null)||w.journalId?.let{!financeLookupIdIsUuid(it)}==true)return false
    if(w.state in setOf("PENDING","APPROVED","REJECTED","CHANGE_REQUESTED","SUPERSEDED")&&w.approvalRequestId?.let(::financeLookupIdIsUuid)!=true)return false
    return w.approvalRequestId==null||financeLookupIdIsUuid(w.approvalRequestId)
}
internal fun stocktakeShortageReviewMatches(r:StocktakeShortageReviewDetailDto,a:com.hiltech.shared.core.approval.ApprovalRequestDto)=
    a.subjectType=="FINANCE_STOCKTAKE_POSTING"&&a.state=="PENDING"&&r.approvalRequestId==a.approvalRequestId&&
    stocktakeShortageProposalValid(r.proposal)&&r.proposal.id==a.subjectId&&r.proposal.subjectVersion==a.subjectVersion&&
    r.proposal.policyKey==a.policyKey&&r.proposal.policyVersion==a.policyVersion

@Serializable data class StocktakeSurplusBasisDto(val organizationId:String,val adjustmentId:String,val movementId:String,val physicalApprovalId:String,
    val stockItemId:String,val storageLocationId:String,val appliedBy:String,val itemCode:String,val itemName:String,
    val expectedQuantity:String,val countedQuantity:String,val deltaQuantity:String,val unit:String,val occurredOn:String)
@Serializable data class StocktakeSurplusPrepareDto(val operationId:String,val basis:StocktakeSurplusBasisDto,val periodId:String,val amount:String,
    val currency:String,val inventoryAccountId:String,val incomeAccountId:String,val valuationReference:String,
    val treatmentReference:String,val evidenceId:String,val evidenceSha256:String)
@Serializable data class StocktakeSurplusProposalDto(val id:String,val basis:StocktakeSurplusBasisDto,val periodId:String,val amount:String,
    val currency:String,val inventoryAccountId:String,val inventoryAccountName:String,val incomeAccountId:String,val incomeAccountName:String,
    val valuationReference:String,val treatmentReference:String,val evidenceId:String,val evidenceSha256:String,
    val preparedBy:String,val subjectVersion:Long,val policyKey:String,val policyVersion:Int)
@Serializable data class StocktakeSurplusWorkDto(val basis:StocktakeSurplusBasisDto,val currency:String,val period:FinanceDeskPeriodDto?=null,
    val inventoryChoices:List<FinanceSettlementAccountChoiceDto>,val incomeChoices:List<FinanceSettlementAccountChoiceDto>,
    val hasMoreInventoryChoices:Boolean,val hasMoreIncomeChoices:Boolean,val proposal:StocktakeSurplusProposalDto?=null,
    val state:String,val approvalRequestId:String?=null,val journalId:String?=null)
@Serializable data class StocktakeSurplusReviewDetailDto(val approvalRequestId:String,val proposal:StocktakeSurplusProposalDto,val contentType:String,val sizeBytes:Long)
@Serializable data class StocktakeSurplusReviewDocumentDto(val approvalRequestId:String,val subjectVersion:Long,val evidenceId:String,val sha256:String,
    val contentType:String,val sizeBytes:Long,val base64:String)

internal fun stocktakeSurplusBasisValid(b:StocktakeSurplusBasisDto):Boolean=
    listOf(b.organizationId,b.adjustmentId,b.movementId,b.physicalApprovalId,b.stockItemId,b.storageLocationId,b.appliedBy).all(::financeLookupIdIsUuid)&&
    b.itemCode.isNotBlank()&&b.itemName.isNotBlank()&&b.unit.isNotBlank()&&financeValidCalendarDate(b.occurredOn)&&
    !b.deltaQuantity.startsWith("-")&&settlementCanonicalAmount(b.deltaQuantity)!=null&&
    stocktakeCoverageSourceValid(FinanceStockCostCoverageRowDto(b.movementId,b.stockItemId,b.itemCode,b.itemName,"ADJUSTMENT",b.deltaQuantity,b.unit,b.occurredOn,
        "SURPLUS_VALUATION_REQUIRED",toLocationCode=b.storageLocationId,adjustmentId=b.adjustmentId,adjustmentApprovalId=b.physicalApprovalId,
        adjustmentDelta=b.deltaQuantity,adjustmentExpectedQuantity=b.expectedQuantity,adjustmentCountedQuantity=b.countedQuantity))
internal fun stocktakeSurplusRowMatches(b:StocktakeSurplusBasisDto,org:String,r:FinanceStockCostCoverageRowDto):Boolean=
    stocktakeSurplusBasisValid(b)&&stocktakeCoverageSourceValid(r)&&r.costState=="SURPLUS_VALUATION_REQUIRED"&&
    b.organizationId==org&&b.adjustmentId==r.adjustmentId&&b.physicalApprovalId==r.adjustmentApprovalId&&b.movementId==r.movementId&&
    b.stockItemId==r.stockItemId&&b.itemCode==r.itemCode&&b.itemName==r.itemName&&b.unit==r.unit&&b.occurredOn==r.occurredOn&&
    settlementCanonicalAmount(b.deltaQuantity)==r.adjustmentDelta?.let(::settlementCanonicalAmount)&&
    stocktakeShortageQuantity(b.expectedQuantity)==stocktakeShortageQuantity(r.adjustmentExpectedQuantity)&&
    stocktakeShortageQuantity(b.countedQuantity)==stocktakeShortageQuantity(r.adjustmentCountedQuantity)
internal fun stocktakeSurplusPrepareValid(p:StocktakeSurplusPrepareDto):Boolean=
    stocktakeSurplusBasisValid(p.basis)&&listOf(p.operationId,p.periodId,p.inventoryAccountId,p.incomeAccountId,p.evidenceId).all(::financeLookupIdIsUuid)&&
    p.inventoryAccountId!=p.incomeAccountId&&settlementCanonicalAmount(p.amount)!=null&&p.currency.matches(Regex("[A-Z]{3}"))&&
    stocktakeShortageReferenceValid(p.valuationReference)&&stocktakeShortageReferenceValid(p.treatmentReference)&&p.evidenceSha256.matches(Regex("[a-f0-9]{64}"))
internal fun stocktakeSurplusProposalValid(p:StocktakeSurplusProposalDto):Boolean=
    stocktakeSurplusPrepareValid(StocktakeSurplusPrepareDto(p.id,p.basis,p.periodId,p.amount,p.currency,p.inventoryAccountId,p.incomeAccountId,
        p.valuationReference,p.treatmentReference,p.evidenceId,p.evidenceSha256))&&
    financeLookupIdIsUuid(p.preparedBy)&&p.preparedBy!=p.basis.appliedBy&&p.inventoryAccountName.isNotBlank()&&p.incomeAccountName.isNotBlank()&&
    p.subjectVersion>0&&p.policyVersion>0&&p.policyKey.matches(Regex("[A-Z][A-Z0-9_]{2,79}"))
internal fun stocktakeSurplusWorkMatches(w:StocktakeSurplusWorkDto,org:String,adjustment:String):Boolean{
    if(!stocktakeSurplusBasisValid(w.basis)||w.basis.organizationId!=org||w.basis.adjustmentId!=adjustment||!w.currency.matches(Regex("[A-Z]{3}"))||
        w.state !in setOf("AVAILABLE","BLOCKED","PREPARED","PENDING","APPROVED","REJECTED","CHANGE_REQUESTED","SUPERSEDED","STALE","POSTED"))return false
    if(w.proposal!=null&&(!stocktakeSurplusProposalValid(w.proposal)||w.proposal.basis!=w.basis||w.proposal.currency!=w.currency))return false
    if(w.period!=null&&(!financeLookupIdIsUuid(w.period.id)||w.period.state!="OPEN"||
        !financeValidCalendarDate(w.period.dateStart)||!financeValidCalendarDate(w.period.dateEnd)||w.basis.occurredOn !in w.period.dateStart..w.period.dateEnd))return false
    fun choices(rows:List<FinanceSettlementAccountChoiceDto>,kind:String)=rows.size<=100&&rows.map{it.id}.distinct().size==rows.size&&
        rows.all{financeLookupIdIsUuid(it.id)&&it.accountKind==kind&&it.code.isNotBlank()&&it.name.isNotBlank()}
    if(!choices(w.inventoryChoices,"INVENTORY_ASSET")||!choices(w.incomeChoices,"OTHER_INCOME"))return false
    if(w.state!="AVAILABLE"&&(w.inventoryChoices.isNotEmpty()||w.incomeChoices.isNotEmpty()||w.hasMoreInventoryChoices||w.hasMoreIncomeChoices))return false
    if(w.state=="AVAILABLE"&&(w.period==null||w.proposal!=null))return false
    if(w.state in setOf("PREPARED","PENDING","APPROVED","REJECTED","CHANGE_REQUESTED","SUPERSEDED")&&w.proposal==null)return false
    if((w.state=="POSTED")!=(w.journalId!=null)||w.journalId?.let{!financeLookupIdIsUuid(it)}==true)return false
    if(w.state in setOf("PENDING","APPROVED","REJECTED","CHANGE_REQUESTED","SUPERSEDED")&&w.approvalRequestId?.let(::financeLookupIdIsUuid)!=true)return false
    return w.approvalRequestId==null||financeLookupIdIsUuid(w.approvalRequestId)
}
internal fun stocktakeSurplusPreparedMatches(p:StocktakeSurplusProposalDto,i:StocktakeSurplusPrepareDto):Boolean=
    stocktakeSurplusProposalValid(p)&&p.basis==i.basis&&p.periodId==i.periodId&&settlementCanonicalAmount(p.amount)==settlementCanonicalAmount(i.amount)&&
    p.currency==i.currency&&p.inventoryAccountId==i.inventoryAccountId&&p.incomeAccountId==i.incomeAccountId&&
    p.valuationReference==i.valuationReference&&p.treatmentReference==i.treatmentReference&&p.evidenceId==i.evidenceId&&p.evidenceSha256==i.evidenceSha256
internal fun stocktakeSurplusReviewMatches(d:StocktakeSurplusReviewDetailDto,a:com.hiltech.shared.core.approval.ApprovalRequestDto):Boolean=
    a.subjectType=="FINANCE_STOCKTAKE_POSTING"&&a.state=="PENDING"&&d.approvalRequestId==a.approvalRequestId&&
    financeLookupIdIsUuid(d.approvalRequestId)&&stocktakeSurplusProposalValid(d.proposal)&&d.proposal.id==a.subjectId&&
    d.proposal.subjectVersion==a.subjectVersion&&d.proposal.policyKey==a.policyKey&&d.proposal.policyVersion==a.policyVersion&&
    d.contentType in setOf("application/pdf","image/png","image/jpeg")&&d.sizeBytes in 1L..10485760L
internal fun stocktakeSurplusDocumentMatches(d:StocktakeSurplusReviewDetailDto,f:StocktakeSurplusReviewDocumentDto):Boolean=
    f.approvalRequestId==d.approvalRequestId&&f.subjectVersion==d.proposal.subjectVersion&&f.evidenceId==d.proposal.evidenceId&&
    f.sha256==d.proposal.evidenceSha256&&f.contentType==d.contentType&&f.sizeBytes==d.sizeBytes&&
    f.base64.length.toLong()==((f.sizeBytes+2)/3)*4

class FinanceAccountingDeskApiClient(internal val api:HiltechApiClient,
    private val json:Json=Json { ignoreUnknownKeys=true; explicitNulls=false }) {
    private fun path(org:String):String {
        require(financeLookupIdIsUuid(org))
        return "/v1/finance/organizations/$org/accounting-desk"
    }
    private fun consumptionPath(org:String,flow:String):String{
        require(financeLookupIdIsUuid(org)&&financeLookupIdIsUuid(flow))
        return "/v1/finance/organizations/"+org+"/stock-consumption/"+flow
    }
    suspend fun stockConsumptionWork(org:String,flow:String,installation:String):StockConsumptionWorkDto=
        api.request(HttpMethod.Get,consumptionPath(org,flow),HiltechRequestOptions(installation),
            decode={json.decodeFromString(StockConsumptionWorkDto.serializer(),it)}).also{check(stockConsumptionWorkMatches(it,org,flow))}
    suspend fun prepareStockConsumption(org:String,input:StockConsumptionPrepareDto,installation:String):StockConsumptionWorkDto{
        require(financeLookupIdIsUuid(input.operationId)&&stockConsumptionBasisValid(input.basis)&&input.basis.organizationId==org&&
            financeLookupIdIsUuid(input.periodId)&&financeLookupIdIsUuid(input.expenseAccountId)&&stockConsumptionReferenceValid(input.treatmentReference))
        return api.request(HttpMethod.Post,consumptionPath(org,input.basis.flowId),HiltechRequestOptions(installation,input.operationId),
            json.encodeToString(StockConsumptionPrepareDto.serializer(),input),decode={json.decodeFromString(StockConsumptionWorkDto.serializer(),it)})
            .also{w->check(stockConsumptionWorkMatches(w,org,input.basis.flowId)&&w.basis==input.basis&&
                (w.proposal?.let{it.periodId==input.periodId&&it.expenseAccountId==input.expenseAccountId&&it.treatmentReference==input.treatmentReference}==true))}
    }
    suspend fun requestStockConsumptionReview(org:String,p:StockConsumptionProposalDto,operation:String,installation:String):StockConsumptionWorkDto{
        require(stockConsumptionProposalValid(p)&&p.basis.organizationId==org&&financeLookupIdIsUuid(operation))
        return api.request(HttpMethod.Post,"/v1/finance/organizations/"+org+"/stock-consumption-proposals/"+p.id+"/request-review",
            HiltechRequestOptions(installation,operation),json.encodeToString(StockConsumptionReviewCommandDto.serializer(),StockConsumptionReviewCommandDto(operation)),
            decode={json.decodeFromString(StockConsumptionWorkDto.serializer(),it)}).also{w->
                check(stockConsumptionWorkMatches(w,org,p.basis.flowId)&&w.proposal==p&&w.state in setOf("PENDING","APPROVED","REJECTED","CHANGE_REQUESTED","SUPERSEDED"))}
    }
    suspend fun stockConsumptionReview(a:com.hiltech.shared.core.approval.ApprovalRequestDto,installation:String):StockConsumptionReviewDetailDto{
        require(financeLookupIdIsUuid(a.approvalRequestId))
        return api.request(HttpMethod.Get,"/v1/finance/stock-consumption-reviews/"+a.approvalRequestId,HiltechRequestOptions(installation),
            decode={json.decodeFromString(StockConsumptionReviewDetailDto.serializer(),it)}).also{check(stockConsumptionReviewMatches(it,a))}
    }
    private fun shortagePath(org:String,adjustment:String):String{
        require(financeLookupIdIsUuid(org)&&financeLookupIdIsUuid(adjustment))
        return "/v1/finance/organizations/"+org+"/stocktake-shortages/"+adjustment
    }
    suspend fun stocktakeShortageWork(org:String,adjustment:String,installation:String):StocktakeShortageWorkDto=
        api.request(HttpMethod.Get,shortagePath(org,adjustment),HiltechRequestOptions(installation),
            decode={json.decodeFromString(StocktakeShortageWorkDto.serializer(),it)}).also{check(stocktakeShortageWorkMatches(it,org,adjustment))}
    suspend fun prepareStocktakeShortage(org:String,input:StocktakeShortagePrepareDto,installation:String):StocktakeShortageWorkDto{
        require(financeLookupIdIsUuid(input.operationId)&&stocktakeShortageBasisValid(input.basis)&&input.basis.organizationId==org&&
            financeLookupIdIsUuid(input.periodId)&&financeLookupIdIsUuid(input.expenseAccountId)&&stocktakeShortageReferenceValid(input.treatmentReference))
        return api.request(HttpMethod.Post,shortagePath(org,input.basis.adjustmentId),HiltechRequestOptions(installation,input.operationId),
            json.encodeToString(StocktakeShortagePrepareDto.serializer(),input),decode={json.decodeFromString(StocktakeShortageWorkDto.serializer(),it)})
            .also{w->check(stocktakeShortageWorkMatches(w,org,input.basis.adjustmentId)&&w.basis==input.basis&&
                (w.proposal?.let{it.periodId==input.periodId&&it.expenseAccountId==input.expenseAccountId&&it.treatmentReference==input.treatmentReference}==true))}
    }
    suspend fun requestStocktakeShortageReview(org:String,p:StocktakeShortageProposalDto,operation:String,installation:String):StocktakeShortageWorkDto{
        require(stocktakeShortageProposalValid(p)&&p.basis.organizationId==org&&financeLookupIdIsUuid(operation))
        return api.request(HttpMethod.Post,"/v1/finance/organizations/"+org+"/stocktake-shortage-proposals/"+p.id+"/request-review",
            HiltechRequestOptions(installation,operation),json.encodeToString(StocktakeShortageReviewCommandDto.serializer(),StocktakeShortageReviewCommandDto(operation)),
            decode={json.decodeFromString(StocktakeShortageWorkDto.serializer(),it)}).also{w->
                check(stocktakeShortageWorkMatches(w,org,p.basis.adjustmentId)&&w.proposal==p&&w.state in setOf("PENDING","APPROVED","REJECTED","CHANGE_REQUESTED","SUPERSEDED"))}
    }
    suspend fun stocktakeShortageReview(a:com.hiltech.shared.core.approval.ApprovalRequestDto,installation:String):StocktakeShortageReviewDetailDto{
        require(financeLookupIdIsUuid(a.approvalRequestId))
        return api.request(HttpMethod.Get,"/v1/finance/stocktake-shortage-reviews/"+a.approvalRequestId,HiltechRequestOptions(installation),
            decode={json.decodeFromString(StocktakeShortageReviewDetailDto.serializer(),it)}).also{check(stocktakeShortageReviewMatches(it,a))}
    }
    private fun surplusPath(org:String,adjustment:String):String{
        require(financeLookupIdIsUuid(org)&&financeLookupIdIsUuid(adjustment))
        return "/v1/finance/organizations/"+org+"/stocktake-surpluses/"+adjustment
    }
    suspend fun stocktakeSurplusWork(org:String,adjustment:String,currency:String,installation:String):StocktakeSurplusWorkDto {
        require(currency.matches(Regex("[A-Z]{3}")))
        return api.request(HttpMethod.Get,surplusPath(org,adjustment)+"?currency="+currency,HiltechRequestOptions(installation),
            decode={json.decodeFromString(StocktakeSurplusWorkDto.serializer(),it)}).also{
                check(stocktakeSurplusWorkMatches(it,org,adjustment)&&(it.proposal!=null||it.currency==currency))}
    }
    suspend fun prepareStocktakeSurplus(org:String,input:StocktakeSurplusPrepareDto,installation:String):StocktakeSurplusWorkDto{
        require(input.basis.organizationId==org&&stocktakeSurplusPrepareValid(input))
        return api.request(HttpMethod.Post,surplusPath(org,input.basis.adjustmentId),HiltechRequestOptions(installation,input.operationId),
            json.encodeToString(StocktakeSurplusPrepareDto.serializer(),input),decode={json.decodeFromString(StocktakeSurplusWorkDto.serializer(),it)})
            .also{w->check(stocktakeSurplusWorkMatches(w,org,input.basis.adjustmentId)&&w.basis==input.basis&&
                w.proposal?.let{stocktakeSurplusPreparedMatches(it,input)}==true)}
    }
    suspend fun requestStocktakeSurplusReview(org:String,p:StocktakeSurplusProposalDto,operation:String,installation:String):StocktakeSurplusWorkDto{
        require(stocktakeSurplusProposalValid(p)&&p.basis.organizationId==org&&financeLookupIdIsUuid(operation))
        return api.request(HttpMethod.Post,"/v1/finance/organizations/"+org+"/stocktake-surplus-proposals/"+p.id+"/request-review",
            HiltechRequestOptions(installation,operation),json.encodeToString(StocktakeShortageReviewCommandDto.serializer(),StocktakeShortageReviewCommandDto(operation)),
            decode={json.decodeFromString(StocktakeSurplusWorkDto.serializer(),it)}).also{w->check(stocktakeSurplusWorkMatches(w,org,p.basis.adjustmentId)&&
                w.proposal==p&&w.state in setOf("PENDING","APPROVED","REJECTED","CHANGE_REQUESTED","SUPERSEDED"))}
    }
    suspend fun stocktakeSurplusReview(a:com.hiltech.shared.core.approval.ApprovalRequestDto,installation:String):StocktakeSurplusReviewDetailDto{
        require(financeLookupIdIsUuid(a.approvalRequestId))
        return api.request(HttpMethod.Get,"/v1/finance/stocktake-surplus-reviews/"+a.approvalRequestId,HiltechRequestOptions(installation),
            decode={json.decodeFromString(StocktakeSurplusReviewDetailDto.serializer(),it)}).also{check(stocktakeSurplusReviewMatches(it,a))}
    }
    suspend fun stocktakeSurplusDocument(d:StocktakeSurplusReviewDetailDto,installation:String):StocktakeSurplusReviewDocumentDto{
        require(financeLookupIdIsUuid(d.approvalRequestId))
        return api.request(HttpMethod.Get,"/v1/finance/stocktake-surplus-reviews/"+d.approvalRequestId+"/document",HiltechRequestOptions(installation),
            decode={json.decodeFromString(StocktakeSurplusReviewDocumentDto.serializer(),it)}).also{check(stocktakeSurplusDocumentMatches(d,it))}
    }
    private fun flowPath(org:String,movement:String):String{
        require(financeLookupIdIsUuid(org)&&financeLookupIdIsUuid(movement))
        return "/v1/finance/organizations/"+org+"/stock-cost-flows/"+movement
    }
    suspend fun stockFlowCandidate(org:String,row:FinanceStockCostCoverageRowDto,installation:String):FinanceStockFlowCandidateDto=
        api.request(HttpMethod.Get,flowPath(org,row.movementId),HiltechRequestOptions(installation),
            decode={json.decodeFromString(FinanceStockFlowCandidateDto.serializer(),it)}).also{check(stockFlowCandidateMatches(it,org,row))}
    suspend fun recordStockFlow(org:String,input:FinanceStockFlowInputDto,installation:String):FinanceStockFlowReceiptDto{
        require(financeLookupIdIsUuid(input.operationId)&&input.source.organizationId==org&&stockFlowReferenceValid(input.authorizationReference))
        return api.request(HttpMethod.Post,flowPath(org,input.source.movementId),HiltechRequestOptions(installation,input.operationId),
            json.encodeToString(FinanceStockFlowInputDto.serializer(),input),decode={json.decodeFromString(FinanceStockFlowReceiptDto.serializer(),it)})
            .also{check(stockFlowReceiptMatches(input,it))}
    }
    suspend fun currentStockValuation(org:String,offset:Int,installation:String):FinanceStockCurrentValuationDto {
        require(offset in 0..1_000_000)
        return api.request(HttpMethod.Get,path(org)+"/stock-current-valuation?offset="+offset,
            options=HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString(FinanceStockCurrentValuationDto.serializer(),it)}).also{
                check(financeStockCurrentValuationMatches(it,org,offset)){"FINANCE_STOCK_CURRENT_VALUATION_SCOPE_MISMATCH"}
            }
    }

    suspend fun stockCostCoverage(org:String,offset:Int,installation:String):FinanceStockCostCoveragePageDto {
        require(offset in 0..1_000_000)
        return api.request(HttpMethod.Get,path(org)+"/stock-cost-coverage?offset="+offset,
            options=HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString(FinanceStockCostCoveragePageDto.serializer(),it)}).also{
                check(financeStockCoverageMatches(it,org,offset)){"FINANCE_STOCK_COVERAGE_SCOPE_MISMATCH"}
            }
    }

    suspend fun periods(org:String,installation:String):FinanceDeskPeriodsDto {
        val result=api.request(HttpMethod.Get,path(org)+"/periods",options=HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString(FinanceDeskPeriodsDto.serializer(),it)})
        check(result.organizationId.equals(org,true) && result.records.size<=100 &&
            result.records.map { it.id.lowercase() }.distinct().size==result.records.size &&
            result.records.all { financeLookupIdIsUuid(it.id) && financeValidCalendarDate(it.dateStart) &&
                financeValidCalendarDate(it.dateEnd) && it.dateEnd>=it.dateStart && it.state in setOf("OPEN","CLOSED") })
        return result
    }

    suspend fun ledger(org:String,period:String,offset:Int,installation:String):FinanceDeskLedgerDto {
        require(financeLookupIdIsUuid(period) && offset in 0..1_000_000)
        val result=api.request(HttpMethod.Get,path(org)+"/ledger?periodId=$period&offset=$offset&includeSettlements=true&includeEmployee=true&includePayroll=true&includeOpening=true",
            options=HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString(FinanceDeskLedgerDto.serializer(),it)})
        check(financeDeskLedgerMatches(result,org,period,offset)) { "FINANCE_DESK_LEDGER_SCOPE_MISMATCH" }
        return result
    }

    suspend fun balances(org:String,period:String,installation:String):FinanceDeskBalancesDto {
        require(financeLookupIdIsUuid(period))
        return api.request(HttpMethod.Get,path(org)+"/balances?periodId=$period&includePayroll=true",
            options=HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString(FinanceDeskBalancesDto.serializer(),it)}).also {
                check(financeDeskBalancesMatches(it,org,period)){"FINANCE_DESK_BALANCE_SCOPE_MISMATCH"}
            }
    }

    internal suspend fun projectExpenseCoverage(org: String, period: String, offset: Int, installation: String): FinanceProjectExpenseCoverageDto {
        require(financeLookupIdIsUuid(period) && offset in 0..1_000_000)
        return api.request(HttpMethod.Get, path(org) + "/project-expense-coverage?periodId=$period&offset=$offset",
            options = HiltechRequestOptions(installationId = installation),
            decode = { json.decodeFromString(FinanceProjectExpenseCoverageDto.serializer(), it) }).also { result ->
            check(result.organizationId.equals(org, true) && result.periodId.equals(period, true) && result.offset == offset &&
                result.rows.size <= PROJECT_EXPENSE_COVERAGE_PAGE_SIZE &&
                result.rows.map { it.accountId.lowercase() to it.currency }.distinct().size == result.rows.size &&
                result.rows.all { row ->
                    financeLookupIdIsUuid(row.accountId) && row.accountCode.isNotBlank() && row.accountName.isNotBlank() &&
                        currency(row.currency) && row.linesNeedingAttribution >= 0 &&
                        row.attributionExceptions in 0..row.linesNeedingAttribution &&
                        listOf(row.postedDebit, row.postedCredit, row.unassignedDebit, row.unassignedCredit).all(::amount) &&
                        signedAmount(row.directCost) && signedAmount(row.distributedCost)
                }) { "FINANCE_PROJECT_EXPENSE_COVERAGE_SCOPE_MISMATCH" }
        }
    }

    suspend fun periodReadiness(
        org: String,
        period: FinanceDeskPeriodDto,
        installation: String,
    ): FinancePeriodReadinessDto {
        require(financeLookupIdIsUuid(period.id))
        return api.request(
            HttpMethod.Get,
            path(org) + "/period-readiness?periodId=${period.id}",
            options = HiltechRequestOptions(installationId = installation),
            decode = { json.decodeFromString(FinancePeriodReadinessDto.serializer(), it) },
        ).also {
            check(financePeriodReadinessMatches(it, org, period)) { "FINANCE_PERIOD_READINESS_SCOPE_MISMATCH" }
        }
    }

    suspend fun exposure(org:String,kind:String,offset:Int,installation:String):FinanceDeskExposureDto {
        require(kind in setOf("AP","AR") && offset in 0..1_000_000)
        val result=api.request(HttpMethod.Get,path(org)+"/exposure/$kind?offset=$offset",
            options=HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString(FinanceDeskExposureDto.serializer(),it)})
        check(result.organizationId.equals(org,true) && result.kind==kind && result.offset==offset &&
            !result.isBankBalance && financeValidCalendarDate(result.asOfDate) &&
            result.totals.map { it.currency }.distinct().size==result.totals.size &&
            result.totals.all { currency(it.currency) && amount(it.knownOutstanding) && amount(it.knownOverdue) &&
                it.openWithoutDueDate>=0 && it.exceptionCount>=0 && it.recordCount>=0 } &&
            result.records.size<=50 && result.records.map { it.journalId.lowercase() }.distinct().size==result.records.size &&
            result.records.all { financeLookupIdIsUuid(it.journalId) && currency(it.currency) &&
                amount(it.gross) && amount(it.allocated) &&
                (it.outstanding==null || amount(it.outstanding.removePrefix("-"))) &&
                (it.dueDate==null || financeValidCalendarDate(it.dueDate)) })
        return result
    }
}
