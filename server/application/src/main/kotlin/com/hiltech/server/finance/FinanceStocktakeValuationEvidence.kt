package com.hiltech.server.finance

import com.hiltech.server.documents.FinanceStocktakeValuationTarget
import com.hiltech.server.documents.FinanceStocktakeValuationTargetPort
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.util.UUID

/** Upload and proof resolution only. No proposal, approval or ledger mutation. */
@Component
class FinanceStocktakeValuationEvidence(
    private val jdbc:JdbcTemplate,
    private val authority:FinanceStocktakeShortageSubject,
    private val environment:Environment,
):FinanceStocktakeValuationTargetPort {
    private fun enabled()=environment.getProperty("hiltech.finance.stocktake-posting.surplus-evidence.enabled",Boolean::class.java,false)
    override fun loadTarget(id:UUID):FinanceStocktakeValuationTarget?=jdbc.query("""
        SELECT adjustment_id,organization_id,movement_id,applied_by
        FROM finance_stocktake_applied_adjustment WHERE adjustment_id=? AND delta_quantity>0
    """.trimIndent(),{r,_->FinanceStocktakeValuationTarget(r.getObject(1,UUID::class.java),r.getObject(2,UUID::class.java),
        r.getObject(3,UUID::class.java),r.getObject(4,UUID::class.java))},id).singleOrNull()

    override fun canAccess(actor:UUID,target:FinanceStocktakeValuationTarget):Boolean=
        enabled()&&actor!=target.appliedBy&&authority.allowed(actor,target.organizationId,false)&&loadTarget(target.id)==target

    override fun canReserve(actor:UUID,target:FinanceStocktakeValuationTarget):Boolean=
        canAccess(actor,target)&&authority.binding(target.organizationId,actor)!=null&&
            jdbc.queryForObject("""SELECT NOT EXISTS(SELECT 1 FROM finance_stocktake_posting_proposal
                WHERE organization_id=? AND adjustment_id=?)""",Boolean::class.java,target.organizationId,target.id)==true

    /** Never accept a document from a different adjustment, company or preparer. */
    fun evidenceReady(actor:UUID,org:UUID,adjustment:UUID,evidence:UUID,sha:String):Boolean {
        if(!sha.matches(Regex("[0-9a-f]{64}")))return false
        val target=loadTarget(adjustment)?.takeIf{it.organizationId==org}?:return false
        if(!canAccess(actor,target))return false
        return jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM evidence e JOIN evidence_upload_session u ON u.evidence_id=e.id
             WHERE e.organization_id=? AND e.id=? AND e.target_id=? AND e.target_type='FINANCE_STOCKTAKE_VALUATION'
              AND e.evidence_type_code='FINANCE_STOCKTAKE_VALUATION'
              AND e.evidence_requirement_key='FINANCE_STOCKTAKE_VALUATION_BINARY'
              AND e.captured_by_user_id=? AND e.sha256=? AND e.sha256=u.expected_sha256 AND e.size_bytes=u.expected_size_bytes
              AND e.storage_state='READY' AND u.state='READY' AND e.finalized_at IS NOT NULL AND u.finalized_at IS NOT NULL
              AND e.size_bytes BETWEEN 1 AND 10485760
              AND e.object_key_ref IS NOT NULL AND e.classification_code='HIGHLY_RESTRICTED' AND e.client_visibility_mode='INTERNAL_ONLY'
              AND ((e.security_scan_class='SIGNED_DOCUMENT' AND e.content_type='application/pdf') OR
                   (e.security_scan_class='NATIVE_MEDIA' AND e.content_type IN('image/png','image/jpeg'))))
        """.trimIndent(),Boolean::class.java,org,evidence,adjustment,actor,sha)==true
    }
}
