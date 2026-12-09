package com.hiltech.shared.core.inbox

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.padding
import com.hiltech.shared.core.design.HiltechSectionHeading
import com.hiltech.shared.core.design.HiltechShape
import com.hiltech.shared.core.design.LocalHiltechOperationalColors
import com.hiltech.shared.core.design.hiltechText
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.approval.ApprovalApiClient
import com.hiltech.shared.core.approval.ApprovalRequestDto
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.HiltechStateTag
import com.hiltech.shared.core.design.HiltechStateTone
import com.hiltech.shared.core.procurement.PurchaseOrderReviewApiClient
import com.hiltech.shared.core.procurement.PurchaseOrderReviewWorkspace
import com.hiltech.shared.core.procurement.PurchaseReviewCompletedDto
import com.hiltech.shared.core.procurement.purchaseReviewState
import com.hiltech.shared.core.finance.FinanceFinancingReviewApiClient
import com.hiltech.shared.core.finance.FinanceFinancingReviewSection
import com.hiltech.shared.core.finance.FinanceAccountingDeskApiClient
import com.hiltech.shared.core.finance.FINANCE_PERIOD_CLOSE_REVIEW_SUBJECT
import com.hiltech.shared.core.finance.FinanceGlPeriodCloseApiClient
import com.hiltech.shared.core.finance.FinanceGlPeriodCloseReviewSection
import com.hiltech.shared.core.projects.ProjectProgressCertificateReview
import com.hiltech.shared.core.projects.PROJECT_VARIATION_REVIEW
import com.hiltech.shared.core.projects.ProjectVariationReview
import com.hiltech.shared.core.payroll.PAYROLL_FINAL_PAY_SCOPE_SUBJECT
import com.hiltech.shared.core.payroll.PayrollFinalPayScopeReview
import com.hiltech.shared.core.warehouse.ASSET_RETIREMENT_REVIEW
import com.hiltech.shared.core.warehouse.AssetRetirementReview
import com.hiltech.shared.core.warehouse.SUPPLIER_RETURN_REVIEW
import com.hiltech.shared.core.warehouse.SupplierReturnClaimReview
import com.hiltech.shared.core.finance.SUPPLIER_PAYMENT_REVIEW
import com.hiltech.shared.core.finance.SupplierPaymentReview
import com.hiltech.shared.core.finance.SUPPLIER_CREDIT_ADJUSTMENT_REVIEW
import com.hiltech.shared.core.finance.SupplierCreditAdjustmentReview
import com.hiltech.shared.core.finance.SUPPLIER_COMMERCIAL_CLAIM_REVIEW
import com.hiltech.shared.core.finance.SupplierClaimReview
import com.hiltech.shared.core.finance.FIXED_ASSET_ACCOUNTING_REVIEW
import com.hiltech.shared.core.finance.FixedAssetAccountingReview
import com.hiltech.shared.core.finance.AssetCertificationReview
import com.hiltech.shared.core.finance.CompanyPeriodCertificationApproval
import com.hiltech.shared.core.finance.SERVICE_PAYABLE_SUBJECT
import com.hiltech.shared.core.finance.ServicePayableApproval
import com.hiltech.shared.core.finance.COMPANY_PERIOD_CERTIFICATION_SUBJECT
import com.hiltech.shared.core.finance.RENEWAL_BILLING_SUBJECT
import com.hiltech.shared.core.finance.RenewalBillingApproval
import com.hiltech.shared.core.finance.CONTRACT_TERMINATION_SUBJECT
import com.hiltech.shared.core.finance.ContractTerminationApproval
import com.hiltech.shared.core.finance.PROJECT_RETENTION_SUBJECT
import com.hiltech.shared.core.finance.ProjectRetentionApproval
import com.hiltech.shared.core.finance.PROJECT_COST_DISTRIBUTION_SUBJECT
import com.hiltech.shared.core.finance.ProjectCostDistributionApproval
import com.hiltech.shared.core.finance.ASSET_CERTIFICATION_REVIEW
import com.hiltech.shared.core.finance.SUPPLIER_CREDIT_REVIEW
import com.hiltech.shared.core.finance.SUPPLIER_BANK_RETURN_REVIEW
import com.hiltech.shared.core.finance.SupplierBankReturnReview
import com.hiltech.shared.core.finance.SupplierCreditReview
import com.hiltech.shared.core.projects.PROJECT_PROGRESS_REVIEW
import com.hiltech.shared.core.service.ContractSlaReview
import com.hiltech.shared.core.service.CONTRACT_SLA_REVIEW
import com.hiltech.shared.core.service.PREVENTIVE_REVIEW
import com.hiltech.shared.core.service.PREVENTIVE_CANCELLATION_REVIEW
import com.hiltech.shared.core.service.PreventiveScheduleReview
import com.hiltech.shared.core.finance.StockConsumptionReviewSection
import com.hiltech.shared.core.finance.StocktakeJournalReviewSection
import com.hiltech.shared.core.finance.FinancingReviewCompletedDto
import com.hiltech.shared.core.design.hiltechDateText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class InboxFilter(val label: String, val arabic: String) {
    Attention("Needs you", "يحتاج قرارك"), Unread("Unread", "غير مقروء"), All("All", "الكل"),
}

private data class InboxDetail(
    val item: InboxItemDto,
    val approval: ApprovalRequestDto?,
    val purchaseReceipt: PurchaseReviewCompletedDto? = null,
    val financingReceipt: FinancingReviewCompletedDto? = null,
)

data class InboxApprovalLink(val inboxItemId: String, val approvalRequestId: String)

internal fun inboxApprovalLinkMatches(item: InboxItemDto, link: InboxApprovalLink): Boolean =
    item.inboxItemId == link.inboxItemId && item.sourceType == "APPROVAL_REQUEST" &&
        item.actionKey == "DECIDE_APPROVAL" && item.sourceId == link.approvalRequestId

@Composable
fun InboxWorkspace(
    sessionScope: String,
    inbox: InboxApiClient,
    approvals: ApprovalApiClient,
    installationId: String,
    newOperationId: () -> String,
    purchaseReviews: PurchaseOrderReviewApiClient? = null,
    onReauthenticate: () -> Unit = {},
    financingReviews: FinanceFinancingReviewApiClient? = null,
    exportFinancingDocument: (suspend (String,String,ByteArray,String)->Boolean)? = null,
    stockConsumptionReviews:FinanceAccountingDeskApiClient?=null,
    periodCloseReviews: FinanceGlPeriodCloseApiClient? = null,
    approvalLink: InboxApprovalLink? = null,
    onExitApproval: () -> Unit = {},
) = key(sessionScope, installationId, approvalLink) {
    val jobs = rememberCoroutineScope()
    val colors = LocalHiltechOperationalColors.current
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(InboxFilter.Attention) }
    var items by remember { mutableStateOf<List<InboxItemDto>>(emptyList()) }
    var nextCursor by remember { mutableStateOf<String?>(null) }
    var selectedId by remember { mutableStateOf(approvalLink?.inboxItemId) }
    var detail by remember { mutableStateOf<InboxDetail?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var listing by remember { mutableStateOf(approvalLink == null) }
    var opening by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var listError by remember { mutableStateOf<String?>(null) }
    var detailError by remember { mutableStateOf<String?>(null) }
    var readOperation by remember { mutableStateOf<String?>(null) }

    suspend fun loadPage(cursor: String?): InboxPageDto = when (filter) {
        InboxFilter.Attention -> inbox.workQueue(installationId, cursor = cursor)
        InboxFilter.Unread -> inbox.inbox(installationId, cursor = cursor, read = "UNREAD")
        InboxFilter.All -> inbox.inbox(installationId, cursor = cursor)
    }

    LaunchedEffect(filter, revision) {
        if (approvalLink != null) return@LaunchedEffect
        listing = true
        items = emptyList()
        nextCursor = null
        listError = null
        try {
            val page = loadPage(null)
            items = page.items
            nextCursor = page.nextCursor
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            listError = "LIST_FAILED"
        } finally {
            listing = false
        }
    }

    LaunchedEffect(selectedId, revision) {
        detail = null
        detailError = null
        readOperation = null
        val id = selectedId ?: return@LaunchedEffect
        opening = true
        try {
            val item = inbox.one(id, installationId)
            if (item.inboxItemId != id || (approvalLink != null && !inboxApprovalLinkMatches(item, approvalLink))) {
                error("Inbox source mismatch")
            }
            val approval = if (item.sourceType == "APPROVAL_REQUEST") {
                try {
                    approvals.one(item.sourceId, installationId).takeIf { it.approvalRequestId == item.sourceId }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            } else null
            val purchaseReceipt = if (approval == null && item.sourceType == "APPROVAL_REQUEST" && purchaseReviews != null) {
                try { purchaseReviews.completed(item.sourceId, installationId) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            } else null
            val financingReceipt=if(approval==null&&purchaseReceipt==null&&item.sourceType=="APPROVAL_REQUEST"&&financingReviews!=null){
                try{financingReviews.completed(item.sourceId,installationId)}
                catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){null}
            }else null
            detail = InboxDetail(item, approval, purchaseReceipt,financingReceipt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            detailError = "DETAIL_FAILED"
        } finally {
            opening = false
        }
    }

    val listPane: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                InboxFilter.entries.forEach { choice ->
                    FilterChip(
                        selected = filter == choice,
                        enabled = !saving && !listing,
                        onClick = {
                            if (filter != choice) {
                                selectedId = null
                                filter = choice
                            }
                        },
                        label = { Text(hiltechText(choice.arabic, choice.label)) },
                    )
                }
            }
            if (listing) CircularProgressIndicator()
            listError?.let { Text(inboxErrorLabel(it), color = MaterialTheme.colorScheme.error) }
            if (items.isEmpty() && !listing && listError == null) {
                HiltechPanel(Modifier.fillMaxWidth()) {
                    Text(
                        when (filter) {
                            InboxFilter.Attention -> hiltechText("لا توجد قرارات تنتظرك", "You’re caught up")
                            InboxFilter.Unread -> hiltechText("لا توجد رسائل غير مقروءة", "No unread items")
                            InboxFilter.All -> hiltechText("الوارد فارغ", "Your inbox is empty")
                        },
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }
            OutlinedTextField(query, { query = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(hiltechText("ابحث في الوارد المعروض", "Search visible inbox")) })
            val approvalTitle = hiltechText("طلب موافقة", "Approval request")
            val matching = items.filter { item -> query.isBlank() || (if (item.safeTitleCode == "APPROVAL_DECISION_REQUIRED") approvalTitle else humanizeInboxCode(item.safeTitleCode)).contains(query.trim(), true) || item.safeSummary?.contains(query.trim(), true) == true }
            if (matching.isEmpty() && items.isNotEmpty()) Text(hiltechText("لا توجد نتائج مطابقة.", "No matching items."))
            matching.forEach { item ->
                Surface(onClick = { selectedId = item.inboxItemId }, enabled = !saving,
                    modifier = Modifier.fillMaxWidth(), shape = HiltechShape.medium,
                    color = if (selectedId == item.inboxItemId) colors.selected else colors.surface, contentColor = colors.primaryText) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(inboxTitle(item), style = MaterialTheme.typography.titleMedium,
                                fontWeight = if (item.read) FontWeight.Normal else FontWeight.SemiBold)
                            if (!item.read) Text(hiltechText("غير مقروء", "Unread"), color = colors.accent, style = MaterialTheme.typography.labelMedium)
                            item.safeSummary?.takeIf(String::isNotBlank)?.let {
                                Text(it, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        TextButton(enabled = !saving, onClick = { selectedId = item.inboxItemId }) {
                            Text(if (selectedId == item.inboxItemId) hiltechText("مفتوح", "Selected") else hiltechText("فتح", "Open"))
                        }
                    }
                }
            }
            nextCursor?.let { cursor ->
                OutlinedButton(enabled = !listing && !saving, onClick = {
                    listing = true
                    listError = null
                    jobs.launch {
                        try {
                            val page = loadPage(cursor)
                            items = (items + page.items).distinctBy(InboxItemDto::inboxItemId)
                            nextCursor = page.nextCursor
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            listError = "PAGE_FAILED"
                        } finally {
                            listing = false
                        }
                    }
                }) { Text(hiltechText("تحميل المزيد", "Load more")) }
            }
        }
    }

    val detailPane: @Composable () -> Unit = {
        HiltechPanel(Modifier.fillMaxWidth()) {
            TextButton(enabled = !saving, onClick = {
                if (approvalLink != null) onExitApproval() else selectedId = null
            }) {
                Text(if (approvalLink != null) hiltechText("الرجوع للإدارة", "Back to executive home")
                    else hiltechText("العودة إلى الوارد", "Back to inbox"))
            }
            if (opening) CircularProgressIndicator()
            detailError?.let { Text(inboxErrorLabel(it), color = MaterialTheme.colorScheme.error) }
            detail?.takeIf { it.item.inboxItemId == selectedId }?.let { entry ->
                val item = entry.item
                Text(inboxTitle(item), style = MaterialTheme.typography.titleLarge)
                HiltechStateTag(
                    when {
                        item.actionable -> hiltechText("يحتاج قرارك", "Needs your decision")
                        item.state == "RESOLVED" -> hiltechText("تم الحل", "Resolved")
                        else -> hiltechText("للاطلاع", "For your information")
                    },
                    if (item.actionable) HiltechStateTone.ATTENTION else HiltechStateTone.NEUTRAL,
                )
                item.safeSummary?.takeIf(String::isNotBlank)?.let { Text(it) }
                if (item.sourceType == SLA_ESCALATION_SOURCE) {
                    InboxSlaEscalation(inbox, item, installationId, newOperationId) {
                        detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"))
                        items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                            else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                    }
                }
                entry.approval?.let { approval ->
                    if (approval.subjectType == "PROCUREMENT_PO_CANDIDATE") {
                        if (purchaseReviews == null) Text(hiltechText("مراجعة المشتريات غير متاحة حاليًا في هذه الجلسة. حدّث الاتصال أو راجع مسؤول النظام.",
                            "Purchasing review is currently unavailable in this session. Refresh the connection or contact the administrator."))
                        else PurchaseOrderReviewWorkspace(
                            client = purchaseReviews, candidateId = approval.subjectId, approvalRequestId = approval.approvalRequestId,
                            installationId = installationId, newOperationId = newOperationId,
                            onReauthenticate = onReauthenticate,
                            onRecorded = { result ->
                                detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = result.approvalState))
                                items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                    else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                            },
                        )
                    } else if(approval.subjectType=="FINANCE_STOCKTAKE_POSTING"){
                        if(stockConsumptionReviews==null)Text(hiltechText("مراجعة قيد الجرد غير متاحة في هذه الجلسة.","Stocktake journal review is unavailable in this session."))
                        else StocktakeJournalReviewSection(stockConsumptionReviews,approvals,approval,installationId,newOperationId,exportFinancingDocument,onReauthenticate){state->
                            detail=entry.copy(item=item.copy(actionable=false,state="RESOLVED"),approval=approval.copy(state=state))
                            items=if(filter==InboxFilter.Attention)items.filterNot{it.inboxItemId==item.inboxItemId}
                                else items.map{if(it.inboxItemId==item.inboxItemId)it.copy(actionable=false,state="RESOLVED")else it}
                        }
                    } else if(approval.subjectType=="FINANCE_STOCK_CONSUMPTION"&&stockConsumptionReviews!=null){
                        StockConsumptionReviewSection(stockConsumptionReviews,approvals,approval,installationId,newOperationId,onReauthenticate){state->
                            detail=entry.copy(item=item.copy(actionable=false,state="RESOLVED"),approval=approval.copy(state=state))
                            items=if(filter==InboxFilter.Attention)items.filterNot{it.inboxItemId==item.inboxItemId}
                                else items.map{if(it.inboxItemId==item.inboxItemId)it.copy(actionable=false,state="RESOLVED")else it}
                        }
                    } else if(approval.subjectType=="FINANCE_FINANCING_RECEIPT"&&financingReviews!=null&&exportFinancingDocument!=null){
                        FinanceFinancingReviewSection(financingReviews,approvals,approval,installationId,newOperationId,exportFinancingDocument,onReauthenticate){state->
                            detail=entry.copy(item=item.copy(actionable=false,state="RESOLVED"),approval=approval.copy(state=state))
                            items=if(filter==InboxFilter.Attention)items.filterNot{it.inboxItemId==item.inboxItemId}
                                else items.map{if(it.inboxItemId==item.inboxItemId)it.copy(actionable=false,state="RESOLVED")else it}
                        }
                    } else if (approval.subjectType == PAYROLL_FINAL_PAY_SCOPE_SUBJECT && item.actionable) {
                        PayrollFinalPayScopeReview(approvals, approval, installationId, newOperationId, onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == SUPPLIER_BANK_RETURN_REVIEW && item.actionable) {
                        SupplierBankReturnReview(approvals,approval,installationId,newOperationId,onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == SUPPLIER_CREDIT_ADJUSTMENT_REVIEW && item.actionable) {
                        SupplierCreditAdjustmentReview(approvals, approval, installationId, newOperationId, onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == FIXED_ASSET_ACCOUNTING_REVIEW && item.actionable) {
                        FixedAssetAccountingReview(approvals, approval, installationId, newOperationId, onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == PROJECT_COST_DISTRIBUTION_SUBJECT && item.actionable) {
                        ProjectCostDistributionApproval(approvals,approval,installationId,newOperationId,onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == PROJECT_RETENTION_SUBJECT && item.actionable) {
                        ProjectRetentionApproval(approvals,approval,installationId,newOperationId,onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == CONTRACT_TERMINATION_SUBJECT && item.actionable) {
                        ContractTerminationApproval(approvals,approval,installationId,newOperationId,onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == RENEWAL_BILLING_SUBJECT && item.actionable) {
                        RenewalBillingApproval(approvals,approval,installationId,newOperationId,onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == SERVICE_PAYABLE_SUBJECT && item.actionable) {
                        ServicePayableApproval(approvals,approval,installationId,newOperationId,onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == COMPANY_PERIOD_CERTIFICATION_SUBJECT && item.actionable) {
                        CompanyPeriodCertificationApproval(approvals,approval,installationId,newOperationId,onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == ASSET_CERTIFICATION_REVIEW && item.actionable) {
                        AssetCertificationReview(approvals,approval,installationId,newOperationId,onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == SUPPLIER_COMMERCIAL_CLAIM_REVIEW && item.actionable) {
                        SupplierClaimReview(approvals, approval, installationId, newOperationId, onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == SUPPLIER_CREDIT_REVIEW && item.actionable) {
                        SupplierCreditReview(approvals, approval, installationId, newOperationId, onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == SUPPLIER_PAYMENT_REVIEW && item.actionable) {
                        SupplierPaymentReview(approvals, approval, installationId, newOperationId, onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == SUPPLIER_RETURN_REVIEW && item.actionable) {
                        SupplierReturnClaimReview(approvals, approval, installationId, newOperationId, onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == ASSET_RETIREMENT_REVIEW && item.actionable) {
                        AssetRetirementReview(approvals, approval, installationId, newOperationId, onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == PROJECT_VARIATION_REVIEW && item.actionable) {
                        ProjectVariationReview(approvals, approval, installationId, newOperationId, onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType in setOf(PREVENTIVE_REVIEW, PREVENTIVE_CANCELLATION_REVIEW) && item.actionable) {
                        PreventiveScheduleReview(approvals, approval, installationId, newOperationId, onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == CONTRACT_SLA_REVIEW && item.actionable) {
                        ContractSlaReview(approvals,approval,installationId,newOperationId,onReauthenticate) { state ->
                            detail = entry.copy(item=item.copy(actionable=false,state="RESOLVED"),approval=approval.copy(state=state))
                            items = if(filter==InboxFilter.Attention) items.filterNot { it.inboxItemId==item.inboxItemId }
                                else items.map { if(it.inboxItemId==item.inboxItemId) it.copy(actionable=false,state="RESOLVED") else it }
                        }
                    } else if (approval.subjectType == PROJECT_PROGRESS_REVIEW && item.actionable) {
                        ProjectProgressCertificateReview(approvals,approval,installationId,newOperationId,onReauthenticate) { state ->
                            detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"), approval = approval.copy(state = state))
                            items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                        }
                    } else if (approval.subjectType == FINANCE_PERIOD_CLOSE_REVIEW_SUBJECT && item.actionable) {
                        if (periodCloseReviews == null) {
                            Text(hiltechText("مراجعة إقفال الفترة غير متاحة في هذه الجلسة.", "Period close review is unavailable in this session."))
                        } else {
                            FinanceGlPeriodCloseReviewSection(periodCloseReviews, approvals, approval, installationId,
                                newOperationId, onReauthenticate) { state ->
                                detail = entry.copy(item = item.copy(actionable = false, state = "RESOLVED"),
                                    approval = approval.copy(state = state))
                                items = if (filter == InboxFilter.Attention) items.filterNot { it.inboxItemId == item.inboxItemId }
                                    else items.map { if (it.inboxItemId == item.inboxItemId) it.copy(actionable = false, state = "RESOLVED") else it }
                            }
                        }
                    } else {
                        Text(humanizeInboxCode(approval.subjectType), style = MaterialTheme.typography.titleMedium)
                        HiltechKeyValue(hiltechText("حالة الموافقة", "Approval status"), humanizeInboxCode(approval.state))
                        HiltechKeyValue(hiltechText("إصدار السجل", "Record version"), approval.subjectVersion.toString())
                        HiltechKeyValue(hiltechText("تاريخ الطلب", "Requested at"), approval.createdAt)
                        approval.safeReasonSummary?.takeIf(String::isNotBlank)?.let { Text(it) }
                    }
                }
                HiltechKeyValue(hiltechText("تاريخ آخر تحديث", "Last updated"), item.updatedAt)
                entry.purchaseReceipt?.let { recorded ->
                    HiltechStateTag(purchaseReviewState(recorded.approvalState), HiltechStateTone.CURRENT)
                    Text(if (recorded.decidedByCurrentUser) hiltechText("هذا هو القرار المسجل من حسابك على مقترح الشراء.",
                        "This is the decision recorded by your account on the purchase proposal.") else hiltechText(
                        "أُغلقت المراجعة القديمة في السجل، ولم تُسجّل موافقة على المقترح.", "The outdated review was closed in the record; no proposal approval was recorded."))
                    HiltechKeyValue(hiltechText("تاريخ الإغلاق", "Completed on"), hiltechDateText(recorded.completedAt.take(10)))
                }
                entry.financingReceipt?.let{recorded->
                    HiltechStateTag(if(recorded.state=="APPROVED")hiltechText("استلام التمويل معتمد","Financing receipt approved")
                        else hiltechText("قرار التمويل مسجل","Financing decision recorded"),HiltechStateTone.CURRENT)
                    HiltechKeyValue(hiltechText("القرار","Decision"),humanizeInboxCode(recorded.state))
                    HiltechKeyValue(hiltechText("تاريخ القرار","Decision date"),hiltechDateText(recorded.completedAt.take(10)))
                }
                if (item.sourceType == "APPROVAL_REQUEST" && entry.approval == null && entry.purchaseReceipt == null && entry.financingReceipt==null) {
                    Text(hiltechText("تفاصيل الموافقة غير متاحة في هذه الجلسة.", "The approval details are unavailable for this session."))
                }
                OutlinedButton(enabled = !saving && !opening, onClick = {
                    val request = InboxReadStateRequestDto(readOperation ?: newOperationId().also { readOperation = it })
                    saving = true
                    detailError = null
                    jobs.launch {
                        try {
                            val response = if (item.read) inbox.markUnread(item.inboxItemId, request, installationId)
                            else inbox.markRead(item.inboxItemId, request, installationId)
                            if (response.inboxItemId != item.inboxItemId) error("Inbox source mismatch")
                            readOperation = null
                            detail = entry.copy(item = item.copy(read = response.read))
                            items = if (filter == InboxFilter.Unread && response.read) {
                                items.filterNot { it.inboxItemId == response.inboxItemId }
                            } else {
                                items.map { if (it.inboxItemId == response.inboxItemId) it.copy(read = response.read) else it }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            detailError = "READ_FAILED"
                        } finally {
                            saving = false
                        }
                    }
                }) { Text(if (item.read) hiltechText("تحديد كغير مقروء", "Mark unread") else hiltechText("تحديد كمقروء", "Mark read")) }
            }
        }
    }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { HiltechSectionHeading("INBOX", hiltechText("الوارد والقرارات", "Inbox & decisions"), hiltechText("الطلبات والتنبيهات الموجهة إليك.", "Requests and notifications assigned to you.")) }
        TextButton(enabled = !saving && !listing && !opening, onClick = { revision += 1 }) { Text(hiltechText("تحديث", "Refresh")) }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (approvalLink != null) {
            detailPane()
        } else if (maxWidth < 720.dp) {
            if (selectedId == null) listPane() else detailPane()
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f)) { listPane() }
                Column(Modifier.weight(1.25f)) {
                    if (selectedId != null) detailPane()
                    else HiltechPanel(Modifier.fillMaxWidth()) {
                        Text(hiltechText("تفاصيل الوارد", "Inbox details"), style = MaterialTheme.typography.titleLarge)
                        Text(hiltechText("اختر طلبًا من القائمة لقراءة مصدره وحالته.", "Select an item to inspect its source and status."))
                    }
                }
            }
        }
    }
}

@Composable
private fun inboxTitle(item: InboxItemDto): String = when (item.safeTitleCode) {
    "APPROVAL_DECISION_REQUIRED" -> hiltechText("طلب موافقة", "Approval request")
    "SLA_RESPONSE_ESCALATED" -> hiltechText("تصعيد تأخر الرد التعاقدي", "Contractual response escalation")
    "SLA_RESOLUTION_ESCALATED" -> hiltechText("تصعيد تأخر الحل التعاقدي", "Contractual resolution escalation")
    else -> humanizeInboxCode(item.safeTitleCode)
}

@Composable
private fun inboxErrorLabel(code: String): String = when (code) {
    "LIST_FAILED" -> hiltechText("تعذر تحميل الوارد. حدّث البيانات للمحاولة مرة أخرى.", "Couldn’t load the inbox. Refresh to try again.")
    "DETAIL_FAILED" -> hiltechText("الطلب غير متاح. حدّث البيانات للتحقق من الصلاحية والحالة.", "This item is unavailable. Refresh for current access and status.")
    "PAGE_FAILED" -> hiltechText("تعذر تحميل المزيد من الطلبات.", "Couldn’t load more items. Try again.")
    "READ_FAILED" -> hiltechText("تعذر تحديث حالة القراءة. حاول مرة أخرى.", "Couldn’t update the read status. Try again.")
    else -> code
}

private fun humanizeInboxCode(code: String): String =
    code.lowercase().replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
