# Event contracts

| Event | Version | Producer | Exchange (type) | Routing key | Schema | Example |
|---|---|---|---|---|---|---|
| `order.created` | 1 | Orders | `orders.events` (topic, durable) | `order.created.v1` | [order-created.v1.schema.json](order-created.v1.schema.json) | [order-created.v1.example.json](order-created.v1.example.json) |
| `order.created` | 2 | Orders | `orders.events` (topic, durable) | `order.created.v2` | [order-created.v2.schema.json](order-created.v2.schema.json) | [order-created.v2.example.json](order-created.v2.example.json) |
| `order.cancelled` | 1 | Orders | `orders.events` (topic, durable) | `order.cancelled.v1` | [order-cancelled.v1.schema.json](order-cancelled.v1.schema.json) | [order-cancelled.v1.example.json](order-cancelled.v1.example.json) |

## Full cancellation

Orders persists `CANCELLATION_PENDING` before contacting Inventory. If Inventory is unavailable or its response is lost,
Orders retries automatically using the same order ID. Inventory acknowledges a repeated release without restoring stock
again. After Inventory confirms release, Orders records `CANCELLED` and adds one event to its outbox in the same transaction.

`order.cancelled.v1` uses `content_type = application/json`, `message_id` equal to `eventId`, and `type = order.cancelled.v1`.
The closed payload carries the cancellation time and the released quantity for each original SKU. Its routing key binds to
`notifications.order-cancelled.v1`, a durable quorum queue with `notifications.order-cancelled.v1.dlq` for rejected messages.
Notifications stores one `ORDER_CANCELLED` per event ID and retains the existing `ORDER_CONFIRMED` entry.

## Confirmation delivery and rolling upgrades

Orders writes one v1 event and one v2 event in the same transaction that confirms each new order after Inventory
reserves stock. They share the order ID, confirmation time, and items. Each event has its own UUID. V2 adds the
required `data.deliveryOption` field. Contact and address details stay in the Orders database.

| Version | Routing key and AMQP type | Queue |
|---|---|---|
| 1 | `order.created.v1` | `notifications.order-created.v1` |
| 2 | `order.created.v2` | `notifications.order-created.v2` |

Both versions use `content_type = application/json`, the event UUID as `message_id`, and the headers
`event-type = order.created` and `event-version` set to the numeric payload version. The queue for each version
has a matching `.dlq` through `notifications.dlx`.

Apply the additive RabbitMQ topology in [definitions.json](../../infra/rabbitmq/definitions.json) before deploying
either service version. Compose imports it when RabbitMQ starts. Keep the v1 binding in place. With Orders upgraded
first, the old consumer processes v1 and the durable v2 queue holds events for later enrichment. With Notifications
upgraded first, it creates the usual confirmation from the old producer's v1 event.

The first version received creates the confirmation and determines its notification ID, source event ID and timestamps.
V2 fills in the delivery option and message on that same record. A later v1 or repeated v2 leaves the enriched record
intact. The Notifications database enforces one confirmation per order, and the cancellation notification has its own
identity.

## Validation and delivery guarantees

- Both producer schemas are closed at the envelope, data, and item levels. Existing v1 readers continue to receive the
  original v1 payload. The updated reader accepts either version and requires a supported delivery option for v2.
- Producer schema conformance and consumer compatibility are checked separately. Notifications requires a readable
  event with a supported version, an event ID, an occurrence time, and an order ID. It uses an empty item list when
  `data.items` is omitted and tolerates unknown properties. Unreadable or unsupported events go to the queue's DLQ.
- An additive optional field requires a producer schema update and can retain the major version when consumers tolerate it.
  A new required field or a change to a field's type or meaning calls for a new major version.
- Delivery is at-least-once. The outbox relay uses publisher confirms, and queues are durable with persistent messages.
- The system tests use an exclusive observer queue to check the published payloads and AMQP properties against the
  contracts. They also exercise both delivery orders and redelivery through the Notifications API.
