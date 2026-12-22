# V0158 — stocktake adjustment financial source and shortage cost

Continue the existing Financial Core and Warehouse stocktake. The exact
approved, applied physical adjustment is joined to its original snapshot,
latest count, discrepancy and canonical inventory adjustment approval.
Pending, unapplied, mismatched or unverified sources cannot acquire a
financial carrying cost.

For a shortage, the existing V0156 independent finance allocation uses the
single unambiguous remaining input in the exact warehouse pool. Quantity and
value are apportioned using the same six-decimal rule, immutable records
and item lock. A shortage is a final outflow, never an input layer. Multiple
layers and unresolved predecessors remain blocked. This is an allocation,
not a loss journal or another physical adjustment.

A surplus exposes its actual signed quantity and count/approval references,
but remains financially unresolved until an independently reviewed
documented value and accounting counterpart are recorded. No automatic
last-purchase/zero price or revenue classification is assumed. It does not
become a valued root and blocks subsequent allocation in that pool.

The existing Accounting Desk on Windows and Android exposes these states,
the exact count/expected/variance, and the existing allocation action for
eligible shortages. The stocktake source is validated by the shared native
contract with exact six-decimal arithmetic. The mixed PostgreSQL fixture
exercises the canonical physical adjustment projector for both signs,
shortage allocation, wrong amount rejection and unvalued surplus.

Remaining: reviewed financial journals for shortage and surplus, documented
surplus valuation input, multi-layer costing, correction handling, closing
valuation/reconciliation, actual CI and device UAT. No production activation
or real accounting event.
