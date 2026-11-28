package com.hiltech.server.finance

import com.hiltech.server.approval.ApprovalPersistencePort
import com.hiltech.server.approval.ApprovalPolicyMode
import com.hiltech.server.approval.ApprovalSubjectRef
import com.hiltech.server.approval.ApprovalSubjectVersionSource
import com.hiltech.server.approval.CompanyReviewPolicyKeys
import com.hiltech.server.documents.FinanceFinancingEvidenceTarget
import com.hiltech.server.documents.FinanceFinancingEvidenceTargetPort
import com.hiltech.server.operationalaccess.OperationalAuthorityPort
import com.hiltech.server.operationalaccess.currentOperationalAuthority
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Clock
import java.time.ZoneOffset
import java.util.UUID

internal const val FINANCING_RECEIPT_SUBJECT="FINANCE_FINANCING_RECEIPT"
private const val CASH_ROUTE="hiltech.finance.cash-allocation"
internal fun financingReceiptAmount(text:String):BigDecimal?=
    text.takeIf{it.matches(Regex("[0-9]{1,18}([.][0-9]{1,6})?"))}?.let{BigDecimal(it)}
        ?.takeIf{it.signum()>0}?.stripTrailingZeros()

internal fun financingReviewVersion(vararg components:Any):Long =
    (ByteBuffer.wrap(MessageDigest.getInstance("SHA-256")
        .digest((listOf("HILTECH_FINANCING_RECEIPT_V1")+components.toList()).joinToString("|")
            .toByteArray(Charsets.UTF_8)),0,8).long and Long.MAX_VALUE).coerceAtLeast(1L)

data class FinancingReceiptDraft(val id:UUID,val organizationId:UUID,val sourceId:UUID,val bankLineId:UUID,
    val amount:String,val currency:String,val preparedBy:UUID,
    val agreementReference:String?=null,val funderReference:String?=null,val financingKind:String?=null,
    val bankReference:String?=null,val bookedOn:String?=null,val movementKind:String="RECEIPT")
data class FinancingReceiptVerified(val draft:FinancingReceiptDraft,val evidenceId:UUID,val evidenceHash:String,
    val policyKey:String,val policyVersion:Int,val version:Long)
data class FinancingReviewBinding(val policyKey:String,val policyVersion:Int,val reviewerId:UUID,val reviewerVersion:Long)
data class FinancingBankBasis(val currency:String,val sourceFingerprint:String,val statementHash:String,val lineHash:String)
private data class FinancingReceiptProposalProof(val evidenceId:UUID,val hash:String,val version:Long,val policyKey:String)

@Component
class FinanceFinancingReceiptSubject @org.springframework.beans.factory.annotation.Autowired constructor(private val jdbc:JdbcTemplate,private val approvals:ApprovalPersistencePort,
    private val environment:Environment,private val clock:Clock,private val operationalAuthority:OperationalAuthorityPort?=null):
    ApprovalSubjectVersionSource,FinanceFinancingEvidenceTargetPort {
    private fun enabled()=environment.getProperty("hiltech.finance.financing-receipt.enabled",Boolean::class.java,false)&&
        environment.getProperty(CASH_ROUTE+".enabled",Boolean::class.java,false)
    fun allowed(actor:UUID,org:UUID,operator:Boolean):Boolean {
        if(!enabled())return false
        val property=CASH_ROUTE+(if(operator)".operator-authority-key" else ".preparer-authority-key")
        return currentOperationalAuthority(operationalAuthority,approvals,actor,org,property,
            environment.getProperty(property),clock.instant())!=null
    }
    fun reviewBinding(org:UUID,preparer:UUID):FinancingReviewBinding? {
        if(!allowed(preparer,org,false))return null
        val key=CompanyReviewPolicyKeys.resolve(environment,CASH_ROUTE+".policy-key")
            .takeIf{it.matches(Regex("[A-Z][A-Z0-9_]{2,79}"))}?:return null
        val now=clock.instant()
        val p=approvals.loadActivePolicy(org,key,now)?.takeIf{it.organizationId==org&&it.policyKey==key&&
            it.approvalRequired&&it.mode==ApprovalPolicyMode.SINGLE&&!it.authorityKey.isNullOrBlank()}?:return null
        val reviewer=approvals.resolveCurrentAuthority(org,p.authorityKey!!,now)?:return null
        if(reviewer.organizationId!=org||approvals.actorMatchesAuthority(preparer,reviewer,now))return null
        return FinancingReviewBinding(key,p.versionNumber,reviewer.id,reviewer.version)
    }
    fun draft(org:UUID,id:UUID):FinancingReceiptDraft?=jdbc.query("""SELECT d.*,f.agreement_reference,f.funder_reference,f.source_kind,
           b.external_transaction_id,b.booked_on
        FROM finance_financing_receipt_draft d JOIN finance_financing_source f ON f.organization_id=d.organization_id AND f.id=d.financing_source_id
        JOIN finance_bank_statement_intake_line b ON b.organization_id=d.organization_id AND b.id=d.bank_statement_line_id
        WHERE d.organization_id=? AND d.id=?""",{r,_->FinancingReceiptDraft(r.getObject("id",UUID::class.java),
        r.getObject("organization_id",UUID::class.java),r.getObject("financing_source_id",UUID::class.java),
        r.getObject("bank_statement_line_id",UUID::class.java),r.getBigDecimal("amount").stripTrailingZeros().toPlainString(),
        r.getString("currency").trim(),r.getObject("prepared_by_user_id",UUID::class.java),
        r.getString("agreement_reference"),r.getString("funder_reference"),r.getString("source_kind"),
        r.getString("external_transaction_id"),r.getDate("booked_on").toLocalDate().toString(),r.getString("movement_kind"))},org,id).singleOrNull()
    fun basis(org:UUID,source:UUID,line:UUID,amount:BigDecimal,movement:String="RECEIPT"):FinancingBankBasis? {
        if(movement !in setOf("RECEIPT","PRINCIPAL_REPAY"))return null
        val flow=if(movement=="RECEIPT")"CREDIT" else "DEBIT"
        val cap=if(movement=="RECEIPT")"f.remaining_authorized_amount>=?"
            else "f.source_kind IN('OWNER_LOAN','EXTERNAL_LOAN') AND finance_financing_repayable_principal(f.organization_id,f.id,b.booked_on,?)>=?"
        val now=clock.instant().atOffset(ZoneOffset.UTC)
        val args=mutableListOf<Any>(line,flow,org,source)
        if(movement=="PRINCIPAL_REPAY")args.add(now)
        args.addAll(listOf(amount,now.toLocalDate(),now,amount))
        return jdbc.query("""
        SELECT f.currency,encode(sha256(convert_to(jsonb_build_array(f.id,f.source_kind,f.agreement_reference,
           f.funder_reference,f.currency,f.authorized_amount,f.control_account_id,f.authorization_reference)::text,'UTF8')),'hex') AS source_hash,
           h.statement_sha256,b.original_line_sha256
        FROM finance_financing_receipt_balance f
        JOIN finance_gl_account g ON g.organization_id=f.organization_id AND g.id=f.control_account_id AND g.state='APPROVED'
        JOIN finance_bank_statement_intake_line b ON b.organization_id=f.organization_id AND b.id=? AND b.currency=f.currency AND b.flow=?
        JOIN finance_bank_statement_intake h ON h.organization_id=b.organization_id AND h.id=b.intake_id
        JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id AND a.state='APPROVED'
        JOIN evidence e ON e.organization_id=h.organization_id AND e.id=h.statement_evidence_id
        JOIN evidence_upload_session u ON u.evidence_id=e.id
        WHERE f.organization_id=? AND f.id=? AND $cap
          AND b.booked_on<=? AND h.imported_at<=?
          AND g.account_kind=CASE WHEN f.source_kind='OWNER_CAPITAL' THEN 'EQUITY' ELSE 'OTHER_LIABILITY' END
          AND (g.currency IS NULL OR g.currency=f.currency)
          AND e.target_type='FINANCE_BANK_STATEMENT_INTAKE' AND e.target_id=h.proposal_id
          AND e.storage_state='READY' AND u.state='READY' AND e.finalized_at IS NOT NULL AND u.finalized_at IS NOT NULL
          AND e.object_key_ref IS NOT NULL AND e.sha256=h.statement_sha256 AND e.sha256=u.expected_sha256
          AND e.size_bytes=u.expected_size_bytes AND e.classification_code='HIGHLY_RESTRICTED' AND e.client_visibility_mode='INTERNAL_ONLY'
          AND e.evidence_type_code='FINANCE_BANK_STATEMENT_INTAKE' AND e.security_scan_class='BANK_CANONICAL_CSV' AND e.content_type='text/csv'
          AND NOT EXISTS(SELECT 1 FROM finance_bank_reconciliation_record r WHERE r.organization_id=b.organization_id AND r.intake_id=b.intake_id)
          AND NOT EXISTS(SELECT 1 FROM finance_gl_opening_journal o WHERE o.organization_id=f.organization_id AND o.currency=f.currency AND b.booked_on<o.opening_date)
          AND b.amount-coalesce((SELECT sum(x.amount) FROM finance_bank_committed_usage x
            WHERE x.organization_id=b.organization_id AND x.bank_statement_line_id=b.id),0)>=?
        """,{r,_->FinancingBankBasis(r.getString("currency").trim(),r.getString("source_hash"),
            r.getString("statement_sha256"),r.getString("original_line_sha256"))},
        *args.toTypedArray()).singleOrNull()
    }
    fun evidenceReady(d:FinancingReceiptDraft,id:UUID,sha:String):Boolean=
        sha.matches(Regex("[0-9a-f]{64}"))&&jdbc.queryForObject("""SELECT EXISTS(
            SELECT 1 FROM evidence e JOIN evidence_upload_session u ON u.evidence_id=e.id
            WHERE e.organization_id=? AND e.id=? AND e.target_id=? AND e.target_type='FINANCE_FINANCING_RECEIPT'
              AND e.evidence_type_code='FINANCE_FINANCING_RECEIPT' AND e.captured_by_user_id=?
              AND e.sha256=? AND e.sha256=u.expected_sha256 AND e.size_bytes=u.expected_size_bytes
              AND e.storage_state='READY' AND u.state='READY' AND e.finalized_at IS NOT NULL AND u.finalized_at IS NOT NULL
              AND e.object_key_ref IS NOT NULL AND e.classification_code='HIGHLY_RESTRICTED' AND e.client_visibility_mode='INTERNAL_ONLY'
              AND ((e.security_scan_class='SIGNED_DOCUMENT' AND e.content_type='application/pdf') OR
                   (e.security_scan_class='NATIVE_MEDIA' AND e.content_type IN('image/png','image/jpeg')))
        )""",Boolean::class.java,d.organizationId,id,d.id,d.preparedBy,sha)==true
    fun verified(d:FinancingReceiptDraft,evidence:UUID,sha:String):FinancingReceiptVerified?{
        val review=reviewBinding(d.organizationId,d.preparedBy)?:return null
        val amount=financingReceiptAmount(d.amount)?:return null
        val b=basis(d.organizationId,d.sourceId,d.bankLineId,amount,d.movementKind)?:return null
        if(b.currency!=d.currency||!evidenceReady(d,evidence,sha))return null
        val versionParts=listOf<Any>(d.organizationId,d.id,d.sourceId,d.bankLineId,amount.toPlainString(),d.currency,
            d.preparedBy,b.sourceFingerprint,b.statementHash,b.lineHash,evidence,sha,review.policyKey,
            review.policyVersion,review.reviewerId,review.reviewerVersion)
        val version=financingReviewVersion(*(if(d.movementKind=="RECEIPT")versionParts else versionParts+d.movementKind).toTypedArray())
        return FinancingReceiptVerified(d,evidence,sha,review.policyKey,review.policyVersion,version)
    }
    fun current(org:UUID,id:UUID):FinancingReceiptVerified?{
        val d=draft(org,id)?:return null
        val p=jdbc.query("""SELECT p.evidence_id,p.evidence_sha256,p.review_version,p.policy_key
            FROM finance_financing_receipt_proposal p
            WHERE p.organization_id=? AND p.id=? AND p.financing_source_id=? AND p.bank_statement_line_id=?
              AND p.amount=? AND p.currency=? AND p.prepared_by_user_id=? AND p.movement_kind=?
              AND NOT EXISTS(SELECT 1 FROM finance_financing_receipt_record r WHERE r.organization_id=p.organization_id AND r.proposal_id=p.id)
            """,{r,_->FinancingReceiptProposalProof(r.getObject("evidence_id",UUID::class.java),r.getString("evidence_sha256"),
            r.getLong("review_version"),r.getString("policy_key"))},org,id,d.sourceId,d.bankLineId,BigDecimal(d.amount),d.currency,d.preparedBy,d.movementKind).singleOrNull()?:return null
        val v=verified(d,p.evidenceId,p.hash)?:return null
        return v.takeIf{it.version==p.version&&it.policyKey==p.policyKey}
    }
    override fun supports(subjectType:String)=subjectType==FINANCING_RECEIPT_SUBJECT
    override fun isCurrent(subject:ApprovalSubjectRef)=supports(subject.subjectType)&&
        current(subject.organizationId,subject.subjectId)?.version==subject.subjectVersion
    override fun loadTarget(id:UUID):FinanceFinancingEvidenceTarget?=jdbc.query("""SELECT id,organization_id,prepared_by_user_id
        FROM finance_financing_receipt_draft WHERE id=?""",{r,_->FinanceFinancingEvidenceTarget(r.getObject(1,UUID::class.java),
        r.getObject(2,UUID::class.java),r.getObject(3,UUID::class.java))},id).singleOrNull()
    override fun canReserve(actor:UUID,target:FinanceFinancingEvidenceTarget):Boolean{
        if(actor!=target.preparedBy||!enabled()||loadTarget(target.id)!=target)return false
        val d=draft(target.organizationId,target.id)?:return false
        return reviewBinding(target.organizationId,actor)!=null&&basis(d.organizationId,d.sourceId,d.bankLineId,BigDecimal(d.amount),d.movementKind)!=null&&
            jdbc.queryForObject("SELECT NOT EXISTS(SELECT 1 FROM finance_financing_receipt_proposal WHERE organization_id=? AND id=?)",
                Boolean::class.java,d.organizationId,d.id)==true
    }
    override fun canAccess(actor:UUID,target:FinanceFinancingEvidenceTarget):Boolean{
        if(!enabled()||loadTarget(target.id)!=target||!approvals.isActiveOrganizationMember(target.organizationId,actor,clock.instant()))return false
        if(actor==target.preparedBy&&allowed(actor,target.organizationId,false))return true
        if(allowed(actor,target.organizationId,true))return true
        val key=CompanyReviewPolicyKeys.resolve(environment,CASH_ROUTE+".policy-key")
        val now=clock.instant()
        val p=approvals.loadActivePolicy(target.organizationId,key,now)?:return false
        val authority=p.authorityKey?.let{approvals.resolveCurrentAuthority(target.organizationId,it,now)}?:return false
        return authority.organizationId==target.organizationId&&approvals.actorMatchesAuthority(actor,authority,now)&&
            jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM finance_financing_receipt_proposal WHERE organization_id=? AND id=?)",
                Boolean::class.java,target.organizationId,target.id)==true
    }
}
