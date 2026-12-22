# Supplier payment returns and matching corrections

V0173 records approved payment instructions and confirms matched bank debits.
V0174 preserves the source allocation and the separately posted BANK_VOID
ledger reversal. An allocation void requires correction review. New payment
instructions on the affected payable remain on hold while the discrepancy
remains. Handoff requires an approved company bank account.

V0184 records verified full or partial supplier payment returns against an
actual bank credit, the original payment journal and the original payable.
An independent approval precedes recording. Posting adds the exact bank and
payable journal lines and reopens the affected portion of the payable.

V0190 corrects an approved return match by appending a separate entry linked
to the original return. The correction rechecks the bank evidence, available
unreserved payable, uncorrected return amount and open posting period. Bank
and payable balances, close evidence and the journal register reflect both
entries. The original bank evidence remains available for reconciliation.

The covered paths record evidence and accounting entries. Supplier refunds
owed to HILTECH and reversal of posted supplier credit notes have separate
source and accounting requirements. Company signing authority and the
operational journey require acceptance in the intended environment.
