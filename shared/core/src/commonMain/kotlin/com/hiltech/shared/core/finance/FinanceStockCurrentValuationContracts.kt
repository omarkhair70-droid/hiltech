package com.hiltech.shared.core.finance

import kotlinx.serialization.Serializable

@Serializable data class FinanceStockCurrentAmountDto(val inventoryAccountId:String,val currency:String,val amount:String)
@Serializable data class FinanceStockCurrentItemDto(val stockItemId:String,val itemCode:String,val itemName:String,val unit:String,
    val warehouseQuantity:String,val custodyQuantity:String,val valuationState:String,val unresolvedCount:Long,
    val unpostedCount:Long,val mismatchCount:Long,val invalidLayerCount:Long,val amounts:List<FinanceStockCurrentAmountDto>?=null)
@Serializable data class FinanceStockCurrentAccountDto(val inventoryAccountId:String,val accountCode:String,val accountName:String,val currency:String,
    val knownCarryingAmount:String,val ledgerAmount:String,val differenceToKnown:String)
@Serializable data class FinanceStockCurrentValuationDto(val organizationId:String,val observedAt:String,val offset:Int,val hasMore:Boolean,
    val itemCount:Long,val unresolvedItemCount:Long,val unpostedMovementCount:Long,val accountCount:Long,val hasMoreAccounts:Boolean,
    val differenceAccountCount:Long,val state:String,val records:List<FinanceStockCurrentItemDto>,val accounts:List<FinanceStockCurrentAccountDto>,
    val isHistoricalClosingValuation:Boolean=false)

private val valuationNumber=Regex("-?[0-9]+([.][0-9]{1,6})?")
private fun valuationSigned(v:String)=valuationNumber.matches(v)
private fun valuationNonnegative(v:String)=valuationSigned(v)&&!v.startsWith("-")
private fun valuationCurrency(v:String)=v.matches(Regex("[A-Z]{3}"))
private fun valuationNonzero(v:String)=v.any{it in '1'..'9'}
private fun valuationInstant(v:String)=v.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}([.][0-9]{1,9})?Z"))&&
    financeValidCalendarDate(v.take(10))

/** Exact decimal arithmetic without float conversion. Verify ledger = carrying + difference. */
internal fun stockValuationDifferenceValid(known:String,ledger:String,difference:String):Boolean =
    valuationNonnegative(known) && financeBalanceDifferenceValid(known, ledger, difference)

internal fun financeBalanceDifferenceValid(expected:String,posted:String,difference:String):Boolean {
    if(!valuationSigned(expected)||!valuationSigned(posted)||!valuationSigned(difference))return false
    fun negate(value: String) = if (value.startsWith("-")) value.drop(1) else "-$value"
    val known = expected.removePrefix("-")
    val ledger = if (expected.startsWith("-")) negate(posted) else posted
    val change = if (expected.startsWith("-")) negate(difference) else difference
    fun scaled(value:String):String{
        val p=value.removePrefix("-").split('.')
        return (p[0]+p.getOrElse(1){""}.padEnd(6,'0')).trimStart('0').ifEmpty{"0"}
    }
    fun compare(a:String,b:String)=if(a.length!=b.length)a.length.compareTo(b.length)else a.compareTo(b)
    fun plus(a:String,b:String):String{
        var carry=0;val digits=StringBuilder()
        for(i in 0 until maxOf(a.length,b.length)){
            val n=(a.getOrNull(a.length-1-i)?.digitToInt()?:0)+(b.getOrNull(b.length-1-i)?.digitToInt()?:0)+carry
            digits.append(n%10);carry=n/10
        }
        if(carry!=0)digits.append(carry)
        return digits.reverse().toString().trimStart('0').ifEmpty{"0"}
    }
    fun minus(a:String,b:String):String{
        var borrow=0;val digits=StringBuilder()
        for(i in a.indices){
            var n=a[a.length-1-i].digitToInt()-(b.getOrNull(b.length-1-i)?.digitToInt()?:0)-borrow
            borrow=if(n<0)1 else 0
            if(n<0)n+=10
            digits.append(n)
        }
        return digits.reverse().toString().trimStart('0').ifEmpty{"0"}
    }
    val k=scaled(known);val d=scaled(change);val g=scaled(ledger)
    val order=compare(k,d)
    val calculated=if(change.startsWith("-")){
        if(order<0)"-"+minus(d,k)else minus(k,d)
    }else plus(k,d)
    val actual=if(ledger.startsWith("-")&&g!="0")"-$g"else g
    return calculated==actual
}

internal fun financeStockCurrentValuationMatches(d:FinanceStockCurrentValuationDto,org:String,offset:Int):Boolean {
    if(!financeLookupIdIsUuid(org)||!d.organizationId.equals(org,true)||d.offset!=offset||offset !in 0..1_000_000||
        !valuationInstant(d.observedAt)||d.isHistoricalClosingValuation||
        d.itemCount<0||d.unresolvedItemCount !in 0..d.itemCount||d.unpostedMovementCount<0||
        d.accountCount<0||d.differenceAccountCount !in 0..d.accountCount||
        d.records.size!=minOf(50L,(d.itemCount-offset).coerceAtLeast(0L)).toInt()||
        d.hasMore!=(d.itemCount>offset.toLong()+50L)||
        d.accounts.size!=minOf(100L,d.accountCount).toInt()||d.hasMoreAccounts!=(d.accountCount>100L))return false
    val expectedState=when{
        d.unresolvedItemCount>0||d.unpostedMovementCount>0->"INCOMPLETE"
        d.differenceAccountCount>0->"DIFFERENCE"
        d.itemCount==0L||d.accountCount==0L->"NO_RECORDED_BASIS"
        else->"RECORDED_MATCH"
    }
    if(d.state!=expectedState||d.records.map{it.stockItemId.lowercase()}.distinct().size!=d.records.size||
        d.accounts.map{it.inventoryAccountId.lowercase() to it.currency}.distinct().size!=d.accounts.size||
        d.records.count{it.valuationState!="VALUED"}.toLong()>d.unresolvedItemCount||
        d.accounts.count{valuationNonzero(it.differenceToKnown)}.toLong()>d.differenceAccountCount||
        (!d.hasMoreAccounts&&d.accounts.count{valuationNonzero(it.differenceToKnown)}.toLong()!=d.differenceAccountCount))return false
    if(offset==0&&!d.hasMore&&d.records.count{it.valuationState!="VALUED"}.toLong()!=d.unresolvedItemCount)return false
    return d.records.all{r->
        val amounts=r.amounts
        financeLookupIdIsUuid(r.stockItemId)&&r.itemCode.isNotBlank()&&r.itemName.isNotBlank()&&r.unit.isNotBlank()&&
        valuationSigned(r.warehouseQuantity)&&valuationSigned(r.custodyQuantity)&&
        listOf(r.unresolvedCount,r.unpostedCount,r.mismatchCount,r.invalidLayerCount).all{it>=0}&&r.unpostedCount<=d.unpostedMovementCount&&
        when(r.valuationState){
            "VALUED"->amounts!=null&&r.unresolvedCount==0L&&r.mismatchCount==0L&&r.invalidLayerCount==0L&&
                valuationNonnegative(r.warehouseQuantity)&&valuationNonnegative(r.custodyQuantity)&&
                (amounts.isNotEmpty()||(!valuationNonzero(r.warehouseQuantity)&&!valuationNonzero(r.custodyQuantity)))&&
                amounts.map{it.inventoryAccountId.lowercase() to it.currency}.distinct().size==amounts.size&&
                amounts.all{financeLookupIdIsUuid(it.inventoryAccountId)&&valuationCurrency(it.currency)&&valuationNonnegative(it.amount)}
            "UNRESOLVED_MOVEMENTS"->amounts==null
            "LAYER_MISMATCH"->amounts==null&&(r.mismatchCount>0||r.invalidLayerCount>0)
            else->false
        }
    }&&d.accounts.all{financeLookupIdIsUuid(it.inventoryAccountId)&&it.accountCode.isNotBlank()&&it.accountName.isNotBlank()&&
        valuationCurrency(it.currency)&&stockValuationDifferenceValid(it.knownCarryingAmount,it.ledgerAmount,it.differenceToKnown)}
}
