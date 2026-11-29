# V0157 — reviewed project consumption accounting

The existing physical CONSUME event and a current V0156 carrying allocation
are prerequisites. The immutable proposal binds movement, cost flow, exact
project/site/work order, full amount/currency, inventory credit, one approved
expense debit, open accounting period, company treatment reference and
approval subject version/policy. Transfer, issue and return are not expenses.

The existing settlement journal recognizes STOCK_CONSUMPTION only after an
exact approved proposal. Database guard requires separate preparer, reviewer
and posting actor and current approval policy. Direct posting is restricted to
the open period that includes consumption; historical/closed-period adjustment,
capitalization/WIP, split expenses and corrections are not silently inferred.
No bank or new physical movement is created. The existing general ledger,
trial balance scope and period close include the same posted journal; the
project view retains actual immutable project cost, including an exception
indicator if the original source changes. Supplier acquisition reversal with
carrying descendants is blocked pending explicit cost correction.

This is the database and existing posting/reporting contract; preparing the
proposal, requesting/reviewing it in the canonical approval engine, native
screen actions and complete physical-consumption fixture remain required.
The new stock-consumption authorization route is not enabled or configured.
The test covers rejection of a transfer as a consumption source and the
exact new settlement source pair. No deployment or live accounting action.

## Server integration

The scoped service prepares the exact proposal from the authoritative cost
basis, obtains the current real SINGLE review binding from an explicitly
configured policy, and requests the standard approval engine with no bypass.
The exact source version includes the amount, physical context, selected
expense account, period, treatment reference and current policy/authority
binding. Only an actually assigned reviewer can read the review detail.
The existing posting service revalidates the current proposal and operator
authority before inserting the journal. Route configuration is deliberately
blank/default-OFF. One proposal per movement is supported; a rejected or
stale proposal requires an explicit correction/reproposal contract, not
overwriting audit history. Native prepare/review actions remain to wire.

## Native integration and posted status

The existing stock-cost panel now reads exact consumption candidates, offers
approved expense accounts, obtains a company treatment reference, and
persists the proposal and actual review request. Windows and Android use
the same native component. The currently assigned reviewer sees the actual
source amount, project/site/work references, debit, credit and treatment in
Inbox and decides via the existing approval API; approval itself never
posts. The independent posting queue remains the final action. The stock
coverage read model distinguishes allocated cost from a posted consumption
journal and retains the posted journal reference even if source truth later
changes. Project and work references are currently identifiers, not a
polished linked project detail. Screen-local retry preserves the operation
ID during the mounted session; process-loss decision recovery, full
consumption-to-post positive integration scenario, live policy assignment,
actual CI and device visual tests remain release gates.

## Authorization regression repair
The stock-consumption-only preparer and operator configuration keys are not in the closed operational responsibility catalog. They now require explicit current company authority bindings AND the existing AP prepare/post responsibility. Blank/missing bindings fail closed, without invoking the catalog with an unknown property. The settlement queue uses the same gate. No new company role or grant is implicitly installed. Tests cover disabled/unconfigured routes, missing and cross-organization bindings, and the independent canonical AP grant.
