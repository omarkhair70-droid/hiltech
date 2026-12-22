-- Allocate verified carrying inputs to canonical warehouse movements.
-- No new physical movement, GL posting or assumed multi-layer cost policy.
CREATE TABLE finance_stock_cost_flow (
 id uuid PRIMARY KEY,operation_id uuid NOT NULL UNIQUE,
 organization_id uuid NOT NULL REFERENCES organization(id) ON DELETE RESTRICT,
 movement_id uuid NOT NULL UNIQUE REFERENCES stock_movement(id) ON DELETE RESTRICT,
 source_movement_id uuid NOT NULL REFERENCES stock_movement(id) ON DELETE RESTRICT,
 root_movement_id uuid NOT NULL REFERENCES stock_movement(id) ON DELETE RESTRICT,
 root_journal_id uuid NOT NULL,
 stock_item_id uuid NOT NULL,currency char(3) NOT NULL CHECK(currency ~ '^[A-Z]{3}$'),
 inventory_account_id uuid NOT NULL,
 quantity numeric(20,6) NOT NULL CHECK(quantity>0),
 amount numeric(24,6) NOT NULL CHECK(amount>0),
 root_quantity numeric(20,6) NOT NULL CHECK(root_quantity>0),
 root_amount numeric(24,6) NOT NULL CHECK(root_amount>0),
 source_quantity numeric(20,6) NOT NULL CHECK(source_quantity>=quantity),
 source_amount numeric(24,6) NOT NULL CHECK(source_amount>=amount),
 authorization_reference varchar(160) NOT NULL CHECK(length(btrim(authorization_reference)) BETWEEN 8 AND 160),
 recorded_by_user_id uuid NOT NULL REFERENCES user_identity(id) ON DELETE RESTRICT,
 recorded_at timestamptz NOT NULL,
 correlation_id varchar(128) NOT NULL CHECK(length(btrim(correlation_id))>0),
 FOREIGN KEY(stock_item_id,organization_id) REFERENCES stock_item(id,organization_id) ON DELETE RESTRICT,
 FOREIGN KEY(organization_id,inventory_account_id) REFERENCES finance_gl_account(organization_id,id) ON DELETE RESTRICT,
 CHECK(movement_id<>source_movement_id)
);
CREATE INDEX finance_stock_cost_flow_source ON finance_stock_cost_flow(organization_id,source_movement_id);
CREATE INDEX finance_stock_cost_flow_root ON finance_stock_cost_flow(organization_id,root_movement_id);
CREATE TRIGGER finance_stock_cost_flow_immutable BEFORE UPDATE OR DELETE ON finance_stock_cost_flow
 FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_stock_cost_flow_no_truncate BEFORE TRUNCATE ON finance_stock_cost_flow
 FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();

CREATE VIEW finance_stock_cost_root AS
 SELECT organization_id,movement_id,stock_item_id,quantity,unit_code,currency,carrying_amount,inventory_account_id,journal_id
 FROM finance_stock_movement_cost_coverage
 WHERE cost_state IN('OPENING_VALUED','PURCHASE_VALUED');

-- Preserve immutable audit history, but never propagate a stale root.
CREATE VIEW finance_stock_cost_flow_current AS
 SELECT f.* FROM finance_stock_cost_flow f JOIN finance_stock_cost_root r
  ON r.organization_id=f.organization_id AND r.movement_id=f.root_movement_id
  AND r.stock_item_id=f.stock_item_id AND r.journal_id=f.root_journal_id
  AND r.currency=f.currency AND r.inventory_account_id=f.inventory_account_id
  AND r.quantity=f.root_quantity AND r.carrying_amount=f.root_amount;

CREATE VIEW finance_stock_cost_pool_event AS
 SELECT organization_id,id AS movement_id,stock_item_id,unit_code,quantity,recorded_at,occurred_at,
   'LOCATION'::text AS pool_kind,to_storage_location_id AS pool_id,NULL::uuid AS employee_id,'IN'::text AS direction
 FROM stock_movement WHERE to_storage_location_id IS NOT NULL
 UNION ALL
 SELECT organization_id,id,stock_item_id,unit_code,quantity,recorded_at,occurred_at,
   'LOCATION',from_storage_location_id,NULL::uuid,'OUT'
 FROM stock_movement WHERE from_storage_location_id IS NOT NULL
 UNION ALL
 SELECT organization_id,id,stock_item_id,unit_code,quantity,recorded_at,occurred_at,
   'CUSTODY',work_requirement_instance_id,recipient_target_id,
   CASE WHEN movement_type='ISSUE' THEN 'IN' ELSE 'OUT' END
 FROM stock_movement WHERE movement_type IN('ISSUE','RETURN','CONSUME')
   AND work_requirement_instance_id IS NOT NULL AND recipient_target_type='EMPLOYEE' AND recipient_target_id IS NOT NULL;

CREATE VIEW finance_stock_cost_resolved_movement AS
 SELECT organization_id,movement_id FROM finance_stock_cost_root
 UNION ALL SELECT organization_id,movement_id FROM finance_stock_cost_flow_current;

CREATE VIEW finance_stock_cost_input_layer AS
 WITH inputs AS (
  SELECT r.organization_id,r.movement_id,r.stock_item_id,r.unit_code,r.quantity,
    r.carrying_amount AS amount,r.currency,r.inventory_account_id,
    r.movement_id AS root_movement_id,r.journal_id AS root_journal_id,
    r.quantity AS root_quantity,r.carrying_amount AS root_amount
  FROM finance_stock_cost_root r
  UNION ALL
  SELECT f.organization_id,f.movement_id,f.stock_item_id,m.unit_code,f.quantity,
    f.amount,f.currency,f.inventory_account_id,f.root_movement_id,f.root_journal_id,f.root_quantity,f.root_amount
  FROM finance_stock_cost_flow_current f JOIN stock_movement m ON m.organization_id=f.organization_id AND m.id=f.movement_id
  WHERE m.movement_type IN('TRANSFER','ISSUE','RETURN')
 ), used AS (
  SELECT organization_id,source_movement_id,sum(quantity) AS quantity,sum(amount) AS amount
  FROM finance_stock_cost_flow GROUP BY organization_id,source_movement_id
 )
 SELECT x.*,coalesce(u.quantity,0) AS used_quantity,coalesce(u.amount,0) AS used_amount,
   x.quantity-coalesce(u.quantity,0) AS remaining_quantity,x.amount-coalesce(u.amount,0) AS remaining_amount
 FROM inputs x LEFT JOIN used u ON u.organization_id=x.organization_id AND u.source_movement_id=x.movement_id;

-- An item with more than one remaining source layer is not silently assigned
-- a FIFO/average/specific-identification method. Unresolved predecessors
-- and back-dated ambiguities also block allocation.
CREATE VIEW finance_stock_cost_flow_candidate AS
 WITH possible AS (
  SELECT t.organization_id,t.id AS movement_id,t.stock_item_id,t.movement_type,t.unit_code,t.quantity,
    l.movement_id AS source_movement_id,l.root_movement_id,l.root_journal_id,l.root_quantity,l.root_amount,
    l.currency,l.inventory_account_id,l.quantity AS source_quantity,l.amount AS source_amount,
    l.remaining_quantity,l.remaining_amount,
    finance_stock_acquisition_share(l.amount,l.used_quantity,l.used_quantity+t.quantity,l.quantity) AS amount,
    count(*) OVER(PARTITION BY t.organization_id,t.id) AS layer_count
  FROM stock_movement t
  JOIN finance_stock_cost_pool_event e ON e.organization_id=t.organization_id AND e.movement_id=t.id AND e.direction='OUT'
  JOIN finance_stock_cost_pool_event incoming ON incoming.organization_id=e.organization_id
    AND incoming.stock_item_id=e.stock_item_id AND incoming.unit_code=e.unit_code AND incoming.direction='IN'
    AND incoming.pool_kind=e.pool_kind AND incoming.pool_id=e.pool_id
    AND incoming.employee_id IS NOT DISTINCT FROM e.employee_id
    AND (incoming.recorded_at,incoming.movement_id)<(e.recorded_at,e.movement_id) AND incoming.occurred_at<=e.occurred_at
  JOIN finance_stock_cost_input_layer l ON l.organization_id=incoming.organization_id AND l.movement_id=incoming.movement_id
  WHERE t.movement_type IN('TRANSFER','ISSUE','RETURN','CONSUME')
    AND t.quantity>0 AND t.occurred_at<=t.recorded_at AND l.remaining_quantity>0
    AND ((t.movement_type='TRANSFER' AND e.pool_kind='LOCATION' AND t.to_storage_location_id IS NOT NULL)
      OR (t.movement_type='ISSUE' AND e.pool_kind='LOCATION' AND t.work_requirement_instance_id IS NOT NULL
          AND t.recipient_target_type='EMPLOYEE' AND t.recipient_target_id IS NOT NULL)
      OR (t.movement_type IN('RETURN','CONSUME') AND e.pool_kind='CUSTODY'
          AND t.project_id IS NOT NULL AND t.site_id IS NOT NULL AND t.work_order_id IS NOT NULL))
    AND NOT EXISTS(SELECT 1 FROM finance_stock_cost_flow f WHERE f.organization_id=t.organization_id AND f.movement_id=t.id)
    AND NOT EXISTS(SELECT 1 FROM finance_stock_cost_pool_event earlier
       WHERE earlier.organization_id=e.organization_id AND earlier.stock_item_id=e.stock_item_id AND earlier.unit_code=e.unit_code
         AND earlier.pool_kind=e.pool_kind AND earlier.pool_id=e.pool_id
         AND earlier.employee_id IS NOT DISTINCT FROM e.employee_id
         AND (earlier.recorded_at,earlier.movement_id)<(e.recorded_at,e.movement_id)
         AND (earlier.occurred_at>e.occurred_at OR NOT EXISTS(SELECT 1 FROM finance_stock_cost_resolved_movement r
             WHERE r.organization_id=earlier.organization_id AND r.movement_id=earlier.movement_id)))
    AND NOT EXISTS(SELECT 1 FROM finance_stock_cost_flow later
       JOIN stock_movement lm ON lm.organization_id=later.organization_id AND lm.id=later.movement_id
       WHERE later.organization_id=t.organization_id AND later.stock_item_id=t.stock_item_id
         AND (lm.recorded_at,lm.id)>(t.recorded_at,t.id))
 )
 SELECT * FROM possible WHERE layer_count=1 AND quantity<=remaining_quantity
   AND amount>0 AND amount<=remaining_amount;

CREATE FUNCTION finance_stock_cost_flow_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE m stock_movement%ROWTYPE; c finance_stock_cost_flow_candidate%ROWTYPE;
BEGIN
 SELECT * INTO m FROM stock_movement WHERE organization_id=NEW.organization_id AND id=NEW.movement_id;
 IF NOT FOUND OR m.stock_item_id<>NEW.stock_item_id OR m.quantity<>NEW.quantity OR m.recorded_at>NEW.recorded_at
    OR m.recorded_by=NEW.recorded_by_user_id
 THEN RAISE EXCEPTION 'Independent exact stock cost source required' USING ERRCODE='23514'; END IF;
 PERFORM 1 FROM stock_item WHERE organization_id=m.organization_id AND id=m.stock_item_id FOR NO KEY UPDATE;
 IF NOT FOUND OR NOT EXISTS(SELECT 1 FROM organization o JOIN organization_membership membership ON membership.organization_id=o.id
   JOIN user_identity u ON u.id=membership.user_identity_id
   WHERE o.id=NEW.organization_id AND o.status='ACTIVE' AND o.organization_type='HILTECH'
     AND u.id=NEW.recorded_by_user_id AND u.status='ACTIVE' AND membership.state='ACTIVE'
     AND membership.valid_from<=NEW.recorded_at AND (membership.valid_until IS NULL OR membership.valid_until>NEW.recorded_at))
 THEN RAISE EXCEPTION 'Current independent finance actor required' USING ERRCODE='23514'; END IF;
 SELECT * INTO c FROM finance_stock_cost_flow_candidate WHERE organization_id=NEW.organization_id AND movement_id=NEW.movement_id;
 IF NOT FOUND OR c.source_movement_id<>NEW.source_movement_id OR c.root_movement_id<>NEW.root_movement_id
    OR c.root_journal_id<>NEW.root_journal_id OR c.root_quantity<>NEW.root_quantity OR c.root_amount<>NEW.root_amount
    OR c.quantity<>NEW.quantity OR c.amount<>NEW.amount OR c.source_quantity<>NEW.source_quantity
    OR c.source_amount<>NEW.source_amount OR c.currency<>NEW.currency OR c.inventory_account_id<>NEW.inventory_account_id
    OR NEW.authorization_reference<>btrim(NEW.authorization_reference) OR NEW.authorization_reference ~ '[[:cntrl:]]'
    OR NOT EXISTS(SELECT 1 FROM finance_gl_account a WHERE a.organization_id=NEW.organization_id AND a.id=NEW.inventory_account_id
       AND a.account_kind='INVENTORY_ASSET' AND a.state='APPROVED' AND (a.currency IS NULL OR a.currency=NEW.currency))
 THEN RAISE EXCEPTION 'Cost allocation is ambiguous, stale or not the exact source' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER finance_stock_cost_flow_insert BEFORE INSERT ON finance_stock_cost_flow
 FOR EACH ROW EXECUTE FUNCTION finance_stock_cost_flow_guard();

CREATE VIEW finance_stock_full_cost_coverage AS
 SELECT b.organization_id,b.movement_id,b.stock_item_id,b.item_code,b.item_name,b.movement_type,b.quantity,b.unit_code,
   b.occurred_at,b.recorded_at,b.project_id,b.site_id,b.work_order_id,b.from_location_code,b.to_location_code,b.purchase_order_id,
   CASE WHEN f.id IS NOT NULL AND current_flow.id IS NULL THEN 'COST_FLOW_SOURCE_CHANGED'
        WHEN current_flow.id IS NOT NULL AND b.movement_type='CONSUME' THEN 'CONSUMPTION_COST_ALLOCATED'
        WHEN current_flow.id IS NOT NULL THEN 'COST_FLOW_ALLOCATED' ELSE b.cost_state END AS cost_state,
   coalesce(current_flow.currency,b.currency) AS currency,
   coalesce(current_flow.amount,b.carrying_amount) AS carrying_amount,
   coalesce(current_flow.inventory_account_id,b.inventory_account_id) AS inventory_account_id,
   coalesce(current_flow.root_journal_id,b.journal_id) AS journal_id,
   coalesce(current_flow.authorization_reference,b.source_reference) AS source_reference,
   current_flow.source_movement_id,f.id AS flow_id
 FROM finance_stock_movement_cost_coverage b LEFT JOIN finance_stock_cost_flow f
   ON f.organization_id=b.organization_id AND f.movement_id=b.movement_id
 LEFT JOIN finance_stock_cost_flow_current current_flow
   ON current_flow.organization_id=f.organization_id AND current_flow.id=f.id;
