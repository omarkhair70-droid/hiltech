package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.hiltechText
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable

@Serializable
internal data class FinanceProjectExpenseCoverageDto(
    val organizationId: String,
    val periodId: String,
    val offset: Int,
    val hasMore: Boolean,
    val rows: List<FinanceProjectExpenseCoverageRowDto>,
)

@Serializable
internal data class FinanceProjectExpenseCoverageRowDto(
    val accountId: String,
    val accountCode: String,
    val accountName: String,
    val currency: String,
    val postedDebit: String,
    val postedCredit: String,
    val directCost: String,
    val distributedCost: String,
    val unassignedDebit: String,
    val unassignedCredit: String,
    val linesNeedingAttribution: Long,
    val attributionExceptions: Long,
)

internal const val PROJECT_EXPENSE_COVERAGE_PAGE_SIZE = 25

@Composable
internal fun FinanceProjectExpenseCoveragePanel(
    client: FinanceAccountingDeskApiClient,
    org: String,
    period: String,
    installation: String,
) {
    var open by remember(client, org, period, installation) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = !open }) {
        Text(if (open) hiltechText("إخفاء مطابقة مصروفات المشاريع", "Hide project expense reconciliation")
            else hiltechText("مطابقة مصروفات المشاريع", "Reconcile project expenses"))
    }
    if (open) FinanceProjectExpenseCoveragePage(client, org, period, installation)
}

@Composable
private fun FinanceProjectExpenseCoveragePage(
    client: FinanceAccountingDeskApiClient,
    org: String,
    period: String,
    installation: String,
) {
    var offset by remember(client, org, period, installation) { mutableIntStateOf(0) }
    var retry by remember(client, org, period, installation) { mutableIntStateOf(0) }
    var result by remember(client, org, period, installation, offset, retry) { mutableStateOf<FinanceProjectExpenseCoverageDto?>(null) }
    var unavailable by remember(client, org, period, installation, offset, retry) { mutableStateOf(false) }
    LaunchedEffect(client, org, period, installation, offset, retry) {
        try {
            result = client.projectExpenseCoverage(org, period, offset, installation)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            unavailable = true
        }
    }
    HiltechPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(hiltechText("مصروفات الفترة المرحّلة", "Posted expenses for the period"), style = MaterialTheme.typography.titleMedium)
            Text(hiltechText("تربط المطابقة المصروفات المرحلة بالتكاليف المباشرة والتوزيعات المعتمدة. يظل صافي ربح المشروع الكامل قيد التحقق.",
                "Reconciles posted expenses against direct costs and approved distributions. Complete project profit remains unverified."),
                style = MaterialTheme.typography.bodySmall)
            val data = result
            when {
                unavailable -> {
                    Text(hiltechText("تعذّر تحميل المطابقة لهذه الفترة.", "Reconciliation could not be loaded for this period."),
                        color = MaterialTheme.colorScheme.error)
                    OutlinedButton(onClick = { retry++ }) { Text(hiltechText("إعادة المحاولة", "Retry")) }
                }
                data == null -> Text(hiltechText("جارٍ تحميل المطابقة…", "Loading reconciliation…"))
                data.rows.isEmpty() -> Text(hiltechText("لا توجد مصروفات مرحّلة في هذه الصفحة.", "No posted expenses on this page."))
                else -> data.rows.forEach { row ->
                    HiltechPanel(Modifier.fillMaxWidth()) {
                        Text("${row.accountCode} · ${row.accountName} · ${row.currency}", style = MaterialTheme.typography.titleSmall)
                        HiltechKeyValue(hiltechText("المدين المرحّل", "Posted debit"), row.postedDebit)
                        HiltechKeyValue(hiltechText("الدائن المرحّل", "Posted credit"), row.postedCredit)
                        HiltechKeyValue(hiltechText("تكلفة مباشرة (صافي)", "Direct cost (net)"), row.directCost)
                        HiltechKeyValue(hiltechText("توزيع معتمد (صافي)", "Approved distributions (net)"), row.distributedCost)
                        HiltechKeyValue(hiltechText("مدين غير مسند", "Unassigned debit"), row.unassignedDebit)
                        HiltechKeyValue(hiltechText("دائن غير مسند", "Unassigned credit"), row.unassignedCredit)
                        if (row.linesNeedingAttribution > 0) {
                            Text(hiltechText("سطور تحتاج إسنادًا: ", "Lines needing attribution: ") + row.linesNeedingAttribution)
                        }
                        if (row.attributionExceptions > 0) {
                            Text(hiltechText("استثناءات في الإسناد: ", "Attribution exceptions: ") + row.attributionExceptions,
                                color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
            if (offset > 0) OutlinedButton(onClick = { offset -= PROJECT_EXPENSE_COVERAGE_PAGE_SIZE }) {
                Text(hiltechText("الصفحة السابقة", "Previous page"))
            }
            if (data?.hasMore == true) OutlinedButton(onClick = { offset += PROJECT_EXPENSE_COVERAGE_PAGE_SIZE }) {
                Text(hiltechText("الصفحة التالية", "Next page"))
            }
        }
    }
}
