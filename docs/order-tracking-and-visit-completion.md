# Order tracking and visit completion

Accepted orders display `#` followed by the existing PostgreSQL order sequence. The sequence is unique across orders and visits. Order UUIDs remain the identifiers for API requests. Dine-In uses the existing table label, and Takeaway retains its pickup reference.

The Manager cash queue includes the service mode, table or pickup reference, and each payable order number included in the pending payment. The Manager should review those details and confirm cash only after collection.

Use **My Orders → View My Bill → Finish Visit** after settlement and handoff. The backend checks ownership, bill version, settlement, handoff, unresolved allergy decisions and Assistance. An interrupted close can be retried. An empty visit can switch service modes after the customer confirms any draft discard. A visit with obligations must be resolved before starting another.

## Deployment

1. Build the server and both Windows distributions from the same revision with Java 21. Retain the current server and client packages.
2. Back up PostgreSQL and verify the restore. Rehearse Flyway V27 on that copy and verify historical orders, receipts and Manager sign-in.
3. During a maintenance window, stop application writes and upgrade the server first. V27 extends the visit closure audit to identify an authorized terminal. Existing Manager audit records remain valid.
4. Update the Customer and Kitchen/Manager modules using the existing per-device installation procedure. Retain each device's protected credentials, trust store, shortcuts and backend URL.
5. Verify trusted HTTPS and matching references across Customer, Kitchen and Manager. Check a Dine-In visit and a Takeaway visit using explicitly designated acceptance data. Verify cash, handoff, receipt and Finish Visit before reopening normal operations.

An expired visit with accepted orders can be resumed in its original mode for settlement and closure. Historical receipt recovery after closure requires a Manager-authorized code. The separate V26 showcase provisioning and photography tools are outside this rollout.
