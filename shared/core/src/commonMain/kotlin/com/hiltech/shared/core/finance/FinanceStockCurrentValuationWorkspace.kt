package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.hiltech.shared.core.design.*

@Composable
internal fun DeskStockCurrentValuation(data:FinanceStockCurrentValuationDto){
    HiltechPanel(Modifier.fillMaxWidth()){
        Text(hiltechText("تقييم المخزون المتبقي","Remaining inventory valuation"),style=MaterialTheme.typography.titleLarge)
        Text(when(data.state){
            "RECORDED_MATCH"->hiltechText("القيم المسجلة متطابقة مع حسابات المخزون","Recorded carrying values match inventory accounts")
            "INCOMPLETE"->hiltechText("التقييم أو الترحيل غير مكتمل","Valuation or posting incomplete")
            "DIFFERENCE"->hiltechText("توجد فروق تحتاج فحصًا","Differences require investigation")
            else->hiltechText("لا توجد قاعدة تقييم مسجلة كافية","No recorded valuation basis")
        },style=MaterialTheme.typography.titleMedium,
            color=if(data.state=="RECORDED_MATCH")MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
        Text(hiltechText("قراءة حالية من الحركات والقيود المسجلة، وليست شهادة جرد فعلي أو تقييم إقفال تاريخي.",
            "Current recorded movements and journals, not a physical count certification or historical closing valuation."),
            style=MaterialTheme.typography.bodySmall)
        HiltechKeyValue(hiltechText("وقت قراءة المصدر (UTC)","Source observed (UTC)"),data.observedAt.replace('T',' '))
        HiltechKeyValue(hiltechText("الأصناف ذات حركة مسجلة","Items with recorded movements"),data.itemCount.toString())
        HiltechKeyValue(hiltechText("أصناف غير محسومة القيمة","Unresolved valuation items"),data.unresolvedItemCount.toString())
        HiltechKeyValue(hiltechText("تكاليف مخصصة لم تُرحّل","Allocated costs awaiting posting"),data.unpostedMovementCount.toString())
        HiltechKeyValue(hiltechText("حسابات وعملات بها فرق","Account/currency pairs with differences"),data.differenceAccountCount.toString())
        if(data.state=="INCOMPLETE")Text(hiltechText("الفروق أدناه مقابل القيمة المعروفة فقط؛ لا تمثل فرقًا نهائيًا حتى حل الاستثناءات وترحيل التكاليف.",
            "Differences below are against known amounts only; not final variances until exceptions and pending postings are resolved."))
    }
    Text(hiltechText("المطابقة حسب الحساب والعملة","Account and currency comparison"),style=MaterialTheme.typography.titleLarge)
    if(data.accounts.isEmpty())Text(hiltechText("لا توجد أرصدة مخزون مسجلة للمقارنة.","No recorded inventory balances to compare."))
    data.accounts.forEach{a->
        HiltechPanel(Modifier.fillMaxWidth()){
            Text(a.accountName+" · "+a.accountCode,style=MaterialTheme.typography.titleMedium)
            HiltechKeyValue(hiltechText("القيمة المعروفة المتبقية","Known remaining carrying amount"),a.knownCarryingAmount+" "+a.currency)
            HiltechKeyValue(hiltechText("صافي حساب المخزون بالدفتر","Recorded net inventory GL"),a.ledgerAmount+" "+a.currency)
            HiltechKeyValue(hiltechText("الدفتر ناقص القيمة المعروفة","Ledger less known carrying amount"),a.differenceToKnown+" "+a.currency)
            if(a.differenceToKnown.any{it in '1'..'9'})Text(hiltechText("راجع المصدر والقيود غير المرحلة.","Review source and unposted journals."),
                color=MaterialTheme.colorScheme.error)
        }
    }
    if(data.hasMoreAccounts)Text(hiltechText("تظهر أول 100 حساب/عملة؛ الإجماليات تشمل كل السجلات.",
        "First 100 account/currency pairs shown; summary counts include all pairs."),style=MaterialTheme.typography.bodySmall)
    Text(hiltechText("تفاصيل الأصناف","Inventory item details"),style=MaterialTheme.typography.titleLarge)
    if(data.records.isEmpty())Text(hiltechText("لا توجد أصناف في هذه الصفحة.","No items on this page."))
    data.records.forEach{r->
        HiltechPanel(Modifier.fillMaxWidth()){
            Text(r.itemName+" · "+r.itemCode,style=MaterialTheme.typography.titleMedium)
            HiltechKeyValue(hiltechText("بالمخازن","Warehouse quantity"),r.warehouseQuantity+" "+r.unit)
            HiltechKeyValue(hiltechText("بعهدة الفنيين","Issued custody quantity"),r.custodyQuantity+" "+r.unit)
            if(r.valuationState!="VALUED"){
                Text(if(r.valuationState=="LAYER_MISMATCH")hiltechText("تعارض الكميات أو طبقات التكلفة","Quantity or carrying-layer mismatch")
                    else hiltechText("القيمة غير محسومة من المصدر","Value unresolved at source"),
                    color=MaterialTheme.colorScheme.error)
                HiltechKeyValue(hiltechText("حركات غير محسومة","Unresolved movements"),r.unresolvedCount.toString())
                HiltechKeyValue(hiltechText("مواقع أو عهد غير متطابقة","Mismatched pools"),r.mismatchCount.toString())
                HiltechKeyValue(hiltechText("طبقات غير صالحة","Invalid layers"),r.invalidLayerCount.toString())
            }else{
                Text(hiltechText("القيمة الدفترية المتبقية المؤكدة","Verified remaining carrying value"))
                r.amounts.orEmpty().groupBy{it.currency}.forEach{(currency,amounts)->
                    amounts.forEach{a->
                        val account=data.accounts.singleOrNull{it.inventoryAccountId==a.inventoryAccountId&&it.currency==currency}
                        HiltechKeyValue(account?.let{it.accountName+" · "+it.accountCode}?:a.inventoryAccountId,a.amount+" "+currency)
                    }
                }
                if(r.amounts.orEmpty().isEmpty())Text(hiltechText("لا توجد طبقات متبقية لهذا الصنف.","No remaining carrying layers for this item."))
            }
            if(r.unpostedCount>0)HiltechKeyValue(hiltechText("تكاليف لم تُرحّل","Unposted cost movements"),r.unpostedCount.toString())
        }
    }
}
