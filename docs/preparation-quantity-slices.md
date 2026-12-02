# Preparation quantities and mixed stations

The first slice preserves accepted line IDs, station snapshots, quantities, handoff thresholds and pricing. Independently owned lines can progress at different stations. Customer shows partial progress across lines. Kitchen Details counts units, excluding cancelled items. A held line cannot receive an assignment or be reassigned. A Chef can still release a pre-existing unstarted assignment on a held line.

V32 adds a separate allocation record below the accepted line. The REST paths are relative to `/api/v1`.

| Method and path | Request and access |
| --- | --- |
| `GET /kitchen/items/{item}/allocations` | A personally authenticated Chef sees their allocations. A personal Supervisor sees all allocations for the restaurant's item. |
| `POST /kitchen/items/{item}/allocations` | A personal Chef claims `quantity` using the current item `expectedVersion`. The response is the updated ticket. |
| `PATCH /kitchen/items/{item}/allocations/{allocation}` | Send `action` and the allocation's `expectedVersion`. Owners can send `STARTED`, `READY` or `RELEASED`. A personal Supervisor can send `REASSIGNED` with `chefId` and a nonblank `reason`. The response is the updated ticket. |

Updates serialize on the existing order lock. Stale versions return `VERSION_CONFLICT`. Claims exceeding the available quantity return `QUANTITY_UNAVAILABLE`. Legacy whole-line mutations on allocation-managed items return `ALLOCATION_REQUIRED`. Claim, start, ready and transfer enforce current station eligibility and the allergy hold. Release applies to unstarted work. Transfer keeps the original start timestamp. Customer edits or cancellations of a still-unstarted line release its allocations in the same transaction.

Order lines optionally carry `quantityProgress` with `allocated`, `preparing`, `ready`, `handedOff`, `available` and `outstanding` counts. `pricing.quantity` remains the purchased quantity. `ready` counts units not yet handed off; `handedOff` counts served Dine-in or collected Takeaway units; `outstanding` excludes both. The Customer and Waiter projections omit individual allocation identities.

An authorized, on-duty Waiter may hand off any cleared READY units while other units are still being prepared. Only those ready quantities transition to SERVED or COLLECTED; unfinished units retain their allocations and preparation state. The order and visit remain active until all non-cancelled lines are ready and then handed off. The final order-level handoff record remains the gate for whole-visit settlement, receipts and review eligibility; this does not create multiple bills or change charge allocation.

The estimator divides linear workload snapshots into unclaimed one-unit jobs and assigned allocations. Work already started uses its recorded start time and occupies its assigned Chef and station until the remaining work completes. Completed units leave the queue. Profile workloads explicitly scale per unit, so this division uses the accepted snapshot. Missing durations, inconsistent snapshots and unavailable staff or station capacity produce an unavailable estimate. There is no configured batch-capacity field. The existing wait-estimate endpoints and expiry behavior are retained.
