package com.hiltech.shared.core.executive

import com.hiltech.shared.core.design.HiltechLanguage

/**
 * Compact, strictly window-scoped read of already-authorized producer data.
 *
 * This is NOT company-wide search, an executive risk score or a total count.
 * In particular, Project and Inbox reads can be bounded before the source's
 * access filtering and cannot prove that "nothing needs attention."
 */
enum class ExecutivePulseState {
    CRITICAL_VISIBLE,
    ATTENTION_VISIBLE,
    UNVERIFIED,
    WINDOW_EMPTY,
    SOURCE_UNAVAILABLE,
}

data class ExecutivePulseItem(
    val label: String,
    val state: ExecutivePulseState,
    val statement: String,
    val incomplete: Boolean,
)

fun executiveVisiblePulse(
    home: ExecutiveHomeDto,
    language: HiltechLanguage = HiltechLanguage.Arabic,
): List<ExecutivePulseItem> {
    val decisions = home.needsYou
    val projects = home.projects
    val assets = home.assetExceptions

    val decisionsState = when {
        !executiveDecisionsTrusted(home) -> ExecutivePulseState.SOURCE_UNAVAILABLE
        decisions.items.isNotEmpty() -> ExecutivePulseState.ATTENTION_VISIBLE
        decisions.partial || decisions.status != "CURRENT" -> ExecutivePulseState.UNVERIFIED
        else -> ExecutivePulseState.WINDOW_EMPTY
    }

    val projectStates = projects.items.map { it.healthState }
    val projectState = when {
        !executiveSectionTrusted(projects, EXECUTIVE_PROJECT_SOURCE) -> ExecutivePulseState.SOURCE_UNAVAILABLE
        "CRITICAL" in projectStates -> ExecutivePulseState.CRITICAL_VISIBLE
        "ON_HOLD" in projectStates || "ATTENTION" in projectStates -> ExecutivePulseState.ATTENTION_VISIBLE
        projectStates.any { it != "HEALTHY" } || projects.partial || projects.status != "CURRENT" ->
            ExecutivePulseState.UNVERIFIED
        else -> ExecutivePulseState.WINDOW_EMPTY
    }

    val assetState = when {
        !executiveSectionTrusted(assets, EXECUTIVE_ASSET_SOURCE) -> ExecutivePulseState.SOURCE_UNAVAILABLE
        assets.items.isNotEmpty() -> ExecutivePulseState.ATTENTION_VISIBLE
        assets.partial || assets.status != "CURRENT" -> ExecutivePulseState.UNVERIFIED
        else -> ExecutivePulseState.WINDOW_EMPTY
    }

    return listOf(
        ExecutivePulseItem(
            label = language.text("قراراتك", "Your decisions"),
            state = decisionsState,
            statement = when (decisionsState) {
                ExecutivePulseState.ATTENTION_VISIBLE -> language.text("توجد قرارات ظاهرة لك تحتاج مراجعة.", "Decisions are available for your review.")
                ExecutivePulseState.SOURCE_UNAVAILABLE -> language.text("تعذر التحقق من قائمة قراراتك.", "Your decisions could not be verified.")
                ExecutivePulseState.UNVERIFIED -> language.text("القراءة جزئية؛ لا يمكن الجزم باكتمال القرارات.", "Some decisions may be unavailable in this view.")
                else -> language.text("لا توجد قرارات ظاهرة في نافذة القراءة الحالية.", "No decisions are visible in this view.")
            },
            incomplete = decisions.partial || decisions.status != "CURRENT" || !executiveDecisionsTrusted(home),
        ),
        ExecutivePulseItem(
            label = language.text("صحة المشاريع", "Project health"),
            state = projectState,
            statement = when (projectState) {
                ExecutivePulseState.CRITICAL_VISIBLE -> language.text("توجد مشاريع بحالة حرجة في النافذة المتاحة.", "Some visible projects are marked critical.")
                ExecutivePulseState.ATTENTION_VISIBLE -> language.text("توجد مشاريع متوقفة أو تحتاج انتباهًا.", "Some visible projects are on hold or need attention.")
                ExecutivePulseState.SOURCE_UNAVAILABLE -> language.text("تعذر التحقق من مصدر صحة المشاريع.", "Project health could not be verified.")
                ExecutivePulseState.UNVERIFIED -> language.text("بيانات الصحة أو تغطية المشاريع غير مكتملة.", "Project coverage or health assessments are incomplete.")
                else -> language.text("لم تظهر مشكلة في نافذة المشاريع المقروءة.", "No issues are visible in this project view.")
            },
            incomplete = projects.partial || projects.status != "CURRENT" ||
                !executiveSectionTrusted(projects, EXECUTIVE_PROJECT_SOURCE) ||
                projectStates.any { it != "HEALTHY" && it != "CRITICAL" && it != "ON_HOLD" && it != "ATTENTION" },
        ),
        ExecutivePulseItem(
            label = language.text("خدمة المعدات", "Equipment service"),
            state = assetState,
            statement = when (assetState) {
                ExecutivePulseState.ATTENTION_VISIBLE -> language.text("توجد استثناءات معدات في المخازن الظاهرة لصلاحياتك.", "Equipment exceptions are visible in your authorized warehouses.")
                ExecutivePulseState.SOURCE_UNAVAILABLE -> language.text("تعذر التحقق من استثناءات المعدات.", "Equipment exceptions could not be verified.")
                ExecutivePulseState.UNVERIFIED -> language.text("بيانات المعدات غير مكتملة؛ لا يمكن إثبات خلوها من الاستثناءات.", "Equipment records are incomplete.")
                else -> language.text("لا توجد استثناءات ظاهرة في نافذة المعدات الحالية.", "No equipment exceptions are visible in this view.")
            },
            incomplete = assets.partial || assets.status != "CURRENT" ||
                !executiveSectionTrusted(assets, EXECUTIVE_ASSET_SOURCE),
        ),
    )
}
