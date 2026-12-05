package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.hiltechText

@Composable
internal fun FinancePeriodReadinessPanel(report: FinancePeriodReadinessDto) {
    HiltechPanel(Modifier.fillMaxWidth()) {
        Text(hiltechText("فحوصات إقفال الفترة", "Period close checks"), style = MaterialTheme.typography.titleLarge)
        HiltechKeyValue(
            hiltechText("حالة الفترة", "Period state"),
            if (report.periodState == "CLOSED") hiltechText("مقفلة", "Closed") else hiltechText("مفتوحة", "Open"),
        )
        HiltechKeyValue(
            hiltechText("وقت قراءة المصدر (UTC)", "Source observed (UTC)"),
            report.observedAt.replace('T', ' '),
        )
        if (report.fullPostedScope) {
            Text(hiltechText(
                "نتائج الفحوصات تخص السجلات المتاحة وقت القراءة. إقفال الفترة يتطلب اعتمادًا منفصلًا.",
                "Checks reflect the records available at the time shown. Closing the period requires separate approval.",
            ), style = MaterialTheme.typography.bodySmall)
        } else {
            Text(hiltechText(
                "عرض الفحوصات الكاملة يتطلب صلاحية الاطلاع على قيود الرواتب.",
                "Full checks require access to payroll journals.",
            ), style = MaterialTheme.typography.bodySmall)
        }
    }
    if (!report.fullPostedScope) return
    val prioritizedChecks = report.checks.sortedBy {
        when (it.state) {
            "BLOCKED" -> 0
            "REVIEW" -> 1
            else -> 2
        }
    }
    FinancePeriodChecks(prioritizedChecks, report.controlDifferences)
}

@Composable
internal fun FinancePeriodChecks(
    checks: List<FinancePeriodReadinessCheckDto>,
    controlDifferences: List<FinancePeriodControlDifferenceDto> = emptyList(),
) {
    val differencesByCheck = controlDifferences.groupBy { it.checkCode }
    checks.forEach { check ->
        HiltechPanel(Modifier.fillMaxWidth()) {
            val status = when (check.state) {
                "PASS" -> hiltechText("اجتاز الفحص", "Passed")
                "BLOCKED" -> hiltechText("مانع", "Blocked")
                "REVIEW" -> hiltechText("تحتاج مراجعة", "Review needed")
                else -> hiltechText("لم يتم التحقق", "Unverified")
            }
            HiltechKeyValue(
                readinessCheckLabel(check),
                check.count?.let { "$status · $it" } ?: status,
            )
            val differences = differencesByCheck[check.code].orEmpty()
            differences.forEach { difference ->
                HorizontalDivider()
                Text(
                    difference.accountCode?.let { code ->
                        hiltechText("الحساب $code", "Account $code")
                    } ?: hiltechText("ذمة بدون ربط بحساب أستاذ", "Obligation without a ledger account"),
                    style = MaterialTheme.typography.titleSmall,
                )
                HiltechKeyValue(
                    hiltechText("الرصيد المتوقع من الذمم", "Expected from obligations"),
                    "${difference.expectedBalance} ${difference.currency}",
                )
                val posted = difference.postedBalance
                val delta = difference.difference
                if (posted != null && delta != null) {
                    HiltechKeyValue(
                        hiltechText("الرصيد المرحّل في الأستاذ", "Posted in the ledger"),
                        "$posted ${difference.currency}",
                    )
                    HiltechKeyValue(
                        hiltechText("الفرق بين المرحّل والمتوقع", "Posted less expected"),
                        "$delta ${difference.currency}",
                    )
                }
            }
            if (differences.isNotEmpty() && (check.count ?: 0) > differences.size.toLong()) {
                Text(hiltechText(
                    "تظهر أول ${differences.size} من ${check.count} نتيجة.",
                    "Showing the first ${differences.size} of ${check.count} results.",
                ), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
internal fun readinessCheckLabel(check: FinancePeriodReadinessCheckDto): String = when (check.code) {
    "PERIOD_ENDED" -> hiltechText("انتهاء الفترة", "Period ended")
    "POSTED_JOURNAL_INTEGRITY" -> hiltechText("سلامة قيود الفترة · عدد القيود المخالفة", "Journal integrity · invalid journals")
    "RECORDED_ACTIVITY" -> hiltechText("الحركة المسجلة · عدد القيود", "Recorded activity · journals")
    "PRIOR_JOURNAL_INTEGRITY" -> hiltechText("سلامة القيود السابقة · عدد الفترات المخالفة", "Prior journal integrity · affected periods")
    "PERIOD_CONTINUITY" -> hiltechText("تسلسل الفترات المحاسبية", "Accounting period continuity")
    "PRIOR_PERIOD_CLOSURES" -> hiltechText("الفترات السابقة · عدد الفترات المفتوحة", "Prior periods · open periods")
    "POSTED_TRIAL_BALANCE" -> hiltechText("ميزان المراجعة المسجل · عدد العملات غير المتوازنة", "Recorded trial balance · unbalanced currencies")
    "RECORDED_OPENING_BASIS" -> hiltechText("أساس الافتتاح · عدد العملات دون قيد افتتاح", "Opening basis · currencies without an opening journal")
    "RECORDED_POSITION_EQUATION" -> hiltechText("معادلة المركز المالي · عدد العملات للمراجعة", "Financial position equation · currencies to review")
    "RECORDED_CASH_CLASSIFICATION" -> hiltechText("تصنيف حركة النقد · عدد العملات للمراجعة", "Cash movement classification · currencies to review")
    "PERIOD_END_INVENTORY" -> when (check.state) {
        "REVIEW" -> hiltechText("مخزون نهاية الفترة · استثناءات المصدر", "Period-end inventory · source exceptions")
        "PASS", "BLOCKED" -> hiltechText("مخزون نهاية الفترة · فروق الحساب والعملة", "Period-end inventory · account and currency differences")
        else -> hiltechText("تقييم المخزون في نهاية الفترة", "Period-end inventory valuation")
    }
    "PERIOD_END_ASSET_CERTIFICATION" -> hiltechText("شهادة مطابقة سجل الأصول","Fixed asset reconciliation certificate")
    "PERIOD_END_ACCEPTED_SERVICES" -> hiltechText("الخدمات المقبولة دون قيد محاسبي","Accepted services without ledger postings")
    "SUBLEDGER_COMPLETENESS" -> hiltechText("اكتمال الدفاتر الفرعية", "Subledger completeness")
    "PERIOD_END_AP" -> hiltechText("مطابقة الموردين حتى نهاية الفترة", "Period-end supplier reconciliation")
    "PERIOD_END_SUPPLIER_SETTLEMENTS" -> hiltechText("أدلة تسويات الموردين والمرتجعات", "Supplier settlement and return evidence")
    "PERIOD_END_AR" -> hiltechText("مطابقة العملاء حتى نهاية الفترة", "Period-end customer reconciliation")
    "PERIOD_END_TREASURY" -> hiltechText("ترحيل حركات الخزينة المسجلة", "Recorded treasury postings")
    "PERIOD_END_EMPLOYEE" -> hiltechText("ترحيل تسويات وعهد الموظفين", "Recorded employee settlement postings")
    "PERIOD_END_PAYROLL" -> hiltechText("ترحيل أحداث الرواتب المسجلة", "Recorded payroll postings")
    "PERIOD_END_BANK_BALANCE" -> hiltechText("مطابقة رصيد البنك مع الكشف المعتمد", "Bank balance against signed statement")
    "PERIOD_END_AP_CONTROL_ACCOUNT" -> hiltechText(
        "مطابقة ذمم الموردين لكل حساب وعملة", "Supplier reconciliation by account and currency",
    )
    "PERIOD_END_AR_CONTROL_ACCOUNT" -> hiltechText(
        "مطابقة ذمم العملاء لكل حساب وعملة", "Customer reconciliation by account and currency",
    )
    "PERIOD_END_CASH_COUNT" -> hiltechText("مطابقة الخزينة مع محضر الجرد", "Cash balance against witnessed count")
    else -> hiltechText("اعتماد إقفال الشركة", "Company close certification")
}
