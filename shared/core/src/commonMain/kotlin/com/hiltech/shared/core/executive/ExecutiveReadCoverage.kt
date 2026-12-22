package com.hiltech.shared.core.executive

import com.hiltech.shared.core.design.HiltechLanguage

/**
 * Phase 13B source-integrity ledger: states exactly what a *single*
 * permissioned, bounded ExecutiveHome snapshot can and cannot establish.
 *
 * No "green company" from a capped query, no synthetic KPI, freshness SLA,
 * extra data fetch, persistent executive copy or elevated read permission.
 */
enum class ExecutiveCoverageState {
    VISIBLE_WINDOW,
    INCOMPLETE,
    UNAVAILABLE,
    AWAITING_SOURCE_CONTRACT,
}

data class ExecutiveCoverageLine(
    val label: String,
    val state: ExecutiveCoverageState,
    val statement: String,
    val visibleCount: Int?,
    val sourceAsOf: String?,
    val caveats: List<String>,
)

fun executiveReadCoverage(
    home: ExecutiveHomeDto,
    language: HiltechLanguage = HiltechLanguage.Arabic,
): List<ExecutiveCoverageLine> {
    fun <T> line(
        label: String,
        section: ExecutiveSectionDto<T>,
        expectedSource: String,
        extraCaveats: List<String> = emptyList(),
        scopeTrusted: Boolean = true,
    ): ExecutiveCoverageLine {
        val validStatus = section.status == "CURRENT" || section.status == "PARTIAL"
        val expected = section.source == expectedSource
        val available = executiveSectionTrusted(section, expectedSource) && scopeTrusted
        val bounded = section.partial || section.status == "PARTIAL" || section.nextCursor != null
        val caveats = buildList {
            if (section.status == "UNAVAILABLE") add(language.text("المصدر غير متاح الآن، وليس صفرًا.", "The source is currently unavailable."))
            else if (!validStatus) add(language.text("حالة المصدر غير معروفة؛ يلزم مراجعة العقد.", "The source returned an unknown status."))
            if (!expected) add(language.text("هوية المصدر لا تطابق العقد المتوقع.", "The source identity did not match the expected record."))
            if (!scopeTrusted) add(language.text("نطاق البيانات لا يطابق صلاحية القراءة المعتمدة.", "The returned records did not match your authorized scope."))
            if (bounded) add(language.text("القراءة محدودة وقد توجد عناصر خارج النافذة الحالية.", "More records may exist outside this view."))
            if (section.unavailableReason != null) add(language.text("كود نقص المصدر: ", "Source limitation code: ") + section.unavailableReason)
            addAll(extraCaveats)
        }
        val state = when {
            !available -> ExecutiveCoverageState.UNAVAILABLE
            bounded || caveats.isNotEmpty() -> ExecutiveCoverageState.INCOMPLETE
            else -> ExecutiveCoverageState.VISIBLE_WINDOW
        }
        return ExecutiveCoverageLine(
            label = label,
            state = state,
            statement = when (state) {
                ExecutiveCoverageState.UNAVAILABLE -> language.text("لا توجد قراءة موثوقة لهذا المصدر.", "This source could not be verified.")
                ExecutiveCoverageState.INCOMPLETE -> language.text("توجد قراءة مرئية، لكن التغطية غير مكتملة أو تحتاج مراجعة.", "The visible records are partial or need review.")
                ExecutiveCoverageState.VISIBLE_WINDOW -> language.text("النافذة المسترجعة من المصدر متاحة؛ ليست إجمالي الشركة.", "The source returned the current set of visible records.")
                ExecutiveCoverageState.AWAITING_SOURCE_CONTRACT -> language.text("بانتظار عقد قراءة وصلاحيات معتمد.", "Awaiting an approved source and access configuration.")
            },
            // Do not count malformed/untrusted producer data as genuine rows.
            visibleCount = if (available) section.items.size else null,
            sourceAsOf = if (available) section.sourceAsOf else null,
            caveats = caveats,
        )
    }

    val inboxCaveats = buildList {
        // Current Inbox producer is actor-wide, not selected-organization scoped.
        if (home.needsYouScope == "CURRENT_ACTOR_ACROSS_AUTHORIZED_MEMBERSHIPS") {
            add(language.text("القرارات تخص المستخدم عبر عضوياته المصرح بها؛ ليست إجمالي المؤسسة المحددة.", "Decisions are scoped to you across authorized memberships."))
        } else {
            add(language.text("نطاق قرارات المستخدم غير معروف أو تغيّر عن العقد المراجع.", "The scope of your decisions could not be confirmed."))
        }
    }

    val projects = home.projects.items
    val projectHealthUncertain = projects.count { it.healthState !in
        setOf("HEALTHY", "ATTENTION", "CRITICAL", "ON_HOLD") }
    val projectHealthNoAsOf = projects.count { it.healthAsOf == null }
    val projectCaveats = buildList {
        if (projectHealthUncertain > 0)
            add(language.text("بعض المشاريع الظاهرة ليس لها تقييم صحة مؤكد.", "Some visible projects do not have a verified health assessment."))
        if (projectHealthNoAsOf > 0)
            add(language.text("بعض تقييمات صحة المشاريع ليس لها وقت مصدر موثوق.", "Some health assessments have no verified timestamp."))
        // ProjectsService.myProjects bounds the DB query before source
        // ACL filtering; fewer displayed records prove nothing global.
        add(language.text("اختيار المشاريع محدود قبل التحقق من ظهور كل مشروع؛ لا يمثل الحافظة كاملة.", "The source selects a limited set of projects before checking access to each project."))
    }

    val assetCaveats = buildList {
        if (home.assetExceptions.items.any { it.evaluatedAt.isBlank() })
            add(language.text("وقت تقييم مصدر بعض المعدات غير متاح.", "Some equipment assessments have no timestamp."))
    }

    return buildList {
        add(line(
            language.text("قرارات المستخدم", "Your decisions"), home.needsYou, EXECUTIVE_INBOX_SOURCE, inboxCaveats,
            scopeTrusted = home.needsYouScope == EXECUTIVE_ACTOR_SCOPE,
        ))
        add(line(language.text("صحة المشاريع", "Project health"), home.projects, EXECUTIVE_PROJECT_SOURCE, projectCaveats))
        add(line(language.text("استثناءات المعدات", "Equipment exceptions"), home.assetExceptions, EXECUTIVE_ASSET_SOURCE, assetCaveats))
        // Pending source domains are disclosures, never a source outage or
        // evidence of a healthy/empty domain.
        home.pendingDomains.distinctBy { it.domain }.forEach { pending ->
            add(
                ExecutiveCoverageLine(
                    label = pending.domain,
                    state = ExecutiveCoverageState.AWAITING_SOURCE_CONTRACT,
                    statement = language.text("هذا النطاق غير موصول كمصدر إداري معتمد حتى الآن.", "This domain is awaiting an approved executive data source."),
                    visibleCount = null,
                    sourceAsOf = null,
                    caveats = listOf(language.text("حالة الاعتماد: ", "Approval status: ") + pending.status),
                ),
            )
        }
    }
}
