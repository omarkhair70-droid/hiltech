package com.hiltech.shared.core.executive

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.hiltechDateText
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.OperationalWorkspaceBack
import com.hiltech.shared.core.finance.FinanceProjectChoiceDto
import com.hiltech.shared.core.finance.FinanceProjectSourceApiClient
import com.hiltech.shared.core.finance.ProjectFinanceEntry
import com.hiltech.shared.core.finance.ProjectFinancePane
import com.hiltech.shared.core.finance.ProjectFinanceSources
import com.hiltech.shared.core.projects.ProjectSummaryDto
import com.hiltech.shared.core.projects.ProjectsApiClient
import com.hiltech.shared.core.work.ProjectHealthDto
import com.hiltech.shared.core.work.ReviewProgressHealthApiClient
import kotlinx.coroutines.CancellationException

internal fun executiveProjectSourceMatches(
    project: ProjectSummaryDto, health: ProjectHealthDto?, target: ExecutiveDestination, organization: String,
): Boolean = project.projectId == target.entityId && project.organizationId == organization &&
    (target.kind != ExecutiveDestinationKind.PROJECT_HEALTH ||
        (health != null && health.projectId == project.projectId && health.projectVersion == project.version))

@Composable
internal fun ExecutiveProjectSourceDetail(
    projects: ProjectsApiClient, healths: ReviewProgressHealthApiClient?, target: ExecutiveDestination,
    organization: String, device: String, back: () -> Unit,
    projectFinance: FinanceProjectSourceApiClient? = null,
    onReauthenticate: () -> Unit = {},
    onOpenOperationalProject: (() -> Unit)? = null,
    actorScope: String? = null,
) {
    val focus = LocalFocusManager.current
    var project by remember(target, organization, device) { mutableStateOf<ProjectSummaryDto?>(null) }
    var health by remember(target, organization, device) { mutableStateOf<ProjectHealthDto?>(null) }
    var retry by remember(target, organization, device) { mutableIntStateOf(0) }
    var unavailable by remember(target, organization, device) { mutableStateOf(false) }
    var showFinance by remember(target, organization, device, projectFinance, actorScope) { mutableStateOf(false) }
    LaunchedEffect(projects, healths, target, organization, device, retry) {
        project = null
        health = null
        unavailable = false
        try {
            val current = projects.detail(target.entityId, device)
            val assessment = if (target.kind == ExecutiveDestinationKind.PROJECT_HEALTH)
                healths?.health(target.entityId, device) else null
            check(executiveProjectSourceMatches(current, assessment, target, organization))
            project = current
            health = assessment
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            unavailable = true
        }
    }
    val source = project
    val destination: (@Composable () -> Unit)? = if (showFinance && source != null && projectFinance != null) {
        {
            ProjectFinanceSources(
                projectFinance, organization, device, onReauthenticate,
                initialProject = FinanceProjectChoiceDto(source.projectId, source.projectCode, source.name),
                onBackToProject = { showFinance = false },
                linkedBackLabel = hiltechText("الرجوع إلى سجل المشروع", "Back to project overview"),
            )
        }
    } else null
    if (destination == null) OperationalWorkspaceBack(back)
    ProjectFinancePane(destination) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = back) { Text(hiltechText("الرجوع للإدارة", "Back to executive home")) }
            val current = project
            if (current != null) {
                Text(current.name, style = MaterialTheme.typography.headlineSmall)
                if (projectFinance != null) {
                    ProjectFinanceEntry(
                        projectFinance, organization, device, current.projectId, actorScope,
                        label = hiltechText("السجلات المالية للمشروع", "Project finance records"),
                        enabled = true, signIn = onReauthenticate,
                        open = { focus.clearFocus(force = true); showFinance = true },
                    )
                }
                onOpenOperationalProject?.let { open ->
                    OutlinedButton(onClick = open) {
                        Text(hiltechText("فتح مساحة المشروع", "Open project workspace"))
                    }
                }
                HiltechKeyValue(hiltechText("رمز المشروع", "Project code"), current.projectCode)
                HiltechKeyValue(hiltechText("العميل", "Client"), current.clientDisplayName)
                HiltechKeyValue(hiltechText("الحالة", "Lifecycle state"), executiveProjectState(current.lifecycleState))
                HiltechKeyValue(hiltechText("المسؤول", "Responsible person"),
                    current.currentResponsibility.principalLabel ?: hiltechText("غير محدد", "Unassigned"))
                HiltechKeyValue(hiltechText("المواقع", "Sites"), current.siteCount.toString())
                current.startDatePlanned?.let { HiltechKeyValue(hiltechText("البداية المخططة", "Planned start"), hiltechDateText(it)) }
                current.endDatePlanned?.let { HiltechKeyValue(hiltechText("النهاية المخططة", "Planned finish"), hiltechDateText(it)) }
                val status = health
                if (status != null) {
                    HiltechKeyValue(hiltechText("حالة التنفيذ", "Project health"), executiveProjectState(status.state))
                    HiltechKeyValue(hiltechText("وقت التقييم", "Assessed at"), status.asOf)
                    val signals = status.signals.filter { target.signalSourceId == null || it.sourceId == target.signalSourceId }
                    if (target.signalSourceId != null && signals.isEmpty()) {
                        Text(hiltechText("الإشارة المحددة لم تعد موجودة في التقييم الحالي.", "The selected signal is absent from the current assessment."))
                    }
                    signals.forEach { signal ->
                        HiltechPanel {
                            Text(signal.summary)
                            HiltechKeyValue(hiltechText("درجة الخطورة", "Severity"), executiveProjectState(signal.severity))
                            HiltechKeyValue(hiltechText("آخر رصد", "Last observed"), signal.lastObservedAt)
                        }
                    }
                }
            } else if (unavailable) {
                Text(hiltechText("تعذّر قراءة سجل المشروع الحالي.", "The current project record is unavailable."))
                OutlinedButton(onClick = { retry++ }) { Text(hiltechText("إعادة المحاولة", "Retry")) }
            } else {
                Text(hiltechText("جارٍ قراءة سجل المشروع…", "Reading project record…"))
            }
        }
    }
}

@Composable
internal fun executiveProjectState(state: String): String = when (state) {
    "DRAFT" -> hiltechText("مسودة", "Draft")
    "PLANNED" -> hiltechText("مخطط", "Planned")
    "KICKOFF" -> hiltechText("بدء المشروع", "Kickoff")
    "ACTIVE" -> hiltechText("نشط", "Active")
    "ON_HOLD" -> hiltechText("متوقف مؤقتًا", "On hold")
    "COMPLETED" -> hiltechText("مكتمل", "Completed")
    "CLOSED" -> hiltechText("مغلق", "Closed")
    "CANCELLED" -> hiltechText("ملغى", "Cancelled")
    "HEALTHY", "ON_TRACK" -> hiltechText("ضمن الخطة", "On track")
    "AT_RISK", "WARNING" -> hiltechText("معرّض للتأخير", "At risk")
    "ATTENTION" -> hiltechText("يحتاج متابعة", "Needs attention")
    "CRITICAL" -> hiltechText("حرج", "Critical")
    "HIGH" -> hiltechText("مرتفعة", "High")
    "MEDIUM" -> hiltechText("متوسطة", "Medium")
    "LOW" -> hiltechText("منخفضة", "Low")
    "UNKNOWN" -> hiltechText("غير معروفة", "Unknown")
    "UNAVAILABLE" -> hiltechText("غير متاح", "Unavailable")
    else -> state
}
