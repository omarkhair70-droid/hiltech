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
