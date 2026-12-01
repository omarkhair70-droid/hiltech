# HIL-039 supplier response — draft

V0177 records append-only documented supplier responses against the existing physical dispatch. Split quantity responses (replacement promised, credit promised, refused) cannot exceed dispatch quantity and are serialized on the dispatch row. A supplier document line cannot be reused for another response in the company. The native receipt screen exposes partial and full response coverage, distinct from physical replacement or financial credit.

This is not the complete supplier credit/return lifecycle. No stock or accounting journal is created by a response. Independent response correction, evidence binary and verification, actual replacement intake, approved credit note, carrying-cost and AP/GL reconciliation, and populated integration/role/device tests remain executable work. No production deployment. V0176 database CI hit Maven HTTP 429 before executing tests; do not interpret the other nine checks as database acceptance.
