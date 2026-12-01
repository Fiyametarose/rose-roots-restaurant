# Order tracking and visit completion

Accepted orders display `#` followed by the existing PostgreSQL order sequence. The sequence is unique across orders and visits. Order UUIDs remain the identifiers for API requests. Dine-In uses the existing table label, and Takeaway retains its pickup reference.

The Manager cash queue includes the service mode, table or pickup reference, and each payable order number included in the pending payment. The Manager should review those details and confirm cash only after collection.

After service, open Payment and Receipt from My Bill. Once the server verifies full settlement and the required handoff, it closes the visit automatically. Dismiss the verified receipt to return to Welcome. An interrupted acknowledgement can be retried. An empty visit can switch service modes after draft discard is confirmed.

## Deployment

1. Build the server and both Windows distributions from the same revision with Java 21. Retain the current server and client packages.
2. Back up PostgreSQL and verify the restore. Rehearse Flyway V28 on that copy and verify historical orders, receipts and Manager sign-in.
3. During a maintenance window, stop application writes and upgrade the server first. V28 adds the pickup sequence, explicit Waiter permissions, and an automatic closure audit linked to the verified payment. Existing records and pickup references remain valid.
4. Update the Customer and Kitchen/Manager modules using the existing per-device installation procedure. Retain each device's protected credentials, trust store, shortcuts and backend URL.
5. Verify trusted HTTPS and matching references across Customer, Kitchen and Manager. Check a Dine-In visit and a Takeaway visit using explicitly designated acceptance data. Verify cash, handoff, receipt and automatic visit closure before reopening normal operations.

An expired visit with accepted orders can be resumed in its original mode for settlement and closure. Historical receipt recovery after closure requires a Manager-authorized code. The separate V26 showcase provisioning and photography tools are outside this rollout.

## Three-PC V28 acceptance

- Server PC: verify a V27 backup by restoring it to an isolated PostgreSQL 17 instance. Rehearse V28 and compare historical visit, order, payment, receipt and authorization records. Retain the V27 backend and client packages.
- Kitchen/Manager PC: select a Waiter with both table assignments and Takeaway permission. Verify service for an assigned table and collection for a short pickup reference, then verify rejection for an unauthorized table and an off-duty Waiter. Check the persisted actor in handoff history.
- Customer PC: order at the assigned table, confirm cash initiation waits for service, then confirm actual cash collection as an authorized Waiter, Supervisor, or Manager. Verify the receipt and return to Welcome. Open a new visit and verify isolation. Repeat for Takeaway, checking the pickup code on all screens.
- Simulate a disconnected Customer and a retried Manager confirmation on isolated data. Verify one payment, one receipt and one closure. Test a previously paid visit whose final handoff happens after upgrade.
- Before traffic resumes, rollback means stopping V28 and restoring the verified V27 backup before using V27 packages. If V28 accepted new transactions, preserve those records and plan recovery before restoring an older backup.
