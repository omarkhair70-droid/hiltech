-- Historical principal is a liability carried into the first ledger period,
-- not a newly received loan or an artificial treasury movement.
CREATE VIEW finance_gl_opening_loan_obligation AS
 SELECT j.organization_id,
   md5(j.id::text||':loan:'||l.ordinality::text||':'||o.ordinality::text)::uuid AS id,
   j.id AS opening_journal_id,j.period_id AS fiscal_period_id,j.opening_date,j.posted_at,j.currency,
   (l.value->>'accountId')::uuid AS control_account_id,
   (o.value->>'financingSourceId')::uuid AS financing_source_id,
   o.value->>'documentReference' AS document_reference,(o.value->>'documentDate')::date AS document_date,
   (o.value->>'amount')::numeric(24,6) AS amount,
   encode(sha256(convert_to(jsonb_build_array(j.id,l.value->>'accountId',j.currency,j.opening_date,o.value)::text,'UTF8')),'hex') AS source_fingerprint
 FROM finance_gl_opening_journal j
 CROSS JOIN LATERAL jsonb_array_elements(j.lines) WITH ORDINALITY l(value,ordinality)
 CROSS JOIN LATERAL jsonb_array_elements(coalesce(l.value->'loanObligations','[]'::jsonb)) WITH ORDINALITY o(value,ordinality);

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
     OR account.account_kind NOT IN('FIXED_ASSET','OTHER_ASSET','OTHER_LIABILITY','EQUITY','BANK_ASSET','CUSTOMER_RECEIVABLE','SUPPLIER_PAYABLE','INVENTORY_ASSET','EMPLOYEE_ADVANCE_ASSET','EMPLOYEE_IMPREST_ASSET','PAYROLL_PAYABLE')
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

CREATE OR REPLACE FUNCTION finance_financing_repayable_principal(p_org uuid,p_source uuid,p_booked date,p_at timestamptz)
RETURNS numeric LANGUAGE sql STABLE AS $$
 SELECT coalesce((SELECT sum(o.amount) FROM finance_gl_opening_loan_obligation o
      WHERE o.organization_id=p_org AND o.financing_source_id=p_source AND o.opening_date<=p_booked AND o.posted_at<=p_at),0)
        +coalesce(sum(r.amount) FILTER(WHERE r.movement_kind='RECEIPT'
           AND j.id IS NOT NULL AND j.posted_at<=p_at AND b.booked_on<=p_booked),0)
        -coalesce(sum(r.amount) FILTER(WHERE r.movement_kind='PRINCIPAL_REPAY'),0)
 FROM finance_financing_receipt_record r
 JOIN finance_bank_statement_intake_line b ON b.organization_id=r.organization_id AND b.id=r.bank_statement_line_id
 LEFT JOIN finance_settlement_gl_journal j ON j.organization_id=r.organization_id AND j.source_id=r.id
    AND j.source_type=CASE WHEN r.movement_kind='RECEIPT' THEN 'FINANCING_RECEIPT' ELSE 'FINANCING_REPAYMENT' END
 WHERE r.organization_id=p_org AND r.financing_source_id=p_source;
$$;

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
 IF NEW.movement_kind='RECEIPT' AND (received+NEW.amount>f.authorized_amount OR EXISTS(
     SELECT 1 FROM finance_gl_opening_loan_obligation o WHERE o.organization_id=f.organization_id AND o.financing_source_id=f.id))
 THEN RAISE EXCEPTION 'Financing draw limit unavailable or exceeded' USING ERRCODE='23514'; END IF;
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

CREATE OR REPLACE VIEW finance_financing_receipt_balance AS
 SELECT f.*,coalesce(r.recorded,0) AS recorded_amount,coalesce(r.posted,0) AS posted_amount,
   CASE WHEN o.amount IS NOT NULL THEN 0::numeric ELSE f.authorized_amount-coalesce(r.recorded,0) END AS remaining_authorized_amount,
   CASE WHEN f.source_kind<>'OWNER_CAPITAL' THEN coalesce(r.repayment_recorded,0) END AS repayment_recorded_amount,
   CASE WHEN f.source_kind<>'OWNER_CAPITAL' THEN coalesce(r.repayment_posted,0) END AS repayment_posted_amount,
   CASE WHEN f.source_kind<>'OWNER_CAPITAL' THEN coalesce(o.amount,0)+coalesce(r.posted,0)-coalesce(r.repayment_posted,0) END AS posted_principal_outstanding,
   CASE WHEN f.source_kind<>'OWNER_CAPITAL' THEN coalesce(o.amount,0)+coalesce(r.posted,0)-coalesce(r.repayment_recorded,0) END AS repayable_amount,
   o.amount AS opening_principal_amount
 FROM finance_financing_source f LEFT JOIN finance_gl_opening_loan_obligation o
   ON o.organization_id=f.organization_id AND o.financing_source_id=f.id
 LEFT JOIN LATERAL (
   SELECT sum(r.amount) FILTER(WHERE r.movement_kind='RECEIPT') AS recorded,
          sum(r.amount) FILTER(WHERE r.movement_kind='RECEIPT' AND j.id IS NOT NULL) AS posted,
          sum(r.amount) FILTER(WHERE r.movement_kind='PRINCIPAL_REPAY') AS repayment_recorded,
          sum(r.amount) FILTER(WHERE r.movement_kind='PRINCIPAL_REPAY' AND j.id IS NOT NULL) AS repayment_posted
   FROM finance_financing_receipt_record r LEFT JOIN finance_settlement_gl_journal j
      ON j.organization_id=r.organization_id AND j.source_id=r.id
      AND j.source_type=CASE WHEN r.movement_kind='RECEIPT' THEN 'FINANCING_RECEIPT' ELSE 'FINANCING_REPAYMENT' END
   WHERE r.organization_id=f.organization_id AND r.financing_source_id=f.id
 ) r ON true;
