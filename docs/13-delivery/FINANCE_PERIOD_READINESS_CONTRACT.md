# V0163 — period journal integrity and close diagnostics

The existing period-close fingerprint already includes AP, AR, AP reversals, settlement (including stocktake and consumption), payroll and opening journals. This increment checks each journal independently (at least two valid lines, positive equal debit and credit, existing scoped accounts). Opposing invalid journals cannot cancel each other into a passing aggregate. The existing approval subject refuses structurally invalid snapshots; an additional period-locking database trigger rechecks the same integrity, fingerprint and observation before closure. No existing approval or immutable close event is replaced.

The accounting desk's read-only period diagnostic checks the selected period, prior journal integrity, calendar gaps, earlier closures, recorded trial balance, opening coverage, position and treasury classification. A reader lacking existing payroll authority receives only a restricted status. Empty recorded activity and absent opening evidence are review conditions.

The shared Windows and Android accounting desk shows these diagnostics for a selected accounting period. The client validates the organization, period identity and dates and hides the full checklist when the server returns a restricted scope. Diagnostics are read-only and expose the source observation time.

Period-end inventory now replays verified carrying-layer quantities and amounts through the selected period's exclusive UTC cutoff and compares carrying amounts with posted inventory account balances by account and currency. It uses current verified source evidence and includes only accounting entries assigned to the selected or prior periods. Missing or changed sources, unposted cost movements and pool or layer differences require review. An open cutoff, calendar gaps or an empty recorded basis remain unverified. The separate current inventory report still shows a current observation.

Other subledger evidence, the approval-bound close checklist and actual device acceptance remain open. These diagnostics do not certify the company close or enable posting.
