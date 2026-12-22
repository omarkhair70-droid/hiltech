CREATE TABLE finance_supplier_payment_instruction (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    payable_journal_id uuid NOT NULL,
    bank_account_id uuid NOT NULL,
    payable_fingerprint char(64) NOT NULL,
    currency char(3) NOT NULL CHECK(currency ~ '^[A-Z]{3}$'),
    amount numeric(24,6) NOT NULL CHECK(amount>0),
    beneficiary_reference varchar(180) NOT NULL CHECK(length(btrim(beneficiary_reference))>=8),
    signing_mandate_reference varchar(180) NOT NULL CHECK(length(btrim(signing_mandate_reference))>=8),
    subject_version bigint NOT NULL CHECK(subject_version>0),
    policy_version integer NOT NULL,
    signer_binding_id uuid NOT NULL,
    signer_binding_version bigint NOT NULL,
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    UNIQUE(id,organization_id),
    FOREIGN KEY(organization_id,payable_journal_id) REFERENCES finance_ap_posted_journal(organization_id,id),
    FOREIGN KEY(organization_id,bank_account_id) REFERENCES finance_bank_account_register(organization_id,id)
);
CREATE INDEX finance_supplier_instruction_lookup ON finance_supplier_payment_instruction(organization_id,payable_journal_id,prepared_at DESC);

CREATE TABLE finance_supplier_payment_event (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    instruction_id uuid NOT NULL,
    event_number integer NOT NULL CHECK(event_number>0),
    event_type varchar(22) NOT NULL CHECK(event_type IN ('HANDED_OFF','BANK_DEBIT_CONFIRMED','UNPAID_REMAINDER','CANCELLED')),
    external_reference varchar(180) NOT NULL CHECK(length(btrim(external_reference))>=5),
    allocation_id uuid UNIQUE,
    recorded_by uuid NOT NULL REFERENCES user_identity(id),
    recorded_at timestamptz NOT NULL,
    UNIQUE(instruction_id,event_number),
    FOREIGN KEY(instruction_id,organization_id) REFERENCES finance_supplier_payment_instruction(id,organization_id),
    FOREIGN KEY(organization_id,allocation_id) REFERENCES finance_cash_allocation_record(organization_id,id),
    CHECK((event_type='BANK_DEBIT_CONFIRMED')=(allocation_id IS NOT NULL))
);
CREATE UNIQUE INDEX finance_supplier_handoff_once ON finance_supplier_payment_event(instruction_id) WHERE event_type='HANDED_OFF';
CREATE UNIQUE INDEX finance_supplier_terminal_once ON finance_supplier_payment_event(instruction_id) WHERE event_type IN ('UNPAID_REMAINDER','CANCELLED');

CREATE VIEW finance_supplier_instruction_control AS
SELECT i.*, x.handoff_recorded,x.closed,x.confirmed_amount,x.posted_amount,x.event_number,
       CASE WHEN x.closed THEN 0 ELSE greatest(i.amount-x.confirmed_amount,0) END AS reserved_amount
FROM finance_supplier_payment_instruction i CROSS JOIN LATERAL (
    SELECT COALESCE(bool_or(e.event_type='HANDED_OFF'),false) AS handoff_recorded,
           COALESCE(bool_or(e.event_type IN ('UNPAID_REMAINDER','CANCELLED')),false) AS closed,
           COALESCE(sum(a.allocated_amount),0) AS confirmed_amount,
           COALESCE(sum(g.amount),0) AS posted_amount,
           COALESCE(max(e.event_number),0) AS event_number
    FROM finance_supplier_payment_event e
    LEFT JOIN finance_cash_allocation_effective a ON a.organization_id=e.organization_id AND a.id=e.allocation_id
    LEFT JOIN finance_settlement_gl_journal g ON g.organization_id=a.organization_id AND g.source_id=a.id AND g.source_type='BANK_ALLOCATION'
    WHERE e.organization_id=i.organization_id AND e.instruction_id=i.id
) x;

CREATE FUNCTION guard_supplier_payment_instruction() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    j finance_ap_posted_journal;
    outstanding numeric;
    reserved numeric;
BEGIN
    SELECT * INTO STRICT j FROM finance_ap_posted_journal WHERE organization_id=NEW.organization_id AND id=NEW.payable_journal_id FOR UPDATE;
    SELECT outstanding_amount INTO outstanding FROM finance_ap_ar_source_balance WHERE organization_id=j.organization_id
        AND journal_id=j.id AND source_kind='AP' AND NOT reversed;
    SELECT COALESCE(sum(i.reserved_amount),0) INTO reserved FROM finance_supplier_instruction_control i
        WHERE i.organization_id=j.organization_id AND i.payable_journal_id=j.id AND EXISTS (
            SELECT 1 FROM approval_request p WHERE p.organization_id=i.organization_id AND p.subject_type='FINANCE_SUPPLIER_PAYMENT'
                AND p.subject_id=i.id AND p.subject_version=i.subject_version AND p.state IN ('PENDING','APPROVED')
        );
    IF outstanding IS NULL OR NEW.amount+reserved>outstanding OR NEW.currency<>j.currency
        OR NEW.payable_fingerprint<>j.ledger_fingerprint_sha256
        OR NOT EXISTS (SELECT 1 FROM finance_bank_account_register b WHERE b.organization_id=j.organization_id
            AND b.id=NEW.bank_account_id AND b.currency=j.currency AND b.state='APPROVED')
    THEN RAISE EXCEPTION 'Current posted payable and exact approved bank source required' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_payment_instruction_guard BEFORE INSERT ON finance_supplier_payment_instruction
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_payment_instruction();

CREATE FUNCTION guard_supplier_payment_event() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    i finance_supplier_instruction_control;
    a record;
    h timestamptz;
BEGIN
    SELECT * INTO STRICT i FROM finance_supplier_instruction_control WHERE id=NEW.instruction_id AND organization_id=NEW.organization_id;
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=i.organization_id AND id=i.payable_journal_id FOR UPDATE;
    SELECT * INTO STRICT i FROM finance_supplier_instruction_control WHERE id=NEW.instruction_id AND organization_id=NEW.organization_id;
    IF i.closed OR NEW.event_number<>i.event_number+1 THEN
        RAISE EXCEPTION 'Supplier payment state changed' USING ERRCODE='23514';
    END IF;
    IF NEW.event_type='CANCELLED' THEN
        IF i.handoff_recorded THEN RAISE EXCEPTION 'Handed-off instructions need an external result' USING ERRCODE='23514'; END IF;
        RETURN NEW;
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM approval_request p JOIN approval_decision d ON d.approval_request_id=p.id
        JOIN approval_authority_binding b ON b.id=i.signer_binding_id AND b.organization_id=i.organization_id
        WHERE p.organization_id=i.organization_id AND p.subject_type='FINANCE_SUPPLIER_PAYMENT'
            AND p.subject_id=i.id AND p.subject_version=i.subject_version AND p.state='APPROVED'
            AND p.policy_key='FINANCE_SUPPLIER_PAYMENT_SIGNOFF' AND p.policy_version=i.policy_version
            AND p.requester_user_id=i.prepared_by AND d.subject_version=i.subject_version AND d.decision='APPROVE'
            AND d.actor_user_id=b.principal_user_id AND d.actor_user_id<>i.prepared_by
            AND (NEW.event_type<>'HANDED_OFF' OR (b.active AND b.version=i.signer_binding_version AND b.effective_from<=NEW.recorded_at
                AND (b.effective_to IS NULL OR b.effective_to>NEW.recorded_at)))
    ) THEN RAISE EXCEPTION 'Company signatory approval required' USING ERRCODE='23514'; END IF;
    IF NEW.event_type='HANDED_OFF' THEN
        IF i.handoff_recorded OR NOT EXISTS (
            SELECT 1 FROM finance_ap_ar_source_balance b WHERE b.organization_id=i.organization_id AND b.source_kind='AP'
            AND b.journal_id=i.payable_journal_id AND NOT b.reversed AND b.outstanding_amount>=i.amount
        ) THEN RAISE EXCEPTION 'Payable changed before external handoff' USING ERRCODE='23514'; END IF;
        RETURN NEW;
    END IF;
    SELECT recorded_at INTO h FROM finance_supplier_payment_event WHERE instruction_id=i.id AND event_type='HANDED_OFF';
    IF NOT FOUND OR h>NEW.recorded_at OR i.confirmed_amount>=i.amount THEN
        RAISE EXCEPTION 'An open verified handoff is required' USING ERRCODE='23514';
    END IF;
    IF NEW.event_type='BANK_DEBIT_CONFIRMED' THEN
        SELECT x.*,b.account_id,b.flow,b.external_transaction_id,b.booked_on INTO a
            FROM finance_cash_allocation_effective x
            JOIN finance_bank_statement_intake_line b ON b.organization_id=x.organization_id AND b.id=x.bank_statement_line_id
            WHERE x.organization_id=i.organization_id AND x.id=NEW.allocation_id;
        IF NOT FOUND OR a.source_kind<>'AP' OR a.source_journal_id<>i.payable_journal_id OR a.currency<>i.currency
            OR a.account_id<>i.bank_account_id OR a.flow<>'DEBIT' OR a.external_transaction_id<>NEW.external_reference
            OR a.booked_on<(h AT TIME ZONE 'UTC')::date OR i.confirmed_amount+a.allocated_amount>i.amount
        THEN RAISE EXCEPTION 'Confirmed debit must match the payable, bank account and approved amount' USING ERRCODE='23514'; END IF;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_payment_event_guard BEFORE INSERT ON finance_supplier_payment_event
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_payment_event();
CREATE TRIGGER supplier_payment_instruction_immutable BEFORE UPDATE OR DELETE ON finance_supplier_payment_instruction
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER supplier_payment_event_immutable BEFORE UPDATE OR DELETE ON finance_supplier_payment_event
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
