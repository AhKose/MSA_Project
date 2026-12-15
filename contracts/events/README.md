# Event contracts

| Event | Version | Producer | Exchange (type) | Routing key | Schema | Example |
|---|---|---|---|---|---|---|
| `order.created` | 1 | Orders | `orders.events` (topic, durable) | `order.created.v1` | [order-created.v1.schema.json](order-created.v1.schema.json) | [order-created.v1.example.json](order-created.v1.example.json) |
| `order.cancelled` | 1 | Orders | `orders.events` (topic, durable) | `order.cancelled.v1` | [order-cancelled.v1.schema.json](order-cancelled.v1.schema.json) | [order-cancelled.v1.example.json](order-cancelled.v1.example.json) |

## Full cancellation

Orders persists `CANCELLATION_PENDING` before contacting Inventory. If Inventory is unavailable or its response is lost,
Orders retries automatically using the same order ID. Inventory acknowledges a repeated release without restoring stock
again. After Inventory confirms release, Orders records `CANCELLED` and adds one event to its outbox in the same transaction.

`order.cancelled.v1` uses `content_type = application/json`, `message_id` equal to `eventId`, and `type = order.cancelled.v1`.
The closed payload carries the cancellation time and the released quantity for each original SKU. Its routing key binds to
`notifications.order-cancelled.v1`, a durable quorum queue with `notifications.order-cancelled.v1.dlq` for rejected messages.
Notifications stores one `ORDER_CANCELLED` per event ID and retains the existing `ORDER_CONFIRMED` entry.

## Order creation routing

```
Orders --(outbox relay, publisher confirms)--> exchange orders.events (topic, vhost msa)
    routing key order.created.v1
        └── binding "order.created.v1" ──> queue notifications.order-created.v1 (quorum) ──> Notifications
                                              └─ rejected / unreadable messages
                                                 ──> exchange notifications.dlx ──> queue notifications.order-created.v1.dlq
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
  that confirms the order. A relay publishes it with publisher confirms and marks it published afterwards.
- Consumers must be idempotent. Notifications enforces a unique constraint on `eventId`.
- Messages are persistent and queues are durable quorum queues, so they survive broker restarts with the volume.

## Verification

`system-tests` binds a separate temporary queue (`smoke.order-created.<random>`, exclusive, auto-delete)
to `orders.events` with `order.created.v1`, creates an order, and validates the received payload and AMQP
properties against this schema. It never reads from `notifications.order-created.v1`.
