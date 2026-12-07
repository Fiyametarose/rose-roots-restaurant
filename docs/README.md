# Documentation

## Start here

- [Project overview](../README.md), [architecture](architecture.md), [development and verification](development.md), and [contributing](../CONTRIBUTING.md)

## Engineering guides and contracts

- Ordering and item changes — [Ordering API](ordering-api-v1.openapi.json), [accepted-item changes](accepted-item-changes.md), [wait estimates](dynamic-wait-estimates.md), and [dish preparation configuration](dish-preparation.md)
- Staff operations — [Workstations](kitchen-workstations.md), [staff lifecycle](staff-lifecycle.md), [Chef preparation](chef-preparation.md), [Chef shifts and station configuration](chef-shifts.md), [shifts and Assistance ownership](staff-duty-v24.md), and [Waiter handoff](waiter-handoff.md)
- Cash settlement — [Payment API](payment-settlement-v1.openapi.json), [payment rules](payment-settlement-v1.md), and [Customer cash checkout](customer-cash-payments.md)
- Catalog publication — [Catalog publication design](catalog-publication.md)

The payment guides above describe the cash contract. See the [current payment overview](../README.md#payments-and-receipts) for the optional M-Pesa sandbox workflow.

## Verification, deployment and recovery

- [Connected desktop evidence](connected-desktop-verification.md) and [JavaFX UI audit](javafx-ui-audit.md)
- [Windows showcase setup](showcase-windows.md), [showcase provisioning](showcase-provisioning.md), [showcase photography](showcase-photography.md)

## Application screenshots

The [Manager catalog capture](phase2c-screenshots/populated-menu-management.png) in the main README comes from an earlier Windows build with fixture data. Images linked from the records below show the application at the time of those records.

Current-release captures are still needed for Customer menu and checkout, the Chef station board and allergy hold, Waiter handoff, Supervisor prioritization, Manager settlement and reporting, and the three-column pickup display. Capture these with disposable fixtures and redact terminal credentials, personal details, pickup proof, and receipt recovery codes.

## Historical project records

These records describe decisions, screenshots and capabilities at their original phase. Use the current guides above for commands and deployment. The [V25](v25-windows-rollout.md) and [V26](v26-windows-rollout.md) rollout procedures are retained for historical recovery reference.

- [Admin Phase 1](admin-phase-1.md), [catalog Phase 2A](admin-phase-2a.md), [image editing Phase 2B](admin-phase-2b.md), [catalog import Phase 2C](admin-phase-2c.md), [orders Phase 3A](admin-phase-3a.md), [reviews Phase 3B](admin-phase-3b.md) and [branding Phase 4A](admin-phase-4a.md)
- [Customer UI plan](customer-interface-plan.md), [Customer REST handoff](customer-phase-4c2b-rest.md), [payment proposal](customer-task7-payments-contract-proposal.md), [Customer review evidence](customer-v10-review-verification.md), and [reviews proposal](reviews-contract-proposal.md)
- [Integration decisions](joint-integration-decision-summary.md), [first ordering backend](ordering-backend-4c2a.md), [Kitchen contract review](kitchen-phase4b-customer-contract-review.md), and [parallel development](parallel-development.md)
- [Ordering v1 notes](ordering-integration-v1.md), [draft 2 handoff](ordering-draft-2-handoff.md), [confirmation](customer-order-confirmation.md), [tracking](customer-order-tracking.md), [Assistance proposal](customer-assistance.md), and [Task 7 Customer handoff](customer-task7-integration-handoff.md)
- Kitchen contract records — [approval](../kitchen-app/docs/phase-4b-kitchen-approval.md), [proposal](../kitchen-app/docs/phase-4b-kitchen-contract-proposal.md), and [change summary](../kitchen-app/docs/phase-4b-contract-change-summary.md)
- [Historical database operations](database-environment.md), [two-PC demonstration](two-pc-demonstration.md), [two-PC Windows guide](two-pc-windows-demo.md), and [Kitchen two-PC notes](../kitchen-app/docs/two-pc-deployment.md)
