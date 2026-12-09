# HIL-039 supplier return claim preparation checkpoint

V0175 adds claim preparation and independent review from a completed, PO-linked receipt and exact RECEIVE movement. Claim quantity is capped by unclaimed received quantity with a receipt-line lock; immutable history and original source documents remain. Rejected/cancelled/superseded review no longer consumes claim capacity. Existing company policy administration and exact Inbox review are reused. The native receipt detail can prepare and review claims, not dispatch goods.

This is not closure of HIL-039. Physical supplier handoff, reservation/on-hand validation, serial/lot identity, replacement intake, supplier credit and accounting reconciliation are separate open engineering requirements. Do not classify them as company-only blockers or use internal employee RETURN to simulate an external return. No deployment is authorized; verify CI and real PostgreSQL/role/device journeys.
