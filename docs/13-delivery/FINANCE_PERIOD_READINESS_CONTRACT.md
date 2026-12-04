# V0163 — period journal integrity and close diagnostics

The existing period-close fingerprint already includes AP, AR, AP reversals, settlement (including stocktake and consumption), payroll and opening journals. This increment checks each journal independently (at least two valid lines, positive equal debit and credit, existing scoped accounts). Opposing invalid journals cannot cancel each other into a passing aggregate. The existing approval subject refuses structurally invalid snapshots; an additional period-locking database trigger rechecks the same integrity, fingerprint and observation before closure. No existing approval or immutable close event is replaced.

The accounting desk's read-only period diagnostic checks the selected period, prior journal integrity, calendar gaps, earlier closures, recorded trial balance, opening coverage, position and treasury classification. A reader lacking existing payroll authority receives only a restricted status. Empty recorded activity and absent opening evidence are review conditions.

The shared Windows and Android accounting desk shows these diagnostics for a selected accounting period. The client validates the organization, period identity and dates and hides the full checklist when the server returns a restricted scope. Diagnostics are read-only and expose the source observation time.

Period-end inventory now replays verified carrying-layer quantities and amounts through the selected period's exclusive UTC cutoff and compares carrying amounts with posted inventory account balances by account and currency. It uses current verified source evidence and includes only accounting entries assigned to the selected or prior periods. Missing or changed sources, unposted cost movements and pool or layer differences require review. An open cutoff, calendar gaps or an empty recorded basis remain unverified. The separate current inventory report still shows a current observation.

The existing close review now has an assigned-reviewer inbox action on both native hosts. It retrieves period dates and the journal count and fingerprint bound to the pending approval version. It records decisions through the existing Approval Engine. Executing the immutable close remains the independently authorized Finance operator's action.

V0164 compares recorded supplier/customer obligations and settlement, treasury, employee and payroll events with the selected and earlier fiscal periods. Missing, mismatched and overallocated recognized sources appear as review exceptions. An empty recorded basis stays unverified. Bank statement coverage, employee and historical opening completeness, company policies, controlled sign-off and device acceptance require separate evidence.

The close subject binds the current and prior ledger snapshots, reconciliation evidence, checklist values, policy version and assigned reviewer authority. A newly prepared approval becomes stale when any of those inputs change. Reviewers can see the checklist associated with the pending request, and the close event retains its checklist fingerprint. The company-close certification status and existing feature gates remain authoritative.

Treasury close checks compare mapped GL balances with uniquely matched internally signed bank statements ending on the closing date and witnessed cash counts on that date. A cash count must cover the last voucher movement through the UTC cutoff. Missing or stale evidence requires review. A demonstrated balance difference blocks close preparation.

The supplier and customer control-account checks compare cumulative recorded obligations, opening items, reversals and posted settlements with GL closing balances for each control account and currency. The expected balance follows the exact approved original posting proposal or historical opening schedule. A missing source-to-account link or a nonzero difference blocks closing, including differences on separate accounts that sum to zero in the same currency. An empty recorded basis remains unverified.

The authorized accounting desk lists the affected account code, currency,
expected balance, posted balance and signed difference for each exception
shown. An obligation without a valid account link shows the source amount and
leaves the posted balance and difference unavailable. The checklist counts all
exceptions and displays up to 25 per control check. The diagnostic uses the
same full-posted-scope access as the existing readiness report. The desk shows
blocking checks first, then checks that need review. Approval
decisions continue to use their existing bound checklist.
