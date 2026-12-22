-- Preserve all existing receipts; the same immutable proposal and evidence
-- workflow can also represent principal repaid against an actual bank debit.
ALTER TABLE finance_financing_receipt_draft ADD COLUMN movement_kind varchar(16) NOT NULL DEFAULT 'RECEIPT'
 CHECK(movement_kind IN('RECEIPT','PRINCIPAL_REPAY'));
ALTER TABLE finance_financing_receipt_proposal ADD COLUMN movement_kind varchar(16) NOT NULL DEFAULT 'RECEIPT'
 CHECK(movement_kind IN('RECEIPT','PRINCIPAL_REPAY'));
ALTER TABLE finance_financing_receipt_record ADD COLUMN movement_kind varchar(16) NOT NULL DEFAULT 'RECEIPT'
 CHECK(movement_kind IN('RECEIPT','PRINCIPAL_REPAY'));

-- Only posted receipts booked no later than the repayment count. Reserve
-- all recorded repayments, including ones awaiting their own GL posting.
CREATE FUNCTION finance_financing_repayable_principal(p_org uuid,p_source uuid,p_booked date,p_at timestamptz)
RETURNS numeric LANGUAGE sql STABLE AS $$
 SELECT coalesce(sum(r.amount) FILTER(WHERE r.movement_kind='RECEIPT'
           AND j.id IS NOT NULL AND j.posted_at<=p_at AND b.booked_on<=p_booked),0)
        -coalesce(sum(r.amount) FILTER(WHERE r.movement_kind='PRINCIPAL_REPAY'),0)
 FROM finance_financing_receipt_record r
 JOIN finance_bank_statement_intake_line b ON b.organization_id=r.organization_id AND b.id=r.bank_statement_line_id
 LEFT JOIN finance_settlement_gl_journal j ON j.organization_id=r.organization_id AND j.source_id=r.id
    AND j.source_type=CASE WHEN r.movement_kind='RECEIPT' THEN 'FINANCING_RECEIPT' ELSE 'FINANCING_REPAYMENT' END
 WHERE r.organization_id=p_org AND r.financing_source_id=p_source;
$$;

CREATE OR REPLACE VIEW finance_bank_reconciliation_snapshot AS
WITH recognized_bank_events AS (
 SELECT organization_id,bank_statement_line_id,id AS event_id,
        source_kind || '_JOURNAL' AS source_kind,
        source_journal_id AS source_id,
        allocated_amount::numeric(24,6) AS amount
 FROM finance_cash_allocation_effective
 UNION ALL
 SELECT organization_id,bank_statement_line_id,id,
        ('FUNDING_' || draft_kind)::varchar AS source_kind,
        employee_draft_id AS source_id,amount::numeric(24,6)
 FROM finance_employee_funding_record
 UNION ALL
 SELECT organization_id,bank_statement_line_id,id,
        ('SETTLEMENT_' || action)::varchar AS source_kind,
        funding_record_id AS source_id,amount::numeric(24,6)
 FROM finance_employee_settlement_record
 WHERE bank_statement_line_id IS NOT NULL
 UNION ALL
 SELECT organization_id,bank_statement_line_id,id,
        'EXPENSE_REIMBURSEMENT' AS source_kind,
        expense_draft_id AS source_id,amount::numeric(24,6)
 FROM finance_expense_reimbursement_record
 UNION ALL
 SELECT e.organization_id,e.bank_statement_line_id,e.id,
        ('PAYROLL_' || e.action)::varchar AS source_kind,
        e.instruction_id AS source_id,e.amount::numeric(24,6)
 FROM finance_payroll_result_event e
 WHERE e.bank_statement_line_id IS NOT NULL AND NOT EXISTS(
   SELECT 1 FROM finance_payroll_result_event correction
   WHERE correction.organization_id=e.organization_id AND correction.corrects_event_id=e.id)
 UNION ALL
 SELECT organization_id,bank_statement_line_id,id,CASE WHEN movement_kind='RECEIPT' THEN 'FINANCING_RECEIPT' ELSE 'FINANCING_REPAYMENT' END AS source_kind,
        financing_source_id AS source_id,amount::numeric(24,6)
 FROM finance_financing_receipt_record
), matching AS (
 SELECT organization_id,bank_statement_line_id,
        sum(amount)::numeric(24,6) AS matched_amount,
        string_agg(concat_ws(':',event_id,source_kind,source_id,amount),
          '+' ORDER BY event_id) AS match_sources
 FROM recognized_bank_events
 GROUP BY organization_id,bank_statement_line_id
)
SELECT h.organization_id,h.id AS intake_id,h.account_id,h.statement_sha256,
       h.statement_lines_sha256,h.currency,h.opening_balance,h.closing_balance,
       h.expected_line_count,
       count(b.id)::bigint AS actual_line_count,
       coalesce(sum(b.amount) FILTER (WHERE b.flow='CREDIT'),0)::numeric(24,6) AS total_credit,
       coalesce(sum(b.amount) FILTER (WHERE b.flow='DEBIT'),0)::numeric(24,6) AS total_debit,
       coalesce(sum(coalesce(m.matched_amount,0)),0)::numeric(24,6) AS total_matched,
       coalesce(bool_and(coalesce(m.matched_amount,0)=b.amount),false) AS fully_matched,
       encode(sha256(convert_to(
         coalesce(string_agg(concat_ws(':',
           b.id,b.external_transaction_id,b.booked_on,b.flow,b.currency,
           b.amount,b.original_line_sha256,coalesce(m.matched_amount,0),
           coalesce(m.match_sources,'NONE')),
           '|' ORDER BY b.id),'EMPTY'),'UTF8')),'hex') AS match_sha256
FROM finance_bank_statement_intake h
JOIN finance_bank_statement_intake_line b
 ON b.organization_id=h.organization_id AND b.intake_id=h.id
LEFT JOIN matching m ON m.organization_id=b.organization_id
 AND m.bank_statement_line_id=b.id
GROUP BY h.organization_id,h.id;

CREATE OR REPLACE FUNCTION finance_financing_receipt_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_financing_receipt_proposal%ROWTYPE;
        f finance_financing_source%ROWTYPE;
        b finance_bank_statement_intake_line%ROWTYPE;
        a approval_request%ROWTYPE;
        used numeric; received numeric;
BEGIN
 SELECT * INTO p FROM finance_financing_receipt_proposal WHERE organization_id=NEW.organization_id AND id=NEW.proposal_id;
 IF p.id IS NULL OR p.movement_kind<>NEW.movement_kind OR p.financing_source_id<>NEW.financing_source_id OR p.bank_statement_line_id<>NEW.bank_statement_line_id
    OR p.evidence_id<>NEW.evidence_id OR p.currency<>NEW.currency OR p.amount<>NEW.amount
    OR p.prepared_by_user_id=NEW.recorded_by_user_id OR NEW.recorded_at<p.created_at
 THEN RAISE EXCEPTION 'Financing receipt must equal its approved immutable proposal' USING ERRCODE='23514'; END IF;
 SELECT * INTO f FROM finance_financing_source WHERE organization_id=NEW.organization_id AND id=NEW.financing_source_id FOR UPDATE;
 IF f.id IS NULL OR f.currency<>NEW.currency OR p.created_at<f.registered_at
    OR (NEW.movement_kind='PRINCIPAL_REPAY' AND f.source_kind NOT IN('OWNER_LOAN','EXTERNAL_LOAN'))
    OR NOT EXISTS(SELECT 1 FROM finance_gl_account g WHERE g.organization_id=f.organization_id AND g.id=f.control_account_id
      AND g.state='APPROVED' AND g.account_kind=(CASE WHEN f.source_kind='OWNER_CAPITAL' THEN 'EQUITY' ELSE 'OTHER_LIABILITY' END)
      AND (g.currency IS NULL OR g.currency=f.currency))
 THEN RAISE EXCEPTION 'Approved financing source and control account required' USING ERRCODE='23514'; END IF;
 SELECT coalesce(sum(amount),0) INTO received FROM finance_financing_receipt_record
 WHERE organization_id=NEW.organization_id AND financing_source_id=NEW.financing_source_id AND movement_kind='RECEIPT';
 IF NEW.movement_kind='RECEIPT' AND received+NEW.amount>f.authorized_amount
 THEN RAISE EXCEPTION 'Financing receipts exceed authorized agreement amount' USING ERRCODE='23514'; END IF;
 SELECT * INTO b FROM finance_bank_statement_intake_line WHERE organization_id=NEW.organization_id AND id=NEW.bank_statement_line_id FOR UPDATE;
 IF b.id IS NULL OR b.flow<>(CASE WHEN NEW.movement_kind='RECEIPT' THEN 'CREDIT' ELSE 'DEBIT' END) OR b.currency<>NEW.currency OR b.booked_on>(NEW.recorded_at AT TIME ZONE 'UTC')::date
    OR EXISTS(SELECT 1 FROM finance_gl_opening_journal o WHERE o.organization_id=NEW.organization_id AND o.currency=NEW.currency AND b.booked_on<o.opening_date)
    OR NOT EXISTS(SELECT 1 FROM finance_bank_statement_intake h WHERE h.organization_id=b.organization_id AND h.id=b.intake_id
       AND h.account_id=b.account_id AND h.imported_at<=NEW.recorded_at)
 THEN RAISE EXCEPTION 'Actual post-cutover same-currency bank movement with correct direction required' USING ERRCODE='23514'; END IF;
 IF NEW.movement_kind='PRINCIPAL_REPAY' THEN
   IF NOT EXISTS(SELECT 1 FROM finance_financing_receipt_draft d
       WHERE d.organization_id=p.organization_id AND d.id=p.id AND d.movement_kind=p.movement_kind
         AND d.financing_source_id=p.financing_source_id AND d.bank_statement_line_id=p.bank_statement_line_id
         AND d.amount=p.amount AND d.currency=p.currency AND d.prepared_by_user_id=p.prepared_by_user_id)
      OR NEW.amount>finance_financing_repayable_principal(NEW.organization_id,NEW.financing_source_id,b.booked_on,NEW.recorded_at)
   THEN RAISE EXCEPTION 'Repayment requires exact loan draft and available posted principal' USING ERRCODE='23514'; END IF;
 END IF;
 SELECT coalesce(sum(amount),0) INTO used FROM finance_bank_committed_usage
 WHERE organization_id=NEW.organization_id AND bank_statement_line_id=NEW.bank_statement_line_id;
 IF used+NEW.amount>b.amount
 THEN RAISE EXCEPTION 'Financing cannot reuse another allocated bank movement' USING ERRCODE='23514'; END IF;
 IF NOT EXISTS(SELECT 1 FROM evidence e JOIN evidence_upload_session u ON u.evidence_id=e.id
    WHERE e.organization_id=p.organization_id AND e.id=p.evidence_id AND e.target_type='FINANCE_FINANCING_RECEIPT' AND e.target_id=p.id
      AND e.sha256=p.evidence_sha256 AND e.storage_state='READY' AND u.state='READY'
      AND e.finalized_at IS NOT NULL AND u.finalized_at IS NOT NULL AND e.object_key_ref IS NOT NULL
      AND e.sha256=u.expected_sha256 AND e.size_bytes=u.expected_size_bytes
      AND e.classification_code='HIGHLY_RESTRICTED' AND e.client_visibility_mode='INTERNAL_ONLY')
 THEN RAISE EXCEPTION 'Verified financing receipt evidence required' USING ERRCODE='23514'; END IF;
 SELECT * INTO a FROM approval_request WHERE organization_id=NEW.organization_id AND id=NEW.approval_request_id;
 IF a.id IS NULL OR a.state<>'APPROVED' OR a.subject_type<>'FINANCE_FINANCING_RECEIPT'
    OR a.subject_id IS DISTINCT FROM p.id OR a.subject_version<>p.review_version OR a.policy_key<>p.policy_key
    OR a.requester_user_id<>p.prepared_by_user_id OR a.completed_at IS NULL
    OR a.completed_at<p.created_at OR a.completed_at>NEW.recorded_at
    OR NOT EXISTS(SELECT 1 FROM approval_decision d WHERE d.approval_request_id=a.id AND d.decision='APPROVE'
       AND d.subject_version=a.subject_version AND d.actor_user_id<>p.prepared_by_user_id AND d.actor_user_id<>NEW.recorded_by_user_id)
    OR NOT EXISTS(SELECT 1 FROM approval_policy_version v WHERE v.organization_id=NEW.organization_id AND v.policy_key=p.policy_key
       AND v.version_number=a.policy_version AND v.lifecycle_state='ACTIVE' AND v.approval_required=true AND v.step_mode='SINGLE'
       AND v.effective_from<=NEW.recorded_at AND (v.effective_to IS NULL OR v.effective_to>NEW.recorded_at))
 THEN RAISE EXCEPTION 'Independent current approval of exact financing receipt required' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END; $$;

ALTER TABLE finance_settlement_gl_journal
 DROP CONSTRAINT finance_settlement_gl_journal_source_type_check,
 DROP CONSTRAINT finance_settlement_gl_journal_source_kind_check,
 DROP CONSTRAINT finance_settlement_gl_source_scope_check,
 ADD CONSTRAINT finance_settlement_gl_journal_source_type_check CHECK(source_type IN(
 'BANK_ALLOCATION','CASH_VOUCHER','BANK_VOID','EMPLOYEE_FUNDING','EMPLOYEE_RETURN','IMPREST_EXPENSE','EXPENSE_REIMBURSEMENT','PAYROLL_RECOVERY','PAYROLL_OPENING_PAYMENT','FINANCING_RECEIPT','FINANCING_REPAYMENT')),
 ADD CONSTRAINT finance_settlement_gl_journal_source_kind_check CHECK(source_kind IN('AP','AR','EA','EI','ER','PR','PO','FC','FL')),
 ADD CONSTRAINT finance_settlement_gl_source_scope_check CHECK(
    (source_type IN('BANK_ALLOCATION','CASH_VOUCHER','BANK_VOID') AND source_kind IN('AP','AR')
       AND source_journal_id IS NOT NULL AND employee_funding_record_id IS NULL AND expense_claim_id IS NULL)
 OR (source_type IN('EMPLOYEE_FUNDING','EMPLOYEE_RETURN','IMPREST_EXPENSE') AND source_kind IN('EA','EI')
       AND source_journal_id IS NULL AND employee_funding_record_id IS NOT NULL AND expense_claim_id IS NULL)
 OR (source_type='EXPENSE_REIMBURSEMENT' AND source_kind='ER'
       AND source_journal_id IS NULL AND employee_funding_record_id IS NULL AND expense_claim_id IS NOT NULL)
 OR (((source_type='PAYROLL_RECOVERY' AND source_kind='PR') OR (source_type='PAYROLL_OPENING_PAYMENT' AND source_kind='PO'))
       AND source_journal_id IS NULL AND employee_funding_record_id IS NOT NULL AND expense_claim_id IS NULL)
 OR (((source_type='FINANCING_RECEIPT' AND source_kind IN('FC','FL')) OR (source_type='FINANCING_REPAYMENT' AND source_kind='FL')) AND source_journal_id IS NULL
       AND employee_funding_record_id IS NULL AND expense_claim_id IS NULL));

CREATE OR REPLACE VIEW finance_settlement_gl_source_v2 AS
WITH funding AS (
 SELECT f.*,CASE WHEN f.draft_kind='EMPLOYEE_ADVANCE' THEN 'EA' ELSE 'EI' END AS custody_kind,
        CASE WHEN f.draft_kind='EMPLOYEE_ADVANCE' THEN 'EMPLOYEE_ADVANCE_ASSET' ELSE 'EMPLOYEE_IMPREST_ASSET' END AS custody_account_kind,
        p.display_name AS employee_name
 FROM finance_employee_custody_source f
 JOIN employee e ON e.id=f.employee_id AND e.organization_id=f.organization_id
 JOIN person p ON p.id=e.person_id
)
SELECT s.*,NULL::uuid AS employee_funding_record_id,NULL::uuid AS expense_claim_id,NULL::varchar AS required_debit_kind
 FROM finance_settlement_gl_source s
UNION ALL
SELECT f.organization_id,'EMPLOYEE_FUNDING',f.id,f.custody_kind,NULL::uuid,f.approval_request_id,
 f.amount,f.currency,f.recorded_at,'BANK',b.account_id,a.bank_name || ' · ' || a.masked_account_reference,
 f.employee_id,f.employee_name,NULL::uuid,NULL::uuid,g.id,f.id,NULL::uuid,f.custody_account_kind
FROM funding f
JOIN finance_bank_statement_intake_line b ON b.organization_id=f.organization_id AND b.id=f.bank_statement_line_id
JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id
LEFT JOIN finance_gl_account g ON g.organization_id=b.organization_id AND g.treasury_bank_account_id=b.account_id
 AND g.currency=f.currency AND g.state='APPROVED'
UNION ALL
SELECT r.organization_id,CASE WHEN r.action='IMPREST_RECEIPTS_ACCEPTED' THEN 'IMPREST_EXPENSE' ELSE 'EMPLOYEE_RETURN' END,
 r.id,f.custody_kind,NULL::uuid,r.approval_request_id,r.amount,r.currency,r.recorded_at,
 CASE WHEN r.action='IMPREST_RECEIPTS_ACCEPTED' THEN 'EVIDENCE' ELSE 'BANK' END,b.account_id,
 CASE WHEN r.action='IMPREST_RECEIPTS_ACCEPTED' THEN 'Accepted custody receipts' ELSE a.bank_name || ' · ' || a.masked_account_reference END,
 r.employee_id,f.employee_name,NULL::uuid,g.id,coalesce(f.opening_control_account_id,j.debit_account_id),f.id,NULL::uuid,
 CASE WHEN r.action='IMPREST_RECEIPTS_ACCEPTED' THEN 'COST' ELSE NULL END
FROM finance_employee_settlement_record r
JOIN funding f ON f.organization_id=r.organization_id AND f.id=r.funding_record_id
LEFT JOIN finance_settlement_gl_journal j ON j.organization_id=f.organization_id AND j.source_type='EMPLOYEE_FUNDING' AND j.source_id=f.id
LEFT JOIN finance_bank_statement_intake_line b ON b.organization_id=r.organization_id AND b.id=r.bank_statement_line_id
LEFT JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id
LEFT JOIN finance_gl_account g ON g.organization_id=b.organization_id AND g.treasury_bank_account_id=b.account_id
 AND g.currency=r.currency AND g.state='APPROVED'
UNION ALL
SELECT r.organization_id,'EXPENSE_REIMBURSEMENT',r.id,'ER',NULL::uuid,r.approval_request_id,
 r.amount,r.currency,r.recorded_at,'BANK',b.account_id,a.bank_name || ' · ' || a.masked_account_reference,
 r.employee_id,p.display_name,NULL::uuid,NULL::uuid,g.id,NULL::uuid,r.expense_draft_id,'COST'
FROM finance_expense_reimbursement_record r
JOIN employee e ON e.id=r.employee_id AND e.organization_id=r.organization_id
JOIN person p ON p.id=e.person_id
JOIN finance_bank_statement_intake_line b ON b.organization_id=r.organization_id AND b.id=r.bank_statement_line_id
JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id
LEFT JOIN finance_gl_account g ON g.organization_id=b.organization_id AND g.treasury_bank_account_id=b.account_id
 AND g.currency=r.currency AND g.state='APPROVED'
UNION ALL
SELECT r.organization_id,'PAYROLL_RECOVERY',r.id,'PR',NULL::uuid,r.approval_request_id,
 r.amount,r.currency,r.recorded_at,'BANK',b.account_id,a.bank_name || ' · ' || a.masked_account_reference,
 r.employee_id,p.display_name,NULL::uuid,g.id,o.recovery_account_id,o.id,NULL::uuid,NULL::varchar
FROM finance_employee_settlement_record r
JOIN finance_payroll_recovery_obligation o ON o.organization_id=r.organization_id AND o.id=r.funding_record_id
JOIN employee e ON e.organization_id=r.organization_id AND e.id=r.employee_id JOIN person p ON p.id=e.person_id
JOIN finance_bank_statement_intake_line b ON b.organization_id=r.organization_id AND b.id=r.bank_statement_line_id
JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id
LEFT JOIN finance_gl_account g ON g.organization_id=b.organization_id AND g.treasury_bank_account_id=b.account_id
 AND g.currency=r.currency AND g.state='APPROVED'
WHERE r.action='PAYROLL_RECOVERY_CONFIRMED'
UNION ALL
SELECT r.organization_id,'PAYROLL_OPENING_PAYMENT',r.id,'PO',NULL::uuid,r.approval_request_id,
 r.amount,r.currency,r.recorded_at,'BANK',b.account_id,a.bank_name || ' · ' || a.masked_account_reference,
 r.employee_id,p.display_name,NULL::uuid,o.control_account_id,g.id,o.id,NULL::uuid,NULL::varchar
FROM finance_employee_settlement_record r
JOIN finance_gl_opening_payroll_obligation o ON o.organization_id=r.organization_id AND o.id=r.funding_record_id
JOIN employee e ON e.organization_id=r.organization_id AND e.id=r.employee_id JOIN person p ON p.id=e.person_id
JOIN finance_bank_statement_intake_line b ON b.organization_id=r.organization_id AND b.id=r.bank_statement_line_id
JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id
LEFT JOIN finance_gl_account g ON g.organization_id=b.organization_id AND g.treasury_bank_account_id=b.account_id
 AND g.currency=r.currency AND g.state='APPROVED'
WHERE r.action='PAYROLL_OPENING_PAID'
UNION ALL
SELECT r.organization_id,'FINANCING_RECEIPT',r.id,
 CASE WHEN f.source_kind='OWNER_CAPITAL' THEN 'FC' ELSE 'FL' END,NULL::uuid,r.approval_request_id,
 r.amount,r.currency,r.recorded_at,'BANK',b.account_id,a.bank_name || ' · ' || a.masked_account_reference,
 f.id,f.funder_reference::varchar(160),NULL::uuid,g.id,f.control_account_id,NULL::uuid,NULL::uuid,NULL::varchar
FROM finance_financing_receipt_record r
JOIN finance_financing_source f ON f.organization_id=r.organization_id AND f.id=r.financing_source_id
JOIN finance_bank_statement_intake_line b ON b.organization_id=r.organization_id AND b.id=r.bank_statement_line_id
JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id
LEFT JOIN finance_gl_account g ON g.organization_id=b.organization_id AND g.treasury_bank_account_id=b.account_id
 AND g.currency=r.currency AND g.state='APPROVED'
WHERE r.movement_kind='RECEIPT'
UNION ALL
SELECT r.organization_id,'FINANCING_REPAYMENT',r.id,
 'FL',NULL::uuid,r.approval_request_id,
 r.amount,r.currency,r.recorded_at,'BANK',b.account_id,a.bank_name || ' · ' || a.masked_account_reference,
 f.id,f.funder_reference::varchar(160),NULL::uuid,f.control_account_id,g.id,NULL::uuid,NULL::uuid,NULL::varchar
FROM finance_financing_receipt_record r
JOIN finance_financing_source f ON f.organization_id=r.organization_id AND f.id=r.financing_source_id
JOIN finance_bank_statement_intake_line b ON b.organization_id=r.organization_id AND b.id=r.bank_statement_line_id
JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id
LEFT JOIN finance_gl_account g ON g.organization_id=b.organization_id AND g.treasury_bank_account_id=b.account_id
 AND g.currency=r.currency AND g.state='APPROVED'
WHERE r.movement_kind='PRINCIPAL_REPAY' AND f.source_kind IN('OWNER_LOAN','EXTERNAL_LOAN');

CREATE OR REPLACE VIEW finance_financing_receipt_balance AS
 SELECT f.*,coalesce(r.recorded,0) AS recorded_amount,coalesce(r.posted,0) AS posted_amount,
   f.authorized_amount-coalesce(r.recorded,0) AS remaining_authorized_amount,
   CASE WHEN f.source_kind<>'OWNER_CAPITAL' THEN coalesce(r.repayment_recorded,0) END AS repayment_recorded_amount,
   CASE WHEN f.source_kind<>'OWNER_CAPITAL' THEN coalesce(r.repayment_posted,0) END AS repayment_posted_amount,
   CASE WHEN f.source_kind<>'OWNER_CAPITAL' THEN coalesce(r.posted,0)-coalesce(r.repayment_posted,0) END AS posted_principal_outstanding,
   CASE WHEN f.source_kind<>'OWNER_CAPITAL' THEN coalesce(r.posted,0)-coalesce(r.repayment_recorded,0) END AS repayable_amount
 FROM finance_financing_source f LEFT JOIN LATERAL (
   SELECT sum(r.amount) FILTER(WHERE r.movement_kind='RECEIPT') AS recorded,
          sum(r.amount) FILTER(WHERE r.movement_kind='RECEIPT' AND j.id IS NOT NULL) AS posted,
          sum(r.amount) FILTER(WHERE r.movement_kind='PRINCIPAL_REPAY') AS repayment_recorded,
          sum(r.amount) FILTER(WHERE r.movement_kind='PRINCIPAL_REPAY' AND j.id IS NOT NULL) AS repayment_posted
   FROM finance_financing_receipt_record r LEFT JOIN finance_settlement_gl_journal j
      ON j.organization_id=r.organization_id AND j.source_id=r.id
      AND j.source_type=CASE WHEN r.movement_kind='RECEIPT' THEN 'FINANCING_RECEIPT' ELSE 'FINANCING_REPAYMENT' END
   WHERE r.organization_id=f.organization_id AND r.financing_source_id=f.id
 ) r ON true;
