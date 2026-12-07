package com.hiltech.shared.core.executive

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.executiveTimestamp
import com.hiltech.shared.core.design.LocalHiltechLanguage
import com.hiltech.shared.core.design.hiltechText

/**
 * No new network request and no durable cache: the brief is a compact lens
 * on the currently rendered, already actor/org-checked Home response.
 */
@Composable
fun ExecutiveOperationalBriefSection(
    home: ExecutiveHomeDto,
    onOpenSource: (ExecutiveDestination) -> Unit,
    canOpenDestination: (ExecutiveDestination) -> Boolean = { true },
) {
    val language = LocalHiltechLanguage.current
    val brief = remember(home, language) { buildExecutiveOperationalBrief(home, language = language) }
    val coverage = remember(home, language) { executiveReadCoverage(home, language) }
    var expanded by remember(home.viewerIdentityId, home.organizationId, home.correlationId, home.asOf) {
        mutableStateOf(false)
    }
    var showCoverage by remember(home.viewerIdentityId, home.organizationId, home.correlationId, home.asOf) {
        mutableStateOf(false)
    }
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(hiltechText("موجز التشغيل", "Operating brief"), style = MaterialTheme.typography.titleMedium)
                    Text(
                        hiltechText("قراءة محدودة من نفس المصادر والصلاحيات — بلا إجماليات شركة أو تنبؤات.", "A short view of the records you can access."),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) hiltechText("إخفاء", "Hide") else hiltechText("عرض", "Show"))
                }
            }
            if (expanded) {
                Text(
                    hiltechText(
                        "القرارات تخص المستخدم الحالي عبر العضويات المسموح بها. يُعاد التحقق من الصلاحية عند فتح السجل.",
                        "Decisions are scoped to your authorized memberships. Access is checked when you open a record.",
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                brief.lanes.forEach { lane ->
                    HorizontalDivider()
                    Text(lane.label, style = MaterialTheme.typography.titleSmall)
                    lane.sourceAsOf?.let { at ->
                        Text(
                            hiltechText("وقت لقطة المصدر: ", "Source snapshot: ") + executiveTimestamp(at),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (lane.sourceStatus !in setOf("CURRENT", "PARTIAL")) {
                        Text(
                            hiltechText("مصدر هذه البيانات غير متاح حاليًا؛ لا نعرض نتائج محفوظة أو صفرًا مفترضًا.", "This source is currently unavailable."),
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else {
                        if (lane.entries.isEmpty()) {
                            Text(
                                hiltechText("لم تظهر عناصر في نافذة القراءة الحالية؛ لا يعني ذلك خلو الشركة منها.", "No records are visible in this view."),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        lane.entries.forEach { item ->
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(item.title, style = MaterialTheme.typography.bodyLarge)
                                if (item.priority == ExecutiveBriefPriority.SOURCE_CRITICAL) {
                                    Text(
                                        hiltechText("حرج وفق تقييم المصدر", "Marked critical by the source"),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                } else if (item.priority == ExecutiveBriefPriority.UNVERIFIED) {
                                    Text(
                                        hiltechText("حالة المصدر غير مؤكدة", "Source status unverified"),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(item.detail, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    hiltechText("المصدر: ", "Source: ") + item.sourceType + " / " + item.sourceId +
                                        hiltechText(" · النسخة: ", " · Version: ") + (item.sourceVersion?.toString() ?: hiltechText("غير متاحة", "Unavailable")) +
                                        hiltechText(" · تاريخ المصدر: ", " · Observed: ") +
                                        (item.observedAt?.let(::executiveTimestamp) ?: hiltechText("غير متاح", "Unavailable")),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                item.destination?.takeIf(canOpenDestination)?.let { destination ->
                                    OutlinedButton(onClick = { onOpenSource(destination) }) {
                                        Text(hiltechText("راجع في النظام الأصلي", "Open source record"))
                                    }
                                }
                            }
                        }
                    }
                    if (lane.extraVisibleItems) {
                        Text(
                            hiltechText("هناك عناصر أخرى ظاهرة في الصفحة الأصلية؛ هذا الموجز يعرض أول ثلاث فقط.", "The full overview contains more records."),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (lane.incomplete) {
                        Text(
                            hiltechText("تغطية المصدر جزئية أو غير مؤكدة — لا تُفسّر غياب العناصر على أنه لا توجد مخاطر.", "Source coverage is partial or unverified."),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                HorizontalDivider()
                OutlinedButton(onClick = { showCoverage = !showCoverage }) {
                    Text(if (showCoverage) hiltechText("إخفاء حدود البيانات", "Hide source coverage") else hiltechText("ما الذي لا نعرفه عن البيانات؟", "Review source coverage"))
                }
                if (showCoverage) {
                    Text(
                        hiltechText("مراجعة تغطية المصدر؛ عدد العناصر الظاهر ليس إجمالي المؤسسة، ووقت التجميع ليس دليلًا على حداثة كل سجل.", "Check which sources returned records and when each source was read."),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    coverage.forEach { line ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(line.label, style = MaterialTheme.typography.titleSmall)
                            Text(
                                when (line.state) {
                                    ExecutiveCoverageState.VISIBLE_WINDOW -> hiltechText("نافذة المصدر متاحة", "Visible records available")
                                    ExecutiveCoverageState.INCOMPLETE -> hiltechText("القراءة جزئية أو غير مؤكدة", "Partial or unverified records")
                                    ExecutiveCoverageState.UNAVAILABLE -> hiltechText("المصدر غير متاح أو غير مطابق", "Source could not be verified")
                                    ExecutiveCoverageState.AWAITING_SOURCE_CONTRACT -> hiltechText("بانتظار اعتماد مصدر القراءة", "Awaiting a data source")
                                },
                                color = if (line.state == ExecutiveCoverageState.UNAVAILABLE)
                                    MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium,
                            )
                            Text(line.statement, style = MaterialTheme.typography.bodySmall)
                            line.visibleCount?.let { count ->
                                Text(
                                    hiltechText("عناصر النافذة الظاهرة: ", "Visible records: ") + count,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            line.sourceAsOf?.let { at ->
                                Text(
                                    hiltechText("وقت لقطة المصدر: ", "Source snapshot: ") + executiveTimestamp(at),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            line.caveats.forEach { note ->
                                Text(
                                    "• " + note,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                Text(
                    hiltechText("آخر تجميع: ", "Last refreshed: ") + executiveTimestamp(brief.assembledAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
