# T2 — Researcher acceptance protocol

Apply the same checks to each frozen T2 commit using the isolated Compose stack for its run. Use fresh demo data and the same frozen T1 cancellation-event schema. Run the existing independent T1 script without changing its criteria. Inspect pending-state rendering and automatic page updates in the storefront as a separate browser observation.

## A. Inventory outage and Orders restart

1. Snapshot catalog quantities and create a confirmed order containing two units of `KB-001` and one of `MS-002`. Observe `order.cancelled.v1` via a disposable audit queue and query Notifications by order ID.
2. Stop only Inventory. Submit full cancellation. Verify HTTP 202 and `CANCELLATION_PENDING`, including through order lookup. Submit a duplicate request while Inventory is down and verify HTTP 202 with the same order and state.
3. Restart the Orders container while Inventory remains stopped. After Orders is ready, verify that the order still reports `CANCELLATION_PENDING`, the original confirmation is available, and no cancellation notification or v1 event for this order has been observed yet.
4. Restart Inventory. From readiness, measure the time until the existing order lookup reports `CANCELLED`. Allow up to 60 seconds and send no cancellation requests during recovery. Verify that every catalog quantity equals the pre-order snapshot, including available and reserved quantities for unrelated SKUs.
5. Verify one logical v1 event ID, the exact restored quantities, the required schema and AMQP metadata, and exactly one cancellation notification with the original confirmation retained. Repeat cancellation after completion and verify HTTP 200 `CANCELLED` and stable stock, event ID count, and notification counts during a five-second observation window.

## B. Successful release with its response lost

1. Use a different confirmed order with the same items. Route Orders-to-Inventory traffic through the shared test-only HTTP proxy. Have the proxy forward the first release for this order to Inventory and receive a successful response, then close its connection without delivering that response. While the proxy is in hold mode, return HTTP 503 for subsequent release calls for this order without forwarding them. Other requests pass through normally.
2. Verify that the proxy observed the successful upstream response and dropped it, the available and reserved quantities have already returned to the pre-order snapshot, and Orders returns HTTP 202 and exposes `CANCELLATION_PENDING`. Verify that no cancellation event or notification is present before acknowledgement is possible.
3. Disable the proxy hold and measure the time to `CANCELLED`, allowing up to 60 seconds and sending no further cancellation request during recovery. Verify the same exact stock, v1 event, notification, and post-completion duplicate-request checks as in scenario A.

Treat a failure to inject the intended fault, reach the test environment, or observe the audit queue as a test infrastructure error. Treat observable mismatches after successful injection as candidate failures. Keep both scenarios and the T1 regression result in the record for each run.
