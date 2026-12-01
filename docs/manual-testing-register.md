# Consolidated manual testing register

Status is provisional where a workflow has yet to be checked against its full acceptance criteria. Evidence from the local V29 clean export and V30 audit walkthrough is noted where it applies. The deployed installation is outside this register's test scope.

| # | Requirement | Status | Evidence or open check |
|---|---|---|---|
| 1 | Quantity-based Chef claims | Verified | V32 adds versioned Chef allocations and audit history. Java 21 suite passed 195 tests with disposable PostgreSQL 17. HTTPS tests covered 6/5/3 and a single 14-unit claim, competing final claims, stale writes, role, shift and station restrictions, allergy holds and declines, release, transfer of started work and the handoff gate. Packaged run `79559f0f` showed two Chefs splitting a line, Customer and Waiter viewing partial progress, and handoff after all stations finished. |
| 2 | Mixed-station orders | Verified for whole-line jobs | PostgreSQL verified concurrent claims across three stations, cross-station rejection and blocked partial handoff. Windows run `da6c5a9c` showed partial progress in Kitchen and Customer, then Waiter handoff after all stations finished. Per-allocation progress remains in item 1. |
| 3 | Kitchen Configuration clipping | Verified | Each tab now has its own scrollable viewport. Packaged Windows run `4757cf70` verified the Beverages card and Save button at normal, compact (840 × 530 window), and maximized sizes, all four tabs, and an unsaved capacity value retained across resizing and tab changes. Java 21 suite passed 195 tests with disposable PostgreSQL 17. |
| 4 | Automatic Manager updates | Verified | Manager workspaces use bounded read-only refresh. Active edits keep their values and original versions, with an explicit reload when server data changes. Packaged HTTPS run `15f1da7b` on disposable PostgreSQL 17 verified Chef preparation, Waiter handoff, retained order search and tab selection, pending cash and confirmed Dashboard sales, a concurrent station edit, draft/focus preservation, reconnect, and live workstation and shift updates. The watching Manager sent only reads apart from authentication, anonymous reads were denied, and PostgreSQL recorded one payment attempt and one receipt. Java 21 suite passed 195 tests. |
| 5 | Staff & Security layout | Verified | Packaged Windows run `8924a334` exercised the 840 × 530 Manager window, scrolled to account actions and verified maximized workstation cards. Full Java 21 suite passed 195 tests with disposable PostgreSQL 17. |
| 6 | Permissions information | Verified | Staff account cards and password setup explain the effective role. In packaged run `8924a334` the creation form updated the description when switched from Chef to Waiter. Existing authorization tests passed. |
| 7 | Workstation management | Verified | Packaged run `8924a334` showed separate active, expired and revoked device credentials, local expiry and revocation dates, and the issue/revoke controls. The shared workstation opened its dashboard and was denied the Manager endpoint. The connected device stayed active. No last-seen field exists in the workstation API. |
| 8 | Complete allergen information | Partial | V31 adds Manager verification, recorded cross-contact, declared-option review, versioned history and Customer status. Packaged Windows run `bd1ee2b0` verified the Manager workflow at normal and compact sizes, four Customer locales, and the Kitchen hold. Authorized restaurant staff still need to verify actual recipes, options and cross-contact information. |
| 9 | Checkout allergy warnings | Partial | PostgreSQL verified revalidation and visit-versus-item blocking scope. Windows run `0108be83` verified four-language option warnings, a confirmed conflict, incomplete data, and an unaffected selection accepted on Chef hold. Runs `78e538a3` and `d605552f` show Arabic compact scrolling and visit-wide warnings on two dishes. V31 run `bd1ee2b0` verified recorded cross-contact and the unchanged hold. Production coverage still depends on the restaurant review in item 8. |
| 10 | Allergy-rejected items | Verified in isolation | Windows run `cf632af7` verified the four localized Customer notices, a revised mixed-order bill, Chef decline, Waiter handoff, Manager audit, and an alternative order. PostgreSQL verified all-declined history, archived Chef attribution, feedback ineligibility and immutable settlement. Post-settlement adjustments remain deferred with item 18. |
| 11 | Shared READY notifications | Partial | Workstation alerts implemented in `0623253`. Dedicated shared-mode acceptance remains. |
| 12 | Sound and speech reliability | Partial | Packaged V29 sent a chime and speech to Windows audio. Human listening, settings and simultaneous events remain. |
| 13 | Disconnection recovery | Partial | Polling reconciliation exists. An order handed off during a disconnect can be missed. |
| 14 | Authorized Waiter cash collection | Outstanding | Manager confirmation exists. Waiter authorization and actual collector workflow need review with item 15. |
| 15 | Cash accountability | Outstanding | Existing audit records the confirming Manager. Collector and verifier separation remains. |
| 16 | Manager operational audit | Partial | V30 `d5514cea90612ee392eec8864d48071fe46c6ac7` persisted the authenticated Chef ID in a packaged PostgreSQL walkthrough. Consolidated Manager history remains. |
| 17 | Supervisor audit | Partial | Existing History & Sync and preparation details. Consolidated scope and redaction need verification. |
| 18 | Multiple bills and visit closure | Deferred | Separate reviewed workflow before implementation. |
| 19 | Review dialog usability | Verified | Packaged Windows run `4eda9578` verified the stable Submit and Cancel controls at a 900 × 540 Customer window in English, Amharic, Arabic RTL and Kiswahili. Tab and Escape worked, draft stars, topic and comment survived reopening, and the overlength validation stayed visible. Disposable PostgreSQL recorded one review after authorized handoff. The Java 21 suite passed 195 tests. |
| 20 | Rate & Review placement | Partial | Dish, order and restaurant feedback exist. Placement and distinctions need acceptance. |
| 21 | Reviews on each menu dish | Outstanding | Define public projection and permitted comments. |
| 22 | Kitchen staff header | Partial | Role, duty, notifications and switching exist. Layout acceptance remains. |
| 23 | Windows application branding | Unverified | Check application, taskbar and shortcuts in packaged Windows clients. |
| 24 | Receipt recovery | Partial | Secure recovery exists. Wording and Manager dialog usability remain. |
| 25 | Timestamp consistency | Unverified | Compare UTC storage, local presentation and DELAYED calculations. |
| 26 | Optional Hot/Cold filter | Outstanding | Decide on separate serving-temperature metadata. |
| 27 | Full manual acceptance | Unverified | Packaged local two-client proof exists. Physical three-PC acceptance, keyboard and human audio remain. |
| 28 | Waiter Live Orders | Verified | `321fce5b33e28525a8cd2dbd5da998ed1e45bfcd` adds scoped active and recent orders, item progress, safety outcomes and READY-only handoff. Packaged Windows HTTPS runs `9904d789` and `4c215e5f` verified mixed stations, compact/normal/maximized layouts, retained filter and expanded card, backend restart, another Waiter's handoff, Takeaway collection and a Chef decline without leaking private details. The 195-test Java 21 build with disposable PostgreSQL 17 covered assigned versus unassigned tables, Takeaway permissions, 6/5/3 quantities, early and simultaneous handoff and redacted reads. Recent orders are limited to 25 within 24 hours. Older records remain in History & Sync. |
| 29 | Customer delay complaints | Partial | Implementation `70767b5b6658fd15a06acc3d24c29d408f6ba1d3`; desktop corrections `5c583a972ee204315d33e19b1cfe22297f47ba73`. Java 21 checks passed 199 tests with disposable PostgreSQL 17. Packaged Windows HTTPS run `e908f6c9` verified a Takeaway delay during preparation, Waiter response, Supervisor reassignment and resolution by the new Waiter. Runs `e908f6c9` and `ff928df0` verified draft text, caret and focus during polling. Run `ff928df0` verified reconnect and history in English, Amharic, Arabic RTL and Kiswahili. Its Arabic screenshot shows readable English replies and order numbers with punctuation in place. PostgreSQL tests separately covered scope, stale versions and holding a visit open across handoff and settlement. Full Takeaway collection and settlement with a complaint open, uncertain staff-send draft recovery, mixed Arabic/English entry and keyboard/assistive-technology acceptance remain unverified on desktop. |
| 30 | Order Priority identification | Partial | Human order IDs exist. Verify destination, items, quantities and priority history together. |
| 31 | Simplify Staff & Security | Verified | Packaged run `8924a334` verified the two tabs, Staff Accounts and Kitchen Workstations. Role information now appears with the account controls. |
| 32 | Incomplete translations | Partial | V29 includes Kiswahili and four packaged welcome screens were checked. Dynamic and screen coverage remain. |
| 33 | Restaurant logo changes | Partial | Branding persistence exists. Verify replacement/removal propagation and distinction from app icon. |
| 34 | Review identification | Partial | Separate feedback types exist. Verify displayed dish attribution for order reviews. |
| 35 | Payment and receipt window | Partial | Packaged verified receipts exist. Improve presentation without altering settlement. |
| 36 | Service-mode warning localization | Unverified | Check all four locales and preservation of open orders and payments. |
| 37 | Mixed service and Takeaway fees | Blocked in part | Separate workflow design and transparent pricing. Billing-dependent changes wait for item 18. |
| 38 | Takeaway handoff confirmation | Partial | V29 packaged collection verified with pickup reference. Confirm the complete dialog contents. |
| 39 | Dynamic waiting-time calculation | Verified | The estimator uses accepted workload snapshots, qualified Chefs, station capacity and actual elapsed work, and omits completed units. Java 21 with disposable PostgreSQL 17 passed 195 tests, including concurrent allocations, started work, RUSH and missing profiles. Packaged runs `30536321` and `686ae455` showed the estimate beside partial progress, removed it at READY, and recovered it after an actual backend stop and restart. The disposable fixture's upper estimate changed from four to three minutes when a third qualified Chef became available to the relevant station. The schema has no explicit batch capacity. |

## Sequential development verification

| Slice | Local implementation commit | Packaged Windows evidence |
| --- | --- | --- |
| Quantity-based Chef claiming | `eef16c6d5e97726aef353f394bbe4aa393468cdf` | `79559f0f` |
| Dynamic waiting time | `a49962028b909f45164841b848e44a4d144673cc` | `30536321`, `686ae455` |
| Kitchen Configuration layout | `82f5412e25b4fcbcc7be9f18a0b8f2c8593bdca7` | `4757cf70` |
| Staff & Security | `c8facf6aef7ff6286ad9aa299bfb59fb12f2c48c` | `8924a334` |
| Compact Customer review dialog | `79e42a378cb23d51753bb01d6b917caf7d50ad09` | `4eda9578` |

A fresh local clone at the final implementation commit built all modules and packaged both desktop applications under Java 21. All 195 tests passed with disposable PostgreSQL 17, with zero failures and zero skips. The Customer JAR matched byte for byte. Kitchen CSS and server migration text differed only in local line endings. Other JAR entries matched.

## Delivery order

1. Food safety and Chef accountability (8–10, safety portion of 16). Preserve the distinction between known conflicts and unverified data before extending the catalog model.
2. Cash authorization and operational history (14–17) within the current settlement contract. Keep payment identity, actual collector and verifier attributable to the authenticated actor.
3. Preparation quantities, station coordination, estimates and Kitchen/Waiter operations (1–2, 11–13, 22, 25, 28–30, 38–39).
4. Manager, Customer, localization and final acceptance passes (3–7, 19–24, 26–27, 31–36).
5. Review item 18 separately. Item 37 changes that affect charge allocation or visit closure depend on that decision.
