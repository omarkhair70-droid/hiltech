package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.NativeOperationalWorkspace
import com.hiltech.shared.core.OperationalWorkspaceBack
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.HiltechStateTag
import com.hiltech.shared.core.design.HiltechStateTone
import com.hiltech.shared.core.design.LocalHiltechOperationalColors
import com.hiltech.shared.core.design.hiltechDateText
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.finance.FinanceProjectSourceApiClient.Companion.EVENT_PAGE_SIZE
import com.hiltech.shared.core.finance.FinanceProjectSourceApiClient.Companion.PROJECT_PAGE_SIZE
import com.hiltech.shared.core.network.HiltechApiException
import kotlinx.coroutines.CancellationException

fun financeProjectSourcesWorkspace(
    client: FinanceProjectSourceApiClient,
    org: String,
    installation: String,
    newAllocationOperation: (() -> String)? = null,
    costDistributionSession: ProjectCostDistributionSession = ProjectCostDistributionSession(),
    onReauthenticate: () -> Unit,
): NativeOperationalWorkspace = NativeOperationalWorkspace(
    id = "finance-project-sources",
    label = "السجلات المالية للمشاريع",
    canReadSource = {
        try {
            client.choices(org, "", 0, installation)
            true
        } catch (failure: HiltechApiException) {
            if (failure.httpStatus in setOf(401, 403, 404)) false else throw failure
        }
    },
    content = { key(client, org, installation) { ProjectFinanceSources(client, org, installation, onReauthenticate,
        newAllocationOperation = newAllocationOperation,costDistributionSession=costDistributionSession) } },
)

@Composable
internal fun ProjectFinanceSources(
    client: FinanceProjectSourceApiClient,
    org: String,
    installation: String,
    onReauthenticate: () -> Unit,
    initialProject: FinanceProjectChoiceDto? = null,
    onBackToProject: (() -> Unit)? = null,
    linkedBackLabel: String? = null,
    newAllocationOperation: (() -> String)? = null,
    costDistributionSession: ProjectCostDistributionSession? = null,
) {
    var input by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    var selected by remember(initialProject) { mutableStateOf(initialProject) }
    var choiceOffset by remember { mutableIntStateOf(0) }
    var eventOffset by remember { mutableIntStateOf(0) }
    var revision by remember { mutableIntStateOf(0) }
    var choices by remember { mutableStateOf<FinanceProjectChoicesDto?>(null) }
    var report by remember { mutableStateOf<FinanceProjectEventsDto?>(null) }
    var failure by remember { mutableStateOf<Exception?>(null) }
    var loading by remember { mutableStateOf(true) }
    val project = selected
    var billingOpen by remember(client,org,installation,project?.id) { mutableStateOf(false) }
    LaunchedEffect(client, org, installation, project, search, choiceOffset, eventOffset, revision) {
        choices = null
        report = null
        failure = null
        loading = true
        try {
            if (project == null) choices = client.choices(org, search, choiceOffset, installation)
            else report = client.events(org, project.id, eventOffset, installation)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = error
        }
        loading = false
    }

    val showBilling = billingOpen && project != null && report?.projectId == project.id && report?.canReadBilling == true
    if (showBilling || project != null) {
        OperationalWorkspaceBack {
            when {
                showBilling -> billingOpen = false
                onBackToProject != null -> onBackToProject()
                else -> { selected = null; eventOffset = 0 }
            }
        }
    }
    if (showBilling && project != null) {
        ProjectBillingWorkspace(client,org,project,installation,onReauthenticate) { billingOpen=false }
        return
    }

    key(project?.id, choiceOffset, eventOffset) {
        val colors = LocalHiltechOperationalColors.current
        Surface(Modifier.fillMaxSize(), color = colors.canvas, contentColor = colors.primaryText) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                LazyColumn(
                    modifier = Modifier.widthIn(max = 960.dp).fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (project == null) {
                        if(newAllocationOperation!=null && costDistributionSession!=null) item(key="project-cost-distribution") {
                            ProjectCostDistributionPanel(client,org,installation,newAllocationOperation,onReauthenticate,
                                costDistributionSession) { revision++ }
                        }
                        item {
                            OutlinedTextField(
                                value = input,
                                onValueChange = { input = it.take(100) },
                                label = { Text(hiltechText("اسم المشروع أو رمزه", "Project name or code")) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedButton(onClick = {
                                search = input.trim()
                                choiceOffset = 0
                                revision += 1
                            }) { Text(hiltechText("بحث", "Search")) }
                        }
                    } else {
                        item {
                            TextButton(onClick = onBackToProject ?: { selected = null; eventOffset = 0 }) {
                                val label = if (onBackToProject == null) {
                                    hiltechText("كل المشاريع", "All projects")
                                } else {
                                    linkedBackLabel ?: hiltechText("الرجوع إلى المشروع", "Back to project")
                                }
                                Text(label)
                            }
                            HiltechPanel(Modifier.fillMaxWidth()) {
                                Text(hiltechText("مالية المشروع", "Project finance"), style = MaterialTheme.typography.labelLarge,
                                    color = colors.accent)
                                Text(project.name, style = MaterialTheme.typography.headlineSmall)
                                Text(project.code, style = MaterialTheme.typography.bodyMedium, color = colors.secondaryText)
                            }
                        }
                    }
                    if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    failure?.let { error ->
                        item {
                            val unauthorized = (error as? HiltechApiException)?.let {
                                it.httpStatus == 401 || it.code == "REAUTH_REQUIRED"
                            } == true
                            val denied = (error as? HiltechApiException)?.httpStatus in setOf(403, 404)
                            val message = when {
                                unauthorized -> hiltechText("يلزم تسجيل الدخول.", "Sign in to continue.")
                                denied -> hiltechText("المصدر غير متاح للصلاحية الحالية.", "The source is unavailable with your current access.")
                                else -> hiltechText("تعذر تحميل السجلات.", "The records could not be loaded.")
                            }
                            Text(message, color = MaterialTheme.colorScheme.error)
                            OutlinedButton(onClick = { if (unauthorized) onReauthenticate() else revision += 1 }) {
                                Text(if (unauthorized) hiltechText("تسجيل الدخول", "Sign in") else hiltechText("إعادة المحاولة", "Try again"))
                            }
                        }
                    }
                    choices?.let { page ->
                        if (page.projects.isEmpty()) item {
                            Text(hiltechText("لا توجد مشاريع مطابقة.", "No projects match your search."))
                        }
                        items(page.projects, key = { it.id }) { choice ->
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    choices = null
                                    eventOffset = 0
                                    selected = choice
                                },
                            ) {
                                Column(Modifier.fillMaxWidth()) {
                                    Text(choice.name, style = MaterialTheme.typography.titleSmall)
                                    Text(choice.code, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        item { ProjectSourcePaging(page.offset, page.hasMore, PROJECT_PAGE_SIZE) { choiceOffset = it } }
                    }
                    report?.takeIf { it.projectId == project?.id }?.let { page ->
                        item {
                            HiltechKeyValue(hiltechText("آخر قراءة من الخادم", "Source observed at"), page.observedAt)
                            if (page.canReadBilling) OutlinedButton(onClick = { billingOpen=true }) {
                                Text(hiltechText("العقود والفوترة", "Contracts and billing"))
                            }
                            TextButton(onClick = { eventOffset = 0; revision += 1 }) {
                                Text(hiltechText("تحديث السجلات", "Refresh records"))
                            }
                        }
                        page.postedContribution?.let { rows ->
                            item { ProjectPostedContribution(rows) }
                        }
                        if (page.records.isEmpty()) item {
                            Text(hiltechText("لا توجد سجلات مالية ضمن المصادر المعروضة لهذا المشروع.", "No records are available for this project in the covered sources."))
                        }
                        items(page.records, key = { it.sourceKind + ":" + it.sourceId }) { event ->
                            ProjectSourceEvent(event)
                        }
                        item { ProjectSourcePaging(page.offset, page.hasMore, EVENT_PAGE_SIZE) { eventOffset = it } }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProjectPostedContribution(rows: List<FinanceProjectPostedContributionDto>) {
    var expanded by remember { mutableStateOf(false) }
    val latestPeriod = rows.firstOrNull()?.periodId
    val visibleRows = if (expanded) rows else rows.filter { it.periodId == latestPeriod }
    HiltechPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(hiltechText("مساهمة المشروع المرحّلة", "Posted project contribution"), style = MaterialTheme.typography.titleMedium)
            if (rows.isEmpty()) {
                Text(hiltechText("مفيش قيود إيراد أو تكلفة مباشرة مرحّلة ضمن المصادر المغطاة.",
                    "No posted revenue or direct costs in the covered sources."))
            } else {
                Text(hiltechText("إيراد المبيعات بعد استبعاد الضريبة، مطروح منه المصروف المباشر المرحّل في نفس الفترة والعملة.",
                    "Sales revenue excluding tax, less posted direct expense in the same period and currency."),
                    style = MaterialTheme.typography.bodySmall)
                visibleRows.forEach { row ->
                    key(row.periodId, row.currency) {
                        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Text("${hiltechDateText(row.periodStart)} – ${hiltechDateText(row.periodEnd)} · ${row.currency}",
                                style = MaterialTheme.typography.titleSmall)
                            BoxWithConstraints(Modifier.fillMaxWidth()) {
                                if (maxWidth >= 560.dp) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                        PostedContributionFacts(row, Modifier.weight(1f))
                                    }
                                } else {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        PostedContributionFacts(row, Modifier)
                                    }
                                }
                            }
                            if (row.journalsNeedingReview > 0) HiltechStateTag(
                                hiltechText("قيود تكلفة مصدرها يحتاج مراجعة ${row.journalsNeedingReview}",
                                    "Cost journals with sources needing review ${row.journalsNeedingReview}"),
                                HiltechStateTone.ATTENTION,
                            )
                        }
                    }
                }
                if (rows.any { it.periodId != latestPeriod }) TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) hiltechText("إخفاء الفترات الأقدم", "Hide older periods")
                        else hiltechText("عرض الفترات الأقدم", "Show older periods"))
                }
                Text(hiltechText("النتيجة بعد التوزيع تحتسب حصص التكاليف المسجلة للمشروع.",
                    "The result after allocation includes shared costs recorded for the project."),
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun PostedContributionFacts(row: FinanceProjectPostedContributionDto, modifier: Modifier) {
    HiltechKeyValue(hiltechText("الإيراد", "Revenue"), row.revenue, modifier)
    HiltechKeyValue(hiltechText("التكلفة المباشرة", "Direct cost"), row.directCost, modifier)
    HiltechKeyValue(hiltechText("المساهمة", "Contribution"), row.contribution, modifier)
    row.allocatedCost?.let { HiltechKeyValue(hiltechText("التكلفة الموزّعة","Allocated cost"),it,modifier) }
    row.afterAllocatedCosts?.let { HiltechKeyValue(hiltechText("النتيجة بعد التوزيع","Result after allocation"),it,modifier) }
}

@Composable
private fun ProjectSourcePaging(offset: Int, hasMore: Boolean, pageSize: Int, onPage: (Int) -> Unit) {
    if (offset == 0 && !hasMore) return
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(enabled = offset > 0, onClick = { onPage(offset - pageSize) }) {
            Text(hiltechText("السابق", "Previous"))
        }
        TextButton(enabled = hasMore && offset + pageSize <= 100_000, onClick = { onPage(offset + pageSize) }) {
            Text(hiltechText("التالي", "Next"))
        }
    }
}

@Composable
private fun ProjectSourceEvent(event: FinanceProjectEventDto) {
    var expanded by remember { mutableStateOf(false) }
    HiltechPanel(Modifier.fillMaxWidth()) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= 560.dp) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.weight(1f)) { ProjectSourceStatus(event) }
                    Column(horizontalAlignment = Alignment.End) {
                        ProjectSourceAmount(event, expanded) { expanded = !expanded }
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ProjectSourceStatus(event)
                    ProjectSourceAmount(event, expanded) { expanded = !expanded }
                }
            }
        }
        if (expanded) SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HiltechKeyValue(hiltechText("وقت تسجيل المصدر", "Source recorded at"), event.sourceRecordedAt)
                HiltechKeyValue(hiltechText("مرجع السجل", "Record reference"), event.sourceRecordId ?: event.sourceId)
                event.journalId?.let { HiltechKeyValue(hiltechText("القيد المرحل", "Posted journal"), it) }
                event.reversalJournalId?.let { HiltechKeyValue(hiltechText("القيد العكسي", "Reversal journal"), it) }
                val start = event.fiscalPeriodStart
                val end = event.fiscalPeriodEnd
                if (start != null && end != null) {
                    HiltechKeyValue(hiltechText("بداية الفترة المالية", "Fiscal period starts"), hiltechDateText(start))
                    HiltechKeyValue(hiltechText("نهاية الفترة المالية", "Fiscal period ends"), hiltechDateText(end))
                }
                event.obligation?.let { obligation ->
                    obligation.dueDate?.let { due ->
                        HiltechKeyValue(hiltechText("تاريخ الاستحقاق", "Due date"), hiltechDateText(due))
                    }
                    obligation.outstandingAmount?.let { amount ->
                        HiltechKeyValue(hiltechText("المتبقي من الذمة", "Outstanding obligation"), "$amount ${event.currency}")
                    }
                    if (obligation.reviewRequired) {
                        HiltechStateTag(
                            hiltechText("تسوية الذمة تحتاج مراجعة", "Obligation settlement requires review"),
                            HiltechStateTone.ATTENTION,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProjectSourceStatus(event: FinanceProjectEventDto) {
    val type = when (event.sourceKind) {
        "AP_PAYABLE" -> hiltechText("ذمة مورد", "Supplier payable")
        "AR_RECEIVABLE" -> hiltechText("ذمة عميل", "Customer receivable")
        "STOCK_CONSUMPTION" -> hiltechText("تكلفة مواد مستخدمة", "Stock consumption cost")
        "EMPLOYEE_PERSONAL_EXPENSE_REIMBURSEMENT" -> hiltechText("رد مصروف موظف", "Employee expense reimbursement")
        else -> hiltechText("سجل مالي", "Financial record")
    }
    val (status, tone) = when {
        event.reversed -> hiltechText("القيد الأصلي معكوس", "Original entry reversed") to HiltechStateTone.NEUTRAL
        event.status == "GL_STOCK_COST_POSTED_SOURCE_CHANGED" ->
            hiltechText("مرحل · تغير مصدر التكلفة", "Posted · cost source changed") to HiltechStateTone.ATTENTION
        event.glRecognized -> hiltechText("مرحل إلى الدفتر", "Posted to the ledger") to HiltechStateTone.CURRENT
        event.observedBankAllocation ->
            hiltechText("إثبات بنكي مسجّل · بانتظار الترحيل", "Bank evidence recorded · awaiting posting") to HiltechStateTone.ATTENTION
        else -> hiltechText("مصدر مسجّل", "Source recorded") to HiltechStateTone.NEUTRAL
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(type, style = MaterialTheme.typography.titleMedium)
        HiltechStateTag(status, tone)
    }
}

@Composable
private fun ProjectSourceAmount(event: FinanceProjectEventDto, expanded: Boolean, toggleReferences: () -> Unit) {
    Text(event.originalAmount + " " + event.currency, style = MaterialTheme.typography.titleLarge)
    TextButton(onClick = toggleReferences) {
        Text(if (expanded) hiltechText("إخفاء المراجع", "Hide references") else hiltechText("عرض المراجع", "View references"))
    }
}
