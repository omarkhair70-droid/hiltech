# Financial Core — inventory cost coverage (V0155)

## Existing authority

The physical stock ledger is the only quantity authority. Opening carrying
values are already posted in the opening journal (V0137). A verified supplier
invoice is already recognized by AP posting (V0081); AP reversal is append-only
(V0083). This increment never posts that purchase a second time.

## Acquisition basis

The read projection maps the exact current full matched single-stock invoice
and unreversed AP journal to the accepted, closed PO receipt movements.
There must be a single invoice for the PO and exactly one posted inventory
debit account, with no other debit except recoverable tax. Incompatible,
partial, reversed, unverified, mixed-account and ambiguous sources remain
unresolved. Recoverable tax is not included in the carrying value; the amount
is the actual approved inventory debit, not a PO price or gross invoice guess.

Multiple exact deliveries of the same item and unit are apportioned by actual
received quantity, using cumulative six-decimal rounding in occurrence/UUID
order. The sum must equal the posted inventory debit exactly and all resulting
shares must be positive. This allocates a single already-approved homogeneous
purchase amount; it is not a choice of FIFO or weighted-average cost flow.

## Operator surface

The existing Accounting Desk has a source-authorized stock cost tab for both
native platforms. It reports current physical movement coverage, quantity,
locations, known carrying input and source reference, with an explicit
unresolved state for missing amounts. The scoped API is read-only, no-store,
paged, and uses the existing AP/AR and ledger report authorities. It creates
no company policy, transaction, physical movement or extra journal.

## Remaining

Cost-flow policy and auditable layer allocations across transfer, custody
issue/return, consumption and stocktake adjustment remain separate. Mixed or
partial invoices, non-PO receipts, acquisition reversals and resulting
adjustments require explicit treatment. This report is not an inventory
closing valuation, project-cost ledger, or new company-wide trial balance.
The mixed-bank PostgreSQL test covers opening provenance, null unresolved
costs, and exact allocation arithmetic; full purchase-to-stock fixture and
actual device visual/UAT remain verification gates.
