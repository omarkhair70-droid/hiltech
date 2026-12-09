# HIL-039 physical supplier return — draft

V0176 records one manual signed handoff per independently approved V0175 claim. Each claim may cover a partial original receipt. An append-only dispatch creates exactly one SUPPLIER_RETURN stock movement, debits the same original warehouse location, and checks current usable quantity excluding reservations, damage and quarantine under the stock item lock. Original receiving rows remain untouched. A dispatched claim still consumes original receipt capacity even if its approval is later superseded.

The source authorization requires receiving/master scope and stock transfer authority. Independent reviewer and policy must still be current at execution. Shared native receipt UI records a signed handoff reference and exposes the resulting movement ID. No supplier receipt or external response is invented.

Remaining engineering: positive populated PostgreSQL contract and concurrent-writer proofs, supplier response/cancellation/replacement/credit-note lifecycle, serial/lot and damaged/quarantined release, exact carrying-layer and AP/GL adjustment, evidence upload and live device/company acceptance. Existing unresolved-movement valuation gates deliberately do not claim a value for SUPPLIER_RETURN. This commit is not full HIL-039 closure. No deployment.
