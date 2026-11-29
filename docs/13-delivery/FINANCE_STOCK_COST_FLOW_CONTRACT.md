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
