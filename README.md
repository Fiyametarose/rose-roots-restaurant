# Rose & Roots Restaurant Management System

Rose & Roots connects customer self-ordering, kitchen preparation, table service, takeaway collection, and payment settlement through two Windows desktop applications and a shared restaurant backend. Customers and staff see updates from the same order records across separate workstations.

[Architecture](docs/architecture.md) · [Build and run](docs/development.md) · [Windows deployment](docs/showcase-windows.md) · [Documentation](docs/README.md)

## What the system does

| Workspace | Capabilities |
| --- | --- |
| Customer | Browse the localized menu, customize portions, disclose allergies, get server-priced quotes, follow order progress, request Assistance, pay, retrieve receipts, and leave eligible feedback. |
| Kitchen and Chef | Monitor station queues, claim quantities, record preparation and readiness, review allergy holds, and retain an audit trail for preparation decisions. |
| Waiter | Handle assigned Assistance and cash collection, serve ready portions at the table, and verify takeaway collection with a private PIN or receipt proof. |
| Supervisor | Monitor workload and delays, manage audited priority changes, and reassign eligible preparation or Assistance work. |
| Manager | Manage the catalog, translations, branding, team accounts, workstations, tables, terminals, and stations. Review payments, authorize cash receipt recovery, and inspect customer feedback. |

### Dine-in and takeaway

Dine-in supports multiple order rounds on one bill. Portions packaged to go are still served at the table. Customers pay after service, then finish the visit after any outstanding Assistance is resolved. Eligible accepted items can be edited or cancelled before preparation begins.

Payment-first takeaway keeps an unpaid checkout out of the kitchen queue. Settlement admits the order, and a standalone display shows public pickup references under **Submitted**, **Preparing**, and **Ready to Collect**. Verified collection removes the reference. Terminal reset follows server-confirmed release or visit closure.

Customers can disclose allergies and request help during a visit. The server checks declared allergens and selected options, and held items require an authorized Chef decision before preparation. Feedback eligibility follows actual service or collection.

### Payments and receipts

Authorized staff can settle cash payments, and verified settlements produce immutable receipts. Cash works with Daraja disabled. The optional Safaricom Daraja sandbox integration supports M-Pesa prompts and provider-status reconciliation for dine-in and takeaway. Checkout shows the final whole-shilling charge before a prompt. Eligible cash payouts on M-Pesa orders are recorded separately and preserve the original receipt.

Automated tests simulate provider responses. Sandbox configuration and testing are separate from production payment processing. The release verification did not establish live settlement.

## Architecture

~~~mermaid
flowchart LR
    customer["Customer terminal · JavaFX"] -->|"HTTPS REST · terminal credential"| api["Spring Boot REST API"]
    staff["Kitchen, Waiter, Supervisor and Manager · JavaFX"] -->|"HTTPS REST · scoped authentication"| api
    display["Takeaway pickup display · JavaFX"] -->|"HTTPS polling · public references"| api
    api -->|"JDBC and JPA transactions"| database[("PostgreSQL 17")]
    api -->|"Optional sandbox initiation and status query"| provider["Safaricom Daraja sandbox"]
    provider -->|"HTTPS callback via configured relay"| api
~~~

| Module | Stack and responsibility |
| --- | --- |
| [Customer](customer/) | Java 21 and JavaFX 21.0.8. Self-ordering, payment and the standalone pickup display. |
| [Kitchen and Manager](kitchen-app/) | Java 21 and JavaFX 21.0.8. Shared kitchen board and role-specific staff workspaces. |
| [Server](server/) | Spring Boot 4.0.10, PostgreSQL 17 and Flyway. Pricing, authorization, transaction processing, and persistence. |

The clients use authenticated HTTPS requests and polling for shared state. The server checks scoped terminal and workstation credentials, personal staff roles, and Manager session and CSRF protections. Database transactions, version checks, and idempotency protect against conflicting actions and duplicate submissions. Receipt recovery, retry, and reconnect paths reconcile with persisted server state. [Architecture and workflow details](docs/architecture.md)

## Verification

The verified integration baseline passed **250 automated tests with zero failures or skips** on Java 21 and disposable PostgreSQL 17. Flyway applied all **43 migrations** on a fresh database. Upgrade fixtures from V5, V8, and V27 also reached V43. [Verified baseline](https://github.com/Fiyametarose/rose-roots-restaurant/commit/29097ca4b7fdd138b55f33f17534cf0a2f623b3e)

- **Concurrency:** PostgreSQL integration tests cover competing Chef claims, simultaneous Waiter handoffs, replayed cash collection, and duplicate payment requests.
- **Packaged desktop checks:** Recorded Windows runs exercised connected ordering, preparation, assistance, handoff, receipts, and reconnect behavior. The LAN setup supports separate PCs for the Customer terminal, staff workstation, and backend, with an optional pickup-display screen.
- **Workload coverage:** Tests exercise concurrent operations and station wait estimates. The project records no throughput benchmark or production load rating.

See the [desktop verification record](docs/connected-desktop-verification.md) and [acceptance register](docs/manual-testing-register.md) for the scope and limits of individual runs.

## Build and run

Use a Java 21 JDK and Git. The checked-in Gradle 9.8.1 wrapper downloads build dependencies as needed. The packaged desktop target is Windows.

~~~powershell
git clone https://github.com/Fiyametarose/rose-roots-restaurant.git
cd rose-roots-restaurant
.\gradlew.bat build
.\gradlew.bat :customer:installDist :kitchen-app:installDist :server:bootJar
~~~

For a local UI walkthrough, use `:customer:runDemo` and `:kitchen-app:run` with `ROSE_KITCHEN_MODE=local`. For connected execution, start PostgreSQL 17 and the Spring Boot server, then provision clients and configure trusted HTTPS. The full integration suite requires the `ROSE_TEST_DB_*` settings for a disposable database. [Development and verification](docs/development.md) · [Windows setup and launch](docs/showcase-windows.md)

## Application screenshots

![Manager Menu Management in an earlier application build](docs/phase2c-screenshots/populated-menu-management.png)

*Application capture with fixture data from an earlier Manager build. It illustrates catalog management. See [screenshot coverage](docs/README.md#application-screenshots) for the current screens still to capture.*

## Documentation and contributors

- [Documentation index](docs/README.md) for workflow guides, API contracts, deployment, and historical decisions.
- [Contribution guide](CONTRIBUTING.md) for review expectations, testing, and local configuration.
- [Contributors](https://github.com/Fiyametarose/rose-roots-restaurant/graphs/contributors) and [commit history](https://github.com/Fiyametarose/rose-roots-restaurant/commits/main/) for repository attribution.
