-- Run inside a rollback-only transaction against a disposable, migrated database.
-- Upstream fixture setup supplies already approved procurement and statement records.
DO $proof$
<<scenario>>
DECLARE
    org uuid := gen_random_uuid();
    supplier uuid := gen_random_uuid();
    maker uuid := gen_random_uuid();
    reviewer uuid := gen_random_uuid();
    operator_id uuid := gen_random_uuid();
    period uuid := gen_random_uuid();
    expense_account uuid := gen_random_uuid();
    payable_account uuid := gen_random_uuid();
    tax_account uuid := gen_random_uuid();
    bank_account uuid := gen_random_uuid();
    bank_gl_account uuid := gen_random_uuid();
    bank_intake uuid := gen_random_uuid();
    bank_line uuid := gen_random_uuid();
    bank_proposal uuid := gen_random_uuid();
    allocation_proposal uuid := gen_random_uuid();
    allocation uuid := gen_random_uuid();
    bank_journal uuid := gen_random_uuid();
    bank_match_approval uuid := gen_random_uuid();
    order_id uuid := gen_random_uuid();
    invoice_id uuid := gen_random_uuid();
    acceptance_id uuid := gen_random_uuid();
    handoff_id uuid := gen_random_uuid();
    delivery_evidence uuid := gen_random_uuid();
    invoice_evidence uuid := gen_random_uuid();
    delivery_slot uuid := gen_random_uuid();
    invoice_slot uuid := gen_random_uuid();
    match_id uuid := gen_random_uuid();
    project_id uuid := gen_random_uuid();
    distribution_id uuid := gen_random_uuid();
    recognition uuid := gen_random_uuid();
    reversal uuid := gen_random_uuid();
    original_journal uuid := gen_random_uuid();
    reversal_journal uuid := gen_random_uuid();
    approval_id uuid;
    entry uuid;
    step_id uuid;
    assignment_id uuid;
    policy_key text;
    subject_type text;
    authority_key text;
    binding uuid;
    actor uuid;
    observed timestamptz := '2026-12-10 12:00:00+00';
    hash char(64) := repeat('a',64);
BEGIN
    INSERT INTO organization(id,organization_code,legal_name,display_name,organization_type,status,created_at)
    VALUES (org,'SVC-'||org,'Service test company','Service test company','HILTECH','ACTIVE',observed-interval '20 days'),
           (supplier,'SVC-'||supplier,'Service test supplier','Service test supplier','SUPPLIER','ACTIVE',observed-interval '20 days');
    FOREACH actor IN ARRAY ARRAY[maker,reviewer,operator_id] LOOP
        INSERT INTO user_identity(id,auth_provider,auth_subject,status,primary_organization_id,created_at)
        VALUES (actor,'synthetic',actor::text,'ACTIVE',org,observed-interval '20 days');
        INSERT INTO organization_membership(id,organization_id,user_identity_id,membership_type,state,valid_from)
        VALUES (gen_random_uuid(),org,actor,'EMPLOYEE','ACTIVE',observed-interval '20 days');
    END LOOP;
    INSERT INTO finance_gl_period(id,organization_id,date_start,date_end,state,approved_company_period_reference,created_at)
    VALUES (period,org,'2026-12-01','2026-12-31','OPEN','SERVICE-TEST-PERIOD',observed);
    INSERT INTO finance_bank_account_register VALUES (bank_account,org,'EGP','Synthetic bank','••••1111','SERVICE-TEST-BANK','APPROVED',observed);
    INSERT INTO finance_gl_account(id,organization_id,account_code,account_name,account_kind,currency,state,
        approved_company_chart_reference,created_at,treasury_bank_account_id)
    VALUES (expense_account,org,'SVC-EXP','Synthetic service expense','EXPENSE','EGP','APPROVED','SERVICE-TEST-CHART',observed,NULL),
           (payable_account,org,'SVC-AP','Synthetic service payable','SUPPLIER_PAYABLE','EGP','APPROVED','SERVICE-TEST-CHART',observed,NULL),
           (tax_account,org,'SVC-TAX','Synthetic recoverable tax','TAX_RECOVERABLE','EGP','APPROVED','SERVICE-TEST-CHART',observed,NULL),
           (bank_gl_account,org,'SVC-BANK','Synthetic bank GL','BANK_ASSET','EGP','APPROVED','SERVICE-TEST-CHART',observed,bank_account);
    INSERT INTO project(id,organization_id,project_code,name,client_organization_id,
         lifecycle_state,currency_code,created_at,created_by,updated_at,source_type)
    VALUES (project_id,org,'SVC-PROJ','Synthetic project',org,'DRAFT','EGP',observed,maker,observed,'INTERNAL');

    -- Populate only the already verified upstream records. All V0217 guards
    -- and each ledger operation below run with normal trigger enforcement.
    EXECUTE 'SET LOCAL session_replication_role = replica';
    INSERT INTO procurement_service_order(id,operation_id,organization_id,candidate_id,rfq_id,quote_id,
        supplier_organization_id,approval_request_id,approval_policy_key,approval_policy_version,issuer_authority_binding_id,
        issuer_authority_key,currency,total_amount,issued_by_user_id,issued_at,correlation_id)
    VALUES (order_id,gen_random_uuid(),org,gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),supplier,
        gen_random_uuid(),'TEST_SERVICE_ORDER_REVIEW',1,gen_random_uuid(),'TEST_SERVICE_ORDER_ISSUER','EGP',114,maker,
        observed-interval '5 days','service-payable-proof');
    INSERT INTO procurement_service_document_slot VALUES
        (delivery_slot,gen_random_uuid(),org,order_id,'DELIVERY',maker,observed-interval '4 days','service-payable-proof'),
        (invoice_slot,gen_random_uuid(),org,order_id,'INVOICE',maker,observed-interval '3 days','service-payable-proof');
    INSERT INTO evidence(id,organization_id,target_type,target_id,evidence_requirement_key,evidence_type_code,
        content_type,size_bytes,sha256,captured_at,captured_by_user_id,storage_state,object_key_ref,finalized_at,
        classification_code,client_visibility_mode,created_at,security_scan_class)
    VALUES (delivery_evidence,org,'SERVICE_PURCHASE_DOCUMENT',delivery_slot,'SERVICE_DELIVERY_BINARY','SERVICE_DELIVERY',
        'application/pdf',101,hash,observed-interval '4 days',maker,'READY','synthetic/delivery',observed-interval '4 days',
        'HIGHLY_RESTRICTED','INTERNAL_ONLY',observed-interval '4 days','SIGNED_DOCUMENT'),
        (invoice_evidence,org,'SERVICE_PURCHASE_DOCUMENT',invoice_slot,'SERVICE_INVOICE_BINARY','SERVICE_INVOICE',
        'application/pdf',102,hash,observed-interval '3 days',maker,'READY','synthetic/invoice',observed-interval '3 days',
        'HIGHLY_RESTRICTED','INTERNAL_ONLY',observed-interval '3 days','SIGNED_DOCUMENT');
    INSERT INTO procurement_service_invoice VALUES (invoice_id,gen_random_uuid(),org,order_id,supplier,invoice_slot,'INVOICE',
        invoice_evidence,hash,'SVC-INVOICE-001','2026-12-07','EGP',100,14,114,maker,observed-interval '3 days','service-payable-proof');
    INSERT INTO procurement_service_acceptance VALUES (acceptance_id,gen_random_uuid(),org,order_id,delivery_slot,'DELIVERY',
        delivery_evidence,hash,'ACCEPTED','Verified synthetic delivery',reviewer,observed-interval '4 days','service-payable-proof');
    INSERT INTO procurement_service_invoice_match VALUES (match_id,gen_random_uuid(),org,invoice_id,order_id,1,'MATCHED',
        delivery_evidence,'EGP','EGP',114,114,hash,maker,observed-interval '2 days','service-payable-proof');
    INSERT INTO procurement_service_finance_handoff VALUES (handoff_id,gen_random_uuid(),org,invoice_id,match_id,
        maker,observed-interval '2 days','service-payable-proof');
    INSERT INTO finance_bank_statement_intake_proposal VALUES (bank_proposal,gen_random_uuid(),org,bank_account,invoice_evidence,hash,hash,
        '2026-12-01','2026-12-10',100,70,1,1,'TEST_BANK_INTAKE',maker,observed);
    INSERT INTO finance_bank_statement_intake VALUES (bank_intake,gen_random_uuid(),org,bank_proposal,bank_account,bank_match_approval,
        hash,hash,invoice_evidence,'EGP','2026-12-01','2026-12-10',100,70,1,operator_id,observed,'service-payable-proof');
    INSERT INTO finance_bank_statement_intake_line VALUES (bank_line,org,bank_intake,bank_account,'SVC-SYNTHETIC-TX',
        '2026-12-10','DEBIT','EGP',30,hash);
    EXECUTE 'SET LOCAL session_replication_role = origin';

    ASSERT (SELECT unrecognized_count FROM finance_period_service_acceptance_basis(org,period,observed))=1,
        'Accepted service missing a journal must hold certification';
    FOR entry IN SELECT unnest(ARRAY[recognition,distribution_id,reversal]) LOOP
        IF entry=distribution_id THEN
            subject_type:='FINANCE_PROJECT_COST_DISTRIBUTION';
            policy_key:='FINANCE_PROJECT_COST_DISTRIBUTION_REVIEW';
            authority_key:='FINANCE_PROJECT_COST_DISTRIBUTION_REVIEWER';
        ELSE
            subject_type:='FINANCE_SERVICE_PAYABLE';
            policy_key:='FINANCE_SERVICE_PAYABLE_REVIEW';
            authority_key:='FINANCE_SERVICE_PAYABLE_REVIEWER';
        END IF;

        IF entry<>reversal THEN
            INSERT INTO approval_authority_binding(id,organization_id,authority_key,principal_type,principal_user_id,
                effective_from,created_by_user_id,created_at)
            VALUES (gen_random_uuid(),org,authority_key,'USER',reviewer,observed-interval '1 day',maker,observed)
            RETURNING id INTO binding;
            INSERT INTO approval_policy_version(id,organization_id,policy_key,version_number,lifecycle_state,approval_required,
                step_mode,authority_key,effective_from,created_by_user_id,created_at)
            VALUES (gen_random_uuid(),org,policy_key,1,'ACTIVE',true,'SINGLE',authority_key,observed-interval '1 day',maker,observed);
        ELSE
            SELECT b.id INTO binding FROM approval_authority_binding b
            WHERE b.organization_id=org AND b.authority_key='FINANCE_SERVICE_PAYABLE_REVIEWER';
        END IF;

        IF entry=recognition THEN
            INSERT INTO finance_service_payable_proposal(id,operation_id,organization_id,period_id,action,handoff_id,source_sha256,
                expense_account_id,payable_account_id,tax_account_id,tax_treatment,policy_reference,reason,policy_version,
                reviewer_binding_id,reviewer_binding_version,prepared_by,prepared_at)
            SELECT recognition,gen_random_uuid(),org,period,'RECOGNIZE',s.handoff_id,s.fingerprint,
                expense_account,payable_account,tax_account,'RECOVERABLE','APPROVED-SVC-TREATMENT','Recognize accepted service',1,
                binding,1,maker,observed
            FROM finance_service_payable_source s WHERE s.organization_id=org AND s.invoice_id=scenario.invoice_id;
        ELSIF entry=distribution_id THEN
            INSERT INTO finance_project_cost_distribution_proposal(id,operation_id,organization_id,period_id,source_family,journal_id,
                line_number,account_id,currency,source_amount,direction,policy_reference,reason,policy_version,reviewer_binding_id,
                reviewer_binding_version,prepared_by,prepared_at)
            VALUES (distribution_id,gen_random_uuid(),org,period,'SERVICE_AP',original_journal,1,expense_account,'EGP',100,1,
                'APPROVED-SVC-DISTRIBUTION','Allocate measured service to project',1,binding,1,maker,observed);
            INSERT INTO finance_project_cost_distribution_split VALUES (org,distribution_id,project_id,70);
        ELSE
            INSERT INTO finance_service_payable_proposal(id,operation_id,organization_id,period_id,action,original_id,source_sha256,
                policy_reference,reason,policy_version,reviewer_binding_id,reviewer_binding_version,prepared_by,prepared_at)
            SELECT reversal,gen_random_uuid(),org,period,'REVERSE',j.id,j.ledger_fingerprint_sha256,
                'APPROVED-SVC-REVERSAL','Correct original service account',1,binding,1,maker,observed
            FROM finance_service_payable_posted j WHERE j.id=original_journal;
        END IF;

        approval_id:=gen_random_uuid();
        INSERT INTO approval_request(id,organization_id,subject_type,subject_id,subject_version,policy_key,policy_version,
            requester_user_id,state,reason_code,created_at,completed_at)
        VALUES (approval_id,org,subject_type,entry,1,policy_key,1,maker,'APPROVED','TEST_SERVICE_POSTING',observed,observed);
        step_id:=gen_random_uuid();
        INSERT INTO approval_step(id,approval_request_id,sequence_number,mode,authority_key,state)
        VALUES (step_id,approval_id,1,'SINGLE',authority_key,'COMPLETED');
        assignment_id:=gen_random_uuid();
        INSERT INTO approval_assignment(id,approval_request_id,approval_step_id,principal_type,principal_user_id,state,assigned_at,acted_at)
        VALUES (assignment_id,approval_id,step_id,'USER',reviewer,'ACTED',observed,observed);
        IF entry=recognition THEN
            BEGIN
                INSERT INTO finance_service_payable_posted(id,operation_id,organization_id,period_id,proposal_id,approval_id,posted_by,posted_at)
                VALUES (original_journal,gen_random_uuid(),org,period,entry,approval_id,operator_id,observed);
                RAISE EXCEPTION 'Missing approval decision accepted';
            EXCEPTION WHEN check_violation THEN NULL;
            END;
        END IF;
        INSERT INTO approval_decision(id,approval_request_id,approval_assignment_id,actor_user_id,decision,decided_at,subject_version,operation_id)
        VALUES (gen_random_uuid(),approval_id,assignment_id,reviewer,'APPROVE',observed,1,gen_random_uuid());

        IF entry=distribution_id THEN
            INSERT INTO finance_project_cost_distribution_posted VALUES (entry,org,gen_random_uuid(),approval_id,operator_id,observed);
            CONTINUE;
        END IF;
        IF entry=recognition THEN
            BEGIN
                INSERT INTO finance_service_payable_posted(id,operation_id,organization_id,period_id,proposal_id,approval_id,posted_by,posted_at)
                VALUES (original_journal,gen_random_uuid(),org,period,entry,approval_id,maker,observed);
                RAISE EXCEPTION 'Maker was allowed to post';
            EXCEPTION WHEN check_violation THEN NULL;
            END;
        END IF;
        INSERT INTO finance_service_payable_posted(id,operation_id,organization_id,period_id,proposal_id,approval_id,posted_by,posted_at)
        VALUES (CASE WHEN entry=recognition THEN original_journal ELSE reversal_journal END,
            gen_random_uuid(),org,period,entry,approval_id,operator_id,observed+CASE WHEN entry=reversal THEN interval '1 second' ELSE interval '0' END);
        IF entry=recognition THEN
            ASSERT (SELECT outstanding_amount FROM finance_ap_ar_source_balance WHERE organization_id=org AND journal_id=original_journal)=114;
            ASSERT (SELECT gross_amount FROM finance_lock_obligation_source(org,'AP',original_journal))=114;
            ASSERT (SELECT unrecognized_count FROM finance_period_service_acceptance_basis(org,period,observed))=0;
            ASSERT (SELECT debit=114 AND credit=114 AND invalid_line_count=0 AND line_count=3
                FROM finance_gl_period_journal_integrity WHERE organization_id=org AND journal_id=original_journal);
            ASSERT (SELECT exception_count=0 FROM finance_period_source_reconciliation(org,period,observed) WHERE control_code='PERIOD_END_AP');
            -- A matched bank transaction becomes a settlement GL source with
            -- the service journal's precise AP control. Roll back that choice
            -- before exercising the mutually exclusive unpaid reversal.
            BEGIN
                INSERT INTO approval_policy_version(id,organization_id,policy_key,version_number,lifecycle_state,approval_required,
                    step_mode,authority_key,effective_from,created_by_user_id,created_at)
                VALUES (gen_random_uuid(),org,'TEST_SERVICE_ALLOCATION',1,'ACTIVE',true,'SINGLE',
                    'FINANCE_SERVICE_PAYABLE_REVIEWER',observed-interval '1 day',maker,observed);
                INSERT INTO finance_cash_allocation_proposal
                SELECT allocation_proposal,gen_random_uuid(),org,'AP',original_journal,bank_line,
                    'EGP',30,j.ledger_fingerprint_sha256,hash,1,'TEST_SERVICE_ALLOCATION','Approved bank evidence',maker,observed
                FROM finance_service_payable_posted j WHERE j.id=original_journal;
                INSERT INTO approval_request(id,organization_id,subject_type,subject_id,subject_version,policy_key,policy_version,
                    requester_user_id,state,reason_code,created_at,completed_at)
                VALUES (bank_match_approval,org,'FINANCE_AP_AR_CASH_ALLOCATION',allocation_proposal,1,'TEST_SERVICE_ALLOCATION',
                    1,maker,'APPROVED','TEST_SERVICE_ALLOCATION',observed,observed);
                step_id:=gen_random_uuid();
                INSERT INTO approval_step(id,approval_request_id,sequence_number,mode,authority_key,state)
                VALUES (step_id,bank_match_approval,1,'SINGLE','FINANCE_SERVICE_PAYABLE_REVIEWER','COMPLETED');
                assignment_id:=gen_random_uuid();
                INSERT INTO approval_assignment(id,approval_request_id,approval_step_id,principal_type,principal_user_id,state,assigned_at,acted_at)
                VALUES (assignment_id,bank_match_approval,step_id,'USER',reviewer,'ACTED',observed,observed);
                INSERT INTO approval_decision(id,approval_request_id,approval_assignment_id,actor_user_id,decision,decided_at,subject_version,operation_id)
                VALUES (gen_random_uuid(),bank_match_approval,assignment_id,reviewer,'APPROVE',observed,1,gen_random_uuid());
                INSERT INTO finance_cash_allocation_record VALUES (allocation,gen_random_uuid(),org,allocation_proposal,'AP',
                    original_journal,bank_line,bank_match_approval,1,'TEST_SERVICE_ALLOCATION','EGP',30,operator_id,observed,'service-payable-proof');
                ASSERT (SELECT outstanding_amount FROM finance_ap_ar_source_balance WHERE organization_id=org AND journal_id=original_journal)=84;
                INSERT INTO finance_settlement_gl_journal(id,operation_id,organization_id,source_type,source_id,source_kind,
                    source_journal_id,source_approval_id,period_id,debit_account_id,credit_account_id,amount,currency,source_recorded_at,
                    posted_by_user_id,posted_at,correlation_id)
                VALUES (bank_journal,gen_random_uuid(),org,'BANK_ALLOCATION',allocation,'AP',original_journal,bank_match_approval,
                    period,payable_account,bank_gl_account,30,'EGP',observed,operator_id,observed,'service-payable-proof');
                ASSERT (SELECT debit=30 AND credit=30 AND line_count=2 FROM finance_gl_period_journal_integrity
                    WHERE organization_id=org AND journal_id=bank_journal);
                ASSERT (SELECT exception_count=0 FROM finance_period_source_reconciliation(org,period,observed) WHERE control_code='PERIOD_END_AP');
                INSERT INTO finance_service_payable_proposal(id,operation_id,organization_id,period_id,action,original_id,source_sha256,
                    policy_reference,reason,policy_version,reviewer_binding_id,reviewer_binding_version,prepared_by,prepared_at)
                SELECT reversal,gen_random_uuid(),org,period,'REVERSE',j.id,j.ledger_fingerprint_sha256,
                    'APPROVED-SVC-REVERSAL','Correct original service account',1,binding,1,maker,observed
                FROM finance_service_payable_posted j WHERE j.id=original_journal;
                ASSERT NOT (SELECT finance_service_payable_ready(p) FROM finance_service_payable_proposal p WHERE p.id=reversal),
                    'A partially paid source cannot enter reversal';
                RAISE SQLSTATE 'ZT001';
            EXCEPTION WHEN SQLSTATE 'ZT001' THEN NULL;
            END;
        END IF;
    END LOOP;
    ASSERT NOT EXISTS(SELECT FROM finance_lock_obligation_source(org,'AP',original_journal));
    ASSERT (SELECT reversed AND outstanding_amount IS NULL FROM finance_ap_ar_source_balance
        WHERE organization_id=org AND journal_id=original_journal);
    ASSERT (SELECT count(*)=0 FROM (
        SELECT account_id,sum(CASE WHEN side='DEBIT' THEN amount ELSE -amount END) AS amount
        FROM finance_service_payable_line WHERE organization_id=org GROUP BY account_id
    ) balances WHERE amount<>0);
    ASSERT (SELECT sum(allocated_cost)=0 AND count(*)=2 FROM finance_project_distributed_cost_line WHERE organization_id=org);
    ASSERT (SELECT count(*)=1 AND sum(company_cost)=0 AND sum(distributed_cost)=0
        FROM finance_project_cost_distribution_reconciliation WHERE organization_id=org);
    ASSERT (SELECT unrecognized_count FROM finance_period_service_acceptance_basis(org,period,observed))=0;
    ASSERT (SELECT unrecognized_count FROM finance_period_service_acceptance_basis(org,period,observed+interval '1 second'))=1,
        'A reversed payable cannot certify a still-accepted invoice';
    ASSERT (SELECT journal_count FROM finance_gl_period_close_source WHERE organization_id=org AND period_id=period)=2;
END
$proof$;
