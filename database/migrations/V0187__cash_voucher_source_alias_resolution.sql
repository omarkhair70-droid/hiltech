-- Qualify the AP balance alias separately from the locked cashbox row.
-- Both AP and AR vouchers pass through the shared cap expression.
CREATE OR REPLACE FUNCTION finance_cash_voucher_guard()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_cash_voucher_proposal%ROWTYPE;
        b finance_cashbox_register%ROWTYPE;
        a approval_request%ROWTYPE;
        src_hash char(64);
        src_amount numeric(24,6);
        src_currency char(3);
        total_bank numeric(24,6);
        total_cash numeric(24,6);
        current_cash numeric(24,6);
BEGIN
 SELECT * INTO p FROM finance_cash_voucher_proposal
 WHERE id=NEW.proposal_id AND organization_id=NEW.organization_id;
 IF p.id IS NULL OR p.cashbox_id<>NEW.cashbox_id
   OR p.source_kind<>NEW.source_kind
   OR p.source_journal_id<>NEW.source_journal_id
   OR p.direction<>NEW.direction OR p.amount<>NEW.amount
   OR p.currency<>NEW.currency OR p.prepared_by_user_id=NEW.recorded_by_user_id THEN
  RAISE EXCEPTION 'Cash voucher must equal immutable reviewed proposal'
   USING ERRCODE='23514';
 END IF;
 -- All bank and cash allocation writers serialize on the source journal
 -- BEFORE locking their cash carrier (bank statement line / cashbox).
  SELECT gross_amount,currency,ledger_fingerprint_sha256 INTO src_amount,src_currency,src_hash
 FROM finance_lock_obligation_source(NEW.organization_id,NEW.source_kind,NEW.source_journal_id);
 IF NEW.source_kind='AP' AND EXISTS(SELECT 1 FROM finance_ap_journal_reversal r
     WHERE r.organization_id=NEW.organization_id AND r.original_journal_id=NEW.source_journal_id)
 THEN RAISE EXCEPTION 'Cannot cash-pay reversed supplier payable' USING ERRCODE='23514'; END IF;
 IF EXISTS(SELECT 1 FROM finance_gl_opening_obligation o WHERE o.organization_id=NEW.organization_id
     AND o.source_kind=NEW.source_kind AND o.id=NEW.source_journal_id AND (NEW.recorded_at AT TIME ZONE 'UTC')::date<o.opening_date)
 THEN RAISE EXCEPTION 'Cannot allocate a pre-cutover cash voucher to an opening obligation' USING ERRCODE='23514'; END IF;

 SELECT * INTO b FROM finance_cashbox_register
  WHERE id=NEW.cashbox_id AND organization_id=NEW.organization_id FOR UPDATE;
 IF b.id IS NULL OR b.status<>'ACTIVE' OR b.currency<>NEW.currency
    OR b.custodian_user_id<>NEW.recorded_by_user_id
    OR src_amount IS NULL OR src_currency<>NEW.currency
    OR src_hash<>p.source_ledger_sha256 THEN
  RAISE EXCEPTION 'Approved company cashbox custodian and source required'
    USING ERRCODE='23514';
 END IF;
 IF (NEW.source_kind='AR' AND NEW.direction<>'RECEIPT') OR
    (NEW.source_kind='AP' AND NEW.direction<>'PAYMENT') THEN
  RAISE EXCEPTION 'Cash voucher direction contradicts accounting source'
   USING ERRCODE='23514';
 END IF;
 IF NOT EXISTS(
  SELECT 1 FROM evidence e
  JOIN evidence_upload_session u ON u.evidence_id=e.id
  WHERE e.id=NEW.custody_evidence_id AND e.organization_id=NEW.organization_id
    AND e.target_type='FINANCE_CASH_VOUCHER'
    AND e.target_id=p.id AND e.storage_state='READY'
    AND u.state='READY' AND e.finalized_at IS NOT NULL
    AND u.finalized_at IS NOT NULL AND e.sha256=u.expected_sha256
    AND e.size_bytes=u.expected_size_bytes
    AND e.object_key_ref IS NOT NULL
    AND e.client_visibility_mode='INTERNAL_ONLY'
 ) THEN
  RAISE EXCEPTION 'Physical signed receipt/payment custody evidence required'
   USING ERRCODE='23514';
 END IF;
 SELECT COALESCE(SUM(allocated_amount),0) INTO total_bank
  FROM finance_cash_allocation_effective
  WHERE organization_id=NEW.organization_id AND source_kind=NEW.source_kind
    AND source_journal_id=NEW.source_journal_id;
 SELECT COALESCE(SUM(amount),0) INTO total_cash
  FROM finance_cash_voucher_record
  WHERE organization_id=NEW.organization_id AND source_kind=NEW.source_kind
    AND source_journal_id=NEW.source_journal_id;
 IF (CASE WHEN NEW.source_kind='AP' THEN coalesce((
        SELECT payable.outstanding_amount FROM finance_ap_ar_source_balance payable
          WHERE payable.organization_id=NEW.organization_id AND payable.source_kind='AP'
            AND payable.journal_id=NEW.source_journal_id AND NOT payable.reversed
     ),0)<NEW.amount ELSE total_bank+total_cash+NEW.amount>src_amount END) THEN
  RAISE EXCEPTION 'Cash and bank together exceed source invoice'
   USING ERRCODE='23514';
 END IF;
 SELECT COALESCE(SUM(CASE WHEN direction='RECEIPT' THEN amount ELSE -amount END),0)
 INTO current_cash FROM finance_cash_voucher_record
  WHERE organization_id=NEW.organization_id AND cashbox_id=NEW.cashbox_id;
 IF NEW.direction='PAYMENT' AND
    b.opening_balance+current_cash<NEW.amount THEN
  RAISE EXCEPTION 'Cashbox cannot pay money it does not hold'
   USING ERRCODE='23514';
 END IF;
 SELECT * INTO a FROM approval_request
 WHERE id=NEW.approval_request_id AND organization_id=NEW.organization_id;
 IF a.id IS NULL OR a.state<>'APPROVED'
   OR a.subject_type<>'FINANCE_CASH_VOUCHER'
   OR a.subject_id<>p.id OR a.subject_version<>p.approval_subject_version
   OR a.policy_key<>p.policy_key
   OR a.requester_user_id<>p.prepared_by_user_id
   OR a.completed_at IS NULL OR a.completed_at>NEW.recorded_at
   OR a.requester_user_id=NEW.recorded_by_user_id
   OR NOT EXISTS(
      SELECT 1 FROM approval_decision d
      WHERE d.approval_request_id=a.id AND d.decision='APPROVE'
        AND d.subject_version=a.subject_version
        AND d.actor_user_id<>p.prepared_by_user_id
        AND d.actor_user_id<>NEW.recorded_by_user_id)
   OR NOT EXISTS(
      SELECT 1 FROM approval_policy_version v
      WHERE v.organization_id=NEW.organization_id AND v.policy_key=a.policy_key
        AND v.version_number=a.policy_version
        AND v.lifecycle_state='ACTIVE' AND v.approval_required=true
        AND v.step_mode='SINGLE' AND v.effective_from<=NEW.recorded_at
        AND (v.effective_to IS NULL OR v.effective_to>NEW.recorded_at)
   ) THEN
   RAISE EXCEPTION 'Independent approved receipt/payment with custody required'
     USING ERRCODE='23514';
 END IF;
 RETURN NEW;
END; $$;
