package com.hiltech.server.payroll

import com.hiltech.server.platform.ProductApiException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

@Component
class PayrollFinalPayApprovedScope(private val jdbc: JdbcTemplate) : PayrollApprovedFinalPayScopeSourcePort {
    override fun approvedFor(
        organizationId: UUID,
        payrollPeriodId: UUID,
        employeeId: UUID,
        offboardingCaseId: UUID,
        offboardingCaseVersion: Long,
    ): PayrollApprovedFinalPayScope? = jdbc.query("""
        SELECT id,revision FROM payroll_final_pay_scope_approved
        WHERE organization_id=? AND period_id=? AND employee_id=? AND case_id=? AND case_version=?
    """.trimIndent(), { r, _ ->
        PayrollApprovedFinalPayScope(organizationId, payrollPeriodId, employeeId, offboardingCaseId, offboardingCaseVersion,
            PayrollInputApproval.APPROVED, "FINAL_PAY_SCOPE:${r.getObject(1, UUID::class.java)}", r.getLong(2))
    }, organizationId, payrollPeriodId, employeeId, offboardingCaseId, offboardingCaseVersion).singleOrNull()
}

private data class FinalPayReleasedEvidence(
    val period: UUID, val employee: UUID, val caseVersion: Long, val lastWorkingDate: LocalDate,
    val run: UUID, val runFingerprint: String, val lineFingerprint: String, val employeeState: String,
    val scopeId: UUID, val compensationRef: String, val compensationVersion: Long,
    val financeRef: String, val financeVersion: Long, val statutoryRef: String, val statutoryVersion: Long,
)

@Component
class PayrollFinalPayReleasedEvidence(
    private val jdbc: JdbcTemplate,
    private val inputs: PayrollApprovedInputSourcePort,
) : PayrollVerifiedFinalPayEvidencePort {
    override fun verifiedFor(organizationId: UUID, offboardingCaseId: UUID): PayrollVerifiedFinalPayEvidence? {
        val source = jdbc.query("""
            SELECT s.period_id,s.employee_id,s.case_version,s.last_working_date,r.id,r.source_fingerprint,l.source_fingerprint,
                employee.employee_state,s.id,compensation.source_reference,compensation.revision,finance.source_reference,finance.revision,
                policy.statutory_policy_reference,policy.revision
            FROM payroll_final_pay_scope_approved s
            JOIN payroll_source_record compensation ON compensation.organization_id=s.organization_id AND compensation.id=s.compensation_id
            JOIN payroll_source_record finance ON finance.organization_id=s.organization_id AND finance.id=s.finance_id
            JOIN payroll_source_record policy ON policy.organization_id=s.organization_id AND policy.id=s.statutory_policy_id
            JOIN payroll_run_version r ON r.organization_id=s.organization_id AND r.payroll_period_id=s.period_id
            JOIN payroll_run_release published ON published.organization_id=r.organization_id AND published.run_version_id=r.id
                AND published.run_source_fingerprint=r.source_fingerprint
            JOIN payroll_run_employee_line l ON l.run_version_id=r.id AND l.payroll_period_id=s.period_id AND l.employee_id=s.employee_id
            JOIN payroll_employee_input_snapshot employee ON employee.id=l.employee_snapshot_id
                AND employee.organization_id=s.organization_id AND employee.employee_id=s.employee_id
            WHERE s.organization_id=? AND s.case_id=?
            ORDER BY published.released_at DESC,r.generation DESC,r.id LIMIT 1
        """.trimIndent(), { r, _ -> FinalPayReleasedEvidence(r.getObject(1, UUID::class.java), r.getObject(2, UUID::class.java), r.getLong(3),
            r.getObject(4, LocalDate::class.java), r.getObject(5, UUID::class.java), r.getString(6).trim(), r.getString(7).trim(),
            r.getString(8), r.getObject(9, UUID::class.java), r.getString(10), r.getLong(11), r.getString(12), r.getLong(13),
            r.getString(14), r.getLong(15)) }, organizationId, offboardingCaseId).singleOrNull() ?: return null
        val policy = inputs.policyFor(organizationId, source.period) ?: return null
        try {
            val exact = inputs.verifiedFor(organizationId, source.period, source.employee)
            val separation = exact.separation ?: return null
            if (separation.offboardingCaseId != offboardingCaseId || separation.offboardingCaseVersion != source.caseVersion ||
                separation.approvedFinalPayScopeRef != "FINAL_PAY_SCOPE:${source.scopeId}") return null
            val result = Payroll9bCalculator.calculate(organizationId, source.period, source.employee, policy, exact.components,
                exact.coverageReceipts, source.employeeState, separation)
            if (source.lineFingerprint != result.sourceFingerprint) return null
        } catch (_: ProductApiException) {
            return null
        }
        return PayrollVerifiedFinalPayEvidence(organizationId, offboardingCaseId, source.caseVersion, source.employee,
            source.lastWorkingDate, source.run, source.runFingerprint, PayrollInputApproval.APPROVED, source.compensationRef,
            source.compensationVersion, source.financeRef, source.financeVersion, source.statutoryRef, source.statutoryVersion)
    }
}
