package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.network.HiltechApiException
import kotlinx.coroutines.CancellationException

internal enum class ProjectFinanceAccess { CHECKING, AVAILABLE, DENIED, UNAVAILABLE, SIGN_IN }

@Composable
internal fun ProjectFinanceEntry(
    client: FinanceProjectSourceApiClient,
    organization: String,
    installation: String,
    projectId: String,
    actorScope: String?,
    label: String,
    enabled: Boolean,
    signIn: () -> Unit,
    open: () -> Unit,
) {
    var attempt by remember(client, actorScope, organization, installation, projectId) { mutableIntStateOf(0) }
    var result by remember(client, actorScope, organization, installation, projectId, attempt) {
        mutableStateOf(ProjectFinanceAccess.CHECKING)
    }
    LaunchedEffect(client, actorScope, organization, installation, projectId, attempt) {
        result = try {
            client.events(organization, projectId, 0, installation, limit = 1)
            ProjectFinanceAccess.AVAILABLE
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HiltechApiException) {
            when {
                error.httpStatus == 401 || error.code == "REAUTH_REQUIRED" -> ProjectFinanceAccess.SIGN_IN
                error.httpStatus == 403 || error.httpStatus == 404 -> ProjectFinanceAccess.DENIED
                else -> ProjectFinanceAccess.UNAVAILABLE
            }
        } catch (_: Exception) {
            ProjectFinanceAccess.UNAVAILABLE
        }
    }

    when (result) {
        ProjectFinanceAccess.AVAILABLE -> OutlinedButton(onClick = open, enabled = enabled) { Text(label) }
        ProjectFinanceAccess.UNAVAILABLE, ProjectFinanceAccess.SIGN_IN -> {
            val signInRequired = result == ProjectFinanceAccess.SIGN_IN
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    if (signInRequired) hiltechText("سجّل الدخول لفتح السجلات المالية.", "Sign in to open finance records.")
                    else hiltechText("تعذّر التحقق من السجلات المالية للمشروع.", "Project finance records could not be verified."),
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(enabled = enabled, onClick = { if (signInRequired) signIn() else attempt++ }) {
                    Text(if (signInRequired) hiltechText("تسجيل الدخول", "Sign in") else hiltechText("إعادة التحقق", "Check access again"))
                }
            }
        }
        ProjectFinanceAccess.CHECKING, ProjectFinanceAccess.DENIED -> Unit
    }
}

/**
 * Keep the source composed so its live form, active tab and scroll survive a finance visit.
 * Only the active pane is measured and placed, so the source cannot receive interaction beneath it.
 */
@Composable
internal fun ProjectFinancePane(
    destination: (@Composable () -> Unit)?,
    source: @Composable () -> Unit,
) {
    Layout(
        modifier = Modifier.fillMaxSize(),
        content = {
            val sourceModifier = if (destination == null) Modifier else Modifier
                .focusProperties { canFocus = false }
                .clearAndSetSemantics { hideFromAccessibility() }
            Box(sourceModifier.fillMaxSize()) { source() }
            if (destination != null) Box(Modifier.fillMaxSize()) { destination() }
        },
    ) { panes, constraints ->
        if (panes.size == 2) panes.first().measure(Constraints.fixed(0, 0))
        val active = panes.last().measure(constraints)
        layout(active.width, active.height) { active.placeRelative(0, 0) }
    }
}
