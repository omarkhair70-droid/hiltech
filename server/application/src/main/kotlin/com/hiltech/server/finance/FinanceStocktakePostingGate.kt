package com.hiltech.server.finance

import org.springframework.core.env.Environment
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** Current, independently reviewed source; not a second posting or physical movement. */
internal data class StocktakePostingSnapshot(
    val organizationId:UUID,val proposalId:UUID,val adjustmentId:UUID,val periodId:UUID,val preparedBy:UUID,
    val direction:String,val debitAccountId:UUID,val creditAccountId:UUID,val amount:String,val currency:String,
    val valuationReference:String,val treatmentReference:String,
){
    fun matches(actor:UUID,org:UUID,source:FinanceSettlementSource,period:FinanceDeskPeriod):Boolean=
        actor!=preparedBy&&organizationId==org&&source.sourceType=="STOCKTAKE_ADJUSTMENT"&&source.sourceKind=="ST"&&
        proposalId==source.sourceId&&periodId==period.id&&period.state=="OPEN"&&
        debitAccountId==source.debitAccountId&&creditAccountId==source.creditAccountId&&debitAccountId!=creditAccountId&&
        source.sourceJournalId==null&&source.requiredDebitKind==null&&source.originalSettlementId==null&&
        source.employeeFundingRecordId==null&&source.expenseClaimId==null&&
        settlementAmount(source.amount)?.let{settlementAmount(amount)?.compareTo(it)==0}==true&&currency==source.currency

    fun matches(request:FinanceSettlementPost):Boolean=
        request.sourceType=="STOCKTAKE_ADJUSTMENT"&&request.sourceKind=="ST"&&request.sourceId==proposalId&&
        request.periodId==periodId&&request.debitAccountId==debitAccountId&&request.creditAccountId==creditAccountId&&
        settlementAmount(request.amount)?.let{settlementAmount(amount)?.compareTo(it)==0}==true&&
        request.currency==currency&&request.accountingTreatmentRef==null
}
internal fun StocktakeShortageProposal.postingSnapshot()=StocktakePostingSnapshot(basis.organizationId,id,basis.adjustmentId,periodId,
    preparedBy,"SHORTAGE",expenseAccountId,basis.inventoryAccountId,basis.amount,basis.currency,basis.sourceReference,treatmentReference)
internal fun StocktakeSurplusProposal.postingSnapshot()=StocktakePostingSnapshot(basis.organizationId,id,basis.adjustmentId,periodId,
    preparedBy,"SURPLUS",inventoryAccountId,incomeAccountId,amount,currency,valuationReference,treatmentReference)

@Component
class FinanceStocktakePostingGate(private val jdbc:JdbcTemplate,private val environment:Environment,
    private val shortage:FinanceStocktakeShortageSubject,private val surplus:FinanceStocktakeSurplusSubject){
    fun allowed(actor:UUID,org:UUID):Boolean=
        environment.getProperty("hiltech.finance.stocktake-posting.ledger.enabled",Boolean::class.java,false)&&shortage.allowed(actor,org,true)

    private fun current(actor:UUID,org:UUID,source:FinanceSettlementSource,period:FinanceDeskPeriod?,at:Instant):StocktakePostingSnapshot? {
        if(period==null||!allowed(actor,org)||source.sourceType!="STOCKTAKE_ADJUSTMENT"||source.sourceKind!="ST")return null
        val p=shortage.current(org,source.sourceId)?.postingSnapshot()?:surplus.current(org,source.sourceId)?.postingSnapshot()?:return null
        if(!p.matches(actor,org,source,period))return null
        if(jdbc.queryForObject("SELECT finance_stocktake_posting_eligible(?,?,?,?,?,?)",Boolean::class.java,
                org,source.sourceId,source.sourceApprovalId,actor,period.id,at.atOffset(ZoneOffset.UTC))!=true)return null
        return p
    }
    fun queueRow(actor:UUID,org:UUID,source:FinanceSettlementSource,period:FinanceDeskPeriod?,at:Instant):FinanceSettlementSource? {
        val p=current(actor,org,source,period,at)?:return null
        return source.copy(stocktakeDirection=p.direction,reviewedPeriodId=p.periodId,stocktakeAdjustmentId=p.adjustmentId,
            stocktakeValuationReference=p.valuationReference,stocktakeTreatmentReference=p.treatmentReference)
    }
    fun canPost(actor:UUID,org:UUID,request:FinanceSettlementPost,source:FinanceSettlementSource,period:FinanceDeskPeriod,at:Instant):Boolean=
        current(actor,org,source,period,at)?.matches(request)==true
}
