-- V0158: a financial shortage consumes the exact available carrying layer.
-- A surplus has no inferred purchase price or accounting counterpart.
-- Only the canonical, approved and physically applied adjustment is eligible.
CREATE VIEW finance_stocktake_applied_adjustment AS
 SELECT m.organization_id,m.id AS movement_id,r.id AS adjustment_id,r.approval_request_id,
   r.inventory_discrepancy_id,r.stocktake_session_id,r.stock_item_id,r.storage_location_id,
   r.delta_quantity,d.expected_quantity,d.counted_quantity,r.unit_code,
   r.requested_by,r.requested_at,r.applied_by,r.applied_at,m.occurred_at,
   r.reason,c.id AS count_record_id
 FROM stock_movement m
 JOIN inventory_adjustment_request r ON r.organization_id=m.organization_id
   AND r.id=m.inventory_adjustment_request_id AND r.applied_movement_id=m.id
 JOIN inventory_discrepancy d ON d.organization_id=r.organization_id AND d.id=r.inventory_discrepancy_id
   AND d.stocktake_session_id=r.stocktake_session_id AND d.stock_item_id=r.stock_item_id
   AND d.storage_location_id=r.storage_location_id
 JOIN stocktake_snapshot_line s ON s.organization_id=d.organization_id AND s.id=d.snapshot_line_id
   AND s.stocktake_session_id=d.stocktake_session_id AND s.stock_item_id=d.stock_item_id
   AND s.storage_location_id=d.storage_location_id
 JOIN stock_count_record c ON c.organization_id=d.organization_id AND c.id=d.latest_count_record_id
   AND c.snapshot_line_id=s.id AND c.stocktake_session_id=s.stocktake_session_id
   AND c.stock_item_id=s.stock_item_id AND c.storage_location_id=s.storage_location_id
 JOIN approval_request a ON a.organization_id=r.organization_id AND a.id=r.approval_request_id
   AND a.subject_type='INVENTORY_ADJUSTMENT_REQUEST' AND a.subject_id=r.id
   AND a.subject_version=r.version-1 AND a.policy_key='INVENTORY_ADJUSTMENT_STANDARD'
   AND a.requester_user_id=r.requested_by AND a.state='APPROVED'
 WHERE m.movement_type='ADJUSTMENT' AND m.stock_item_id=r.stock_item_id
   AND m.quantity=abs(r.delta_quantity) AND m.unit_code=r.unit_code AND m.unit_code=s.unit_code AND m.unit_code=c.unit_code
   AND r.approval_status='APPROVED' AND r.applied_by=m.recorded_by AND r.applied_at=m.recorded_at
   AND r.applied_at>=r.requested_at AND m.occurred_at<=m.recorded_at
   AND a.completed_at>=r.requested_at AND a.completed_at<=r.applied_at
   AND d.state='CLOSED' AND NOT d.source_changed_since_snapshot
   AND d.variance_quantity=r.delta_quantity AND d.expected_quantity=s.expected_on_hand_qty
   AND d.counted_quantity=c.counted_quantity AND d.counted_quantity-d.expected_quantity=r.delta_quantity
   AND NOT EXISTS(SELECT 1 FROM stock_count_record newer
      WHERE newer.organization_id=c.organization_id AND newer.supersedes_count_record_id=c.id)
   AND ((r.delta_quantity<0 AND m.from_storage_location_id=r.storage_location_id AND m.to_storage_location_id IS NULL)
     OR (r.delta_quantity>0 AND m.to_storage_location_id=r.storage_location_id AND m.from_storage_location_id IS NULL));

CREATE OR REPLACE VIEW finance_stock_cost_flow_candidate AS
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
  WHERE t.movement_type IN('TRANSFER','ISSUE','RETURN','CONSUME','ADJUSTMENT')
    AND t.quantity>0 AND t.occurred_at<=t.recorded_at AND l.remaining_quantity>0
    AND ((t.movement_type='TRANSFER' AND e.pool_kind='LOCATION' AND t.to_storage_location_id IS NOT NULL)
      OR (t.movement_type='ISSUE' AND e.pool_kind='LOCATION' AND t.work_requirement_instance_id IS NOT NULL
          AND t.recipient_target_type='EMPLOYEE' AND t.recipient_target_id IS NOT NULL)
      OR (t.movement_type IN('RETURN','CONSUME') AND e.pool_kind='CUSTODY'
          AND t.project_id IS NOT NULL AND t.site_id IS NOT NULL AND t.work_order_id IS NOT NULL)
      OR (t.movement_type='ADJUSTMENT' AND e.pool_kind='LOCATION' AND EXISTS(
          SELECT 1 FROM finance_stocktake_applied_adjustment a
          WHERE a.organization_id=t.organization_id AND a.movement_id=t.id AND a.delta_quantity<0)))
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

-- The same existing immutable allocation guard revalidates the exact
-- candidate under the item lock. A shortage is an OUT movement only.
-- It never becomes a new input layer; an unvalued surplus blocks subsequent
-- allocations at its location via the existing unresolved-predecessor gate.
CREATE OR REPLACE VIEW finance_stock_full_cost_coverage AS
 SELECT b.organization_id,b.movement_id,b.stock_item_id,b.item_code,b.item_name,b.movement_type,b.quantity,b.unit_code,
   b.occurred_at,b.recorded_at,b.project_id,b.site_id,b.work_order_id,b.from_location_code,b.to_location_code,b.purchase_order_id,
   CASE WHEN f.id IS NOT NULL AND current_flow.id IS NULL THEN 'COST_FLOW_SOURCE_CHANGED'
        WHEN current_flow.id IS NOT NULL AND b.movement_type='CONSUME' THEN 'CONSUMPTION_COST_ALLOCATED'
        WHEN current_flow.id IS NOT NULL AND b.movement_type='ADJUSTMENT' AND a.delta_quantity<0 THEN 'SHORTAGE_COST_ALLOCATED'
        WHEN b.movement_type='ADJUSTMENT' AND a.movement_id IS NULL THEN 'ADJUSTMENT_SOURCE_UNVERIFIED'
        WHEN b.movement_type='ADJUSTMENT' AND a.delta_quantity<0 THEN 'SHORTAGE_COST_REQUIRED'
        WHEN b.movement_type='ADJUSTMENT' AND a.delta_quantity>0 THEN 'SURPLUS_VALUATION_REQUIRED'
        WHEN current_flow.id IS NOT NULL THEN 'COST_FLOW_ALLOCATED' ELSE b.cost_state END AS cost_state,
   coalesce(current_flow.currency,b.currency) AS currency,
   coalesce(current_flow.amount,b.carrying_amount) AS carrying_amount,
   coalesce(current_flow.inventory_account_id,b.inventory_account_id) AS inventory_account_id,
   coalesce(current_flow.root_journal_id,b.journal_id) AS journal_id,
   coalesce(current_flow.authorization_reference,b.source_reference) AS source_reference,
   current_flow.source_movement_id,f.id AS flow_id,
   a.adjustment_id,a.approval_request_id AS adjustment_approval_id,a.delta_quantity AS adjustment_delta,
   a.expected_quantity AS adjustment_expected_quantity,a.counted_quantity AS adjustment_counted_quantity
 FROM finance_stock_movement_cost_coverage b LEFT JOIN finance_stock_cost_flow f
   ON f.organization_id=b.organization_id AND f.movement_id=b.movement_id
 LEFT JOIN finance_stock_cost_flow_current current_flow
   ON current_flow.organization_id=f.organization_id AND current_flow.id=f.id
 LEFT JOIN finance_stocktake_applied_adjustment a ON a.organization_id=b.organization_id AND a.movement_id=b.movement_id;

CREATE VIEW finance_stocktake_financial_basis AS
 SELECT a.*,c.cost_state,c.currency,c.carrying_amount,c.inventory_account_id,c.journal_id AS original_cost_journal_id,
   c.flow_id AS cost_flow_id,c.source_movement_id
 FROM finance_stocktake_applied_adjustment a JOIN finance_stock_full_cost_coverage c
   ON c.organization_id=a.organization_id AND c.movement_id=a.movement_id;
