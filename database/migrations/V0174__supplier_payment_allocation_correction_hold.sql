-- A void is an accounting correction, never evidence of a bank refund.
-- Keep the historic link and expose independently posted reversals; do not
-- allow a corrected match to silently reopen a handed-off instruction.
CREATE VIEW finance_supplier_instruction_correction AS
SELECT i.organization_id,i.id AS instruction_id,i.payable_journal_id,
       sum(v.amount) AS voided_amount,
       COALESCE(sum(g.amount),0) AS reversal_posted_amount
FROM finance_supplier_payment_instruction i
JOIN finance_supplier_payment_event e ON e.organization_id=i.organization_id AND e.instruction_id=i.id
JOIN finance_cash_allocation_void_record v ON v.organization_id=e.organization_id AND v.original_record_id=e.allocation_id
LEFT JOIN finance_settlement_gl_journal g ON g.organization_id=v.organization_id AND g.source_type='BANK_VOID' AND g.source_id=v.id
GROUP BY i.organization_id,i.id,i.payable_journal_id;

CREATE FUNCTION guard_supplier_payment_correction_hold() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE j_id uuid;
BEGIN
    IF TG_TABLE_NAME='finance_supplier_payment_instruction' THEN
        j_id:=NEW.payable_journal_id;
    ELSE
        SELECT payable_journal_id INTO STRICT j_id FROM finance_supplier_payment_instruction
            WHERE organization_id=NEW.organization_id AND id=NEW.instruction_id;
        IF NEW.event_type='CANCELLED' THEN RETURN NEW; END IF;
    END IF;
    -- Same serialization point used by allocation void and payment guards.
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=NEW.organization_id AND id=j_id FOR UPDATE;
    IF EXISTS(SELECT 1 FROM finance_supplier_instruction_correction
        WHERE organization_id=NEW.organization_id AND payable_journal_id=j_id AND voided_amount>0) THEN
        RAISE EXCEPTION 'Existing payment allocation correction requires reconciliation; no new payment authorized' USING ERRCODE='23514';
    END IF;
    IF TG_TABLE_NAME='finance_supplier_payment_event' THEN
        IF NEW.event_type='HANDED_OFF' AND NOT EXISTS(
            SELECT 1 FROM finance_supplier_payment_instruction i
            JOIN finance_bank_account_register b ON b.organization_id=i.organization_id AND b.id=i.bank_account_id
            WHERE i.organization_id=NEW.organization_id AND i.id=NEW.instruction_id AND b.state='APPROVED' AND b.currency=i.currency
        ) THEN RAISE EXCEPTION 'Paying account is no longer approved' USING ERRCODE='23514'; END IF;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_payment_instruction_correction_hold BEFORE INSERT ON finance_supplier_payment_instruction
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_payment_correction_hold();
CREATE TRIGGER supplier_payment_event_correction_hold BEFORE INSERT ON finance_supplier_payment_event
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_payment_correction_hold();
