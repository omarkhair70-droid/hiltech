# V0156 — stock carrying cost flow

The existing warehouse quantity ledger remains authoritative. An immutable
cost-flow record can link a real transfer, issue, custody return or consumption
to exactly one eligible remaining carrying input. Issue and return move
inventory carrying value; consumption allocates cost to its existing work
context but does not post an expense. Cumulative six-decimal apportionment
conserves quantity and value. Unknown predecessors, multiple input layers,
insufficient capacity, stale roots and ambiguous chronology are blocked.
No FIFO or weighted-average company policy is assumed.

The independent finance actor must supply an actual company authorization
reference; a reference is an operator attestation, not an ApprovalEngine
decision. Original records remain immutable; changed acquisition truth
invalidates derived availability, not historical audit records. No warehouse
movement or GL journal is created by this migration.

Database and synthetic transfer-chain tests are added. Native API/actions,
purchase/custody full-path tests, consumption GL posting, multi-layer costing
policy, adjustments, reversals/corrections, and final closing valuation remain
separate work. No production activation.

## Native and server integration
The existing stock-cost tab now exposes current single-source carrying
allocations and stale-root exceptions. The authorized finance operator can
request the exact candidate, view quantity, cost and original source,
supply a real company approval reference and record an immutable allocation.
The separate action is default-OFF (HILTECH_FINANCE_STOCK_COST_FLOW_ENABLED),
requires the existing AP/AR reporting and AP posting authorities, an independent
actor and recent reauthentication. Idempotency retains the same request on
an uncertain result while the screen remains mounted. No automated approval
or financial posting is claimed; recovery after process loss, full native
visual/UAT, multi-layer policy, stock adjustments and consumption posting
remain open.
