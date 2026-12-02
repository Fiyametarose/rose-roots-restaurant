# Connected Customer and Kitchen/Admin walkthrough

Use Java 21, disposable PostgreSQL 17 and both packaged Windows clients from the same revision. Use the installed Customer terminal and Kitchen workstation credentials. Chefs, Supervisors and Waiters sign in with their own passwords in Kitchen. Managers use the separate Manager workspace. Follow the [three-PC deployment guide](showcase-windows.md) for release packaging, provisioning and physical acceptance.

1. Start the installed Customer and Kitchen shortcuts against the same trusted HTTPS origin. See [Windows showcase setup and startup](showcase-windows.md). Confirm Customer displays the provisioned table and Kitchen shows Server connected. Use personal staff sign-in for preparation and handoff.
2. Add a dish with priced options, edit the cart line and quantity, and confirm the automatic restaurant quote. Verify known ingredient and known selected-option allergy conflicts block the affected configurations. Submit a valid order without allergies and record its order ID. Confirm automatic Kitchen discovery and Customer readback of PREPARING and READY. Confirm the order remains in Handoff until staff explicitly marks it Served.
3. Start another round in the same visit. Confirm the cart is empty before adding new lines. Submit one ordinary line and two lines that disclose an allergy without a known ingredient conflict. Advance the ordinary line while the others are held. Approve one held item and decline the other with a reason. Confirm the approved item can advance, the declined item remains visible in history, and the payable bill includes both rounds minus the declined amount.
4. Submit every Assistance request type offered by Customer. Confirm automatic Kitchen discovery and match request IDs. Follow one request from Submitted through Acknowledged, In progress, and Completed, checking Customer after each action.
5. Before any item is served or collected, verify review submission is unavailable in a fresh visit even when food is READY. After handoff, open Customer Orders and send a 1-star food review with a distinctive comment. Verify Customer acknowledgment, persistence after reopening Orders, and duplicate prevention. Confirm the same feedback appears in connected Kitchen Reviews and in Manager analytics. Sign in to Admin separately, save a follow-up, reopen it, and confirm that Kitchen cannot read the private follow-up. On a new eligible visit, skip the review and confirm no review or rating is created.
6. Start or switch to a different authorized visit. Confirm orders, bill, Assistance, review drafts, and review acknowledgment from the prior visit do not appear there. Record revision, scenario, timestamps, and IDs where available. Keep desktop and PostgreSQL evidence distinct from REST fixture evidence.

## Staff operations

1. In Manager **Staff & Security**, create a Chef and a Kitchen Supervisor. Set their personal staff passwords. Active, individually signed-in Chefs can review allergies.
2. In Manager **Kitchen Configuration**, assign the Chef to a station, set that station's parallel slots, and start the Chef's shift. Confirm the server reports one assigned and available Chef. Use Add Dish or Edit Dish to save the preparation station and durations for a catalog item and submit another round containing that item. Verify the line appears in the selected Kitchen station. Existing orders retain their original routing.
3. Mark and remove both Rush and Delayed from the connected Supervisor Priority Queue and from the Manager's Order priority tab. Enter a reason for each change. Verify an ordinary Chef cannot make these changes and a Rush order still cannot start a held item.
4. Open **History & Sync** after explicit service or pickup. Find the same order UUID, final state, and recorded handoff time. Check that disabled managed staff credentials and Manager sessions lose access on their next server request.

## Normal Takeaway cash checkout (V40)

Only newly opened server-confirmed Takeaway visits use the payment-first flow. Existing visits retain their original workflow.

- Use Order Review to start or resume the same cash checkout. The terminal calls POST or GET on /api/v1/sessions/{id}/takeaway-checkout over HTTPS. Staff use the existing cash queue and see the pickup reference and original amount. Kitchen sees the order only after acceptance and settlement both commit.
- If a checkout shows recorded cash without acceptance, retry admission from the staff cash queue using the saved tender. The retry does not take cash again. Catalog or allergy conflicts still block admission and leave the recorded payment visible for reconciliation.
- The owning terminal displays the private PIN and receipt proof only for the accepted and paid order. Use Start New Customer in that payment dialog to release the terminal through POST /api/v1/sessions/{id}/takeaway-checkout/release. Releasing the tablet does not record pickup.
- From the READY Waiter card, enter the PIN, or select Forgot PIN and enter the private receipt proof. The COLLECTED request includes the proof and expected order version. A public pickup number is insufficient. Staff should hand over the order after the server confirms collection.
- An allergy decline or an authorized unavailable-item rejection creates the exact item refund owed. Staff Cash Payments and Manager Orders & Payments show the refund. Confirm only after actually returning that amount. The original receipt remains immutable.

Still verify this flow in the packaged Windows interfaces, including the four Customer locales, compact-window layout, the audible READY announcement, and interrupting the tablet connection before and after release.
