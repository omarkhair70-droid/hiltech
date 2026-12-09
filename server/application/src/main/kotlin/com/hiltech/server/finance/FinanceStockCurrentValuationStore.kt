package com.hiltech.server.finance

import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant
import java.util.UUID
import java.sql.ResultSet

data class FinanceStockCurrentAmount(val inventoryAccountId:UUID,val currency:String,val amount:String)
data class FinanceStockCurrentItem(val stockItemId:UUID,val itemCode:String,val itemName:String,val unit:String,
    val warehouseQuantity:String,val custodyQuantity:String,val valuationState:String,val unresolvedCount:Long,
    val unpostedCount:Long,val mismatchCount:Long,val invalidLayerCount:Long,val amounts:List<FinanceStockCurrentAmount>?)
data class FinanceStockCurrentAccount(val inventoryAccountId:UUID,val accountCode:String,val accountName:String,val currency:String,
    val knownCarryingAmount:String,val ledgerAmount:String,val differenceToKnown:String)
data class FinanceStockCurrentValuation(val organizationId:UUID,val observedAt:String,val offset:Int,val hasMore:Boolean,
    val itemCount:Long,val unresolvedItemCount:Long,val unpostedMovementCount:Long,val accountCount:Long,val hasMoreAccounts:Boolean,
    val differenceAccountCount:Long,
    val state:String,val records:List<FinanceStockCurrentItem>,val accounts:List<FinanceStockCurrentAccount>,
    val isHistoricalClosingValuation:Boolean=false)

internal fun stockCurrentReconciliationState(items:Long,unresolved:Long,unposted:Long,accounts:Long,differences:Long):String=when{
    unresolved>0||unposted>0->"INCOMPLETE"
    differences>0->"DIFFERENCE"
    items==0L||accounts==0L->"NO_RECORDED_BASIS"
    else->"RECORDED_MATCH"
}

internal class FinanceStockCurrentValuationStore(private val jdbc:JdbcTemplate){
    private fun ResultSet.number(column:String)=getBigDecimal(column).stripTrailingZeros().toPlainString()
    fun read(org:UUID,offset:Int,observedAt:Instant):FinanceStockCurrentValuation{
        val counts=jdbc.queryForMap("""SELECT count(*) AS items,count(*) FILTER(WHERE valuation_state<>'VALUED') AS unresolved,
            coalesce(sum(unposted_count),0)::bigint AS unposted FROM finance_stock_current_valuation_item WHERE organization_id=?""",org)
        val accountCounts=jdbc.queryForMap("""SELECT count(*) AS accounts,count(*) FILTER(WHERE difference_to_known<>0) AS differences
            FROM finance_stock_current_reconciliation WHERE organization_id=?""",org)
        val items=(counts["items"] as Number).toLong();val unresolved=(counts["unresolved"] as Number).toLong()
        val unposted=(counts["unposted"] as Number).toLong()
        val accountCount=(accountCounts["accounts"] as Number).toLong();val differences=(accountCounts["differences"] as Number).toLong()
        val page=jdbc.query("""SELECT * FROM finance_stock_current_valuation_item WHERE organization_id=?
            ORDER BY item_code,stock_item_id LIMIT 51 OFFSET ?""",{r,_->
            FinanceStockCurrentItem(r.getObject("stock_item_id",UUID::class.java),r.getString("item_code"),r.getString("item_name"),
                r.getString("unit_code"),r.number("warehouse_quantity"),r.number("custody_quantity"),r.getString("valuation_state"),
                r.getLong("unresolved_count"),r.getLong("unposted_count"),r.getLong("mismatch_count"),r.getLong("invalid_layer_count"),null)
        },org,offset)
        val records=page.take(50).map{item->
            if(item.valuationState!="VALUED")item else item.copy(amounts=jdbc.query("""
                SELECT inventory_account_id,currency,carrying_amount FROM finance_stock_current_valuation_amount
                WHERE organization_id=? AND stock_item_id=? ORDER BY currency,inventory_account_id
            """.trimIndent(),{r,_->FinanceStockCurrentAmount(r.getObject("inventory_account_id",UUID::class.java),
                r.getString("currency").trim(),r.number("carrying_amount"))},org,item.stockItemId))
        }
        val accounts=jdbc.query("""SELECT * FROM finance_stock_current_reconciliation WHERE organization_id=?
            ORDER BY currency,account_code,inventory_account_id LIMIT 101""",{r,_->
            FinanceStockCurrentAccount(r.getObject("inventory_account_id",UUID::class.java),r.getString("account_code"),
                r.getString("account_name"),r.getString("currency").trim(),r.number("known_carrying_amount"),
                r.number("ledger_amount"),r.number("difference_to_known"))
        },org)
        return FinanceStockCurrentValuation(org,observedAt.toString(),offset,page.size>50,items,unresolved,unposted,
            accountCount,accounts.size>100,differences,stockCurrentReconciliationState(items,unresolved,unposted,accountCount,differences),records,accounts.take(100))
    }
}
