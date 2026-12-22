# V0161 — independently authorized stocktake posting

The existing settlement-ledger queue and posting endpoint now have the ST source kind connected to current exact negative and positive proposals, under the separate hiltech.finance.stocktake-posting.ledger.enabled flag (default false), the existing stocktake operator binding and canonical AP posting responsibility. No production flags, policies or chart accounts are provisioned.

Queue candidates must have the current open reviewed period, a separate authorized poster, a matching independent approved decision, and for surplus the exact restricted valuation delivery to the approving reviewer before their decision. Recheck the source-owned version and fixed debit/credit accounts, exact amount, currency and period within the idempotent posting command. V0161 adds the delivery and separation guard to database inserts alongside V0159; no new physical movement or bank action. A posted positive adjustment becomes a carrying-cost root through the existing view.

Both native hosts reuse the existing settlement-ledger confirmation screen. Show direction, physical adjustment reference, approval reference, and the reviewed treatment and valuation references. Never edit approved journal accounts or substitute an unknown value. Pending commands use the existing retained idempotency mechanism.

Automated and disposable PostgreSQL contract results must be verified on the exact head. Independent operator, reviewer and preparer device acceptance, company-approved valuation policy, closing inventory reconciliation, and production activation remain open.
