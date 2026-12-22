-- Signed maintenance terms are the required surface of the Renewal guard.
BEGIN;
CREATE TEMP TABLE commercial_contract (id uuid PRIMARY KEY);
CREATE TEMP TABLE commercial_service_renewal_source (
    contract_id uuid PRIMARY KEY, opportunity_id uuid NOT NULL, organization_id uuid NOT NULL, client_organization_id uuid NOT NULL
);
CREATE TEMP TABLE commercial_opportunity (
    id uuid PRIMARY KEY, organization_id uuid NOT NULL, client_organization_id uuid NOT NULL,
    state varchar(20) NOT NULL, created_by uuid NOT NULL
);
CREATE TEMP TABLE commercial_service_renewal (LIKE public.commercial_service_renewal);
CREATE TRIGGER renewal_guard BEFORE INSERT ON commercial_service_renewal
    FOR EACH ROW EXECUTE FUNCTION public.guard_commercial_service_renewal();

DO $$
DECLARE
    contract uuid := gen_random_uuid();
    original uuid := gen_random_uuid();
    first_renewal uuid := gen_random_uuid();
    next_renewal uuid := gen_random_uuid();
    company uuid := gen_random_uuid();
    other_company uuid := gen_random_uuid();
    customer uuid := gen_random_uuid();
    other_customer uuid := gen_random_uuid();
    actor uuid := gen_random_uuid();
BEGIN
    INSERT INTO commercial_contract VALUES (contract);
    INSERT INTO commercial_opportunity VALUES (first_renewal,company,customer,'OPEN',actor),(next_renewal,company,customer,'OPEN',actor);
    BEGIN
        INSERT INTO commercial_service_renewal VALUES (first_renewal,contract,actor,now());
        RAISE EXCEPTION 'Renewal without a signed service source accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    INSERT INTO commercial_service_renewal_source VALUES (contract,original,company,customer);
    UPDATE commercial_opportunity SET client_organization_id=other_customer WHERE id=first_renewal;
    BEGIN
        INSERT INTO commercial_service_renewal VALUES (first_renewal,contract,actor,now());
        RAISE EXCEPTION 'Another customer accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    UPDATE commercial_opportunity SET organization_id=other_company,client_organization_id=customer WHERE id=first_renewal;
    BEGIN
        INSERT INTO commercial_service_renewal VALUES (first_renewal,contract,actor,now());
        RAISE EXCEPTION 'Another company accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    UPDATE commercial_opportunity SET organization_id=company WHERE id=first_renewal;
    INSERT INTO commercial_service_renewal VALUES (first_renewal,contract,actor,now());
    BEGIN
        INSERT INTO commercial_service_renewal VALUES (next_renewal,contract,actor,now());
        RAISE EXCEPTION 'Concurrent renewal accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    UPDATE commercial_opportunity SET state='WITHDRAWN' WHERE id=first_renewal;
    INSERT INTO commercial_service_renewal VALUES (next_renewal,contract,actor,now());
    IF (SELECT count(*) FROM commercial_service_renewal WHERE source_contract_id=contract)<>2 THEN
        RAISE EXCEPTION 'Earlier renewal history was lost';
    END IF;
END;
$$;
ROLLBACK;
