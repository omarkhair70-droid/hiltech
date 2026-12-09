# Financing source contract — Financial Core

A company-approved financing agreement is setup, not a receipt or a journal.
The same Company Settings authority, recent reauthentication, idempotent command
and audit contract as other financial configuration is used. No new permissions
are automatically granted.

Source classifications:
- OWNER_CAPITAL: approved EQUITY account.
- OWNER_LOAN: approved OTHER_LIABILITY account.
- EXTERNAL_LOAN: approved OTHER_LIABILITY account.

Each immutable source requires a company-attested authorization reference,
unique agreement reference, funder name/reference, currency, positive exact
authorized amount, and an eligible company chart account. The registered
amount is an agreed ceiling, not paid-in capital, bank balance, or loan
principal outstanding. No production funder, amount, interest rate or maturity
date is assumed. The funding agreement reference is not a bank account number.

The existing native financial setup surface lists and registers these sources.
The service validates account eligibility and database triggers enforce scope,
classification and immutability. Creation does not create an AP/AR record,
expense, bank movement or ledger journal.

Follow-up: independently reviewed confirmed financing receipts, shared bank
allocation capacity, separate principal repayments and GL posting against
the approved source; historical loan schedules and cash handling require
their own source contracts. Do not report a live balance until these flows
are integrated and verified.

## V0150: recorded bank receipts and ledger projection

The immutable proposal/receipt tables require an exact independently approved
receipt, verified restricted financing proof, an imported same-currency bank
credit after cutover, and both agreement and shared bank capacity. The
existing reconciliation signature includes financing receipts, with no late
matches to signed statements. The normal settlement journal posts the
approved bank asset debit and the source's equity or loan liability credit.
The accounting desk classifies these posted movements as FINANCING, not
revenue. Setup exposes separate recorded, posted and remaining agreement
amounts; these are not the loan principal outstanding.

The receipt preparation, evidence upload target, approval subject resolver
and native signed-recording controls are still follow-up work; the database
contract is not an operational receipt entry workflow yet. Loan repayments,
historical loan schedules, cash receipts and corrections are not implemented
by this migration.

## V0151: receipt preparation, approval and private evidence API

The pre-upload draft freezes the financing source, actual bank line, amount,
currency and preparer. The existing canonical Evidence lifecycle reserves,
verifies and serves a restricted PDF/PNG/JPEG against that exact draft.
Preparation requires finalized evidence uploaded by the preparer, rechecks
the actual bank statement, available source and bank capacity, and derives
the approval version from immutable source fingerprints, bank evidence,
receipt proof and the current company reviewer binding. The operator records
only the approved exact proposal and cannot be the preparer. Recheck the source
and bank under locks at record time; no new money transfer.

The existing cash-allocation operational responsibilities and configured
review policy are reused, and the financing-specific gate defaults OFF
(`hiltech.finance.financing-receipt.enabled`). No new authority or policy is
automatically created. The native selection, attachment and completion UI
must still be wired to these endpoints and verified before activation. Loan
repayments, opening schedules and correction handling remain out of scope.

## Native receipt preparation and completion

The existing Finance Review workspace exposes a financing receipt tab only
when the source-owned preparer endpoint confirms access. It selects existing
financing agreements and eligible bank credits from paged company records,
resumes the preparer's last 100 saved receipts, uses the shared Android and
Desktop document picker and canonical signed upload, and requests independent
review of the finalized proof. No manual UUID entry or balance editing is
needed for new receipt preparation. The daily accounting completion queue
uses the existing exact-source reread and idempotent recording contract.
Posting remains a separate action in the settlement ledger.

The financing gate remains OFF. Reviewers still need a dedicated source-detail
and protected-document decision surface; the generic Inbox currently does
not expose a financing-specific decision UI. End-to-end approval, recovery
after process loss, and real-device visual verification remain release gates.

## V0152: assigned review and decision

Financing requests in the existing Inbox use the current assigned-approval
authorization and exact subject fingerprint. The reviewer can save the
restricted PDF/image after the server verifies its actual byte length and
SHA-256. The same native document export checks the digest on the device.
Approval requires a source-bound verified delivery record for the same
reviewer and request version even through the generic decision API. Delivery
does not prove human inspection: the UI separately asks the reviewer to
confirm that the agreement, bank movement, amount and proof were inspected.
The standard approval decision endpoint retains recent authentication and
idempotency. A rejected receipt requires a reason. The current reviewer can
recover their recorded decision from the original approval reference.
The financing bank picker calculates remaining capacity directly from the
shared bank usage view rather than an unrelated exception projection.
The financing receipt gate remains off pending full integration and visual
verification; no new company permission, reviewer or live transfer is created.

## V0153: principal repayments and loan balances

The existing financing movement tables carry an immutable RECEIPT or
PRINCIPAL_REPAY action. Historical receipt rows default to RECEIPT.
Repayments may only use owner/external loans, a real imported debit of
the same currency and an independently approved exact proposal matching
its draft. Capacity is limited to principal actually posted (receipts
booked no later than the debit) minus all recorded repayments, including
unposted ones. Repayment does not restore the agreement draw limit.
Shared reconciliation includes repayment separately. The settlement ledger
debits loan liability and credits bank asset; cash flow classifies this as
a financing outflow, not an operating expense. The balance view separates
recorded and posted repayments, posted principal outstanding and repayable
principal. The mixed-bank PostgreSQL contract exercises partial and full
repayment and rejection of wrong account, excess and wrong-direction
movements. The existing native ledger and accounting report recognize the
new source. Repayment preparation/approval selection and register display
still require the application-layer follow-up; the feature is not activated.
Interest, fees, capital withdrawals, revolving limits, historical loan
opening schedules and physical-cash repayments are separate contracts.

### V0153 native movement workflow

The existing financing workspace now selects receipt or principal repayment,
and selects only loans with posted principal remaining for the repayment
action. Bank choices are same-currency debits with remaining shared
capacity, further bounded by posted principal available for the booking
date. The exact action is persisted in the draft/proposal/record and included
in the repayment review fingerprint. Existing receipt fingerprints remain
unchanged. The native review displays the action before the decision; the
completion workspace rechecks the action along with the other source facts.
The financing register shows recorded repayments, posted repayments,
outstanding posted principal and remaining repayable principal for loans.
This completes the application-layer wiring described above, not release
verification. The financing feature remains disabled by default.

## V0154: historical loan principal at ledger cutover

An immutable opening credit schedule associates each old loan's remaining
principal with its approved financing agreement, historical document and
matching company liability account/currency. The schedule must equal the
control-account opening credit, and an agreement cannot appear twice or
overlap already recorded financing movements. Opening principal enters the
existing repayment capacity calculation only after the opening journal is
posted and never creates a financing receipt or cash-flow event.
For historical loans the prior cumulative draw history is not inferred from
the remaining principal: further receipts on that agreement are blocked
until a separate verified draw-history contract exists. A zero remaining
draw capacity here is a restriction, not a claim the contractual limit
is exhausted. Loan opening registration must precede posting the immutable
opening journal; no retroactive fabrication or automatic journal amendment.
The migration and synthetic database contract are included. Native opening
schedule entry and register labelling require the accompanying UI update.

### V0154 native opening and register integration

The existing company opening workspace now selects approved loan agreements
belonging to the selected liability account and currency, records a historical
document date/reference and exact remaining principal, and includes the
individual schedule in the same reviewed immutable opening journal. The
approved loan control accounts require a separate loan schedule, and the
setup register displays opening principal separately from post-cutover
receipts and repayments. Historical draw capacity is shown as blocked
rather than asserted as an exhausted contractual amount. Native and server
validation tests cover exact totals, duplicate agreements and incompatible
schedule types. The API and database remain authoritative; real-device and
release verification are still required.
