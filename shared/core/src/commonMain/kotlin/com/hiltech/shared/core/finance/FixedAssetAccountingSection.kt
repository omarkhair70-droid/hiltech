package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.approval.ApprovalApiClient
import com.hiltech.shared.core.approval.ApprovalDecisionRequestDto
import com.hiltech.shared.core.approval.ApprovalRequestDto
import com.hiltech.shared.core.design.HiltechDateField
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.HiltechRecordChoice
import com.hiltech.shared.core.design.HiltechRecordPicker
import com.hiltech.shared.core.design.HiltechStateTag
import com.hiltech.shared.core.design.HiltechStateTone
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.network.HiltechApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

internal const val FIXED_ASSET_ACCOUNTING_REVIEW = "FINANCE_ASSET_ACCOUNTING"

@Serializable internal data class AssetAccountingCostDto(
    val kind: String, val journalId: String, val line: Int, val accountId: String, val reference: String,
    val amount: String, val currency: String, val postedOn: String,
) {
    val key: String get() = "$kind/$journalId/$line"
}

@Serializable internal data class AssetAccountingChoiceDto(
    val id: String, val code: String, val name: String, val ownership: String, val nextAction: String? = null,
    val gross: String? = null, val accumulated: String? = null, val residual: String? = null,
    val currency: String? = null, val retiredOn: String? = null,
    val sale: AssetSaleSourceDto? = null,
)

@Serializable internal data class AssetOpeningContraDto(
    val journalId: String, val line: Int, val accountId: String, val amount: String, val currency: String,
)

@Serializable internal data class AssetSaleSourceDto(
    val journalId: String, val invoiceNumber: String, val currency: String, val netProceeds: String,
    val receivable: String, val allocated: String, val outstanding: String,
)

@Serializable internal data class AssetAccountingRowDto(
    val id: String, val assetCode: String, val assetName: String, val ownership: String, val action: String,
    val effectiveOn: String, val documentReference: String, val reason: String, val currency: String, val gross: String,
    val accumulated: String, val amount: String? = null, val residual: String? = null, val source: String? = null,
    val cost: String, val contra: String, val expense: String, val retirementExpense: String, val state: String,
    val canPost: Boolean, val journalId: String? = null,
    val assetId: String? = null, val originalDepreciationId: String? = null,
    val canRequestDepreciationReversal: Boolean = false,
    val openingContraLine: Int? = null, val openingAccumulated: String? = null,
    val sale: AssetSaleSourceDto? = null, val saleGainAccount: String? = null, val saleNetResult: String? = null,
)

@Serializable internal data class AssetAccountingPageDto(
    val canPrepare: Boolean, val assets: List<AssetAccountingChoiceDto>, val costSources: List<AssetAccountingCostDto>,
    val accounts: List<SupplierClaimAccountDto>, val periods: List<SupplierCreditPeriodDto>, val rows: List<AssetAccountingRowDto>,
    val openingContraSources: List<AssetOpeningContraDto> = emptyList(),
)

@Serializable internal data class AssetCapitalizationDto(
    val sourceKind: String, val journalId: String, val sourceLine: Int, val costAccountId: String,
    val contraAccountId: String, val depreciationAccountId: String, val retirementAccountId: String, val residualAmount: String,
    val openingGrossAmount: String? = null, val openingContraLine: Int? = null, val openingAccumulatedAmount: String? = null,
)

@Serializable internal data class AssetAccountingDraftDto(
    val operationId: String, val assetId: String, val periodId: String, val action: String,
    val effectiveOn: String, val documentReference: String, val reason: String,
    val capitalization: AssetCapitalizationDto? = null, val depreciationAmount: String? = null,
    val originalDepreciationId: String? = null, val sale: AssetSaleTreatmentDto? = null,
)

@Serializable internal data class AssetSaleTreatmentDto(val journalId: String, val gainAccountId: String)

@Serializable internal data class PostFixedAssetDto(val operationId: String)

private data class AssetRegisterCommand(
    val draft: AssetAccountingDraftDto? = null, val proposal: String? = null, val postingOperation: String? = null,
)

@Composable
internal fun FixedAssetAccountingSection(
    api: FinancePaymentPreflightApiClient, org: String, installation: String, newOperation: () -> String,
    reauthenticate: () -> Unit,
) = key(api,org,installation) {
    FixedAssetRegister(api,org,installation,newOperation,reauthenticate)
}

@Composable
private fun FixedAssetRegister(
    api: FinancePaymentPreflightApiClient, org: String, installation: String, newOperation: () -> String,
    reauthenticate: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf<AssetAccountingPageDto?>(null) }
    var assetSearch by remember { mutableStateOf("") }
    var journalSearch by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("" to "") }
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var savedState by remember { mutableStateOf<String?>(null) }
    var command by remember { mutableStateOf<AssetRegisterCommand?>(null) }

    LaunchedEffect(api,org,installation,filter,revision) {
        busy = true
        failed = false
        try {
            page = api.fixedAssets(org,filter.first,filter.second,installation)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: HiltechApiException) {
            if (e.httpStatus==401 || e.code=="REAUTH_REQUIRED") reauthenticate()
            failed = true
        } catch (_: Exception) {
            failed = true
        } finally {
            busy = false
        }
    }

    fun send(intent: AssetRegisterCommand) {
        command = intent
        busy = true
        failed = false
        savedState = null
        scope.launch {
            try {
                val draft = intent.draft
                val result = if (draft!=null) api.prepareFixedAsset(org,draft,installation)
                    else api.postFixedAsset(org,requireNotNull(intent.proposal),requireNotNull(intent.postingOperation),installation)
                savedState = result.state
                command = null
                revision++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: HiltechApiException) {
                if (e.httpStatus==401 || e.code=="REAUTH_REQUIRED") reauthenticate()
                if (e.httpStatus in setOf(400,403,404,409,422)) command = null
                failed = true
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }

    HiltechPanel(Modifier.fillMaxWidth()) {
        Text(hiltechText("سجل الأصول الثابتة","Fixed asset register"),style=MaterialTheme.typography.titleLarge)
        AssetColumns(
            first = {
                AssetField(hiltechText("رمز أو اسم الأصل","Asset code or name"),assetSearch,{assetSearch=it},100,!busy && command==null)
            },
            second = {
                AssetField(hiltechText("مرجع فاتورة الشراء أو قيد الافتتاح","Purchase invoice or opening reference"),
                    journalSearch,{journalSearch=it},100,!busy && command==null)
            },
        )
        OutlinedButton(enabled=!busy && command==null,onClick={
            filter=assetSearch.trim() to journalSearch.trim()
            revision++
        }) { Text(hiltechText("بحث وتحديث","Search and refresh")) }
        if (busy) Text(hiltechText("جارٍ تحميل السجل…","Loading the register…"))
        if (failed) Text(hiltechText("تعذر إتمام الإجراء. حدّث السجل وتحقق من المستند والفترة والاعتماد.",
            "The action could not finish. Refresh the register and check the source, period and approval."),color=MaterialTheme.colorScheme.error)
        command?.let { pending ->
            OutlinedButton(enabled=!busy,onClick={send(pending)}) { Text(hiltechText("إعادة محاولة الطلب","Retry this request")) }
        }
        when (savedState) {
            "PENDING" -> Text(hiltechText("أُرسل للمراجع المعيّن.","Sent to the assigned reviewer."))
            "POSTED" -> Text(hiltechText("تم تسجيل المعالجة المعتمدة.","Approved treatment recorded."))
        }
    }
    page?.let { current ->
        if (current.canPrepare) HiltechPanel(Modifier.fillMaxWidth()) {
            key(filter,revision) {
                AssetAccountingForm(current,!busy && command==null,newOperation) { send(AssetRegisterCommand(draft=it)) }
            }
        } else if (!busy) {
            Text(hiltechText("يلزم وجود فترة مفتوحة وسياسة اعتماد نشطة ومراجع مستقل لإعداد معالجة.",
                "Preparing a treatment requires an open fiscal period, an active policy and an independent reviewer."))
        }
        if (current.rows.isEmpty() && !busy) Text(hiltechText("لا توجد معاملات مطابقة.","No matching treatments."))
        current.rows.forEach { row ->
            key(row.id) {
                HiltechPanel(Modifier.fillMaxWidth()) {
                    AssetAccountingTerms(row)
                    if (row.canPost) Button(enabled=!busy && command==null,onClick={
                        send(AssetRegisterCommand(proposal=row.id,postingOperation=newOperation()))
                    }) { Text(hiltechText("ترحيل المعالجة المعتمدة","Post approved treatment")) }
                    val original = row.journalId
                    val asset = row.assetId
                    if (current.canPrepare && row.canRequestDepreciationReversal && original != null && asset != null) {
                        AssetDepreciationReversalForm(row,current.periods,original,asset,!busy && command==null,newOperation) {
                            send(AssetRegisterCommand(draft=it))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AssetDepreciationReversalForm(
    row: AssetAccountingRowDto,
    periods: List<SupplierCreditPeriodDto>,
    original: String,
    asset: String,
    editable: Boolean,
    newOperation: () -> String,
    prepare: (AssetAccountingDraftDto) -> Unit,
) {
    var opened by remember { mutableStateOf(false) }
    var periodId by remember { mutableStateOf(periods.singleOrNull()?.id.orEmpty()) }
    var day by remember { mutableStateOf("") }
    var reference by remember { mutableStateOf("") }
    var reason by remember { mutableStateOf("") }
    OutlinedButton(enabled=editable,onClick={opened=!opened}) {
        Text(if (opened) hiltechText("إغلاق نموذج التصحيح","Close correction form")
            else hiltechText("طلب عكس الإهلاك","Request depreciation reversal"))
    }
    if (opened) {
        val period = periods.singleOrNull { it.id==periodId }
        HiltechRecordPicker(hiltechText("الفترة المفتوحة","Open fiscal period"),periodId,periods.map {
            HiltechRecordChoice(it.id,"${it.from} – ${it.through}")
        },{periodId=it},allowKnownReference=false,enabled=editable)
        HiltechDateField(hiltechText("تاريخ التصحيح","Correction date"),day,{day=it},optional=false,enabled=editable)
        AssetField(hiltechText("مرجع مستند التصحيح","Correction document"),reference,{reference=it},180,editable)
        AssetField(hiltechText("سبب عكس الإهلاك","Reason for reversal"),reason,{reason=it},500,editable)
        OutlinedButton(enabled=editable && period!=null && day in period.from..period.through &&
            day>=row.effectiveOn && reference.trim().length>=3 && reason.trim().length>=8,onClick={
            prepare(AssetAccountingDraftDto(newOperation(),asset,periodId,"DEPR_REVERSAL",day,reference.trim(),reason.trim(),
                originalDepreciationId=original))
        }) { Text(hiltechText("إرسال عكس القيد للاعتماد","Submit full reversal for approval")) }
    }
}

@Composable
private fun AssetAccountingForm(
    page: AssetAccountingPageDto, editable: Boolean, newOperation: () -> String, prepare: (AssetAccountingDraftDto) -> Unit,
) {
    var assetId by remember { mutableStateOf("") }
    val assets = page.assets.filter { it.nextAction!=null }
    HiltechRecordPicker(hiltechText("الأصل","Asset"),assetId,assets.map {
        HiltechRecordChoice(it.id,"${it.code} · ${it.name}",assetAction(requireNotNull(it.nextAction)))
    },{assetId=it},allowKnownReference=false,enabled=editable)
    if (assets.isEmpty()) Text(hiltechText("لا توجد أصول مؤهلة في نتيجة البحث.","No eligible assets match the search."))
    assets.singleOrNull { it.id==assetId }?.let { asset ->
        key(asset.id) { AssetTreatmentFields(asset,page,editable,newOperation,prepare) }
    }
}

@Composable
private fun AssetTreatmentFields(
    asset: AssetAccountingChoiceDto, page: AssetAccountingPageDto, editable: Boolean,
    newOperation: () -> String, prepare: (AssetAccountingDraftDto) -> Unit,
) {
    val action = requireNotNull(asset.nextAction)
    val capitalize = action=="CAPITALIZE"
    val depreciate = action=="DEPRECIATE"
    val saleRetirement = action=="SALE_RETIREMENT"
    var journal by remember { mutableStateOf("") }
    var periodId by remember { mutableStateOf(page.periods.singleOrNull()?.id.orEmpty()) }
    var effectiveOn by remember { mutableStateOf(asset.retiredOn.orEmpty()) }
    var residual by remember { mutableStateOf("") }
    var depreciation by remember { mutableStateOf("") }
    var contraId by remember { mutableStateOf("") }
    var depreciationId by remember { mutableStateOf("") }
    var retirementId by remember { mutableStateOf("") }
    var gainId by remember { mutableStateOf("") }
    var reference by remember { mutableStateOf("") }
    var reason by remember { mutableStateOf("") }
    val cost = page.costSources.singleOrNull { it.key==journal }
    val period = page.periods.singleOrNull { it.id==periodId }
    var openingGross by remember(journal) { mutableStateOf("") }
    var openingLine by remember(journal,contraId) { mutableStateOf("") }
    var openingAccumulated by remember(journal,contraId,openingLine) { mutableStateOf("") }
    val opening = cost?.kind=="OPENING"
    val openingLines = page.openingContraSources.filter { it.journalId==cost?.journalId && it.accountId==contraId }
    val openingCredit = openingLines.singleOrNull { it.line.toString()==openingLine }
    Text(assetAction(action),style=MaterialTheme.typography.titleMedium)
    HiltechKeyValue(hiltechText("الملكية المسجلة","Recorded ownership"),asset.ownership)
    if (capitalize) {
        HiltechRecordPicker(hiltechText("بند تكلفة الأصل المرحّل","Posted fixed asset debit"),journal,page.costSources.map {
            HiltechRecordChoice(it.key,"${it.reference} · ${it.postedOn}","${it.amount} ${it.currency} · ${it.kind} / ${it.line}")
        },{journal=it},allowKnownReference=false,enabled=editable)
        cost?.let { entry ->
            val accounts = page.accounts.filter { it.currency==null || it.currency==entry.currency }
            val depreciationAccounts = accounts.filter { it.kind=="EXPENSE" }
            AssetAccountPicker(hiltechText("حساب مجمع الإهلاك","Accumulated depreciation"),contraId,accounts.filter { it.kind=="ACCUMULATED_DEPRECIATION" },
                {contraId=it},editable)
            AssetAccountPicker(hiltechText("مصروف الإهلاك","Depreciation expense"),depreciationId,depreciationAccounts,{depreciationId=it},editable)
            AssetAccountPicker(hiltechText("خسارة الاستبعاد","Disposal loss"),retirementId,depreciationAccounts,{retirementId=it},editable)
            AssetField(hiltechText("القيمة المتبقية المعتمدة","Approved residual value"),residual,{residual=it},25,editable)
            if (opening) {
                HorizontalDivider()
                Text(hiltechText("ربط بالأرصدة الافتتاحية","Link cutover balances"),style=MaterialTheme.typography.titleSmall)
                HiltechKeyValue(hiltechText("رصيد التكلفة المتاح للتخصيص","Available gross cost"),"${entry.amount} ${entry.currency}")
                AssetField(hiltechText("التكلفة الإجمالية للأصل من الكشف","Asset gross cost from the schedule"),
                    openingGross,{openingGross=it},25,editable)
                HiltechRecordPicker(hiltechText("الإهلاك قبل الافتتاح","Depreciation before cutover"),openingLine,
                    listOf(HiltechRecordChoice("none",hiltechText("لا يوجد إهلاك سابق","No prior depreciation"))) +
                        openingLines.map { HiltechRecordChoice(it.line.toString(),
                            hiltechText("بند دائن","Credit line")+" ${it.line}"," ${it.amount} ${it.currency}") },
                    {openingLine=it},allowKnownReference=false,enabled=editable)
                if (openingCredit!=null) {
                    HiltechKeyValue(hiltechText("مجمع الإهلاك المتاح للتخصيص","Available accumulated depreciation"),
                        "${openingCredit.amount} ${openingCredit.currency}")
                    AssetField(hiltechText("مجمع إهلاك الأصل من الكشف","Asset accumulated depreciation from the schedule"),
                        openingAccumulated,{openingAccumulated=it},25,editable)
                }
            }
        }
    } else {
        HiltechKeyValue(hiltechText("تكلفة الأصل","Gross cost"),"${asset.gross} ${asset.currency}")
        HiltechKeyValue(hiltechText("مجمع الإهلاك","Accumulated depreciation"),"${asset.accumulated} ${asset.currency}")
        if (depreciate) AssetField(hiltechText("إهلاك الفترة حسب جدول الشركة","Depreciation from the company schedule"),
            depreciation,{depreciation=it},25,editable)
        if (saleRetirement) {
            HorizontalDivider()
            val source = asset.sale
            if (source==null) {
                Text(hiltechText("لا توجد فاتورة بيع مؤهلة بنفس عملة الأصل في سجل الاستبعاد.",
                    "The disposal record has no eligible posted sale invoice in the asset currency."),
                    color=MaterialTheme.colorScheme.error)
            } else {
                AssetSaleFacts(source)
                AssetAccountPicker(hiltechText("حساب ربح الاستبعاد","Disposal gain account"),gainId,
                    page.accounts.filter { it.kind=="OTHER_INCOME" && (it.currency==null || it.currency==source.currency) },
                    {gainId=it},editable)
            }
        }
    }
    HiltechRecordPicker(hiltechText("الفترة المفتوحة","Open fiscal period"),periodId,page.periods.map {
        HiltechRecordChoice(it.id,"${it.from} – ${it.through}")
    },{periodId=it},allowKnownReference=false,enabled=editable)
    HiltechDateField(hiltechText("تاريخ المعالجة","Accounting date"),effectiveOn,{effectiveOn=it},
        optional=false,enabled=editable && (asset.retiredOn==null || saleRetirement))
    AssetField(hiltechText("مرجع المستند أو جدول الإهلاك","Supporting document or depreciation schedule"),
        reference,{reference=it},180,editable)
    AssetField(hiltechText("سبب المعالجة","Treatment reason"),reason,{reason=it},500,editable)
    val eligibleCost = cost?.takeIf { source -> effectiveOn>=source.postedOn &&
        listOf(contraId,depreciationId,retirementId).all { id ->
            page.accounts.any { it.id==id && (it.currency==null || it.currency==source.currency) }
        } && residual.trim().matches(Regex("[0-9]{1,18}(\\.[0-9]{1,6})?")) }
    val eligibleOpening = !opening || (settlementCanonicalAmount(openingGross.trim())!=null &&
        (openingLine=="none" || openingCredit!=null && settlementCanonicalAmount(openingAccumulated.trim())!=null))
    val eligibleSale = !saleRetirement || (asset.sale!=null && effectiveOn>=asset.retiredOn.orEmpty() &&
        page.accounts.any { it.id==gainId && it.kind=="OTHER_INCOME" && (it.currency==null || it.currency==asset.sale.currency) })
    val eligible = period!=null && effectiveOn in period.from..period.through &&
        (!capitalize || eligibleCost!=null && eligibleOpening) && eligibleSale &&
        (!depreciate || settlementCanonicalAmount(depreciation.trim())!=null)
    OutlinedButton(enabled=editable && eligible && reference.trim().length>=3 && reason.trim().length>=8,onClick={
        val treatment = eligibleCost?.let {
            AssetCapitalizationDto(it.kind,it.journalId,it.line,it.accountId,contraId,depreciationId,retirementId,residual.trim(),
                openingGross.trim().takeIf { opening },openingCredit?.line,
                openingAccumulated.trim().takeIf { openingCredit!=null })
        }
        prepare(AssetAccountingDraftDto(newOperation(),asset.id,periodId,action,effectiveOn,reference.trim(),reason.trim(),
            treatment,depreciation.trim().takeIf{depreciate},sale=asset.sale?.takeIf { saleRetirement }?.let {
                AssetSaleTreatmentDto(it.journalId,gainId)
            }))
    }) { Text(hiltechText("إرسال للاعتماد","Submit for approval")) }
}

@Composable
private fun AssetColumns(first: @Composable () -> Unit, second: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth>=600.dp) {
            Row(horizontalArrangement=Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f)) { first() }
                Column(Modifier.weight(1f)) { second() }
            }
        } else {
            Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                first()
                second()
            }
        }
    }
}

@Composable
private fun AssetAccountingTerms(row: AssetAccountingRowDto) {
    AssetColumns(
        first = {
            Text("${row.assetCode} · ${row.assetName}",style=MaterialTheme.typography.titleMedium)
            Text("${assetAction(row.action)} · ${row.effectiveOn}",style=MaterialTheme.typography.bodyMedium)
        },
        second = {
            when(row.state) {
                "POSTED" -> HiltechStateTag(hiltechText("مُرحّلة","Posted"),HiltechStateTone.CURRENT)
                "PENDING" -> HiltechStateTag(hiltechText("بانتظار الاعتماد","Awaiting approval"),HiltechStateTone.ATTENTION)
                "APPROVED" -> HiltechStateTag(hiltechText("معتمدة","Approved"),HiltechStateTone.CURRENT)
                "REJECTED" -> HiltechStateTag(hiltechText("مرفوضة","Rejected"),HiltechStateTone.BLOCKED)
            }
        },
    )
    AssetFacts(buildList {
        row.amount?.let {
            val label = if (row.action=="DEPR_REVERSAL") hiltechText("قيمة الإهلاك المعكوسة","Depreciation reversed")
                else hiltechText("مصروف المعالجة","Treatment expense")
            add(label to "$it ${row.currency}")
        }
        add(hiltechText("التكلفة الإجمالية","Gross cost") to "${row.gross} ${row.currency}")
        val accumulatedLabel = if (row.openingContraLine!=null) hiltechText("مجمع إهلاك الافتتاح","Opening accumulated depreciation")
            else hiltechText("مجمع الإهلاك قبل المعالجة","Accumulated before treatment")
        add(accumulatedLabel to "${row.accumulated} ${row.currency}")
        row.residual?.let { add(hiltechText("القيمة المتبقية","Residual value") to "$it ${row.currency}") }
        row.saleNetResult?.let { add(hiltechText("صافي ربح أو خسارة البيع","Net gain or loss on sale") to "$it ${row.currency}") }
    })
    row.sale?.let {
        HorizontalDivider()
        AssetSaleFacts(it)
        row.saleGainAccount?.let { gain -> HiltechKeyValue(hiltechText("حساب ربح الاستبعاد","Disposal gain account"),gain) }
    }
    HorizontalDivider()
    AssetFacts(buildList {
        add(hiltechText("مرجع المستند","Supporting document") to row.documentReference)
        add(hiltechText("الملكية","Ownership") to row.ownership)
        row.originalDepreciationId?.let { add(hiltechText("قيد الإهلاك الأصلي","Original depreciation journal") to it) }
        row.source?.let { add(hiltechText("قيد إثبات التكلفة","Original cost journal") to it) }
        row.openingContraLine?.let { add(hiltechText("بند دائن في نفس قيد الافتتاح","Credit line in the same opening journal") to it.toString()) }
        if (row.action!="DEPRECIATE") add(hiltechText("حساب الأصل","Asset cost account") to row.cost)
        add(hiltechText("حساب مجمع الإهلاك","Accumulated depreciation") to row.contra)
        if (row.action!="DERECOGNIZE") add(hiltechText("حساب مصروف الإهلاك","Depreciation expense") to row.expense)
        if (row.action!="DEPRECIATE") add(hiltechText("حساب خسارة الاستبعاد","Disposal loss") to row.retirementExpense)
    })
    HiltechKeyValue(hiltechText("سبب المعالجة","Treatment reason"),row.reason)
}

@Composable
private fun AssetSaleFacts(source: AssetSaleSourceDto) {
    Text(hiltechText("فاتورة بيع الأصل","Asset sale invoice"),style=MaterialTheme.typography.titleSmall)
    AssetFacts(listOf(
        hiltechText("رقم الفاتورة","Invoice number") to source.invoiceNumber,
        hiltechText("المتحصلات دون الضريبة","Net sale proceeds") to "${source.netProceeds} ${source.currency}",
        hiltechText("إجمالي ذمة العميل","Original receivable") to "${source.receivable} ${source.currency}",
        hiltechText("التحصيل المسجل","Allocated receipts") to "${source.allocated} ${source.currency}",
        hiltechText("الرصيد المستحق","Outstanding balance") to "${source.outstanding} ${source.currency}",
    ))
}

@Composable
private fun AssetFacts(facts: List<Pair<String,String>>) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (maxWidth>=720.dp) 3 else 2
        Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
            facts.chunked(columns).forEach { cells ->
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    cells.forEach { (label,value) -> HiltechKeyValue(label,value,Modifier.weight(1f)) }
                    repeat(columns-cells.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
internal fun FixedAssetAccountingReview(
    api: ApprovalApiClient, approval: ApprovalRequestDto, device: String, newOperation: () -> String,
    reauthenticate: () -> Unit, recorded: (String) -> Unit,
) = key(approval.approvalRequestId) {
    val scope = rememberCoroutineScope()
    var row by remember { mutableStateOf<AssetAccountingRowDto?>(null) }
    var reason by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var pending by remember { mutableStateOf<ApprovalDecisionRequestDto?>(null) }
    LaunchedEffect(reload) {
        failed = false
        try {
            row = api.fixedAssetAccountingReview(approval.approvalRequestId,device).also {
                check(it.id==approval.subjectId && it.state=="PENDING")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: HiltechApiException) {
            if (e.httpStatus==401 || e.code=="REAUTH_REQUIRED") reauthenticate()
            failed = true
        } catch (_: Exception) {
            failed = true
        }
    }
    fun decide(input: ApprovalDecisionRequestDto) {
        busy = true
        failed = false
        pending = input
        scope.launch {
            try {
                val result = api.decide(approval.approvalRequestId,input,device)
                check(result.approvalRequestId==approval.approvalRequestId)
                pending = null
                recorded(result.state)
            } catch (e: CancellationException) {
                throw e
            } catch (e: HiltechApiException) {
                if (e.httpStatus==401 || e.code=="REAUTH_REQUIRED") reauthenticate()
                failed = true
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }
    row?.let {
        AssetAccountingTerms(it)
        AssetField(hiltechText("سبب القرار","Decision reason"),reason,{reason=it},500,!busy && pending==null)
        if (pending==null) Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled=!busy && reason.isNotBlank(),onClick={decide(ApprovalDecisionRequestDto(newOperation(),"APPROVE",reason.trim()))}) {
                Text(hiltechText("اعتماد","Approve"))
            }
            OutlinedButton(enabled=!busy && reason.isNotBlank(),onClick={decide(ApprovalDecisionRequestDto(newOperation(),"REJECT",reason.trim()))}) {
                Text(hiltechText("رفض","Reject"))
            }
        }
    }
    if (failed) {
        Text(hiltechText("تعذر استكمال المراجعة.","Could not complete the review."),color=MaterialTheme.colorScheme.error)
        OutlinedButton(enabled=!busy,onClick={ val input=pending; if(input==null) reload++ else decide(input) }) {
            Text(hiltechText("إعادة المحاولة","Retry"))
        }
    }
}

@Composable
private fun AssetField(label: String,value: String,change: (String)->Unit,max: Int,editable: Boolean) {
    OutlinedTextField(value,{change(it.take(max))},label={Text(label)},enabled=editable,modifier=Modifier.fillMaxWidth(),singleLine=max<500)
}

@Composable
private fun AssetAccountPicker(label: String,value: String,accounts: List<SupplierClaimAccountDto>,change: (String)->Unit,editable: Boolean) {
    HiltechRecordPicker(label,value,accounts.map { HiltechRecordChoice(it.id,"${it.code} · ${it.name}") },
        change,allowKnownReference=false,enabled=editable)
}

@Composable
private fun assetAction(action: String) = when(action) {
    "CAPITALIZE" -> hiltechText("ربط تكلفة الأصل بقيد الإثبات","Link fixed asset cost")
    "DEPR_REVERSAL" -> hiltechText("عكس إهلاك مُرحّل","Posted depreciation reversal")
    "DEPRECIATE" -> hiltechText("ترحيل إهلاك الفترة","Post period depreciation")
    "SALE_RETIREMENT" -> hiltechText("استبعاد أصل بعد البيع","Derecognize sold asset")
    else -> hiltechText("استبعاد أصل بلا متحصلات","Derecognize asset without proceeds")
}

@Composable
internal fun FixedAssetJournalSource(
    api: FinancePaymentPreflightApiClient, org: String, installation: String, proposal: String, journal: String,
) {
    var open by remember { mutableStateOf(false) }
    var row by remember { mutableStateOf<AssetAccountingRowDto?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(open,proposal) {
        if (!open) return@LaunchedEffect
        row = null
        failed = false
        try {
            row = api.postedFixedAsset(org,proposal,installation).also { check(it.journalId==journal) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    OutlinedButton(onClick={open=!open}) {
        Text(if(open) hiltechText("إخفاء معالجة الأصل","Hide asset treatment") else hiltechText("فتح معالجة الأصل","Open asset treatment"))
    }
    if (open) {
        row?.let { AssetAccountingTerms(it) }
        if (failed) Text(hiltechText("تعذر فتح سجل الأصل.","Could not open the asset treatment."),color=MaterialTheme.colorScheme.error)
    }
}
