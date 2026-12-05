# V0159 — restricted surplus valuation Evidence

The target is the canonical applied positive stocktake adjustment, not a new stock movement. A separate feature flag (hiltech.finance.stocktake-posting.surplus-evidence.enabled, default false) and the existing explicit stocktake finance preparer authority are required. Reservation additionally needs current independent review binding and no existing posting proposal. The physical adjustment applier cannot prepare the financial document.

The existing Evidence lifecycle handles PDF/PNG/JPEG, size limits, private storage, exact hash/size, finalization, and HIGHLY_RESTRICTED / INTERNAL_ONLY metadata. Only the capturing, currently authorized preparer can finalize or access through this generic route. Reviewer document delivery must be separately bound to an assigned review, exact proposal version and hash; it is not granted here.

The proof resolver checks organization, adjustment, owner, evidence type, exact hash and READY metadata. No valuation amount is inferred, no new cost root, stock quantity, treasury or GL mutation is made. Surplus proposal, reviewer delivery/decision constraint, native UI and independent posting remain separate work. No production activation.
