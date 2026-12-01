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
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.NativeOperationalWorkspace
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.hiltechText
import kotlinx.coroutines.CancellationException

/**
 * Real Android/Windows Executive 13A+B integration; no invented management role
 * or hardcoded actor claims. The live, authenticated, actor/org-scoped source
 * must explicitly grant a read before the navigation entry becomes visible.
 */
fun executiveNativeWorkspace(
    client: ExecutiveApiClient,
    identityId: String,
    organizationId: String,
    installationId: String,
    authorityRevisionKey: String,
    onOpenProject: ((String) -> Unit)? = null,
): NativeOperationalWorkspace = NativeOperationalWorkspace(
    id = "executive-home",
    label = "الإدارة / Mohamed Home",
    canReadSource = {
        // Failure or source mismatch is interpreted as denied by the host;
        // the expected actor and organization are verified by the client.
        client.home(
            organizationId = organizationId,
            installationId = installationId,
            expectedIdentityId = identityId,
        )
        true
    },
    hostOwnsScroll = false, // ExecutiveHomeSection owns its single bounded vertical scroll.
    content = { exit ->
        var handoverProject by remember(identityId, organizationId, installationId, authorityRevisionKey) { mutableStateOf<String?>(null) }
        val selection = handoverProject
        if (selection != null) ExecutiveHandoverDetail(client, selection, organizationId, installationId) { handoverProject = null }
        else ExecutiveHomeRoute(
            client = client,
            currentIdentityId = identityId,
            currentOrganizationId = organizationId,
            installationId = installationId,
            authorityRevisionKey = authorityRevisionKey,
            onOpenSource = { destination ->
                if (destination.kind == ExecutiveDestinationKind.HANDOVER_PROJECT) {
                    handoverProject = destination.entityId
                } else if (onOpenProject != null && executiveNativeProjectDestination(destination)) {
                    onOpenProject(destination.entityId)
                    exit()
                }
            },
            canOpenDestination = { it.kind == ExecutiveDestinationKind.HANDOVER_PROJECT ||
                (onOpenProject != null && executiveNativeProjectDestination(it)) },
        )
    },
)

fun executiveNativeProjectDestination(destination: ExecutiveDestination): Boolean =
    destination.kind == ExecutiveDestinationKind.PROJECT_DETAIL ||
        destination.kind == ExecutiveDestinationKind.PROJECT_HEALTH

@Composable
private fun ExecutiveHandoverDetail(client: ExecutiveApiClient, project: String, org: String, device: String, back: () -> Unit) {
    var status by remember(project, org, device) { mutableStateOf<ExecutiveHandoverStatusDto?>(null) }
    var unavailable by remember(project, org, device) { mutableStateOf(false) }
    var attempt by remember(project, org, device) { mutableIntStateOf(0) }
    LaunchedEffect(project, org, device, attempt) {
        unavailable = false
        try {
            status = client.handoverStatus(project, org, device)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { status = null; unavailable = true }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(onClick = back) { Text(hiltechText("الرجوع للإدارة", "Back to executive home")) }
        val source = status
        if (source != null) {
            Text(source.projectName, style = MaterialTheme.typography.headlineSmall)
            HiltechKeyValue(hiltechText("حالة التسليم", "Handover state"), executiveHandoverState(source.deliveryState))
            source.packageVersion?.let { HiltechKeyValue(hiltechText("إصدار الحزمة", "Package version"), it.toString()) }
            source.packageCreatedAt?.let { HiltechKeyValue(hiltechText("تاريخ إعداد الحزمة", "Package prepared"), it) }
            source.eventRecordedAt?.let { HiltechKeyValue(hiltechText("آخر قرار مسجل", "Latest recorded decision"), it) }
            HiltechKeyValue(hiltechText("أوامر العمل في المصدر", "Source work orders"), source.workOrderCount.toString())
            HiltechKeyValue(hiltechText("المستندات الحالية", "Current documents"), source.documentCount.toString())
            HiltechKeyValue(hiltechText("المتطلبات المعلقة", "Open requirements"), source.openRequirementCount.toString())
        } else if (unavailable) {
            Text(hiltechText("تعذّر الوصول إلى سجل التسليم.", "The handover source is unavailable."))
            OutlinedButton(onClick = { attempt++ }) { Text(hiltechText("إعادة المحاولة", "Retry")) }
        } else {
            Text(hiltechText("جارٍ قراءة سجل التسليم…", "Reading handover status…"))
        }
    }
}

@Composable
internal fun executiveHandoverState(value: String) = when (value) {
    "NOT_ISSUED" -> hiltechText("لم تُصدر الحزمة", "Package not issued")
    "ISSUED" -> hiltechText("الحزمة صادرة", "Package issued")
    "WITHDRAWN" -> hiltechText("تم سحب الحزمة", "Package withdrawn")
    "CLIENT_ACCEPTED" -> hiltechText("قبول العميل مسجل", "Client acceptance recorded")
    "CLIENT_ACCEPTED_WITH_RESERVATIONS" -> hiltechText("قبول العميل بتحفظات مسجل", "Client acceptance with reservations recorded")
    "CLIENT_REJECTED" -> hiltechText("رفض العميل مسجل", "Client refusal recorded")
    else -> hiltechText("حالة التسليم غير متاحة", "Handover state unavailable")
}
