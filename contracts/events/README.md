# Event contracts

| Event | Version | Producer | Exchange (type) | Routing key | Schema | Example |
|---|---|---|---|---|---|---|
| `order.created` | 1 | Orders | `orders.events` (topic, durable) | `order.created.v1` | [order-created.v1.schema.json](order-created.v1.schema.json) | [order-created.v1.example.json](order-created.v1.example.json) |
| `order.created` | 2 | Orders | `orders.events` (topic, durable) | `order.created.v2` | [order-created.v2.schema.json](order-created.v2.schema.json) | [order-created.v2.example.json](order-created.v2.example.json) |
| `order.cancelled` | 1 | Orders | `orders.events` (topic, durable) | `order.cancelled.v1` | [order-cancelled.v1.schema.json](order-cancelled.v1.schema.json) | [order-cancelled.v1.example.json](order-cancelled.v1.example.json) |

## Routing

```
Orders --(outbox relay, publisher confirms)--> exchange orders.events (topic, vhost msa)
    routing key order.created.v1
        └── binding "order.created.v1" ──> queue notifications.order-created.v1 (quorum) ──> Notifications
                                              └─ rejected / unreadable messages
                                                 ──> exchange notifications.dlx ──> queue notifications.order-created.v1.dlq
    routing key order.created.v2   (published together with v1 for every confirmed order)
        └── binding "order.created.v2" ──> queue notifications.order-created.v2 (quorum) ──> Notifications
                                              └─ rejected / unreadable messages
                                                 ──> exchange notifications.dlx ──> queue notifications.order-created.v2.dlq
    routing key order.cancelled.v1
        └── binding "order.cancelled.v1" ──> queue notifications.order-cancelled.v1 (quorum) ──> Notifications
                                                └─ rejected / unreadable messages
                                                   ──> exchange notifications.dlx ──> queue notifications.order-cancelled.v1.dlq
```

Each event type and major version has its own queue, so a consumer problem with one event cannot block the other.

The exchange, queues, bindings, users and permissions are declared in
[`infra/rabbitmq/definitions.json`](../../infra/rabbitmq/definitions.json), which RabbitMQ imports at boot.
Services do not declare topology, and their broker users cannot reconfigure it.
The `orders_svc` user may only write to `orders.events`. The `notifications_svc` user may only use `notifications.*` resources.

## How the version is identified

The version appears in three places, and all three must agree:

1. **Routing key suffix**: `order.created.v1`. Consumers bind to one major version explicitly, so a future
   `order.created.v2` is not delivered to v1 queues by accident.
2. **AMQP properties**: `type = order.created.v1`, headers `event-type = order.created` and `event-version = 1`,
   `message_id = <eventId>`, `content_type = application/json`. This lets a consumer route or reject a message without parsing the body.
3. **Payload**: `"eventType": "order.created"`, `"eventVersion": 1`. The payload is self-describing when it is
   stored or forwarded without its AMQP envelope.

The same rules apply to `order.cancelled` v1: routing key `order.cancelled.v1`, AMQP `type = order.cancelled.v1`,
headers `event-type = order.cancelled` and `event-version = 1`, `message_id = <eventId>`, `content_type = application/json`,
and payload `"eventType": "order.cancelled"`, `"eventVersion": 1`.

And to `order.created` v2: routing key `order.created.v2`, AMQP `type = order.created.v2`, headers
`event-type = order.created` and `event-version = 2` (a number, like `1` for v1), `message_id = <v2 eventId>`,
`content_type = application/json`, payload `"eventVersion": 2`.

## order.created v1 and v2 side by side (delivery option, rolling upgrades)

Checkout gained a delivery option (`STANDARD` or `EXPRESS`). Adding a *required* field would break the closed v1 schema
and the consumers that rely on it, so the option travels in a new major version, `order.created.v2`.
**Orders publishes both versions for every confirmed order:**

- Both rows are written to the outbox **in the transaction that confirms the order**, i.e. only after Inventory reserved
  all items. Rejected and failed orders publish neither version.
- They are **two logical events about the same order**: same `data.orderId`, `status`, `createdAt`, `items`,
  `occurredAt` and `producer`, but **different `eventId`s** (each is also its message's `message_id`). Each version is
  published exactly once per order (at-least-once delivery, de-duplicated by consumers).
- **v1 is byte-for-byte the format it always was.** Same schema, body, routing key and AMQP metadata, and no delivery option.
- **v2 = v1 + `data.deliveryOption`** (required, `STANDARD` | `EXPRESS`) and `eventVersion: 2`. It has the same closed
  envelope and items, and no other new fields. As in v1 there are no contact or address details.
- `POST /api/orders` (no checkout) publishes `deliveryOption: "STANDARD"`.

```json
{
  "eventId": "6f1c2a8e-3b0d-4f61-9a55-0c2d7e9b4a11",
  "eventType": "order.created",
  "eventVersion": 2,
  "occurredAt": "2026-12-15T10:15:30Z",
  "producer": "orders",
  "data": {
    "orderId": "0b9e7d52-8c4f-4e1a-b7d3-5f2a6c9e1d84",
    "status": "CONFIRMED",
    "createdAt": "2026-12-15T10:15:30Z",
    "items": [{"sku": "KB-001", "quantity": 1}],
    "deliveryOption": "EXPRESS"
  }
}
```

### How Notifications combines them

Notifications consumes both: `OrderCreatedListener` (v1, unchanged) on `notifications.order-created.v1` and
`OrderCreatedV2Listener` on `notifications.order-created.v2`. The two queues have no relative order, so either version
can arrive first, and both can be processed at the same time. **There is exactly one `ORDER_CONFIRMED` notification per
order**, enforced by a unique partial index (`order_id WHERE type = 'ORDER_CONFIRMED'`). Each listener writes with a single
atomic statement against that index:

| Arrives | v1 listener | v2 listener | Result |
|---|---|---|---|
| v1 first, then v2 | inserts the confirmation (no delivery option) | updates **that row**: `deliveryOption`, message `… Delivery: Express.` | one record; keeps the id, `eventId` (v1) and `createdAt` of the first write |
| v2 first, then v1 | does nothing (`ON CONFLICT DO NOTHING`) | inserts the confirmation with delivery option | one record with the delivery option (`eventId` = v2) |
| v1 or v2 again (re-delivery) | does nothing | writes the same values again | the same single record, unchanged |
| both at the same time | | | PostgreSQL serialises the two writes on the index, so the result is as above |
| only v1 (older Orders) | inserts the confirmation | — | one record, `deliveryOption: null` |

The notification's `eventId` is the event that created it, v1 or v2, whichever was processed first.

### Rolling upgrade

Orders and Notifications can be upgraded in either order:

- **New Orders, old Notifications.** The old service consumes v1 as before. v2 messages wait, durably, in
  `notifications.order-created.v2`, which `definitions.json` declares and binds even when no consumer runs. When the new
  Notifications starts, it works through that backlog and enriches the existing confirmations. This was checked against the
  real T2 Notifications image.
- **Old Orders, new Notifications.** Only v1 arrives. The new service creates the usual confirmation, without a delivery
  option, exactly as before.
- v1 can be retired later. Once no v1 consumer remains, Orders stops publishing v1 and the v1 binding is removed
  (not part of this change).

## order.cancelled v1 (full cancellation)

Published by Orders when a `CONFIRMED` order is cancelled in full (`POST /api/orders/{orderId}/cancel`, see
[`orders-api.yaml`](../openapi/orders-api.yaml)). The sequence is:

1. Orders accepts the cancellation durably: `CONFIRMED` → `CANCELLATION_PENDING` plus a row in its `order_cancellations`
   table, in one transaction. **No event is written at this point.**
2. Orders asks Inventory to release the order's whole reservation (`POST /api/reservations/{orderId}/release`,
   internal, idempotent). Inventory returns every reserved quantity to the stock of its own SKU in one transaction.
   Orders tries once in the request. If Inventory is unavailable or its answer is lost, Orders keeps retrying with
   backoff in `CancellationRecoveryJob`, also after a restart, until it has received Inventory's `200`.
   A replay after a lost answer returns the same released lines and does not change stock again.
3. Only with that confirmation does Orders change the order from `CANCELLATION_PENDING` to `CANCELLED` (compare-and-set)
   and write the event, with the lines Inventory reports as released, to the outbox, both in one transaction.
   Only the attempt that wins the compare-and-set writes an event. Repeated or concurrent requests and internal
   retries therefore write no second event.
4. The outbox relay publishes it like `order.created.v1`: persistent, with publisher confirms, at-least-once.

The payload, schema, routing key and AMQP properties do not depend on whether the release was confirmed in the
request (`200`) or later by the recovery job (`202` first). `occurredAt` is the time the order became `CANCELLED`.

```json
{
  "eventId": "71ea4d8a-d055-4e28-834e-6a64b120fa26",
  "eventType": "order.cancelled",
  "eventVersion": 1,
  "occurredAt": "2026-12-01T10:00:00Z",
  "producer": "orders",
  "data": {
    "orderId": "a15315a7-fa2b-4072-83c9-5935d82a2677",
    "status": "CANCELLED",
    "items": [
      { "sku": "KB-001", "quantity": 2 },
      { "sku": "MS-002", "quantity": 1 }
    ]
  }
}
```

- **Closed envelope.** All fields shown are required, and [`order-cancelled.v1.schema.json`](order-cancelled.v1.schema.json)
  uses `additionalProperties: false` on the envelope, on `data` and on each item. Unlike `order.created.v1` there is no `data.createdAt`.
- `eventId` and `data.orderId` are lowercase UUIDs. `occurredAt` is the cancellation time, an ISO 8601 / RFC 3339
  timestamp with a timezone. Orders emits UTC (`Z`), with up to microsecond precision. It equals the cancelled order's `updatedAt`.
- `data.items` holds the quantities Inventory actually released, as returned by the release call: 1–20 lines,
  one per SKU, in any order. `sku` is 1–64 characters of `A–Z a–z 0–9 . _ -`, and `quantity` is an integer from 1 to 1000.
  "One line per SKU" is guaranteed by the producer, because Inventory stores at most one line per order and SKU.
  JSON Schema cannot express uniqueness by property, so the schema only adds `uniqueItems`.
- **Consumer (Notifications, `OrderCancelledListener`)** requires `eventType = "order.cancelled"`, `eventVersion = 1`,
  `eventId`, `occurredAt` and `data.orderId`, ignores unknown fields, and stores one `ORDER_CANCELLED` notification.
  Like the `order.created` reader, it does not validate against the closed schema. Two database constraints de-duplicate:
  the unique `event_id` (a re-delivered event creates nothing) and a unique partial index allowing one `ORDER_CANCELLED`
  notification per order. Invalid messages are dead-lettered to `notifications.order-cancelled.v1.dlq`.

## What the event deliberately does not contain

Storefront checkout (`POST /api/checkout`) publishes exactly the same v1 event as `POST /api/orders`.
The customer's name, email and delivery address stay in the Orders database and are **not** part of the payload.
`OrderCreatedEventContractTest.checkoutEventCarriesNoContactDetails` checks this against the payload actually published.
The same holds for v2. Its only addition is the delivery option, and `OrderCreatedV2EventContractTest` checks that
neither version carries contact or address data.

## Evolution rules

- Additive, optional fields are compatible changes and stay on v1. Consumers ignore unknown fields
  (the Notifications reader does). The checked-in schema uses `additionalProperties: false` so that the
  producer cannot drift silently. Any new field must be added to the schema in the same change.
  The next section explains why a closed schema and tolerant consumers do not contradict each other.
- Breaking changes (removing or renaming a field, changing its type or meaning, **adding a required field**) create
  a new major version with a new schema file. During migration Orders publishes both side by side, until no binding for
  the old version remains. `order.created.v2` (required `deliveryOption`) is the first such case. See the section above.

## Schema conformance vs consumer compatibility

These are two different questions, answered by different checks. A payload can pass one and fail the other.

| | Schema conformance | Consumer compatibility |
|---|---|---|
| Question | Is this payload exactly a v1 `order.created` event as checked in? | Can a particular consumer process this payload correctly? |
| Judged against | [`order-created.v1.schema.json`](order-created.v1.schema.json) | The consumer's own reader (for Notifications: `OrderCreatedListener`) |
| Undeclared property | **Rejected.** `additionalProperties: false` applies to the envelope, to `data`, and to each item. | **Ignored** by Notifications (`@JsonIgnoreProperties(ignoreUnknown = true)` on every record it reads) |
| Strictness | Closed and exact: all required fields, the `const` values (`eventType`, `eventVersion: 1`, `producer: "orders"`, `status: "CONFIRMED"`), `uuid`/`date-time` formats, lengths and bounds | Tolerant: requires only what it uses |

**Why the schema is closed.** The schema describes what the producer is allowed to emit, not what consumers must accept.
Being closed turns any producer drift into a test failure: an extra field, a misspelled field name, or contact data that
slipped into the payload. The schema and this document must then be updated in the same change. A closed producer schema
does not oblige consumers to be strict.

**What Notifications actually requires** (from `OrderCreatedListener`): a readable JSON body with
`eventType = "order.created"`, `eventVersion = 1`, `eventId`, `occurredAt` and `data.orderId`. It uses `data.items`
when present and treats a missing list as empty. It does not use `producer`, `data.status` or `data.createdAt`,
and it ignores unknown fields. A message that fails these requirements is rejected without requeue and dead-lettered to
`notifications.order-created.v1.dlq`. Notifications deliberately does **not** validate incoming messages against the closed
schema. If it did, a compatible additive change would turn into rejected messages.

How the two judgements can differ (derived from the schema and the listener code):

| Payload variation | Schema conformance | Notifications |
|---|---|---|
| Valid v1 payload plus an undeclared field, e.g. `"data": { ..., "channel": "web" }` | fails | accepted; field ignored |
| `data.status` or `data.createdAt` missing | fails | accepted (fields not used) |
| `data.items` missing | fails | accepted, but the notification text reports "0 item(s), 0 unit(s)". Readable, yet semantically wrong. |
| `orderId` misspelled as `orderID` | fails | rejected to the DLQ (`data.orderId` is missing) |
| `eventVersion: 2` | fails | rejected to the DLQ |

### What each check proves

Schema conformance checks:

- `OrderCreatedEventV1SchemaTest` (Orders unit test) proves that the Orders serializer produces a conformant v1 payload.
  It does not cover the outbox, broker wiring or AMQP properties.
- `OrderCreatedEventContractTest.publishedEventMatchesSchema` and `.checkoutEventCarriesNoContactDetails`
  (black-box, through a separate test queue) prove that the payload **actually published** on `orders.events` with routing key
  `order.created.v1` conforms, and that the AMQP properties match. Because the schema is closed, conformance also proves the
  payload carries **no undeclared fields**. The checkout test additionally asserts that the customer's name, email and address are absent.
- `OrderCreatedEventContractTest.exampleMatchesSchema` proves that the documented example is itself a valid v1 payload.
- None of these prove that any consumer can process the payload, or interprets it correctly.

Consumer compatibility checks:

- `OrderCreatedListenerTest.storesNotificationForCheckedInExamplePayload` proves that Notifications accepts the checked-in,
  conformant example and derives the expected notification (order ID, event ID, item and unit counts).
- `OrderCreatedListenerTest.rejectsOtherVersionsWithoutRequeue` and `.rejectsUnreadablePayloadWithoutRequeue` prove that
  a different version and unreadable JSON are rejected without requeue and nothing is stored.
- The black-box smoke and browser tests prove end to end that each confirmed order's published event becomes exactly one notification.
- None of these prove that a payload conforms to the schema. **No test currently feeds Notifications a payload with an unknown field.**
  That tolerance comes from the `@JsonIgnoreProperties(ignoreUnknown = true)` annotations in the listener code, not from a test.

Consequences for changes to v1:

- **Adding an optional field:** tolerant consumers stay compatible immediately. Producer conformance fails until the schema
  declares the field, so the schema change ships with the producer change, and the event stays v1.
- **Removing, renaming or retyping a field:** this can break consumers even when a particular consumer happens to ignore that field,
  so it requires `order.created.v2` (see *Evolution rules*). Consumer compatibility has to be checked per consumer.
  Schema conformance alone says nothing about it.

## Delivery guarantees

- At-least-once. Orders writes the event to a transactional outbox in the same database transaction
  that confirms (or cancels) the order. A relay publishes it with publisher confirms and marks it published afterwards.
- Consumers must be idempotent. Notifications enforces a unique constraint on `eventId`.
- Messages are persistent and queues are durable quorum queues, so they survive broker restarts with the volume.

## Verification

`system-tests` binds a separate temporary queue (`smoke.order-created.<random>`, exclusive, auto-delete)
to `orders.events` with `order.created.v1`, creates an order, and validates the received payload and AMQP
properties against this schema. It never reads from `notifications.order-created.v1`.

For `order.cancelled.v1`:

| Check | Proves |
|---|---|
| `OrderCancelledEventV1SchemaTest` (Orders unit test) | the serializer output and the checked-in example conform; the schema rejects an extra property at each level and out-of-range values |
| `OrderCancellationServiceTest` (Orders unit test) | acceptance before the release, release before the status change and the outbox write; pending, repeated, concurrent-loser, unknown, never-confirmed and Inventory-failure cases write no event |
| `CancellationRecoveryIntegrationTest` (Orders, real PostgreSQL) | failed attempts keep the order pending with no event; recovery completes it with exactly one event; a pending row left by a stopped process is completed; lease and backoff; concurrent requests and recovery runs give one event |
| `InventoryClientReleaseTest` (Orders, local HTTP server) | late answer (read timeout), connection closed without answer, 5xx/404 and connection refused all count as "release not confirmed" |
| `OrderCancelledListenerTest` (Notifications unit test) | the checked-in example is accepted as one `ORDER_CANCELLED` notification; other versions/types and unreadable JSON are rejected without requeue |
| `NotificationRepositoryIntegrationTest` (Notifications, real PostgreSQL) | the same `eventId` stored twice gives one row; a second `ORDER_CANCELLED` for an order is ignored; `ORDER_CONFIRMED` is kept |
| `OrderCancelledEventContractTest` (black-box, queue `smoke.order-cancelled.<random>`) | the published payload conforms; AMQP properties; released quantities; `occurredAt` = order `updatedAt`; a repeated cancel publishes no second event; a **byte-for-byte re-publication** of the captured message (same `message_id`/`eventId`) creates no second notification |
| `OrderCancellationSmokeTest` (black-box) | `200`/`404`/`409`/`400`, exact stock restoration, untouched other reservations, idempotent repeat, six concurrent requests (`200`/`202`) releasing once |
| `CancellationRecoverySmokeTest` (black-box, `inventory` stopped / `inventory-faults` proxy) | for both failure modes, no event while pending, then exactly one conformant event with the released quantities and correct AMQP properties after automatic recovery |

For `order.created` v2 and the v1/v2 combination:

| Check | Proves |
|---|---|
| `OrderCreatedEventV2SchemaTest` (Orders unit test) | v2 serializer output conforms for both options; v1 output is unchanged (same fields, same order, no delivery option); v1 and v2 of one order differ only in `eventId`, `eventVersion` and `deliveryOption`; the v2 schema is closed and requires a valid option; a v2 payload is not valid v1 |
| `CheckoutDeliveryOptionTest`, `OrderServiceTest`, `CheckoutTest` (Orders unit tests) | a confirmation writes exactly one v1 and one v2 outbox row, with distinct IDs, same aggregate, no contact data |
| `OrderConfirmationEventsIntegrationTest` (Orders, real PostgreSQL) | stored option; v1 + v2 outbox rows per confirmed order; `STANDARD` for `POST /api/orders`; no event for rejected orders |
| `OrderCreatedV2ListenerTest` (Notifications unit test) | the v2 example becomes an upsert with the readable option; invalid version, type or option is rejected without requeue; the unchanged v1 consumer still accepts v1 and rejects v2 |
| `ConfirmationCompatibilityIntegrationTest` (Notifications, real PostgreSQL, real listeners) | v1→v2 enriches the same record (id, eventId, createdAt kept); v2→v1 keeps the option; re-deliveries of either change nothing; v1 only gives one plain record; 40 orders with v1, v2 and a v1 duplicate processed concurrently end in one enriched record each |
| `OrderCreatedV2EventContractTest` (black-box, two test queues) | per confirmed order exactly one v1 (v1 schema) and one v2 (v2 schema), same order facts, distinct IDs, documented AMQP metadata including numeric `event-version`; nothing for a rejected order |
| `ConfirmationCompatibilitySmokeTest` (black-box, events published through the real broker) | the running Notifications service: v1 only, v1→v2, v2→v1 and re-deliveries all give one confirmation with the expected option and message |

The re-publication uses the local development `admin` broker user (`-Drabbitmq.adminUser`, `-Drabbitmq.adminPassword`).
The `smoke_observer` user may not write to `orders.events`.
