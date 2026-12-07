# Architecture

```mermaid
flowchart LR
    C["Customer JavaFX"] <-->|"HTTPS REST and polling"| API["Spring Boot REST API"]
    K["Kitchen and Manager JavaFX"] <-->|"HTTPS REST and polling"| API
    API <-->|"Transactions via JDBC and JPA"| DB[("PostgreSQL 17")]
```

Both desktop applications connect to one backend over HTTPS. The standalone pickup display polls a read-only public endpoint. PostgreSQL holds authoritative restaurant state, and desktop clients access it through the API.

## Code map

| Project | Where to start |
| --- | --- |
| Customer | `com.roseroots.customer.app` assembles the application. Navigation selects screens, `components` contains reusable JavaFX controls, `models` and `state` describe the client workflow, and `services.api` and `services.mock` supply connected and local implementations. Locale bundles, images and CSS live in Customer resources. |
| Kitchen and Manager | `com.roseroots.kitchen.app` assembles the workstation and manages personal sign-in and duty. `screens`, `components` and `model` render Kitchen state. `service.http` handles the authenticated Kitchen API. `com.roseroots.admin` contains the protected Manager workspace and Admin API client. |
| Server | `com.roseroots.server.ordering` handles Customer and Kitchen REST operations, identity scopes, visits, quotes, preparation, Assistance, settlement and feedback. `catalog` owns menu data and publication, `admin` contains Manager endpoints and security, and `settings` manages restaurant branding. Flyway SQL is under `server/src/main/resources/db/migration`. |

The desktop projects share JavaFX dependency configuration in `gradle/javafx-desktop.gradle`. Kitchen packages the Customer component stylesheet at `styles/components.css`. Server packages the Customer rose mark at `branding/rose-mark.png`. These are build-time resource copies and introduce no runtime dependency on the Customer app.

## Requests and state changes

- **Identity.** A provisioned Customer terminal uses a revocable bearer credential scoped to its restaurant and terminal. Visits and receipts are scoped server-side. A shared Kitchen workstation has restricted board access. Personal staff sessions authorize role-specific mutations. Manager uses the existing protected session and CSRF checks.
- **Order.** The server validates availability, selected options and allergens, calculates a price quote and accepts the order transactionally with price and preparation snapshots. Submission retries are idempotent. Eligible accepted-item amendments use versions and preserve history and unaffected snapshots.
- **Prepare and serve.** A qualified on-duty Chef claims items and advances RECEIVED → PREPARING → READY. Allergy review and station restrictions are enforced server-side. The Waiter explicitly records SERVED or COLLECTED. Supervisors manage audited priority changes and reassignment.
- **Settle.** A visit can include multiple order rounds. The bill and its version govern payment attempts. Authorized staff confirm cash. Optional Daraja sandbox attempts reconcile provider status before settlement. Verified settlement produces an immutable receipt. Cash receipt recovery is visit-scoped or authorized for one receipt by a Manager.
- **Review.** Actual handoff establishes eligibility. Dish and restaurant feedback are persisted under their applicable rules. Kitchen sees relevant food feedback and Managers see authorized reporting and follow-up.

Clients refresh authoritative state through HTTPS REST polling. Screens reconcile versions on refresh and reconnect after a transient failure. PostgreSQL supplies durable state across restarts. Flyway applies versioned migrations on startup through V43. Add schema changes as reviewed migrations and rehearse upgrades with restored or disposable data.

Read the [documentation index](README.md) for wire contracts, focused workflow guides and historical decisions.

## Order and settlement workflows

~~~mermaid
flowchart TD
    quote["Server-priced quote and allergy checks"] --> mode{"Service type"}
    mode -->|"Dine-in"| tableOrder["Accept order and prepare eligible portions"]
    tableOrder --> serve["Waiter records service of ready portions"]
    serve --> bill["Settle after service and resolved Chef decisions"]
    bill --> finish["Customer finishes after Assistance is resolved"]
    mode -->|"Payment-first takeaway"| checkout["Hold checkout pending verified settlement"]
    checkout --> admit["Admit paid order to the kitchen queue"]
    admit --> prepare["Submitted, Preparing, then Ready to Collect"]
    prepare --> collect["Waiter verifies private pickup proof and records collection"]
    collect --> clear["Remove reference from the public display"]
~~~

The customer may release a paid takeaway terminal while the accepted pickup is still active. Collection remains a separately recorded staff action. Dine-in terminal closure follows the customer's Finish action once the visit is eligible.
