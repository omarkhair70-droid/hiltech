# V0163 — period journal integrity and close diagnostics

The existing period-close fingerprint already includes AP, AR, AP reversals, settlement (including stocktake and consumption), payroll and opening journals. This increment checks each journal independently (at least two valid lines, positive equal debit and credit, existing scoped accounts). Opposing invalid journals cannot cancel each other into a passing aggregate. The existing approval subject refuses structurally invalid snapshots; an additional period-locking database trigger rechecks the same integrity, fingerprint and observation before closure. No existing approval or immutable close event is replaced.

The accounting desk's read-only period diagnostic checks the selected period, prior journal integrity, calendar gaps, earlier closures, recorded trial balance, opening coverage, position and treasury classification. A reader lacking existing payroll authority receives only a restricted status. Empty recorded activity and absent opening evidence are review conditions.

The shared Windows and Android accounting desk shows these diagnostics for a selected accounting period. The client validates the organization, period identity and dates and hides the full checklist when the server returns a restricted scope. Diagnostics are read-only and expose the source observation time.

Period-end inventory now replays verified carrying-layer quantities and amounts through the selected period's exclusive UTC cutoff and compares carrying amounts with posted inventory account balances by account and currency. It uses current verified source evidence and includes only accounting entries assigned to the selected or prior periods. Missing or changed sources, unposted cost movements and pool or layer differences require review. An open cutoff, calendar gaps or an empty recorded basis remain unverified. The separate current inventory report still shows a current observation.

The existing close review now has an assigned-reviewer inbox action on both native hosts. It retrieves period dates and the journal count and fingerprint bound to the pending approval version. It records decisions through the existing Approval Engine. Executing the immutable close remains the independently authorized Finance operator's action.

Other subledger evidence, a checklist bound to the approval beyond the posted journal snapshot, and actual device acceptance remain open. These diagnostics do not certify the company close or enable posting.
