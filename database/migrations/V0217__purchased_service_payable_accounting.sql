-- A service payable follows the approved service order, accepted delivery and
-- matched invoice. Existing goods payable sources keep their original identifiers.
-- A changed delivery can be matched again. Each exact match still has at most
-- one handoff and stale handoffs remain available for audit.
ALTER TABLE procurement_service_finance_handoff
    DROP CONSTRAINT procurement_service_finance_handoff_service_invoice_id_key;

CREATE VIEW finance_service_payable_source AS
SELECT h.id AS handoff_id,h.organization_id,i.id AS invoice_id,i.service_order_id AS order_id,
    i.supplier_organization_id AS supplier_id,i.invoice_number,i.invoice_date,i.currency,
    i.service_amount AS net,i.tax_amount AS tax,i.total_amount AS gross,a.id AS acceptance_id,
    greatest(a.reviewed_at,h.reviewed_at,m.checked_at,i.captured_at,d.finalized_at,b.finalized_at) AS source_recorded_at,
    encode(sha256(convert_to(jsonb_build_array(h.id,m.id,m.source_sha256,a.id,a.evidence_sha256,i.id,
        i.evidence_sha256,i.currency,i.service_amount,i.tax_amount,i.invoice_date)::text,'UTF8')),'hex')::char(64) AS fingerprint
FROM procurement_service_finance_handoff h
JOIN procurement_service_invoice i ON i.organization_id=h.organization_id AND i.id=h.service_invoice_id
JOIN procurement_service_order o ON o.organization_id=h.organization_id AND o.id=i.service_order_id
JOIN procurement_service_invoice_match m ON m.organization_id=h.organization_id AND m.id=h.match_event_id
    AND m.service_invoice_id=i.id AND m.service_order_id=o.id
JOIN LATERAL (
    SELECT a.id,a.outcome,a.evidence_id,a.evidence_sha256,a.reviewed_at
    FROM procurement_service_acceptance a
    WHERE a.organization_id=h.organization_id AND a.service_order_id=o.id
    ORDER BY a.reviewed_at DESC,a.id DESC LIMIT 1
) a ON a.outcome='ACCEPTED' AND a.evidence_id=m.accepted_evidence_id
JOIN evidence d ON d.organization_id=h.organization_id AND d.id=a.evidence_id
    AND d.sha256=a.evidence_sha256 AND d.storage_state='READY' AND d.finalized_at IS NOT NULL AND d.object_key_ref IS NOT NULL
    AND d.classification_code='HIGHLY_RESTRICTED' AND d.client_visibility_mode='INTERNAL_ONLY'
JOIN evidence b ON b.organization_id=h.organization_id AND b.id=i.evidence_id
    AND b.sha256=i.evidence_sha256 AND b.storage_state='READY' AND b.finalized_at IS NOT NULL AND b.object_key_ref IS NOT NULL
    AND b.classification_code='HIGHLY_RESTRICTED' AND b.client_visibility_mode='INTERNAL_ONLY'
WHERE m.result_code='MATCHED' AND i.supplier_organization_id=o.supplier_organization_id
    AND i.currency=o.currency AND i.currency=m.expected_currency AND i.currency=m.invoiced_currency
    AND i.total_amount>0 AND o.total_amount=i.total_amount AND i.total_amount=m.expected_total
    AND i.total_amount=m.invoiced_total AND NOT EXISTS (
        SELECT FROM procurement_service_invoice_match newer
        WHERE newer.organization_id=h.organization_id AND newer.service_invoice_id=i.id AND newer.revision>m.revision
    );

CREATE TABLE finance_service_payable_proposal (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    period_id uuid NOT NULL,
    action text NOT NULL CHECK(action IN ('RECOGNIZE','REVERSE')),
    handoff_id uuid REFERENCES procurement_service_finance_handoff(id),
    original_id uuid,
    source_sha256 char(64) NOT NULL CHECK(source_sha256 ~ '^[a-f0-9]{64}$'),
    expense_account_id uuid,
    payable_account_id uuid,
    tax_account_id uuid,
    tax_treatment text CHECK(tax_treatment IN ('NO_TAX','RECOVERABLE','EXPENSED')),
    policy_reference varchar(180) NOT NULL CHECK(length(btrim(policy_reference))>=4 AND policy_reference !~ '[[:cntrl:]]'),
    reason varchar(500) NOT NULL CHECK(length(btrim(reason))>=8 AND reason !~ '[[:cntrl:]]'),
    policy_version integer NOT NULL CHECK(policy_version>0),
    reviewer_binding_id uuid NOT NULL REFERENCES approval_authority_binding(id),
    reviewer_binding_version bigint NOT NULL CHECK(reviewer_binding_version>0),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    UNIQUE(organization_id,id),
    FOREIGN KEY(organization_id,period_id) REFERENCES finance_gl_period(organization_id,id),
    FOREIGN KEY(organization_id,expense_account_id) REFERENCES finance_gl_account(organization_id,id),
    FOREIGN KEY(organization_id,payable_account_id) REFERENCES finance_gl_account(organization_id,id),
    FOREIGN KEY(organization_id,tax_account_id) REFERENCES finance_gl_account(organization_id,id),
    CHECK(CASE action WHEN 'RECOGNIZE' THEN original_id IS NULL
        AND num_nonnulls(handoff_id,expense_account_id,payable_account_id,tax_treatment)=4
        AND ((tax_treatment='RECOVERABLE')=(tax_account_id IS NOT NULL))
      ELSE original_id IS NOT NULL AND num_nonnulls(handoff_id,expense_account_id,payable_account_id,tax_account_id,tax_treatment)=0 END)
);

CREATE TABLE finance_service_payable_posted (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    period_id uuid NOT NULL,
    proposal_id uuid NOT NULL UNIQUE,
    approval_id uuid NOT NULL UNIQUE REFERENCES approval_request(id),
    original_id uuid UNIQUE,
    invoice_id uuid NOT NULL,
    order_id uuid NOT NULL,
    supplier_id uuid NOT NULL REFERENCES organization(id),
    acceptance_id uuid NOT NULL,
    invoice_number varchar(96) NOT NULL,
    invoice_date date NOT NULL,
    currency char(3) NOT NULL,
    gross numeric(24,6) NOT NULL CHECK(gross>0),
    expense numeric(24,6) NOT NULL CHECK(expense>=0),
    recoverable_tax numeric(24,6) NOT NULL CHECK(recoverable_tax>=0),
    expense_account_id uuid NOT NULL,
    payable_account_id uuid NOT NULL,
    tax_account_id uuid,
    ledger_fingerprint_sha256 char(64) NOT NULL CHECK(ledger_fingerprint_sha256 ~ '^[a-f0-9]{64}$'),
    posted_by uuid NOT NULL REFERENCES user_identity(id),
    posted_at timestamptz NOT NULL,
    UNIQUE(organization_id,id),
    FOREIGN KEY(organization_id,period_id) REFERENCES finance_gl_period(organization_id,id),
    FOREIGN KEY(organization_id,proposal_id) REFERENCES finance_service_payable_proposal(organization_id,id),
    FOREIGN KEY(organization_id,original_id) REFERENCES finance_service_payable_posted(organization_id,id),
    FOREIGN KEY(invoice_id,organization_id) REFERENCES procurement_service_invoice(id,organization_id),
    FOREIGN KEY(order_id,organization_id) REFERENCES procurement_service_order(id,organization_id),
    FOREIGN KEY(acceptance_id,organization_id) REFERENCES procurement_service_acceptance(id,organization_id),
    FOREIGN KEY(organization_id,expense_account_id) REFERENCES finance_gl_account(organization_id,id),
    FOREIGN KEY(organization_id,payable_account_id) REFERENCES finance_gl_account(organization_id,id),
    FOREIGN KEY(organization_id,tax_account_id) REFERENCES finance_gl_account(organization_id,id),
    CHECK(gross=expense+recoverable_tax AND ((recoverable_tax>0)=(tax_account_id IS NOT NULL)))
);
CREATE INDEX service_payable_supplier_invoice ON finance_service_payable_posted
    (organization_id,supplier_id,lower(btrim(invoice_number))) WHERE original_id IS NULL;
CREATE INDEX service_payable_order_history ON finance_service_payable_posted(organization_id,order_id);
CREATE INDEX service_payable_period ON finance_service_payable_posted(organization_id,period_id);
ALTER TABLE finance_service_payable_proposal ADD FOREIGN KEY(organization_id,original_id)
    REFERENCES finance_service_payable_posted(organization_id,id);

CREATE FUNCTION finance_service_payable_duplicate_invoice(org uuid,supplier uuid,document text) RETURNS boolean
LANGUAGE sql STABLE AS $$
    SELECT EXISTS(SELECT FROM finance_service_payable_posted j WHERE j.organization_id=org AND j.supplier_id=supplier
        AND j.original_id IS NULL AND lower(btrim(j.invoice_number))=lower(btrim(document)))
$$;

CREATE FUNCTION finance_service_payable_ready(p finance_service_payable_proposal) RETURNS boolean
LANGUAGE sql STABLE AS $$
SELECT EXISTS (
    SELECT FROM finance_gl_period f
    WHERE f.organization_id=p.organization_id AND f.id=p.period_id AND f.state='OPEN'
        AND NOT EXISTS(SELECT FROM finance_gl_period_close c WHERE c.organization_id=f.organization_id AND c.period_id=f.id)
) AND CASE p.action WHEN 'RECOGNIZE' THEN EXISTS(
    SELECT FROM finance_service_payable_source s
    JOIN finance_gl_account e ON e.organization_id=s.organization_id AND e.id=p.expense_account_id
        AND e.account_kind='EXPENSE' AND e.state='APPROVED' AND (e.currency IS NULL OR e.currency=s.currency)
    JOIN finance_gl_account a ON a.organization_id=s.organization_id AND a.id=p.payable_account_id
        AND a.account_kind='SUPPLIER_PAYABLE' AND a.state='APPROVED' AND (a.currency IS NULL OR a.currency=s.currency)
    WHERE s.organization_id=p.organization_id AND s.handoff_id=p.handoff_id AND s.fingerprint=p.source_sha256
        AND s.source_recorded_at<=p.prepared_at
        AND ((s.tax=0)=(p.tax_treatment='NO_TAX'))
        AND (p.tax_treatment<>'RECOVERABLE' OR EXISTS (
            SELECT FROM finance_gl_account t WHERE t.organization_id=s.organization_id AND t.id=p.tax_account_id
                AND t.account_kind='TAX_RECOVERABLE' AND t.state='APPROVED' AND (t.currency IS NULL OR t.currency=s.currency)
        ))
        AND NOT EXISTS(SELECT FROM finance_service_payable_posted j WHERE j.organization_id=s.organization_id
            AND j.supplier_id=s.supplier_id AND lower(btrim(j.invoice_number))=lower(btrim(s.invoice_number))
            AND j.original_id IS NULL AND NOT EXISTS(SELECT FROM finance_service_payable_posted r WHERE r.original_id=j.id))
        AND NOT EXISTS(SELECT FROM finance_service_payable_posted j WHERE j.organization_id=s.organization_id
            AND j.order_id=s.order_id AND j.original_id IS NULL
            AND NOT EXISTS(SELECT FROM finance_service_payable_posted r WHERE r.original_id=j.id))
        AND NOT EXISTS(SELECT FROM finance_gl_opening_obligation o WHERE o.organization_id=s.organization_id
            AND o.source_kind='AP' AND o.counterparty_id=s.supplier_id AND lower(btrim(o.document_reference))=lower(btrim(s.invoice_number)))
        AND NOT EXISTS(SELECT FROM finance_ap_posted_journal j JOIN finance_payable_candidate c
            ON c.organization_id=j.organization_id AND c.id=j.payable_candidate_id
            WHERE j.organization_id=s.organization_id AND c.supplier_organization_id=s.supplier_id
                AND lower(btrim(c.invoice_number))=lower(btrim(s.invoice_number)))
) ELSE EXISTS (
    SELECT FROM finance_service_payable_posted j
    WHERE j.organization_id=p.organization_id AND j.id=p.original_id AND j.original_id IS NULL
        AND j.ledger_fingerprint_sha256=p.source_sha256
        AND NOT EXISTS(SELECT FROM finance_service_payable_posted r WHERE r.original_id=j.id)
        AND NOT EXISTS(SELECT FROM finance_cash_allocation_effective b WHERE b.organization_id=j.organization_id
            AND b.source_kind='AP' AND b.source_journal_id=j.id)
        AND NOT EXISTS(SELECT FROM finance_cash_voucher_record v WHERE v.organization_id=j.organization_id
            AND v.source_kind='AP' AND v.source_journal_id=j.id)
        AND NOT EXISTS(SELECT FROM finance_settlement_gl_journal b WHERE b.organization_id=j.organization_id
            AND b.source_kind='AP' AND b.source_journal_id=j.id AND b.source_type='BANK_ALLOCATION'
            AND NOT EXISTS(SELECT FROM finance_settlement_gl_journal v WHERE v.organization_id=b.organization_id
                AND v.original_settlement_id=b.id AND v.source_type='BANK_VOID'))
) END
$$;

CREATE FUNCTION guard_finance_service_payable_posting() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_service_payable_proposal;
        s finance_service_payable_source;
        original finance_service_payable_posted;
        period finance_gl_period;
        booked_on date;
BEGIN
    SELECT * INTO STRICT p FROM finance_service_payable_proposal WHERE id=NEW.proposal_id AND organization_id=NEW.organization_id;
    IF p.action='RECOGNIZE' THEN
        PERFORM 1 FROM organization WHERE id=p.organization_id FOR UPDATE;
        PERFORM 1 FROM procurement_service_order o JOIN procurement_service_invoice i ON i.organization_id=o.organization_id
            AND i.service_order_id=o.id JOIN procurement_service_finance_handoff h ON h.organization_id=i.organization_id
            AND h.service_invoice_id=i.id WHERE h.id=p.handoff_id AND h.organization_id=p.organization_id FOR UPDATE OF o;
    ELSE
        SELECT * INTO STRICT original FROM finance_service_payable_posted
            WHERE organization_id=p.organization_id AND id=p.original_id FOR UPDATE;
    END IF;
    SELECT * INTO STRICT period FROM finance_gl_period WHERE organization_id=p.organization_id AND id=p.period_id FOR UPDATE;
    booked_on:=(NEW.posted_at AT TIME ZONE 'UTC')::date;
    IF NEW.period_id<>p.period_id OR NEW.posted_at<p.prepared_at OR booked_on NOT BETWEEN period.date_start AND period.date_end
        OR NOT finance_service_payable_ready(p)
        OR NOT EXISTS (
            SELECT FROM organization_membership m JOIN user_identity u ON u.id=m.user_identity_id
            JOIN organization o ON o.id=m.organization_id AND o.status='ACTIVE' AND o.organization_type='HILTECH'
            WHERE m.organization_id=p.organization_id AND m.user_identity_id=NEW.posted_by
                AND m.state='ACTIVE' AND u.status='ACTIVE' AND m.valid_from<=NEW.posted_at
                AND (m.valid_until IS NULL OR m.valid_until>NEW.posted_at)
        )
        OR NOT EXISTS (
            SELECT FROM approval_request r JOIN approval_decision d ON d.approval_request_id=r.id
            JOIN approval_policy_version v ON v.organization_id=r.organization_id AND v.policy_key=r.policy_key AND v.version_number=r.policy_version
            JOIN approval_authority_binding b ON b.organization_id=r.organization_id AND b.id=p.reviewer_binding_id
            WHERE r.id=NEW.approval_id AND r.organization_id=p.organization_id AND r.subject_id=p.id
                AND r.subject_type='FINANCE_SERVICE_PAYABLE' AND r.policy_key='FINANCE_SERVICE_PAYABLE_REVIEW'
                AND r.subject_version=1 AND r.policy_version=p.policy_version AND r.requester_user_id=p.prepared_by
                AND r.state='APPROVED' AND r.completed_at<=NEW.posted_at
                AND d.decision='APPROVE' AND d.subject_version=1 AND d.decided_at<=NEW.posted_at
                AND d.actor_user_id=b.principal_user_id AND d.actor_user_id<>p.prepared_by
                AND NEW.posted_by NOT IN (p.prepared_by,d.actor_user_id)
                AND b.active AND b.version=p.reviewer_binding_version AND b.principal_type='USER'
                AND b.authority_key='FINANCE_SERVICE_PAYABLE_REVIEWER'
                AND b.effective_from<=NEW.posted_at AND (b.effective_to IS NULL OR b.effective_to>NEW.posted_at)
                AND v.lifecycle_state='ACTIVE' AND v.approval_required AND v.step_mode='SINGLE' AND v.authority_key=b.authority_key
                AND v.effective_from<=NEW.posted_at AND (v.effective_to IS NULL OR v.effective_to>NEW.posted_at)
        )
    THEN RAISE EXCEPTION 'Current independent service payable approval and an open posting period are required' USING ERRCODE='23514'; END IF;
    IF p.action='RECOGNIZE' THEN
        SELECT * INTO STRICT s FROM finance_service_payable_source WHERE organization_id=p.organization_id AND handoff_id=p.handoff_id;
        IF s.invoice_date>booked_on THEN RAISE EXCEPTION 'Service invoice date is in the future' USING ERRCODE='23514'; END IF;
        NEW.original_id:=NULL;
        NEW.invoice_id:=s.invoice_id; NEW.order_id:=s.order_id; NEW.supplier_id:=s.supplier_id; NEW.acceptance_id:=s.acceptance_id;
        NEW.invoice_number:=s.invoice_number; NEW.invoice_date:=s.invoice_date; NEW.currency:=s.currency; NEW.gross:=s.gross;
        NEW.recoverable_tax:=CASE WHEN p.tax_treatment='RECOVERABLE' THEN s.tax ELSE 0 END;
        NEW.expense:=s.gross-NEW.recoverable_tax;
        NEW.expense_account_id:=p.expense_account_id; NEW.payable_account_id:=p.payable_account_id; NEW.tax_account_id:=p.tax_account_id;
    ELSE
        IF original.posted_at>NEW.posted_at THEN RAISE EXCEPTION 'Service reversal cannot precede its posting' USING ERRCODE='23514'; END IF;
        NEW.original_id:=original.id;
        NEW.invoice_id:=original.invoice_id; NEW.order_id:=original.order_id; NEW.supplier_id:=original.supplier_id;
        NEW.acceptance_id:=original.acceptance_id; NEW.invoice_number:=original.invoice_number; NEW.invoice_date:=original.invoice_date;
        NEW.currency:=original.currency; NEW.gross:=original.gross; NEW.expense:=original.expense; NEW.recoverable_tax:=original.recoverable_tax;
        NEW.expense_account_id:=original.expense_account_id; NEW.payable_account_id:=original.payable_account_id; NEW.tax_account_id:=original.tax_account_id;
    END IF;
    NEW.ledger_fingerprint_sha256:=encode(sha256(convert_to(jsonb_build_array(NEW.id,NEW.period_id,NEW.approval_id,
        p.source_sha256,NEW.currency,NEW.gross,NEW.expense,NEW.recoverable_tax,NEW.expense_account_id,
        NEW.payable_account_id,NEW.tax_account_id,NEW.original_id)::text,'UTF8')),'hex');
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_service_payable_guard BEFORE INSERT ON finance_service_payable_posted
    FOR EACH ROW EXECUTE FUNCTION guard_finance_service_payable_posting();
CREATE TRIGGER finance_service_payable_proposal_immutable BEFORE UPDATE OR DELETE ON finance_service_payable_proposal
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_service_payable_posted_immutable BEFORE UPDATE OR DELETE ON finance_service_payable_posted
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_service_payable_proposal_keep BEFORE TRUNCATE ON finance_service_payable_proposal
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_service_payable_posted_keep BEFORE TRUNCATE ON finance_service_payable_posted
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();

CREATE VIEW finance_service_payable_line AS
SELECT j.organization_id,j.id AS journal_id,l.line_number,l.account_id,
    CASE WHEN j.original_id IS NULL THEN l.side WHEN l.side='DEBIT' THEN 'CREDIT' ELSE 'DEBIT' END AS side,l.amount
FROM finance_service_payable_posted j
CROSS JOIN LATERAL (VALUES (1,j.expense_account_id,'DEBIT',j.expense),
    (2,j.tax_account_id,'DEBIT',j.recoverable_tax),(3,j.payable_account_id,'CREDIT',j.gross)) l(line_number,account_id,side,amount)
WHERE l.amount>0;

CREATE FUNCTION guard_duplicate_service_payable_in_goods_ledger() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE supplier uuid;
        document text;
BEGIN
    SELECT c.supplier_organization_id,c.invoice_number INTO supplier,document
    FROM finance_payable_candidate c WHERE c.organization_id=NEW.organization_id AND c.id=NEW.payable_candidate_id;
    IF supplier IS NOT NULL THEN
        PERFORM 1 FROM organization WHERE id=NEW.organization_id FOR UPDATE;
        IF finance_service_payable_duplicate_invoice(NEW.organization_id,supplier,document) THEN
            RAISE EXCEPTION 'Supplier document already belongs to a service payable' USING ERRCODE='23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_a_service_payable_duplicate BEFORE INSERT ON finance_ap_posted_journal
    FOR EACH ROW EXECUTE FUNCTION guard_duplicate_service_payable_in_goods_ledger();

CREATE OR REPLACE FUNCTION finance_gl_opening_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE fiscal finance_gl_period%ROWTYPE; item jsonb; account finance_gl_account%ROWTYPE;
 bank finance_bank_statement_intake%ROWTYPE; bank_count int; amount numeric; debit numeric:=0; credit numeric:=0;
 seen uuid[]:=ARRAY[]::uuid[];
 obligation jsonb; obligation_total numeric; obligation_key text; obligation_kind varchar(2);
 seen_obligations text[]:=ARRAY[]::text[]; obligation_count int:=0;
 stock_value jsonb; stock_source finance_stock_opening_source%ROWTYPE; stock_total numeric;
 seen_stock uuid[]:=ARRAY[]::uuid[]; stock_count int:=0;
 employee_item jsonb; employee_total numeric; employee_key text; employee_kind varchar(24);
 seen_employee text[]:=ARRAY[]::text[]; employee_count int:=0;
 seen_payroll_period text[]:=ARRAY[]::text[]; seen_payroll_ref text[]:=ARRAY[]::text[];
 payroll_key text; payroll_ref text; payroll_end date;
 loan_item jsonb; loan_total numeric; loan_count int:=0; loan_source finance_financing_source%ROWTYPE;
 seen_loans uuid[]:=ARRAY[]::uuid[];
BEGIN
 PERFORM 1 FROM organization WHERE id=NEW.organization_id AND status='ACTIVE' AND organization_type='HILTECH' FOR UPDATE;
 IF NOT FOUND OR NOT EXISTS(SELECT 1 FROM organization_membership m JOIN user_identity u ON u.id=m.user_identity_id
    WHERE m.organization_id=NEW.organization_id AND u.id=NEW.posted_by_user_id AND u.status='ACTIVE' AND m.state='ACTIVE'
      AND m.valid_from<=NEW.posted_at AND (m.valid_until IS NULL OR m.valid_until>NEW.posted_at))
 THEN RAISE EXCEPTION 'Current company membership required' USING ERRCODE='23514'; END IF;
 SELECT * INTO fiscal FROM finance_gl_period WHERE organization_id=NEW.organization_id AND id=NEW.period_id FOR UPDATE;
 IF NOT FOUND OR fiscal.state<>'OPEN' OR fiscal.date_start<>NEW.opening_date
    OR NEW.opening_date>(NEW.posted_at AT TIME ZONE 'UTC')::date
    OR EXISTS(SELECT 1 FROM finance_gl_period p WHERE p.organization_id=NEW.organization_id AND p.id<>fiscal.id
        AND p.date_start<=fiscal.date_end)
    OR EXISTS(SELECT 1 FROM finance_gl_period_close c WHERE c.organization_id=NEW.organization_id AND c.period_id=fiscal.id)
 THEN RAISE EXCEPTION 'Opening requires the first unclosed non-overlapping period' USING ERRCODE='23514'; END IF;
 IF jsonb_typeof(NEW.lines)<>'array' OR jsonb_array_length(NEW.lines) NOT BETWEEN 2 AND 32
 THEN RAISE EXCEPTION 'Opening requires a complete balanced schedule' USING ERRCODE='23514'; END IF;
 FOR item IN SELECT value FROM jsonb_array_elements(NEW.lines) LOOP
   IF jsonb_typeof(item)<>'object' OR NOT (item ?& ARRAY['accountId','side','amount','reference'])
      OR EXISTS(SELECT 1 FROM jsonb_object_keys(item) k WHERE k NOT IN('accountId','side','amount','reference','bankStatementId','obligations','stockValues','employeeObligations','payrollObligations','loanObligations'))
      OR EXISTS(SELECT 1 FROM jsonb_each(item) v WHERE v.key NOT IN('obligations','stockValues','employeeObligations','payrollObligations','loanObligations') AND jsonb_typeof(v.value)<>'string')
      OR item->>'accountId' !~ '^[0-9a-fA-F-]{36}$'
      OR item->>'side' NOT IN('DEBIT','CREDIT')
      OR item->>'amount' !~ '^[0-9]{1,18}([.][0-9]{1,6})?$'
      OR length(btrim(item->>'reference')) NOT BETWEEN 8 AND 240
      OR item->>'reference'<>btrim(item->>'reference') OR item->>'reference' ~ '[[:cntrl:]]'
   THEN RAISE EXCEPTION 'Invalid opening line' USING ERRCODE='23514'; END IF;
   amount:=(item->>'amount')::numeric;
   SELECT * INTO account FROM finance_gl_account a WHERE a.organization_id=NEW.organization_id AND a.id=(item->>'accountId')::uuid;
   IF account.id IS NULL OR account.id=ANY(seen) OR account.state<>'APPROVED' OR amount<=0
     OR (account.currency IS NOT NULL AND account.currency<>NEW.currency)
     OR account.account_kind NOT IN('FIXED_ASSET','OTHER_ASSET','OTHER_LIABILITY','EQUITY','BANK_ASSET','CUSTOMER_RECEIVABLE','SUPPLIER_PAYABLE','INVENTORY_ASSET','EMPLOYEE_ADVANCE_ASSET','EMPLOYEE_IMPREST_ASSET','PAYROLL_PAYABLE','ACCUMULATED_DEPRECIATION')
     OR (account.account_kind='ACCUMULATED_DEPRECIATION' AND item->>'side'<>'CREDIT')
   THEN RAISE EXCEPTION 'Unique approved supported opening accounts required' USING ERRCODE='23514'; END IF;
   seen:=array_append(seen,account.id);
   IF account.account_kind='BANK_ASSET' THEN
     IF NOT (item ? 'bankStatementId') OR item->>'bankStatementId' !~ '^[0-9a-fA-F-]{36}$'
     THEN RAISE EXCEPTION 'Exact approved bank statement required' USING ERRCODE='23514'; END IF;
     SELECT count(*) INTO bank_count FROM finance_bank_statement_intake s WHERE s.organization_id=NEW.organization_id
       AND s.account_id=account.treasury_bank_account_id AND s.date_start=NEW.opening_date AND s.currency=NEW.currency;
     SELECT * INTO bank FROM finance_bank_statement_intake s WHERE s.organization_id=NEW.organization_id
       AND s.id=(item->>'bankStatementId')::uuid AND s.account_id=account.treasury_bank_account_id
       AND s.date_start=NEW.opening_date AND s.currency=NEW.currency;
     IF bank_count<>1 OR bank.id IS NULL OR bank.opening_balance=0 OR bank.imported_at>NEW.posted_at
       OR bank.opening_balance<>(CASE WHEN item->>'side'='DEBIT' THEN amount ELSE -amount END)
     THEN RAISE EXCEPTION 'Bank opening must equal its unique approved statement' USING ERRCODE='23514'; END IF;
   ELSIF item ? 'bankStatementId' THEN
     RAISE EXCEPTION 'Bank evidence cannot support an unrelated account' USING ERRCODE='23514';
   END IF;
   IF account.account_kind IN('CUSTOMER_RECEIVABLE','SUPPLIER_PAYABLE') THEN
     obligation_kind:=CASE WHEN account.account_kind='CUSTOMER_RECEIVABLE' THEN 'AR' ELSE 'AP' END;
     IF item->>'side'<>(CASE WHEN obligation_kind='AR' THEN 'DEBIT' ELSE 'CREDIT' END)
        OR NOT (item ? 'obligations') OR jsonb_typeof(item->'obligations')<>'array'
        OR jsonb_array_length(item->'obligations')=0
     THEN RAISE EXCEPTION 'Control opening requires its complete individual obligations' USING ERRCODE='23514'; END IF;
     obligation_count:=obligation_count+jsonb_array_length(item->'obligations');
     IF obligation_count>1000 THEN RAISE EXCEPTION 'Opening obligation payload exceeds supported size' USING ERRCODE='23514'; END IF;
     obligation_total:=0;
     FOR obligation IN SELECT value FROM jsonb_array_elements(item->'obligations') LOOP
       IF jsonb_typeof(obligation)<>'object'
         OR NOT (obligation ?& ARRAY['counterpartyId','documentReference','documentDate','amount'])
         OR EXISTS(SELECT 1 FROM jsonb_object_keys(obligation) k WHERE k NOT IN('counterpartyId','documentReference','documentDate','dueDate','amount'))
         OR EXISTS(SELECT 1 FROM jsonb_each(obligation) v WHERE jsonb_typeof(v.value)<>'string')
         OR obligation->>'counterpartyId' !~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
         OR length(btrim(obligation->>'documentReference')) NOT BETWEEN 2 AND 96
         OR obligation->>'documentReference'<>btrim(obligation->>'documentReference')
         OR obligation->>'documentReference' ~ '[[:cntrl:]]'
         OR obligation->>'documentDate' !~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'
         OR (obligation->>'documentDate')::date>=NEW.opening_date
         OR (obligation ? 'dueDate' AND (obligation->>'dueDate' !~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'
              OR (obligation->>'dueDate')::date<(obligation->>'documentDate')::date))
         OR obligation->>'amount' !~ '^[0-9]{1,18}([.][0-9]{1,6})?$'
         OR (obligation->>'amount')::numeric<=0
         OR NOT EXISTS(SELECT 1 FROM finance_opening_counterparty c WHERE c.organization_id=NEW.organization_id
             AND c.source_kind=obligation_kind AND c.counterparty_id=(obligation->>'counterpartyId')::uuid)
       THEN RAISE EXCEPTION 'Opening obligation must identify a company counterparty, historical document and positive residual' USING ERRCODE='23514'; END IF;
       obligation_key:=obligation_kind||':'||((obligation->>'counterpartyId')::uuid)::text||':'||lower(obligation->>'documentReference');
       IF obligation_key=ANY(seen_obligations)
         OR EXISTS(SELECT 1 FROM finance_gl_opening_obligation o WHERE o.organization_id=NEW.organization_id
              AND o.source_kind=obligation_kind AND o.counterparty_id=(obligation->>'counterpartyId')::uuid
              AND lower(o.document_reference)=lower(obligation->>'documentReference'))
         OR (obligation_kind='AR' AND EXISTS(SELECT 1 FROM finance_ar_issued_invoice i
              WHERE i.organization_id=NEW.organization_id AND i.customer_organization_id=(obligation->>'counterpartyId')::uuid
              AND lower(btrim(i.invoice_number))=lower(obligation->>'documentReference')))
         OR (obligation_kind='AP' AND EXISTS(SELECT 1 FROM procurement_supplier_invoice_intake i
              WHERE i.organization_id=NEW.organization_id AND i.supplier_organization_id=(obligation->>'counterpartyId')::uuid
              AND lower(btrim(i.invoice_number))=lower(obligation->>'documentReference')))
         OR (obligation_kind='AP' AND finance_service_payable_duplicate_invoice(NEW.organization_id,
              (obligation->>'counterpartyId')::uuid,obligation->>'documentReference'))
       THEN RAISE EXCEPTION 'Historical document is already registered' USING ERRCODE='23514'; END IF;
       seen_obligations:=array_append(seen_obligations,obligation_key);
       obligation_total:=obligation_total+(obligation->>'amount')::numeric;
     END LOOP;
     IF obligation_total<>amount THEN RAISE EXCEPTION 'Opening control account must equal its individual obligations' USING ERRCODE='23514'; END IF;
   ELSIF item ? 'obligations' THEN
     RAISE EXCEPTION 'Only receivable and payable control accounts can contain obligations' USING ERRCODE='23514';
   END IF;
   IF account.account_kind='INVENTORY_ASSET' THEN
     IF item->>'side'<>'DEBIT' OR NOT (item ? 'stockValues') OR jsonb_typeof(item->'stockValues')<>'array'
       OR jsonb_array_length(item->'stockValues')=0
     THEN RAISE EXCEPTION 'Inventory opening needs exact verified stock movements and reviewed values' USING ERRCODE='23514'; END IF;
     stock_count:=stock_count+jsonb_array_length(item->'stockValues');
     IF stock_count>1000 THEN RAISE EXCEPTION 'Opening stock payload exceeds supported size' USING ERRCODE='23514'; END IF;
     stock_total:=0;
     FOR stock_value IN SELECT value FROM jsonb_array_elements(item->'stockValues') LOOP
       IF jsonb_typeof(stock_value)<>'object'
         OR NOT (stock_value ?& ARRAY['movementId','quantity','unit','sourceFingerprint','amount','valuationReference'])
         OR EXISTS(SELECT 1 FROM jsonb_object_keys(stock_value) k WHERE k NOT IN('movementId','quantity','unit','sourceFingerprint','amount','valuationReference'))
         OR EXISTS(SELECT 1 FROM jsonb_each(stock_value) v WHERE jsonb_typeof(v.value)<>'string')
         OR stock_value->>'movementId' !~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
         OR stock_value->>'sourceFingerprint' !~ '^[0-9a-f]{64}$'
         OR stock_value->>'quantity' !~ '^[0-9]{1,14}([.][0-9]{1,6})?$'
         OR stock_value->>'amount' !~ '^[0-9]{1,18}([.][0-9]{1,6})?$'
         OR (stock_value->>'amount')::numeric<=0
         OR length(btrim(stock_value->>'valuationReference')) NOT BETWEEN 8 AND 240
         OR btrim(stock_value->>'valuationReference')<>stock_value->>'valuationReference'
         OR stock_value->>'valuationReference' ~ '[[:cntrl:]]'
       THEN RAISE EXCEPTION 'Invalid inventory valuation schedule entry' USING ERRCODE='23514'; END IF;
       -- Lock the actual movement, reviewed import and verification. Quantity
       -- cannot be invented by Finance or reused across accounts/currencies.
       PERFORM 1 FROM stock_movement m
         JOIN stock_import_verification v ON v.source_row_id=m.source_import_row_id AND v.organization_id=m.organization_id
         JOIN inventory_import_row r ON r.id=v.source_row_id AND r.organization_id=v.organization_id
       WHERE m.organization_id=NEW.organization_id AND m.id=(stock_value->>'movementId')::uuid
       FOR SHARE OF m,v,r;
       SELECT * INTO stock_source FROM finance_stock_opening_source s WHERE s.organization_id=NEW.organization_id
         AND s.movement_id=(stock_value->>'movementId')::uuid AND s.opening_date=NEW.opening_date
         AND s.recorded_at<=NEW.posted_at;
       IF NOT FOUND OR stock_source.quantity<>(stock_value->>'quantity')::numeric
         OR stock_source.unit_code<>stock_value->>'unit'
         OR stock_source.source_fingerprint<>stock_value->>'sourceFingerprint'
         OR stock_source.movement_id=ANY(seen_stock)
         OR EXISTS(SELECT 1 FROM finance_gl_opening_stock_value v WHERE v.organization_id=NEW.organization_id
             AND v.movement_id=stock_source.movement_id)
       THEN RAISE EXCEPTION 'Stock opening source changed, wrong cutover or already valued' USING ERRCODE='23514'; END IF;
       seen_stock:=array_append(seen_stock,stock_source.movement_id);
       stock_total:=stock_total+(stock_value->>'amount')::numeric;
     END LOOP;
     IF stock_total<>amount THEN RAISE EXCEPTION 'Inventory account must equal its reviewed source values' USING ERRCODE='23514'; END IF;
   ELSIF item ? 'stockValues' THEN
     RAISE EXCEPTION 'Inventory valuation cannot support an unrelated account' USING ERRCODE='23514';
   END IF;
   IF account.account_kind IN('EMPLOYEE_ADVANCE_ASSET','EMPLOYEE_IMPREST_ASSET') THEN
     employee_kind:=CASE WHEN account.account_kind='EMPLOYEE_ADVANCE_ASSET' THEN 'EMPLOYEE_ADVANCE' ELSE 'FINANCIAL_IMPREST' END;
     IF item->>'side'<>'DEBIT' OR NOT (item ? 'employeeObligations') OR jsonb_typeof(item->'employeeObligations')<>'array'
       OR jsonb_array_length(item->'employeeObligations')=0
     THEN RAISE EXCEPTION 'Employee opening requires individual historical residuals' USING ERRCODE='23514'; END IF;
     employee_count:=employee_count+jsonb_array_length(item->'employeeObligations');
     IF employee_count>1000 THEN RAISE EXCEPTION 'Employee opening payload exceeds supported size' USING ERRCODE='23514'; END IF;
     employee_total:=0;
     FOR employee_item IN SELECT value FROM jsonb_array_elements(item->'employeeObligations') LOOP
       IF jsonb_typeof(employee_item)<>'object'
         OR NOT (employee_item ?& ARRAY['employeeId','documentReference','documentDate','amount'])
         OR EXISTS(SELECT 1 FROM jsonb_object_keys(employee_item) k WHERE k NOT IN('employeeId','documentReference','documentDate','amount'))
         OR EXISTS(SELECT 1 FROM jsonb_each(employee_item) v WHERE jsonb_typeof(v.value)<>'string')
         OR employee_item->>'employeeId' !~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
         OR employee_item->>'amount' !~ '^[0-9]{1,12}([.][0-9]{1,6})?$'
         OR (employee_item->>'amount')::numeric<=0
         OR employee_item->>'documentDate' !~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'
         OR (employee_item->>'documentDate')::date>=NEW.opening_date
         OR length(btrim(employee_item->>'documentReference')) NOT BETWEEN 2 AND 96
         OR btrim(employee_item->>'documentReference')<>employee_item->>'documentReference'
         OR employee_item->>'documentReference' ~ '[[:cntrl:]]'
         OR NOT EXISTS(SELECT 1 FROM employee e WHERE e.organization_id=NEW.organization_id
             AND e.id=(employee_item->>'employeeId')::uuid)
       THEN RAISE EXCEPTION 'Employee opening needs company employee, historical document and exact residual' USING ERRCODE='23514'; END IF;
       employee_key:=employee_kind||':'||((employee_item->>'employeeId')::uuid)::text||':'||lower(employee_item->>'documentReference');
       IF employee_key=ANY(seen_employee)
         OR EXISTS(SELECT 1 FROM finance_gl_opening_employee_obligation e WHERE e.organization_id=NEW.organization_id
           AND e.draft_kind=employee_kind AND e.employee_id=(employee_item->>'employeeId')::uuid
           AND lower(e.document_reference)=lower(employee_item->>'documentReference'))
         OR EXISTS(SELECT 1 FROM finance_employee_funding_record f
           JOIN finance_bank_statement_intake_line funding_line ON funding_line.organization_id=f.organization_id AND funding_line.id=f.bank_statement_line_id
           WHERE f.organization_id=NEW.organization_id AND f.employee_id=(employee_item->>'employeeId')::uuid
             AND f.draft_kind=employee_kind AND f.currency=NEW.currency AND funding_line.booked_on<NEW.opening_date)
       THEN RAISE EXCEPTION 'Employee historical source overlaps an already recorded obligation or funding' USING ERRCODE='23514'; END IF;
       seen_employee:=array_append(seen_employee,employee_key);
       employee_total:=employee_total+(employee_item->>'amount')::numeric;
     END LOOP;
     IF employee_total<>amount THEN RAISE EXCEPTION 'Employee control opening must equal historical residual schedule' USING ERRCODE='23514'; END IF;
   ELSIF item ? 'employeeObligations' THEN
     RAISE EXCEPTION 'Employee residual schedule cannot support an unrelated account' USING ERRCODE='23514';
   END IF;
   IF account.account_kind='PAYROLL_PAYABLE' THEN
     IF item->>'side'<>'CREDIT' OR NOT (item ? 'payrollObligations')
       OR jsonb_typeof(item->'payrollObligations')<>'array'
       OR jsonb_array_length(item->'payrollObligations')=0
     THEN RAISE EXCEPTION 'Payroll opening requires individual historical unpaid salaries' USING ERRCODE='23514'; END IF;
     employee_count:=employee_count+jsonb_array_length(item->'payrollObligations');
     IF employee_count>1000 THEN RAISE EXCEPTION 'Opening employee and payroll payload exceeds supported size' USING ERRCODE='23514'; END IF;
     employee_total:=0;
     FOR employee_item IN SELECT value FROM jsonb_array_elements(item->'payrollObligations') LOOP
       IF jsonb_typeof(employee_item)<>'object'
         OR NOT (employee_item ?& ARRAY['employeeId','documentReference','documentDate','amount'])
         OR EXISTS(SELECT 1 FROM jsonb_object_keys(employee_item) k WHERE k NOT IN('employeeId','documentReference','documentDate','amount'))
         OR EXISTS(SELECT 1 FROM jsonb_each(employee_item) v WHERE jsonb_typeof(v.value)<>'string')
         OR employee_item->>'employeeId' !~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
         OR employee_item->>'amount' !~ '^[0-9]{1,12}([.][0-9]{1,6})?$'
         OR (employee_item->>'amount')::numeric<=0
         OR employee_item->>'documentDate' !~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'
         OR (employee_item->>'documentDate')::date>=NEW.opening_date
         OR length(btrim(employee_item->>'documentReference')) NOT BETWEEN 2 AND 96
         OR btrim(employee_item->>'documentReference')<>employee_item->>'documentReference'
         OR employee_item->>'documentReference' ~ '[[:cntrl:]]'
         OR NOT EXISTS(SELECT 1 FROM employee e WHERE e.organization_id=NEW.organization_id
             AND e.id=(employee_item->>'employeeId')::uuid)
       THEN RAISE EXCEPTION 'Payroll opening needs a company employee, historical period end and positive residual' USING ERRCODE='23514'; END IF;
       payroll_end:=(employee_item->>'documentDate')::date;
       payroll_key:=((employee_item->>'employeeId')::uuid)::text||':'||payroll_end::text;
       payroll_ref:=((employee_item->>'employeeId')::uuid)::text||':'||lower(employee_item->>'documentReference');
       IF payroll_key=ANY(seen_payroll_period) OR payroll_ref=ANY(seen_payroll_ref)
         OR EXISTS(SELECT 1 FROM finance_gl_opening_payroll_obligation o
           WHERE o.organization_id=NEW.organization_id AND o.currency=NEW.currency
             AND o.employee_id=(employee_item->>'employeeId')::uuid
             AND (o.payroll_period_end=payroll_end OR lower(o.document_reference)=lower(employee_item->>'documentReference')))
         OR EXISTS(SELECT 1 FROM payroll_run_release rel JOIN payroll_run_version r
           ON r.organization_id=rel.organization_id AND r.id=rel.run_version_id
           JOIN payroll_period pp ON pp.organization_id=r.organization_id AND pp.id=r.payroll_period_id
           JOIN payroll_run_employee_line l ON l.run_version_id=r.id
           WHERE r.organization_id=NEW.organization_id AND r.currency=NEW.currency
             AND l.employee_id=(employee_item->>'employeeId')::uuid
             AND payroll_end BETWEEN pp.start_date AND pp.end_date)
       THEN RAISE EXCEPTION 'Historical payroll overlaps an existing opening or released payroll' USING ERRCODE='23514'; END IF;
       seen_payroll_period:=array_append(seen_payroll_period,payroll_key);
       seen_payroll_ref:=array_append(seen_payroll_ref,payroll_ref);
       employee_total:=employee_total+(employee_item->>'amount')::numeric;
     END LOOP;
     IF employee_total<>amount THEN RAISE EXCEPTION 'Payroll payable must equal its individual historical residuals' USING ERRCODE='23514'; END IF;
   ELSIF item ? 'payrollObligations' THEN
     RAISE EXCEPTION 'Payroll residuals require a payroll payable account' USING ERRCODE='23514';
   END IF;
   -- An approved loan control account cannot hide an undifferentiated
   -- historical balance. Unrelated OTHER_LIABILITY accounts remain supported.
   IF item ? 'loanObligations' OR (account.account_kind='OTHER_LIABILITY' AND EXISTS(
      SELECT 1 FROM finance_financing_source f WHERE f.organization_id=NEW.organization_id
       AND f.control_account_id=account.id AND f.currency=NEW.currency AND f.source_kind IN('OWNER_LOAN','EXTERNAL_LOAN'))) THEN
     IF account.account_kind<>'OTHER_LIABILITY' OR item->>'side'<>'CREDIT'
        OR NOT (item ? 'loanObligations') OR jsonb_typeof(item->'loanObligations')<>'array'
        OR jsonb_array_length(item->'loanObligations')=0
        OR item ?| ARRAY['bankStatementId','obligations','stockValues','employeeObligations','payrollObligations']
     THEN RAISE EXCEPTION 'Loan opening requires a separate credit schedule by agreement' USING ERRCODE='23514'; END IF;
     loan_count:=loan_count+jsonb_array_length(item->'loanObligations');
     IF loan_count>1000 THEN RAISE EXCEPTION 'Opening loan payload exceeds supported size' USING ERRCODE='23514'; END IF;
     loan_total:=0;
     FOR loan_item IN SELECT value FROM jsonb_array_elements(item->'loanObligations') LOOP
       IF jsonb_typeof(loan_item)<>'object' OR NOT(loan_item ?& ARRAY['financingSourceId','documentReference','documentDate','amount'])
          OR EXISTS(SELECT 1 FROM jsonb_object_keys(loan_item) k WHERE k NOT IN('financingSourceId','documentReference','documentDate','amount'))
          OR EXISTS(SELECT 1 FROM jsonb_each(loan_item) v WHERE jsonb_typeof(v.value)<>'string')
          OR loan_item->>'financingSourceId' !~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
          OR length(btrim(loan_item->>'documentReference')) NOT BETWEEN 2 AND 96
          OR loan_item->>'documentReference'<>btrim(loan_item->>'documentReference') OR loan_item->>'documentReference' ~ '[[:cntrl:]]'
          OR loan_item->>'documentDate' !~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'
          OR (loan_item->>'documentDate')::date>=NEW.opening_date
          OR loan_item->>'amount' !~ '^[0-9]{1,18}([.][0-9]{1,6})?$' OR (loan_item->>'amount')::numeric<=0
       THEN RAISE EXCEPTION 'Historical loan needs its approved agreement, old document and exact principal' USING ERRCODE='23514'; END IF;
       -- The same loan row serializes receipt/repayment recording and opening.
       SELECT * INTO loan_source FROM finance_financing_source f
        WHERE f.organization_id=NEW.organization_id AND f.id=(loan_item->>'financingSourceId')::uuid FOR UPDATE;
       IF NOT FOUND OR loan_source.source_kind NOT IN('OWNER_LOAN','EXTERNAL_LOAN')
          OR loan_source.currency<>NEW.currency OR loan_source.control_account_id<>account.id
          OR loan_source.registered_at>NEW.posted_at OR (loan_item->>'amount')::numeric>loan_source.authorized_amount
          OR loan_source.id=ANY(seen_loans)
          OR EXISTS(SELECT 1 FROM finance_gl_opening_loan_obligation o WHERE o.organization_id=NEW.organization_id AND o.financing_source_id=loan_source.id)
          OR EXISTS(SELECT 1 FROM finance_financing_receipt_record r WHERE r.organization_id=NEW.organization_id AND r.financing_source_id=loan_source.id)
       THEN RAISE EXCEPTION 'Loan opening is not a unique approved historical residual' USING ERRCODE='23514'; END IF;
       seen_loans:=array_append(seen_loans,loan_source.id);
       loan_total:=loan_total+(loan_item->>'amount')::numeric;
     END LOOP;
     IF loan_total<>amount THEN RAISE EXCEPTION 'Loan control balance must equal individual historical principal' USING ERRCODE='23514'; END IF;
   END IF;
   IF item->>'side'='DEBIT' THEN debit:=debit+amount; ELSE credit:=credit+amount; END IF;
 END LOOP;
 IF debit<=0 OR debit<>credit THEN RAISE EXCEPTION 'Opening debit and credit must balance exactly' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END; $$;

CREATE OR REPLACE VIEW finance_obligation_source AS
 SELECT organization_id,'AP'::varchar(2) AS source_kind,id,fiscal_period_id,gross_amount,currency,ledger_fingerprint_sha256
 FROM finance_ap_posted_journal
 UNION ALL
 SELECT organization_id,'AR'::varchar(2),id,fiscal_period_id,gross_amount,currency,ledger_fingerprint_sha256
 FROM finance_ar_posted_journal
 UNION ALL
 SELECT organization_id,source_kind,id,fiscal_period_id,gross_amount,currency,ledger_fingerprint_sha256
 FROM finance_gl_opening_obligation
 UNION ALL
 SELECT j.organization_id,'AP'::varchar(2),j.id,j.period_id,j.gross,j.currency,j.ledger_fingerprint_sha256
 FROM finance_service_payable_posted j
 WHERE j.original_id IS NULL AND NOT EXISTS(SELECT FROM finance_service_payable_posted r WHERE r.original_id=j.id);

CREATE OR REPLACE FUNCTION finance_lock_obligation_source(org uuid,kind varchar,source uuid) RETURNS SETOF finance_obligation_source
LANGUAGE plpgsql AS $$
BEGIN
 IF kind='AP' THEN
   PERFORM 1 FROM finance_ap_posted_journal j WHERE j.organization_id=org AND j.id=source FOR UPDATE;
 ELSIF kind='AR' THEN
   PERFORM 1 FROM finance_ar_posted_journal j WHERE j.organization_id=org AND j.id=source FOR UPDATE;
 ELSE RETURN;
 END IF;
 IF NOT FOUND AND kind='AP' THEN
   PERFORM 1 FROM finance_service_payable_posted j WHERE j.organization_id=org AND j.id=source AND j.original_id IS NULL FOR UPDATE;
 END IF;
 IF NOT FOUND THEN
   PERFORM 1 FROM finance_gl_opening_obligation o JOIN finance_gl_opening_journal j
      ON j.organization_id=o.organization_id AND j.id=o.opening_journal_id
   WHERE o.organization_id=org AND o.source_kind=kind AND o.id=source FOR UPDATE OF j;
   IF NOT FOUND THEN RETURN; END IF;
 END IF;
 RETURN QUERY SELECT s.* FROM finance_obligation_source s WHERE s.organization_id=org AND s.source_kind=kind AND s.id=source;
END; $$;

CREATE OR REPLACE VIEW finance_ap_ar_source_balance AS
WITH recognized_movements AS (
 SELECT organization_id,source_kind,source_journal_id,
        allocated_amount AS amount
 FROM finance_cash_allocation_effective
 UNION ALL
 SELECT organization_id,source_kind,source_journal_id,
        amount
 FROM finance_cash_voucher_record
 UNION ALL
 SELECT organization_id,'AP'::varchar,payable_journal_id,CASE WHEN correction_of IS NULL THEN -amount ELSE amount END FROM finance_supplier_payment_return_posted
), credit_used AS (
 SELECT organization_id,payable_journal_id,sum(carrying_amount+tax_amount) AS amount
 FROM finance_supplier_credit_posted credit
 WHERE NOT EXISTS (SELECT 1 FROM finance_supplier_credit_adjustment_posted reverse
     WHERE reverse.organization_id=credit.organization_id AND reverse.credit_id=credit.id AND reverse.action='REVERSE')
 GROUP BY organization_id,payable_journal_id
), cash_used AS (
 SELECT organization_id,source_kind,source_journal_id,
        sum(amount) AS allocated_amount
 FROM recognized_movements
 GROUP BY organization_id,source_kind,source_journal_id
)
SELECT j.organization_id, 'AP'::varchar(2) AS source_kind,
       j.id AS journal_id, p.supplier_organization_id AS counterparty_id,
       j.currency,j.posted_at AS recognized_at,
       NULL::date AS contractual_due_date,
       j.gross_amount,
       coalesce(c.allocated_amount,0::numeric) AS allocated_amount,
       CASE WHEN r.id IS NOT NULL THEN NULL::numeric
         ELSE j.gross_amount-coalesce(c.allocated_amount,0::numeric)-coalesce(cr.amount,0)
       END AS outstanding_amount,
       (r.id IS NOT NULL) AS reversed,
       CASE WHEN r.id IS NOT NULL AND c.allocated_amount>0
            THEN 'REVERSED_WITH_BANK_ALLOCATION_EXCEPTION'
            WHEN r.id IS NOT NULL THEN 'REVERSED_NO_OUTSTANDING'
            WHEN cr.amount>0 AND coalesce(c.allocated_amount,0)+cr.amount>j.gross_amount THEN 'OVERALLOCATED_EXCEPTION'
            WHEN cr.amount>0 AND coalesce(c.allocated_amount,0)+cr.amount=j.gross_amount THEN 'SETTLED_WITH_CREDIT'
            WHEN cr.amount>0 THEN 'PARTIALLY_SETTLED_WITH_CREDIT'
            WHEN c.allocated_amount IS NULL THEN 'UNALLOCATED'
            WHEN c.allocated_amount<j.gross_amount THEN 'PARTIALLY_ALLOCATED'
            WHEN c.allocated_amount=j.gross_amount
                 THEN 'ALLOCATED_NOT_BANK_RECONCILED'
            ELSE 'OVERALLOCATED_EXCEPTION'
       END AS accounting_state
FROM finance_ap_posted_journal j
JOIN finance_ap_posting_proposal p ON p.id=j.proposal_id
 AND p.organization_id=j.organization_id
LEFT JOIN cash_used c ON c.organization_id=j.organization_id
 AND c.source_kind='AP' AND c.source_journal_id=j.id
LEFT JOIN credit_used cr ON cr.organization_id=j.organization_id AND cr.payable_journal_id=j.id
LEFT JOIN finance_ap_journal_reversal r ON r.organization_id=j.organization_id
 AND r.original_journal_id=j.id
UNION ALL
SELECT j.organization_id, 'AR'::varchar(2) AS source_kind,
       j.id AS journal_id, i.customer_organization_id AS counterparty_id,
       j.currency,j.posted_at AS recognized_at,
       i.due_date AS contractual_due_date,j.gross_amount,
       coalesce(c.allocated_amount,0::numeric) AS allocated_amount,
       j.gross_amount-coalesce(c.allocated_amount,0::numeric) AS outstanding_amount,
       false AS reversed,
       CASE WHEN c.allocated_amount IS NULL THEN 'UNALLOCATED'
            WHEN c.allocated_amount<j.gross_amount THEN 'PARTIALLY_ALLOCATED'
            WHEN c.allocated_amount=j.gross_amount
                 THEN 'ALLOCATED_NOT_BANK_RECONCILED'
            ELSE 'OVERALLOCATED_EXCEPTION'
       END AS accounting_state
FROM finance_ar_posted_journal j
JOIN finance_ar_issued_invoice i ON i.id=j.issued_invoice_id
 AND i.organization_id=j.organization_id
LEFT JOIN cash_used c ON c.organization_id=j.organization_id
 AND c.source_kind='AR' AND c.source_journal_id=j.id
UNION ALL
SELECT j.organization_id,j.source_kind,j.id,j.counterparty_id,j.currency,j.posted_at,
       j.contractual_due_date,j.gross_amount,coalesce(c.allocated_amount,0::numeric),
       j.gross_amount-coalesce(c.allocated_amount,0::numeric),false,
       CASE WHEN c.allocated_amount IS NULL THEN 'UNALLOCATED'
            WHEN c.allocated_amount<j.gross_amount THEN 'PARTIALLY_ALLOCATED'
            WHEN c.allocated_amount=j.gross_amount THEN 'ALLOCATED_NOT_BANK_RECONCILED'
            ELSE 'OVERALLOCATED_EXCEPTION' END
FROM finance_gl_opening_obligation j
LEFT JOIN cash_used c ON c.organization_id=j.organization_id
 AND c.source_kind=j.source_kind AND c.source_journal_id=j.id
 UNION ALL
 SELECT j.organization_id,'AP'::varchar(2),j.id,j.supplier_id,j.currency,j.posted_at,NULL::date,j.gross,
   coalesce(c.allocated_amount,0),CASE WHEN r.id IS NULL THEN j.gross-coalesce(c.allocated_amount,0) END,
   r.id IS NOT NULL,
   CASE WHEN r.id IS NOT NULL THEN 'REVERSED_NO_OUTSTANDING'
        WHEN c.allocated_amount IS NULL THEN 'UNALLOCATED'
        WHEN c.allocated_amount<j.gross THEN 'PARTIALLY_ALLOCATED'
        WHEN c.allocated_amount=j.gross THEN 'ALLOCATED_NOT_BANK_RECONCILED'
        ELSE 'OVERALLOCATED_EXCEPTION' END
 FROM finance_service_payable_posted j
 LEFT JOIN cash_used c ON c.organization_id=j.organization_id AND c.source_kind='AP' AND c.source_journal_id=j.id
 LEFT JOIN finance_service_payable_posted r ON r.organization_id=j.organization_id AND r.original_id=j.id
 WHERE j.original_id IS NULL;

CREATE OR REPLACE VIEW finance_settlement_gl_source AS
WITH movements AS (
 SELECT r.organization_id,'BANK_ALLOCATION'::varchar AS source_type,r.id AS source_id,r.source_kind,
    r.source_journal_id,r.approval_request_id AS source_approval_id,r.allocated_amount AS amount,r.currency,
    r.recorded_at AS source_recorded_at,'BANK'::varchar AS instrument_kind,b.account_id AS instrument_id,
    a.bank_name || ' · ' || a.masked_account_reference AS instrument_name,
    NULL::uuid AS original_settlement_id,NULL::uuid AS reverse_debit,NULL::uuid AS reverse_credit
 FROM finance_cash_allocation_effective r
 JOIN finance_bank_statement_intake_line b ON b.organization_id=r.organization_id AND b.id=r.bank_statement_line_id
 JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id
 UNION ALL
 SELECT r.organization_id,'CASH_VOUCHER',r.id,r.source_kind,r.source_journal_id,r.approval_request_id,
    r.amount,r.currency,r.recorded_at,'CASH',r.cashbox_id,b.cashbox_code,NULL::uuid,NULL::uuid,NULL::uuid
 FROM finance_cash_voucher_record r
 JOIN finance_cashbox_register b ON b.organization_id=r.organization_id AND b.id=r.cashbox_id
 UNION ALL
 SELECT v.organization_id,'BANK_VOID',v.id,v.source_kind,v.source_journal_id,v.approval_request_id,
    v.amount,v.currency,v.recorded_at,'BANK',b.account_id,a.bank_name || ' · ' || a.masked_account_reference,
    o.id,o.credit_account_id,o.debit_account_id
 FROM finance_cash_allocation_void_record v
 JOIN finance_settlement_gl_journal o ON o.organization_id=v.organization_id
    AND o.source_type='BANK_ALLOCATION' AND o.source_id=v.original_record_id
 JOIN finance_bank_statement_intake_line b ON b.organization_id=v.organization_id AND b.id=v.bank_statement_line_id
 JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id
), controls AS (
 SELECT j.organization_id,'AP'::varchar AS source_kind,j.id AS source_journal_id,
    l.gl_account_id AS control_account_id,p.supplier_organization_id AS counterparty_id
 FROM finance_ap_posted_journal j JOIN finance_ap_posted_journal_line l
    ON l.organization_id=j.organization_id AND l.journal_id=j.id AND l.side='CREDIT'
 JOIN finance_gl_account a ON a.organization_id=l.organization_id AND a.id=l.gl_account_id
    AND a.account_kind='SUPPLIER_PAYABLE'
 JOIN finance_ap_posting_proposal p ON p.organization_id=j.organization_id AND p.id=j.proposal_id
 UNION ALL
 SELECT j.organization_id,'AR',j.id,l.gl_account_id,p.customer_organization_id
 FROM finance_ar_posted_journal j JOIN finance_ar_posted_journal_line l
    ON l.organization_id=j.organization_id AND l.journal_id=j.id AND l.side='DEBIT'
 JOIN finance_gl_account a ON a.organization_id=l.organization_id AND a.id=l.gl_account_id
    AND a.account_kind='CUSTOMER_RECEIVABLE'
 JOIN finance_ar_issued_invoice p ON p.organization_id=j.organization_id AND p.id=j.issued_invoice_id
 UNION ALL
 SELECT organization_id,source_kind,id,control_account_id,counterparty_id
 FROM finance_gl_opening_obligation
 UNION ALL
 SELECT organization_id,'AP',id,payable_account_id,supplier_id
 FROM finance_service_payable_posted WHERE original_id IS NULL
)
SELECT m.organization_id,m.source_type,m.source_id,m.source_kind,m.source_journal_id,m.source_approval_id,
 m.amount,m.currency,m.source_recorded_at,m.instrument_kind,m.instrument_id,m.instrument_name,
 c.counterparty_id,o.display_name AS counterparty_name,m.original_settlement_id,
 CASE WHEN m.source_type='BANK_VOID' THEN m.reverse_debit
      WHEN m.source_kind='AR' THEN a.id ELSE c.control_account_id END AS debit_account_id,
 CASE WHEN m.source_type='BANK_VOID' THEN m.reverse_credit
      WHEN m.source_kind='AR' THEN c.control_account_id ELSE a.id END AS credit_account_id
FROM movements m
LEFT JOIN controls c ON c.organization_id=m.organization_id AND c.source_kind=m.source_kind
    AND c.source_journal_id=m.source_journal_id
LEFT JOIN organization o ON o.id=c.counterparty_id
LEFT JOIN finance_gl_account a ON a.organization_id=m.organization_id AND a.currency=m.currency AND a.state='APPROVED'
    AND ((m.instrument_kind='BANK' AND a.treasury_bank_account_id=m.instrument_id)
      OR (m.instrument_kind='CASH' AND a.treasury_cashbox_id=m.instrument_id));

CREATE OR REPLACE VIEW finance_gl_period_close_source AS
SELECT p.id AS period_id,p.organization_id,p.date_start,p.date_end,p.state,e.journal_count,
 encode(sha256(convert_to(concat_ws('|','FINANCE_GL_PERIOD_CLOSE_SOURCE_V3',
    p.id::text,p.organization_id::text,p.date_start::text,p.date_end::text,p.state,
    e.journal_count::text,COALESCE(e.event_fingerprints,'EMPTY')),'UTF8')),'hex') AS snapshot_sha256
FROM finance_gl_period p CROSS JOIN LATERAL (
 SELECT COUNT(*)::bigint AS journal_count,string_agg(x.fingerprint,'|' ORDER BY x.fingerprint) AS event_fingerprints
 FROM (
 SELECT concat_ws(':','AP',j.id::text,j.payable_candidate_id::text,j.gross_amount::text,j.currency,j.ledger_fingerprint_sha256) AS fingerprint
 FROM finance_ap_posted_journal j WHERE j.organization_id=p.organization_id AND j.fiscal_period_id=p.id
 UNION ALL
 SELECT concat_ws(':','AP_REV',r.id::text,r.original_journal_id::text,r.gross_amount::text,r.currency,r.source_ledger_fingerprint_sha256)
 FROM finance_ap_journal_reversal r WHERE r.organization_id=p.organization_id AND r.target_period_id=p.id
 UNION ALL
 SELECT concat_ws(':','AR',a.id::text,a.issued_invoice_id::text,a.gross_amount::text,a.currency,a.ledger_fingerprint_sha256)
 FROM finance_ar_posted_journal a WHERE a.organization_id=p.organization_id AND a.fiscal_period_id=p.id
 UNION ALL
 SELECT concat_ws(':','SETTLEMENT',s.id::text,s.source_type,s.source_id::text,s.source_journal_id::text,
    s.source_approval_id::text,s.debit_account_id::text,s.credit_account_id::text,s.amount::text,s.currency,
    COALESCE(s.original_settlement_id::text,'-'),
    s.employee_funding_record_id::text,s.expense_claim_id::text,s.accounting_treatment_ref)
 FROM finance_settlement_gl_journal s WHERE s.organization_id=p.organization_id AND s.period_id=p.id
 UNION ALL
 SELECT concat_ws(':','PAYROLL_GL',j.id::text,j.entry_type,j.run_version_id::text,j.release_id::text,
    j.source_event_id::text,j.original_journal_id::text,j.debit_account_id::text,j.credit_account_id::text,
    j.amount::text,j.currency,extract(epoch FROM j.source_recorded_at)::text,
    CASE WHEN j.component_allocations<>'[]'::jsonb THEN encode(sha256(convert_to(j.component_allocations::text,'UTF8')),'hex') END,
    (SELECT encode(sha256(convert_to(jsonb_build_array(s.recovery_account_id,s.recovery_schedule)::text,'UTF8')),'hex')
       FROM finance_payroll_recovery_source s WHERE s.organization_id=j.organization_id AND s.run_version_id=j.run_version_id
         AND j.entry_type='PAYROLL_ACCRUAL'))
 FROM finance_payroll_gl_journal j WHERE j.organization_id=p.organization_id AND j.period_id=p.id
 UNION ALL
 SELECT concat_ws(':','OPENING_BALANCE',j.id::text,j.currency,j.opening_date::text,
    encode(sha256(convert_to(jsonb_build_array(j.company_reference,j.source_reference,j.lines)::text,'UTF8')),'hex'))
 FROM finance_gl_opening_journal j WHERE j.organization_id=p.organization_id AND j.period_id=p.id
 UNION ALL
 SELECT concat_ws(':','SUPPLIER_CREDIT',j.id,j.note_id,j.approval_request_id,j.payable_journal_id,j.dispatch_movement_id,
    j.source_movement_id,j.payable_account_id,j.inventory_account_id,j.tax_account_id,j.quantity,j.carrying_amount,j.tax_amount,j.currency)
 FROM finance_supplier_credit_posted j WHERE j.organization_id=p.organization_id AND j.period_id=p.id
 UNION ALL
 SELECT concat_ws(':','SUPPLIER_PAYMENT_RETURN',r.id,r.proposal_id,r.approval_request_id,r.original_payment_journal_id,
     r.bank_statement_line_id,r.bank_account_id,r.payable_account_id,r.amount,r.currency,r.correction_of)
 FROM finance_supplier_payment_return_posted r WHERE r.organization_id=p.organization_id AND r.period_id=p.id
 UNION ALL
 SELECT concat_ws(':','SUPPLIER_CREDIT_ADJUSTMENT',j.id,j.proposal_id,j.approval_request_id,j.credit_id,j.action,
    j.account_id,j.clearing_account_id,j.payable_account_id,j.tax_account_id,j.carrying_amount,j.tax_amount,j.currency)
 FROM finance_supplier_credit_adjustment_journal j WHERE j.organization_id=p.organization_id AND j.period_id=p.id
 UNION ALL
 SELECT concat_ws(':','SUPPLIER_COMMERCIAL_CLAIM',j.id,j.proposal_id,j.reversal_id,j.approval_request_id,j.action,
    j.account_id,j.credit_account_id,j.bank_line_id,j.currency,j.amount,j.original_refund_id,
    loss.response_id,loss.dispatch_movement_id,loss.source_movement_id,loss.payable_journal_id,loss.quantity,j.original_loss_id)
 FROM finance_supplier_claim_journal j LEFT JOIN finance_supplier_dispatch_loss_posted loss
   ON loss.organization_id=j.organization_id AND loss.id=coalesce(j.original_loss_id,j.id)
 WHERE j.organization_id=p.organization_id AND j.period_id=p.id
 UNION ALL
 SELECT concat_ws(':','ASSET_ACCOUNTING',h.id,h.asset_id,h.proposal_id,h.approval_request_id,h.action,h.effective_on,
    h.currency,h.gross_amount,h.accumulated_amount,h.depreciation_amount,h.retirement_outcome_id,
    h.source_kind,h.source_journal_id,h.source_line_number,h.cost_account_id,h.contra_account_id,h.depreciation_account_id,
    h.retirement_account_id,h.residual_amount,h.original_depreciation_id,h.sale_journal_id,h.sale_gain_account_id)
 FROM finance_asset_accounting_history h
 WHERE h.organization_id=p.organization_id AND h.period_id=p.id AND h.action<>'CAPITALIZE'
 UNION ALL
 SELECT concat_ws(':','SERVICE_PAYABLE',j.id,j.original_id,j.approval_id,j.ledger_fingerprint_sha256)
 FROM finance_service_payable_posted j WHERE j.organization_id=p.organization_id AND j.period_id=p.id
 ) x
) e;

CREATE OR REPLACE VIEW finance_gl_period_journal_integrity AS
 SELECT j.organization_id,j.fiscal_period_id AS period_id,'AP'::text AS journal_family,j.id AS journal_id,j.currency,j.posted_at,
    count(l.journal_id) AS line_count,
    coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0) AS debit,
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0) AS credit,
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.side NOT IN('DEBIT','CREDIT') OR l.amount<=0 OR a.id IS NULL)) AS invalid_line_count
 FROM finance_ap_posted_journal j LEFT JOIN finance_ap_posted_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.fiscal_period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.fiscal_period_id AS period_id,'AR'::text AS journal_family,j.id AS journal_id,j.currency,j.posted_at,
    count(l.journal_id) AS line_count,
    coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0) AS debit,
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0) AS credit,
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.side NOT IN('DEBIT','CREDIT') OR l.amount<=0 OR a.id IS NULL)) AS invalid_line_count
 FROM finance_ar_posted_journal j LEFT JOIN finance_ar_posted_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.fiscal_period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.target_period_id AS period_id,'AP_REVERSAL'::text AS journal_family,j.id AS journal_id,j.currency,j.posted_at,
    count(l.reversal_id) AS line_count,
    coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0) AS debit,
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0) AS credit,
    count(*) FILTER(WHERE l.reversal_id IS NOT NULL AND (l.side NOT IN('DEBIT','CREDIT') OR l.amount<=0 OR a.id IS NULL)) AS invalid_line_count
 FROM finance_ap_journal_reversal j LEFT JOIN finance_ap_journal_reversal_line l ON l.organization_id=j.organization_id AND l.reversal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.target_period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.period_id AS period_id,'SETTLEMENT'::text AS journal_family,j.id AS journal_id,j.currency,j.posted_at,
    count(l.journal_id) AS line_count,
    coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0) AS debit,
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0) AS credit,
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.side NOT IN('DEBIT','CREDIT') OR l.amount<=0 OR a.id IS NULL)) AS invalid_line_count
 FROM finance_settlement_gl_journal j LEFT JOIN finance_settlement_gl_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.period_id AS period_id,'PAYROLL'::text AS journal_family,j.id AS journal_id,j.currency,j.posted_at,
    count(l.journal_id) AS line_count,
    coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0) AS debit,
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0) AS credit,
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.side NOT IN('DEBIT','CREDIT') OR l.amount<=0 OR a.id IS NULL)) AS invalid_line_count
 FROM finance_payroll_gl_journal j LEFT JOIN finance_payroll_gl_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.period_id AS period_id,'OPENING'::text AS journal_family,j.id AS journal_id,j.currency,j.posted_at,
    count(l.journal_id) AS line_count,
    coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0) AS debit,
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0) AS credit,
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.side NOT IN('DEBIT','CREDIT') OR l.amount<=0 OR a.id IS NULL)) AS invalid_line_count
 FROM finance_gl_opening_journal j LEFT JOIN finance_gl_opening_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.period_id,'SUPPLIER_CREDIT'::text,j.id,j.currency,j.posted_at,
    count(l.journal_id),coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0),
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0),
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.amount<=0 OR a.id IS NULL))
 FROM finance_supplier_credit_posted j
 LEFT JOIN finance_supplier_credit_posted_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=l.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.period_id,'SUPPLIER_PAYMENT_RETURN'::text,j.id,j.currency,j.posted_at,
    count(l.journal_id),coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0),
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0),
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.amount<=0 OR a.id IS NULL))
 FROM finance_supplier_payment_return_posted j
 LEFT JOIN finance_supplier_payment_return_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.period_id,'SUPPLIER_CREDIT_ADJUSTMENT'::text,j.id,j.currency,j.posted_at,
    count(l.journal_id),coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0),
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0),
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.amount<=0 OR a.id IS NULL))
 FROM finance_supplier_credit_adjustment_journal j
 LEFT JOIN finance_supplier_credit_adjustment_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.period_id,'SUPPLIER_COMMERCIAL_CLAIM'::text,j.id,j.currency,j.posted_at,
    count(l.journal_id),coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0),
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0),
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.amount<=0 OR a.id IS NULL))
 FROM finance_supplier_claim_journal j
 LEFT JOIN finance_supplier_claim_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT h.organization_id,h.period_id,'ASSET_ACCOUNTING'::text,h.id,h.currency,h.posted_at,
    count(l.journal_id),coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0),
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0),
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.amount<=0 OR a.id IS NULL))
 FROM finance_asset_accounting_history h
 LEFT JOIN finance_asset_accounting_line l ON l.organization_id=h.organization_id AND l.journal_id=h.id
 LEFT JOIN finance_gl_account a ON a.organization_id=h.organization_id AND a.id=l.gl_account_id
 WHERE h.action<>'CAPITALIZE'
 GROUP BY h.organization_id,h.period_id,h.id,h.currency,h.posted_at
 UNION ALL
 SELECT j.organization_id,j.period_id,'SERVICE_PAYABLE'::text,j.id,j.currency,j.posted_at,
    count(l.journal_id),coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0),
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0),
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.amount<=0 OR a.id IS NULL))
 FROM finance_service_payable_posted j
 LEFT JOIN finance_service_payable_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=l.organization_id AND a.id=l.account_id
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at;

CREATE OR REPLACE FUNCTION finance_period_source_reconciliation(target_org uuid, target_period uuid, observed_at timestamptz)
RETURNS TABLE (control_code text, source_count bigint, exception_count bigint, fingerprint text)
LANGUAGE sql STABLE AS $$
WITH scope AS (
    SELECT p.organization_id, p.id, p.date_start, (p.date_end + 1)::timestamp AT TIME ZONE 'UTC' AS cutoff
    FROM finance_gl_period p WHERE p.organization_id = target_org AND p.id = target_period
), periods AS (
    SELECT p.id FROM finance_gl_period p JOIN scope s USING (organization_id)
    WHERE p.id = s.id OR p.date_end < s.date_start
), settlements AS (
    SELECT j.* FROM finance_settlement_gl_journal j JOIN periods p ON p.id = j.period_id
    WHERE j.organization_id = target_org AND j.posted_at <= observed_at
), payroll AS (
    SELECT j.* FROM finance_payroll_gl_journal j JOIN periods p ON p.id = j.period_id
    WHERE j.organization_id = target_org AND j.posted_at <= observed_at
), recorded_settlements AS (
    SELECT 'BANK_ALLOCATION' AS kind, a.id, a.source_kind, a.source_journal_id, a.allocated_amount AS amount, a.currency, a.recorded_at
    FROM finance_cash_allocation_record a WHERE a.organization_id = target_org
    UNION ALL SELECT 'BANK_VOID', v.id, v.source_kind, v.source_journal_id, v.amount, v.currency, v.recorded_at
    FROM finance_cash_allocation_void_record v WHERE v.organization_id = target_org
    UNION ALL SELECT 'CASH_VOUCHER', v.id, v.source_kind, v.source_journal_id, v.amount, v.currency, v.recorded_at
    FROM finance_cash_voucher_record v WHERE v.organization_id = target_org
    UNION ALL SELECT 'EMPLOYEE_FUNDING', f.id, NULL, NULL, f.amount, f.currency, f.recorded_at
    FROM finance_employee_funding_record f WHERE f.organization_id = target_org
    UNION ALL SELECT CASE e.action WHEN 'IMPREST_RECEIPTS_ACCEPTED' THEN 'IMPREST_EXPENSE'
                 WHEN 'PAYROLL_RECOVERY_CONFIRMED' THEN 'PAYROLL_RECOVERY'
                 WHEN 'PAYROLL_OPENING_PAID' THEN 'PAYROLL_OPENING_PAYMENT' ELSE 'EMPLOYEE_RETURN' END,
        e.id, NULL, NULL, e.amount, e.currency, e.recorded_at
    FROM finance_employee_settlement_record e WHERE e.organization_id = target_org
    UNION ALL SELECT 'EXPENSE_REIMBURSEMENT', e.id, NULL, NULL, e.amount, e.currency, e.recorded_at
    FROM finance_expense_reimbursement_record e WHERE e.organization_id = target_org
    UNION ALL SELECT CASE f.movement_kind WHEN 'PRINCIPAL_REPAY' THEN 'FINANCING_REPAYMENT' ELSE 'FINANCING_RECEIPT' END,
        f.id, NULL, NULL, f.amount, f.currency, f.recorded_at
    FROM finance_financing_receipt_record f WHERE f.organization_id = target_org
), settlement_evidence AS (
    SELECT r.*, j.id AS journal_id, j.period_id, j.amount AS posted_amount,
        (j.id IS NOT NULL AND j.amount = r.amount AND j.currency = r.currency
         AND (r.source_kind IS NULL OR (j.source_kind = r.source_kind AND j.source_journal_id = r.source_journal_id))) AS correctly_posted
    FROM recorded_settlements r CROSS JOIN scope s
    LEFT JOIN settlements j ON j.source_type = r.kind AND j.source_id = r.id
    WHERE r.recorded_at < s.cutoff AND r.recorded_at <= observed_at
), obligations AS (
    SELECT 'AP' AS kind, j.id, j.currency, j.gross_amount,
        COALESCE((SELECT sum(CASE l.side WHEN 'CREDIT' THEN l.amount ELSE -l.amount END)
            FROM finance_ap_posted_journal_line l
            JOIN finance_gl_account a ON a.organization_id = l.organization_id AND a.id = l.gl_account_id
            WHERE l.organization_id = target_org AND l.journal_id = j.id AND a.account_kind = 'SUPPLIER_PAYABLE'), 0) AS control_amount,
        EXISTS (SELECT 1 FROM finance_ap_journal_reversal r JOIN periods rp ON rp.id = r.target_period_id
            WHERE r.organization_id = target_org AND r.original_journal_id = j.id AND r.posted_at <= observed_at) AS reversed
    FROM finance_ap_posted_journal j JOIN periods p ON p.id = j.fiscal_period_id
    WHERE j.organization_id = target_org AND j.posted_at <= observed_at
    UNION ALL
    SELECT 'AR', j.id, j.currency, j.gross_amount,
        COALESCE((SELECT sum(CASE l.side WHEN 'DEBIT' THEN l.amount ELSE -l.amount END)
            FROM finance_ar_posted_journal_line l
            JOIN finance_gl_account a ON a.organization_id = l.organization_id AND a.id = l.gl_account_id
            WHERE l.organization_id = target_org AND l.journal_id = j.id AND a.account_kind = 'CUSTOMER_RECEIVABLE'), 0), false
    FROM finance_ar_posted_journal j JOIN periods p ON p.id = j.fiscal_period_id
    WHERE j.organization_id = target_org AND j.posted_at <= observed_at
    UNION ALL
    SELECT o.source_kind, o.id, o.currency, o.gross_amount, o.gross_amount, false
    FROM finance_gl_opening_obligation o JOIN finance_gl_opening_journal j
        ON j.organization_id = o.organization_id AND j.id = o.opening_journal_id
    JOIN periods p ON p.id = j.period_id
    WHERE o.organization_id = target_org AND j.posted_at <= observed_at
    UNION ALL
    SELECT 'AP',j.id,j.currency,j.gross,j.gross,
        EXISTS (SELECT FROM finance_service_payable_posted r JOIN periods rp ON rp.id=r.period_id
            WHERE r.organization_id=target_org AND r.original_id=j.id AND r.posted_at<=observed_at)
    FROM finance_service_payable_posted j JOIN periods p ON p.id=j.period_id
    WHERE j.organization_id=target_org AND j.original_id IS NULL AND j.posted_at<=observed_at
), obligation_evidence AS (
    SELECT o.*, COALESCE(b.allocated, 0) AS allocated
    FROM obligations o LEFT JOIN LATERAL (
        SELECT sum(CASE j.source_type WHEN 'BANK_VOID' THEN -j.amount ELSE j.amount END) AS allocated
        FROM settlements j WHERE j.source_kind = o.kind AND j.source_journal_id = o.id AND j.currency = o.currency
            AND j.source_type IN ('BANK_ALLOCATION','BANK_VOID','CASH_VOUCHER')
    ) b ON true
), facts AS (
    SELECT CASE o.kind WHEN 'AP' THEN 'PERIOD_END_AP' ELSE 'PERIOD_END_AR' END AS code,
        to_jsonb(o)::text AS value,
        o.control_amount <> o.gross_amount OR o.allocated < 0 OR o.allocated > o.gross_amount
            OR (o.reversed AND o.allocated <> 0) AS exception
    FROM obligation_evidence o
    UNION ALL
    SELECT CASE WHEN e.kind IN ('EMPLOYEE_FUNDING','EMPLOYEE_RETURN','IMPREST_EXPENSE','EXPENSE_REIMBURSEMENT')
                THEN 'PERIOD_END_EMPLOYEE' WHEN e.kind IN ('PAYROLL_RECOVERY','PAYROLL_OPENING_PAYMENT')
                THEN 'PERIOD_END_PAYROLL' ELSE 'PERIOD_END_TREASURY' END,
        (to_jsonb(e) - 'recorded_at')::text, NOT e.correctly_posted FROM settlement_evidence e
    UNION ALL
    SELECT CASE e.source_kind WHEN 'AP' THEN 'PERIOD_END_AP' ELSE 'PERIOD_END_AR' END,
        (to_jsonb(e) - 'recorded_at')::text, NOT e.correctly_posted OR NOT EXISTS (
            SELECT 1 FROM obligations o WHERE o.kind = e.source_kind AND o.id = e.source_journal_id AND o.currency = e.currency
        ) FROM settlement_evidence e WHERE e.source_kind IN ('AP','AR')
    UNION ALL
    SELECT 'PERIOD_END_PAYROLL', jsonb_build_array(e.id, e.action, e.amount, e.currency, j.id, j.period_id)::text,
        j.id IS NULL OR j.currency <> e.currency OR j.amount <> e.amount
    FROM finance_payroll_result_event e CROSS JOIN scope s
    LEFT JOIN payroll j ON j.source_event_id = e.id AND j.entry_type = CASE e.action
        WHEN 'SUCCESS' THEN 'PAYROLL_PAYMENT' WHEN 'RETURNED' THEN 'PAYROLL_RETURN' ELSE 'PAYROLL_VOID' END
    WHERE e.organization_id = target_org AND e.recorded_at < s.cutoff AND e.recorded_at <= observed_at
    UNION ALL
    SELECT 'PERIOD_END_PAYROLL', jsonb_build_array(r.id, v.id, v.source_fingerprint, j.id, j.period_id)::text,
        j.id IS NULL
    FROM payroll_run_release r JOIN payroll_run_version v
        ON v.organization_id = r.organization_id AND v.id = r.run_version_id
    CROSS JOIN scope s LEFT JOIN payroll j ON j.release_id = r.id AND j.entry_type = 'PAYROLL_ACCRUAL'
    WHERE r.organization_id = target_org AND r.released_at < s.cutoff AND r.released_at <= observed_at
        AND (v.gross > 0 OR v.deductions > 0 OR v.reimbursements > 0)
), codes AS (
    SELECT unnest(ARRAY['PERIOD_END_AP','PERIOD_END_AR','PERIOD_END_TREASURY','PERIOD_END_EMPLOYEE','PERIOD_END_PAYROLL']) AS code
)
SELECT codes.code, count(facts.value), count(*) FILTER (WHERE facts.exception),
    encode(sha256(convert_to(coalesce(string_agg(facts.value, E'\n' ORDER BY facts.value COLLATE "C"), ''), 'UTF8')), 'hex')
FROM scope CROSS JOIN codes LEFT JOIN facts ON facts.code = codes.code
GROUP BY codes.code ORDER BY codes.code
$$;

CREATE OR REPLACE FUNCTION finance_period_service_acceptance_basis(target_org uuid,target_period uuid,observed_at timestamptz)
RETURNS TABLE(unrecognized_count bigint,fingerprint char(64))
LANGUAGE sql STABLE AS $$
WITH scope AS (
    SELECT id,date_start,(date_end+1)::timestamp AT TIME ZONE 'UTC' AS cutoff
    FROM finance_gl_period WHERE organization_id=target_org AND id=target_period
), periods AS (
    SELECT f.id FROM finance_gl_period f CROSS JOIN scope s WHERE f.organization_id=target_org
        AND (f.id=s.id OR f.date_end<s.date_start)
), reviews AS (
    SELECT DISTINCT ON (a.service_order_id)
        a.id,a.service_order_id,a.evidence_sha256,a.outcome,a.reviewed_at,o.currency,o.total_amount
    FROM procurement_service_acceptance a
    JOIN procurement_service_order o ON o.organization_id=a.organization_id AND o.id=a.service_order_id
    CROSS JOIN scope s
    WHERE a.organization_id=target_org AND a.reviewed_at<s.cutoff AND a.reviewed_at<=observed_at
    ORDER BY a.service_order_id,a.reviewed_at DESC,a.id DESC
)
SELECT count(r.id) FILTER (WHERE r.outcome='ACCEPTED' AND r.total_amount>0 AND j.id IS NULL),
    encode(sha256(convert_to(coalesce(string_agg(
        (CASE WHEN j.id IS NULL THEN jsonb_build_array(r.id,r.service_order_id,r.evidence_sha256,r.outcome,r.currency,r.total_amount)
            ELSE jsonb_build_array(r.id,r.service_order_id,r.evidence_sha256,r.outcome,r.currency,r.total_amount,j.id,j.ledger_fingerprint_sha256)
         END)::text,
        E'\n' ORDER BY r.service_order_id) FILTER (WHERE r.id IS NOT NULL),''),'UTF8')),'hex')::char(64)
FROM scope s LEFT JOIN reviews r ON true
LEFT JOIN LATERAL (
    SELECT j.id,j.ledger_fingerprint_sha256 FROM finance_service_payable_posted j JOIN periods p ON p.id=j.period_id
    WHERE j.organization_id=target_org AND j.order_id=r.service_order_id AND j.acceptance_id=r.id
        AND j.original_id IS NULL AND j.currency=r.currency AND j.gross=r.total_amount AND j.posted_at<=observed_at
        AND NOT EXISTS(SELECT FROM finance_service_payable_posted v JOIN periods vp ON vp.id=v.period_id
            WHERE v.organization_id=target_org AND v.original_id=j.id AND v.posted_at<=observed_at)
) j ON true
GROUP BY s.cutoff
$$;


-- Service costs join the existing reviewed project allocation flow. An exact
-- GL reversal carries the frozen original splits with the opposite sign.
ALTER TABLE finance_project_cost_distribution_proposal DROP CONSTRAINT finance_project_cost_distribution_proposal_source_family_check;
ALTER TABLE finance_project_cost_distribution_proposal ADD CONSTRAINT finance_project_cost_distribution_proposal_source_family_check
    CHECK(source_family IN ('AP','AP_REVERSAL','SETTLEMENT','PAYROLL','FIXED_ASSET','SERVICE_AP'));

CREATE FUNCTION lock_service_project_cost_allocation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM finance_service_payable_posted j
    JOIN finance_project_cost_distribution_proposal p ON p.organization_id=j.organization_id AND p.journal_id=j.id
    WHERE p.organization_id=NEW.organization_id AND p.id=NEW.proposal_id AND p.source_family='SERVICE_AP'
        AND j.original_id IS NULL FOR UPDATE OF j;
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_a_service_cost_allocation_lock BEFORE INSERT ON finance_project_cost_distribution_posted
    FOR EACH ROW EXECUTE FUNCTION lock_service_project_cost_allocation();

CREATE OR REPLACE VIEW finance_project_cost_ledger_line AS
WITH scope AS (
    SELECT j.organization_id,j.fiscal_period_id AS period_id,'AP'::text AS family,j.id AS journal_id,j.currency,
           l.line_number,l.gl_account_id,l.side,l.amount
    FROM finance_ap_posted_journal j JOIN finance_ap_posted_journal_line l
      ON l.organization_id=j.organization_id AND l.journal_id=j.id
    UNION ALL
    SELECT j.organization_id,j.target_period_id,'AP_REVERSAL',j.id,j.currency,l.line_number,l.gl_account_id,l.side,l.amount
    FROM finance_ap_journal_reversal j JOIN finance_ap_journal_reversal_line l
      ON l.organization_id=j.organization_id AND l.reversal_id=j.id
    UNION ALL
    SELECT j.organization_id,j.period_id,'SETTLEMENT',j.id,j.currency,l.line_number,l.gl_account_id,l.side,l.amount
    FROM finance_settlement_gl_journal j JOIN finance_settlement_gl_journal_line l
      ON l.organization_id=j.organization_id AND l.journal_id=j.id
    UNION ALL
    SELECT j.organization_id,j.period_id,'PAYROLL',j.id,j.currency,l.line_number,l.gl_account_id,l.side,l.amount
    FROM finance_payroll_gl_journal j JOIN finance_payroll_gl_journal_line l
      ON l.organization_id=j.organization_id AND l.journal_id=j.id
    UNION ALL
    SELECT j.organization_id,j.period_id,'FIXED_ASSET',j.id,j.currency,l.line_number,l.gl_account_id,l.side,l.amount
    FROM finance_asset_accounting_history j JOIN finance_asset_accounting_line l
      ON l.organization_id=j.organization_id AND l.journal_id=j.id
    UNION ALL
    SELECT j.organization_id,j.period_id,CASE WHEN j.original_id IS NULL THEN 'SERVICE_AP' ELSE 'SERVICE_AP_REVERSAL' END,
           j.id,j.currency,l.line_number,l.account_id,l.side,l.amount
    FROM finance_service_payable_posted j JOIN finance_service_payable_line l
      ON l.organization_id=j.organization_id AND l.journal_id=j.id
)
SELECT s.organization_id,s.period_id,s.family,s.journal_id,s.currency,s.line_number,
       a.id AS account_id,a.account_kind,a.account_code,s.amount,
       CASE s.side WHEN 'DEBIT' THEN 1 ELSE -1 END AS direction,
       count(d.project_id) AS direct_attributions
FROM scope s
JOIN finance_gl_account a ON a.organization_id=s.organization_id AND a.id=s.gl_account_id
LEFT JOIN finance_project_posted_contribution_line d
    ON d.organization_id=s.organization_id AND d.period_id=s.period_id
    AND d.journal_id=s.journal_id AND d.line_number=s.line_number AND d.account_id=s.gl_account_id
    AND d.direct_cost<>0
WHERE a.account_kind IN ('EXPENSE','PAYROLL_EXPENSE') AND s.amount>0 AND s.side IN ('DEBIT','CREDIT')
GROUP BY s.organization_id,s.period_id,s.family,s.journal_id,s.currency,s.line_number,a.id,a.account_kind,a.account_code,s.amount,s.side;

CREATE OR REPLACE FUNCTION finance_project_cost_distribution_ready(p finance_project_cost_distribution_proposal) RETURNS boolean
LANGUAGE sql STABLE STRICT AS $$
 SELECT EXISTS (
    SELECT 1 FROM finance_project_cost_ledger_line l
    JOIN finance_gl_period f ON f.organization_id=l.organization_id AND f.id=l.period_id
    WHERE l.organization_id=p.organization_id AND l.period_id=p.period_id AND l.family=p.source_family
      AND l.journal_id=p.journal_id AND l.line_number=p.line_number AND l.account_id=p.account_id
      AND l.currency=p.currency AND l.amount=p.source_amount AND l.direction=p.direction AND l.direct_attributions=0
      AND f.state='OPEN' AND NOT EXISTS (
          SELECT FROM finance_gl_period_close c WHERE c.organization_id=f.organization_id AND c.period_id=f.id)
 ) AND (
    p.source_family<>'SERVICE_AP'
    OR NOT EXISTS(SELECT FROM finance_service_payable_posted r WHERE r.organization_id=p.organization_id AND r.original_id=p.journal_id)
 ) AND (
    SELECT count(*)<=50 AND coalesce(sum(s.amount),0)<=p.source_amount AND
           (count(*)>0 OR p.corrects_id IS NOT NULL)
           AND coalesce(bool_and(t.organization_id=p.organization_id AND (t.currency_code IS NULL OR t.currency_code=p.currency)),true)
    FROM finance_project_cost_distribution_split s JOIN project t ON t.id=s.project_id
    WHERE s.organization_id=p.organization_id AND s.proposal_id=p.id
 ) AND p.corrects_id IS NOT DISTINCT FROM (
    SELECT active.id FROM finance_project_cost_distribution_current active
    WHERE (active.organization_id,active.period_id,active.source_family,active.journal_id,active.line_number)=
          (p.organization_id,p.period_id,p.source_family,p.journal_id,p.line_number)
 )
$$;

CREATE OR REPLACE VIEW finance_project_distributed_cost_line AS
SELECT p.organization_id,s.project_id,p.period_id,p.currency,p.source_family,p.journal_id,p.line_number,
       p.account_id,p.id AS distribution_id,s.amount*p.direction AS allocated_cost
FROM finance_project_cost_distribution_current p JOIN finance_project_cost_distribution_split s
   ON s.organization_id=p.organization_id AND s.proposal_id=p.id
JOIN finance_project_cost_ledger_line l ON (l.organization_id,l.period_id,l.family,l.journal_id,l.line_number)=
   (p.organization_id,p.period_id,p.source_family,p.journal_id,p.line_number)
WHERE l.direct_attributions=0
UNION ALL
SELECT r.organization_id,s.project_id,r.period_id,r.currency,'SERVICE_AP_REVERSAL',r.id,p.line_number,
       p.account_id,p.id,-s.amount*p.direction
FROM finance_service_payable_posted r
JOIN finance_project_cost_distribution_current p
    ON p.organization_id=r.organization_id AND p.source_family='SERVICE_AP' AND p.journal_id=r.original_id
JOIN finance_project_cost_distribution_split s ON s.organization_id=p.organization_id AND s.proposal_id=p.id;
