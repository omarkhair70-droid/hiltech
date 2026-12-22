package com.hiltech.server.finance

import com.hiltech.server.approval.ApprovalPersistencePort
import com.hiltech.server.approval.ApprovalReadService
import com.hiltech.server.approval.ApprovalRequestState
import com.hiltech.server.platform.HiltechRequestContext
import com.hiltech.server.platform.ProductApiException
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

data class FinanceGlPeriodCloseReviewDetail(
    val approvalRequestId: UUID,
    val snapshot: FinancePeriodCloseSnapshot,
    val dateStart: String,
    val dateEnd: String,
)

@Service
class FinanceGlPeriodCloseReviewService(
    private val jdbc: JdbcTemplate,
    private val approvals: ApprovalPersistencePort,
    private val approvalRead: ApprovalReadService,
    private val subject: FinanceGlPeriodCloseApprovalSubject,
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun review(actor: UUID, approvalId: UUID): FinanceGlPeriodCloseReviewDetail {
        if (!subject.enabled()) unavailable()
        val request = approvals.loadPendingAssignedRequest(approvalId)?.takeIf {
            it.requestId == approvalId && it.subjectType == FINANCE_GL_PERIOD_CLOSE_SUBJECT &&
                it.state == ApprovalRequestState.PENDING && it.requesterUserId != actor
        } ?: unavailable()
        approvalRead.one(actor, approvalId)
        val snapshot = subject.current(request.organizationId, request.subjectId)?.takeIf {
            it.organizationId == request.organizationId && it.periodId == request.subjectId &&
                it.sourceVersion == request.subjectVersion && it.policyKey == request.policyKey &&
                it.policyVersion == request.policyVersion
        } ?: unavailable()
        return jdbc.query(
            "SELECT date_start, date_end FROM finance_gl_period WHERE organization_id = ? AND id = ?",
            { row, _ -> FinanceGlPeriodCloseReviewDetail(approvalId, snapshot, row.getDate(1).toString(), row.getDate(2).toString()) },
            snapshot.organizationId, snapshot.periodId,
        ).singleOrNull() ?: unavailable()
    }

    private fun unavailable(): Nothing = throw ProductApiException(
        "FINANCE_GL_PERIOD_CLOSE_REVIEW_UNAVAILABLE",
        "The assigned period close review is unavailable.",
        HttpStatus.NOT_FOUND,
    )
}

@RestController
class FinanceGlPeriodCloseReviewController(private val service: FinanceGlPeriodCloseReviewService) {
    @GetMapping("/v1/finance/period-close-reviews/{approvalId}")
    fun review(http: HttpServletRequest, @PathVariable approvalId: UUID): ResponseEntity<FinanceGlPeriodCloseReviewDetail> {
        val actor = HiltechRequestContext.current(http).identityId
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?: throw ProductApiException("UNAUTHENTICATED", "Finance login required.", HttpStatus.UNAUTHORIZED)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.review(actor, approvalId))
    }
}
