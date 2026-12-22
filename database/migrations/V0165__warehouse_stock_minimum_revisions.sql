CREATE TABLE warehouse_stock_minimum_revision (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL REFERENCES organization(id) ON DELETE RESTRICT,
    storage_location_id uuid NOT NULL,
    stock_item_id uuid NOT NULL,
    version bigint NOT NULL CHECK (version > 0),
    minimum_quantity numeric(18,6) CHECK (minimum_quantity > 0),
    unit_code varchar(64) NOT NULL CHECK (length(btrim(unit_code)) > 0),
    recorded_by uuid NOT NULL REFERENCES user_identity(id) ON DELETE RESTRICT,
    recorded_at timestamptz NOT NULL,
    reason varchar(500) NOT NULL CHECK (length(btrim(reason)) BETWEEN 12 AND 500),
    UNIQUE (organization_id, storage_location_id, stock_item_id, version),
    FOREIGN KEY (storage_location_id, organization_id) REFERENCES storage_location(id, organization_id) ON DELETE RESTRICT,
    FOREIGN KEY (stock_item_id, organization_id) REFERENCES stock_item(id, organization_id) ON DELETE RESTRICT
);

CREATE FUNCTION reject_warehouse_stock_minimum_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Stock minimum revisions are append only' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER warehouse_stock_minimum_revision_immutable BEFORE UPDATE OR DELETE ON warehouse_stock_minimum_revision
    FOR EACH ROW EXECUTE FUNCTION reject_warehouse_stock_minimum_mutation();
CREATE TRIGGER warehouse_stock_minimum_revision_no_truncate BEFORE TRUNCATE ON warehouse_stock_minimum_revision
    FOR EACH STATEMENT EXECUTE FUNCTION reject_warehouse_stock_minimum_mutation();
