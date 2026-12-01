# Supplier payment correction boundary — draft

V0173 records approved manual instructions and matches debit allocations. The V0174 projection preserves the voided allocation evidence and its separately posted BANK_VOID GL reversal, scoped to the original instruction and payable. A void is not a verified external bank return. A payment instruction with a voided allocation is shown as requiring correction review rather than silently falling back to an ordinary unpaid state. The database serializes with the same AP journal lock and prevents new payment instructions and non-cancellation events on that payable while this discrepancy remains. Handoff also requires a still-approved company bank account.

The shared native UI distinguishes voided allocation and posted reversal totals. No money is moved by this change. The hold is deliberately fail-closed: a verified bank-credit return, partial return allocation, independent resolution/release contract and exact company lifecycle acceptance are still outstanding. No automatic retry or refund is inferred from an allocation void.

The preflight tests now assert the V0173 authorized scope blocker and add positive/negative scope, balance and correction gating. CI verification is required on the exact new HEAD.
