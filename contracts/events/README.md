# Event contracts

| Event | Version | Producer | Exchange (type) | Routing key | Schema | Example |
|---|---|---|---|---|---|---|
| `order.created` | 1 | Orders | `orders.events` (topic, durable) | `order.created.v1` | [order-created.v1.schema.json](order-created.v1.schema.json) | [order-created.v1.example.json](order-created.v1.example.json) |
| `order.created` | 2 | Orders | `orders.events` (topic, durable) | `order.created.v2` | [order-created.v2.schema.json](order-created.v2.schema.json) | [order-created.v2.example.json](order-created.v2.example.json) |
| `order.cancelled` | 1 | Orders | `orders.events` (topic, durable) | `order.cancelled.v1` | [order-cancelled.v1.schema.json](order-cancelled.v1.schema.json) | [order-cancelled.v1.example.json](order-cancelled.v1.example.json) |

`order.created.v1` is unchanged by the cancellation and delivery-option features. Most of this document uses it as the
worked example. The same rules (versioning, closed producer schema, tolerant consumer, delivery guarantees) apply to
`order.created.v2` and `order.cancelled.v1`. Each has its own section:
[order.created v2](#ordercreated-v2-delivery-option-rolling-upgrade) and
[order.cancelled v1](#ordercancelled-v1-full-cancellation).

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

## What the event deliberately does not contain

Storefront checkout (`POST /api/checkout`) publishes exactly the same v1 event as `POST /api/orders`.
The customer's name, email and delivery address stay in the Orders database and are **not** part of the payload.
`OrderCreatedEventContractTest.checkoutEventCarriesNoContactDetails` checks this against the payload actually published.

## Evolution rules

- Additive, optional fields are compatible changes and stay on v1. Consumers ignore unknown fields
  (the Notifications reader does). The checked-in schema uses `additionalProperties: false` so that the
  producer cannot drift silently. Any new field must be added to the schema in the same change.
  The next section explains why a closed schema and tolerant consumers do not contradict each other.
- Breaking changes (removing or renaming a field, changing its type or meaning) create `order.created.v2`
  with a new schema file. During migration Orders publishes v1 and v2 side by side, until no v1 binding remains.
- This has now happened once. The delivery option is a **required** field that v1's contract does not contain, so it
  went into `order.created.v2`, published alongside the unchanged v1. See
  [order.created v2](#ordercreated-v2-delivery-option-rolling-upgrade).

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

## order.created v2 (delivery option, rolling upgrade)

Checkout gained a delivery option (`STANDARD` or `EXPRESS`). Adding a required field to the closed v1 schema would break
conformance, and v1 consumers must keep working, so the option goes into a new major version. Following the *Evolution
rules* below, Orders publishes **v1 and v2 side by side** for every confirmed order:

- `OrderService.confirm` writes **two outbox rows in the confirmation transaction**: one `order.created.v1` and one
  `order.created.v2`. So both exist if and only if the order is confirmed, which happens only after Inventory reserved all
  items. They are two logical events with **distinct `eventId`s** for the **same `data.orderId`**, with identical `occurredAt`,
  `data.status`, `data.createdAt` and `data.items`. Each is relayed at least once, independently and in no guaranteed order.
- v1 is unchanged: same schema, body and AMQP metadata. It has no `deliveryOption`.
- v2 = the closed v1 envelope and item schema, `eventVersion: 2`, plus the **required** `data.deliveryOption`
  (`STANDARD` | `EXPRESS`). The legacy `POST /api/orders` publishes `STANDARD`. There are no other new fields; contact
  details and the delivery address are in neither version.
- AMQP for v2: `content_type = application/json`, `message_id = <v2 eventId>`, `type = order.created.v2`, headers
  `event-type = order.created` and `event-version = 2` (a number), persistent delivery mode.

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
    "items": [{"sku":"KB-001","quantity":1}],
    "deliveryOption": "EXPRESS"
  }
}
```

**Notifications: one confirmation from either version.** Notifications consumes v1 (`OrderCreatedListener`, unchanged)
and v2 (`OrderCreatedV2Listener`) from separate queues. Either may arrive first; from an older Orders only v1 arrives.
A unique index on `(order_id, type)` holds the invariant of **exactly one `ORDER_CONFIRMED` record per order**:

| Arrival | Result |
|---|---|
| v1 only (older producer) | one normal confirmation, `deliveryOption: null`, message as before |
| v1, then v2 | v1 creates it; v2 **enriches that same record** (`INSERT … ON CONFLICT (order_id, type) DO UPDATE`): `deliveryOption` set, message ends with `Delivery: Express.` (or `Standard`); `id`, `eventId`, `createdAt` unchanged |
| v2, then v1 | v2 creates it already enriched; v1's unchanged insert-if-absent (`ON CONFLICT DO NOTHING`) keeps it as it is, so the delivery option stays |
| redelivery of v1 or v2 (any time) | same single record, same content |
| v1 and v2 (and redeliveries) concurrently | each statement is an atomic upsert, so every interleaving ends with the one enriched record. Two concurrent deliveries of the same v2 event can trip the unique `event_id` instead of the arbiter index; that statement fails only after the other has committed and is repeated once, which then takes the update path |

v2 messages without a valid `deliveryOption`, with another version, or unreadable, are dead-lettered to
`notifications.order-created.v2.dlq`.

**Upgrade order.** 1) Broker topology first: import the new `definitions.json` (restart RabbitMQ). This creates
`notifications.order-created.v2` and its binding. Without them a new Orders' v2 events are unroutable and dropped, and a new
Notifications cannot start. 2) Then Orders and Notifications **in either order**:
- new Orders + old Notifications: the old service consumes v1 as before. v2 waits in `notifications.order-created.v2` and is
  applied (enriching the existing confirmations) once Notifications is upgraded.
- old Orders + new Notifications: only v1 arrives; one plain confirmation per order.

v1 can be retired later, once no v1 consumer is left: stop publishing it, then remove its binding and queue. That step is
not part of this change.

Checks:

- `OrderCreatedV2PublicationTest` (Orders): for both options, one confirmation writes exactly one v1 and one v2 with distinct
  event IDs for the same order. They conform to their schemas, v1 has no `deliveryOption`, v2 data = v1 data + `deliveryOption`,
  and neither carries contact data. Legacy creation publishes `STANDARD`, and a rejected order publishes neither. The v2 schema
  rejects a missing, unknown or lower-case option, extra fields and `eventVersion: 1`.
- `OrderCreatedV2ListenerTest` (Notifications): the checked-in example is accepted for both options. v1 payloads, other
  versions, missing or unknown options and unreadable JSON are rejected without requeue.
- `ConfirmationNotificationPostgresTest` (Notifications, real PostgreSQL, real listeners): v1 only, v1→v2, v2→v1 and
  redeliveries, and 100 orders with v1, v2 and a redelivery of each released concurrently. Every order ends with exactly
  one correctly enriched record.
- `OrderCreatedV2EventContractTest` (black-box): the payloads **actually published** for a checkout are exactly one v1 and one
  v2. v1 conforms to the v1 schema, v2 to the v2 schema, and the AMQP properties match, including `event-version` as a number.
- `RollingCompatibilitySmokeTest` (black-box): synthetic v1/v2 events published to `orders.events` in controlled orders
  (v1 only, v1→v2, v2→v1, redeliveries). They exercise the deployed bindings, queues and Notifications.

## order.cancelled v1 (full cancellation)

Published by Orders once per cancelled order, **only after Orders has Inventory's confirmation that the whole reservation was
released**. `POST /api/orders/{orderId}/cancel` first accepts the cancellation durably (`CONFIRMED` → `CANCELLATION_PENDING` plus a
row in `order_cancellations`). Then it calls Inventory's internal, idempotent `POST /api/reservations/{orderId}/release`. When that
call answers `200`, one Orders transaction changes the order from `CANCELLATION_PENDING` to `CANCELLED` with a conditional
update, writes the event to the outbox and marks the cancellation completed.

If the release is not confirmed (Inventory unavailable, timeout, or its successful answer lost), nothing is published. The order
stays `CANCELLATION_PENDING`, and Orders' `CancellationRecovery` job repeats the release with backoff until Inventory answers `200`,
also after an Orders restart. Only the caller that wins the status change writes an event, whether that is the request or the
recovery job. Repeated requests, concurrent requests and internal retries therefore never create a second logical event (a second
`eventId`). The relay is the same as for `order.created.v1`.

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
    "items": [ { "sku": "KB-001", "quantity": 2 }, { "sku": "MS-002", "quantity": 1 } ]
  }
}
```

| Field | Rule |
|---|---|
| envelope, `data`, each item | closed: all shown fields required, no other fields (`additionalProperties: false` at every level) |
| `eventId`, `data.orderId` | lowercase UUID; `eventId` is also the AMQP `message_id` and the de-duplication key |
| `eventType`, `eventVersion`, `producer`, `data.status` | `order.cancelled`, `1`, `orders`, `CANCELLED` |
| `occurredAt` | cancellation time: when the order became `CANCELLED` (after Inventory's confirmation; for a recovered cancellation that is later than the request). ISO 8601 with a timezone (Orders emits UTC `Z`). Equals the order's `updatedAt` after cancellation. |
| `data.items` | the exact quantities Inventory released (taken from the confirmed release response; a repeated release returns the same lines), one line per SKU, any order, 1–20 lines |
| `sku` / `quantity` | 1–64 characters of `A–Z a–z 0–9 . _ -` / integer 1–1000 |

AMQP properties: `content_type = application/json`, `message_id = <eventId>`, `type = order.cancelled.v1`,
headers `event-type = order.cancelled` and `event-version = 1`, persistent delivery mode.
JSON Schema cannot express "each SKU at most once" for objects. Orders guarantees it, because an order and its reservation hold
each SKU once.

**What Notifications requires** (from `OrderCancelledListener`): a readable JSON body with `eventType = "order.cancelled"`,
`eventVersion = 1`, `eventId`, `occurredAt` and `data.orderId`. It uses `data.items` for the message text and ignores unknown
fields, like the `order.created` reader. It stores one `ORDER_CANCELLED` notification. A re-delivery of the same `eventId` is
ignored (unique `event_id`). A partial unique index on `(order_id) WHERE type = 'ORDER_CANCELLED'` also guarantees at most one
cancellation notification per order. The `ORDER_CONFIRMED` notification of the order is kept. Unusable messages are dead-lettered
to `notifications.order-cancelled.v1.dlq`.

Checks:

- `OrderCancelledEventV1SchemaTest` (Orders): the serializer output conforms, and the schema rejects extra fields at
  each level, empty `items`, out-of-range quantity, invalid SKU, `occurredAt` without timezone, and a wrong `status`.
  The checked-in example conforms.
- `OrderCancellationServiceTest` (Orders): acceptance, then release, then status change, outbox write and completion, in that
  order. An unconfirmed release writes no event. A repeated, pending or lost-race cancellation writes no event.
- `CancellationRecoveryPostgresTest` (Orders, real PostgreSQL): a pending cancellation survives a new service instance, is
  claimed with backoff and completed by a retry with one outbox event. Concurrent requests and retries yield one event.
- `OrderCancelledListenerTest` (Notifications): the example is accepted, and re-delivery stores nothing new. An
  `order.created` payload, another version and unreadable JSON are rejected without requeue.
- `OrderCancelledEventContractTest` (black-box): the payload **actually published** conforms, and its AMQP properties and released
  quantities match. Repeating the cancellation publishes no second event for the order.
- `CancellationRecoveryTest` (black-box, `-Precovery`): with Inventory stopped, and with Inventory's answers dropped by a proxy
  after it applied the release, no event is published while the order is `CANCELLATION_PENDING`. After recovery exactly one
  schema-valid event with the released quantities is published, and one notification is stored.

## Delivery guarantees

- At-least-once. Orders writes the event to a transactional outbox in the same database transaction
  that confirms the order. A relay publishes it with publisher confirms and marks it published afterwards.
- Consumers must be idempotent. Notifications enforces a unique constraint on `eventId`.
- Messages are persistent and queues are durable quorum queues, so they survive broker restarts with the volume.

## Verification

`system-tests` binds a separate temporary queue (`smoke.order-created.<random>`, exclusive, auto-delete)
to `orders.events` with `order.created.v1`, creates an order, and validates the received payload and AMQP
properties against this schema. It never reads from `notifications.order-created.v1`.
`OrderCancelledEventContractTest` does the same for `order.cancelled.v1` with `smoke.order-cancelled.<random>`.
