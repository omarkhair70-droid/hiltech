package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.finance.FinanceProjectSourceApiClient.Companion.EVENT_PAGE_SIZE
import com.hiltech.shared.core.finance.FinanceProjectSourceApiClient.Companion.PROJECT_PAGE_SIZE
import com.hiltech.shared.core.network.HiltechApiException
import kotlinx.coroutines.CancellationException

fun financeProjectSourcesWorkspace(
    client: FinanceProjectSourceApiClient,
    org: String,
    installation: String,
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
    content = { key(client, org, installation) { ProjectFinanceSources(client, org, installation, onReauthenticate) } },
)

@Composable
private fun ProjectFinanceSources(
    client: FinanceProjectSourceApiClient,
    org: String,
    installation: String,
    onReauthenticate: () -> Unit,
) {
    var input by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<FinanceProjectChoiceDto?>(null) }
    var choiceOffset by remember { mutableIntStateOf(0) }
    var eventOffset by remember { mutableIntStateOf(0) }
    var revision by remember { mutableIntStateOf(0) }
    var choices by remember { mutableStateOf<FinanceProjectChoicesDto?>(null) }
    var report by remember { mutableStateOf<FinanceProjectEventsDto?>(null) }
    var failure by remember { mutableStateOf<Exception?>(null) }
    var loading by remember { mutableStateOf(true) }
    val project = selected
    LaunchedEffect(project, search, choiceOffset, eventOffset, revision) {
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

    key(project?.id, choiceOffset, eventOffset) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (project == null) {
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
                    TextButton(onClick = { selected = null }) {
                        Text(hiltechText("كل المشاريع", "All projects"))
                    }
                    Text(project.name, style = MaterialTheme.typography.titleLarge)
                    Text(project.code, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        hiltechText(
                            "مبالغ المستندات والقيود المرتبطة بالمشروع. ربحية المشروع تحتاج تغطية محاسبية كاملة.",
                            "Source amounts and posted entries tied to this project. Profitability requires complete accounting coverage.",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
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
                    TextButton(onClick = { eventOffset = 0; revision += 1 }) {
                        Text(hiltechText("تحديث السجلات", "Refresh records"))
                    }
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
    HiltechPanel {
        val type = when (event.sourceKind) {
            "AP_PAYABLE" -> hiltechText("ذمة مورد", "Supplier payable")
            "AR_RECEIVABLE" -> hiltechText("ذمة عميل", "Customer receivable")
            "STOCK_CONSUMPTION" -> hiltechText("تكلفة مواد مستخدمة", "Stock consumption cost")
            "EMPLOYEE_PERSONAL_EXPENSE_REIMBURSEMENT" -> hiltechText("رد مصروف موظف", "Employee expense reimbursement")
            else -> hiltechText("سجل مالي", "Financial record")
        }
        Text(type, style = MaterialTheme.typography.titleSmall)
        Text(event.originalAmount + " " + event.currency, style = MaterialTheme.typography.titleMedium)
        Text(when {
            event.reversed -> hiltechText("القيد الأصلي معكوس", "Original entry reversed")
            event.status == "GL_STOCK_COST_POSTED_SOURCE_CHANGED" -> hiltechText("مرحل · تغير مصدر التكلفة", "Posted · cost source changed")
            event.glRecognized -> hiltechText("مرحل إلى الدفتر", "Posted to the ledger")
            event.observedBankAllocation -> hiltechText("إثبات بنكي مسجّل · بانتظار الترحيل", "Bank evidence recorded · awaiting posting")
            else -> hiltechText("مصدر مسجّل", "Source recorded")
        }, style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) hiltechText("إخفاء المراجع", "Hide references") else hiltechText("عرض المراجع", "View references"))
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
                    HiltechKeyValue(hiltechText("الفترة المالية", "Fiscal period"), "$start – $end")
                }
            }
        }
    }
}
