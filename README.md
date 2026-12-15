# MSA v0: order and inventory reservation, with a storefront

This is a small, runnable microservice system for a software architecture study. A customer browses a catalog,
fills a cart and checks out. Inventory reserves every item or none of them. A confirmed order emits a versioned event,
and Notifications turns it into an in-app notification asynchronously. A confirmed order can be fully cancelled:
Inventory releases the whole reservation, and a second versioned event produces a cancellation notification.
Checkout offers a **Standard** or **Express** delivery option. It is published in `order.created.v2`, alongside the unchanged
`order.created.v1`, so Orders and Notifications can be upgraded independently ([details](#delivery-options-and-ordercreated-v2)).

| | |
|---|---|
| **Local URL** | **http://localhost:8080** (host port configurable with `UI_PORT`) |
| Services | **Orders**, **Inventory**, **Notifications** (Java 21, Spring Boot 4.0.10, Maven Wrapper) |
| Infrastructure | PostgreSQL 17.12 (one database per service), RabbitMQ 4.3.8, nginx 1.30.8 (web layer: pages + API gateway) |
| Contracts | [`contracts/openapi/`](contracts/openapi) (HTTP), [`contracts/events/`](contracts/events) (event schema, example, routing) |

![Storefront catalog](docs/screenshots/desktop-1-catalog.png)

```
                 browser / tests
                       │ http://localhost:${UI_PORT:-8080}
               ┌───────▼────────┐  pages: /  /products/{sku}  /cart  /checkout  /orders/{orderId}
               │  web (nginx)   │  /api/orders*, /api/checkout      → orders
               └──┬─────┬─────┬─┘  /api/products*, /api/reservations* (GET only) → inventory
                  │     │     │    /api/notifications* (GET only)  → notifications
     ┌────────────▼┐  ┌─▼──────────────┐  ┌▼──────────────────┐
     │   orders    │  │   inventory    │  │   notifications   │
     │  checkout,  ├─►│ POST /api/     │  │                   │
     │  outbox ────┼┐ │  reservations  │  │ @RabbitListener   │
     └──────┬──────┘│ └───────┬────────┘  └──┬──────────┬─────┘
            │       │ sync HTTP (all-or-     │          │
            │       │ nothing reservation,   │          │
            │       │ release on cancel)     │          │
            │       └──► RabbitMQ exchange orders.events (topic)
            │             ├ order.created.v1 ──► queue notifications.order-created.v1 ──┘
            │             ├ order.created.v2 ──► queue notifications.order-created.v2 (same service)
            │             └ order.cancelled.v1 ──► queue notifications.order-cancelled.v1 (same service)
     ┌──────▼──────┐  ┌───────▼────────┐  ┌──────────▼────────┐
     │ db: orders  │  │ db: inventory  │  │ db: notifications │   one PostgreSQL server,
     │ orders_svc  │  │ inventory_svc  │  │ notifications_svc │   CONNECT revoked from PUBLIC
     └─────────────┘  └────────────────┘  └───────────────────┘
```

---

## 1. Prerequisites

- Docker with Compose v2 (`docker compose`). Tested with Docker Desktop 4.57 (Engine 29.1.3, Compose v5.0.1) on Windows 11.
  The images are built inside Docker, so **the stack itself needs no local JDK or Maven**.
- **JDK 21** on the host, only to run the tests (`./mvnw` downloads Maven 3.9.12 itself).
- Free host ports: `8080` (UI), `5672` and `15672` (RabbitMQ, bound to 127.0.0.1). All three can be changed, see [§8](#8-configuration).
- The browser tests download Playwright's Chromium (≈150 MB) on their first run.
  To use an installed browser instead, pass `-Dbrowser.channel=msedge` or `-Dbrowser.channel=chrome`.

Commands below use `./mvnw` (bash, macOS/Linux, Git Bash). In PowerShell, use `.\mvnw.cmd` with the same arguments.

## 2. Clean start

```bash
docker compose down --volumes        # optional: delete all previous data, see "B. Full reset" below
docker compose build                 # builds orders, inventory, notifications and web images from source
docker compose up --wait             # starts everything; returns once all health checks pass
docker compose run --rm demo-data    # loads the demo catalog: products, descriptions, images, known stock
```

Then open **http://localhost:8080**.

`docker compose up --wait` waits for Compose health checks. Each Java service is checked with
`GET /actuator/health/readiness` (Spring Boot Actuator), which includes the database and, for Orders and
Notifications, RabbitMQ. PostgreSQL is checked with `pg_isready`, RabbitMQ with `rabbitmq-diagnostics`,
and nginx with `/healthz`. A first build downloads Maven dependencies into a BuildKit cache, which takes a few minutes.

### Demo data

`docker compose run --rm demo-data` sends [`demo-data/products.json`](demo-data/products.json) to Inventory's
internal `PUT /api/products` endpoint, from inside the Compose network. It is idempotent: every run writes each
product's name, description, image path and alt text, and sets its **available** quantity back to the listed value.

| SKU | Product | Available | | SKU | Product | Available |
|---|---|---|---|---|---|---|
| CB-005 | Cable organizer | 3 | | KB-001 | Mechanical keyboard | 25 |
| DL-007 | LED desk lamp | 12 | | LS-006 | Aluminium laptop stand | 10 |
| HB-004 | USB-C hub | 15 | | MN-003 | 27-inch monitor | 8 |
| HP-008 | Wireless headphones | 6 | | MS-002 | Wireless mouse | 40 |

Existing orders, reservations and notifications are kept. See [Resetting the demo](#resetting-the-demo) for the two reset procedures.

### Resetting the demo

There are two procedures with different scope. Run them in PowerShell from the repository root, the folder that holds
`compose.yaml`. Compose then selects the project **`msa-v0`** (the `name:` in `compose.yaml`).

| Data | A. Replenish demo stock | B. Full reset |
|---|---|---|
| Products, descriptions, images, available stock | set back to `demo-data/products.json` | deleted, then recreated from `demo-data/products.json` |
| Orders (confirmed, rejected, failed), checkout contact/delivery details, outbox | kept | **deleted** |
| Reservations (and the *reserved* counts) | kept | **deleted** |
| Notifications | kept | **deleted** |
| RabbitMQ state (queued and dead-lettered messages) | kept | **deleted** |
| Built images, repository files, other Compose projects | kept | kept |
| Browser cart | kept | kept, see [Starting with an empty cart](#starting-with-an-empty-cart) |

#### A. Replenish demo stock

With the stack running (`docker compose up --wait`):

```powershell
docker compose run --rm demo-data
```

This upserts every product listed in [`demo-data/products.json`](demo-data/products.json). It writes name, description,
image path and alt text, and **sets** the available quantity to the listed value. Products missing from the file are left unchanged.
It only calls Inventory's internal `PUT /api/products`. It does not touch the Orders or Notifications databases or the broker.

- **Existing orders, reservations and notifications remain.** Order pages such as `/orders/{orderId}` still open and still show their notification.
- Reservations are **not released** by this command. Available stock is overwritten, not recalculated from reservations.
  The *reserved* counts in `GET /api/products` therefore keep growing across replenishments, except where an order is
  cancelled (a cancellation releases that order's reservation, see [Full cancellation](#full-cancellation)).
- It is idempotent and safe to repeat. The system tests run it themselves before they make stock assertions.

#### B. Full reset

This is not reversible, and no backup is taken. First check which project and volumes are selected:

```powershell
docker compose ls --all                                                  # Compose projects, including stopped ones
docker compose config --format json | ConvertFrom-Json | Select-Object -ExpandProperty name   # expect: msa-v0
docker volume ls --filter label=com.docker.compose.project=msa-v0      # the volumes that will be deleted
```

Then reset, start, and load the demo catalog:

```powershell
docker compose down --volumes
docker compose up --wait
docker compose run --rm demo-data
```

- `docker compose down --volumes` stops and removes the project's containers and network and **deletes its named volumes**,
  `msa-v0_postgres-data` and `msa-v0_rabbitmq-data`. That **deletes every persisted demo record of this Compose project**:
  - the three databases: products and stock, reservations, orders with their checkout details and outbox, and notifications;
  - the RabbitMQ state, including messages still queued or in the dead-letter queue.
- Not affected: the built images (`up --wait` reuses them; add `--build` after source changes), files in the repository,
  and volumes of other Compose projects.
- On the next `up`, PostgreSQL runs `infra/postgres/init` again. That recreates the roles, databases and privileges,
  using the current `*_DB_PASSWORD` values. Each service re-applies its Flyway migrations, and RabbitMQ re-imports `definitions.json`.
  The catalog stays empty until `docker compose run --rm demo-data` has run.
- Order URLs from before the reset then show *Order not found*.
- **Project selection:** if the stack was started under another project name (`docker compose -p <name> ...` or
  `$env:COMPOSE_PROJECT_NAME`), use the same name for all three commands, e.g. `docker compose -p <name> down --volumes`.
  Otherwise the command targets `msa-v0` and leaves the other project's data untouched.

#### Starting with an empty cart

The cart is **not** server data. It lives in the browser's `localStorage` under the key `msa-demo.cart`, for the origin
`http://localhost:8080`. Each browser profile, and each `UI_PORT`, has its own cart. Neither procedure above changes it.
After a full reset the same demo SKUs exist again, so an old cart still shows its items.

To start with an empty cart, use any one of these:

- Open http://localhost:8080/cart and click *Remove* on each line. A confirmed checkout also empties the cart.
- Clear only the cart: on any storefront page, open the browser's developer tools (F12), and in the *Console* run
  `localStorage.removeItem('msa-demo.cart')`. Then reload the page.
- Clear the site data for `http://localhost:8080` (developer tools → *Application* → *Storage* → *Clear site data*,
  or the browser's site settings). This also removes the per-tab `sessionStorage` entry that holds only the last placed order ID.
- Use a new private/incognito window. It starts with empty storage and discards it when closed.

Checkout contact and delivery details are never stored in the browser, so there is nothing else to clear.

### Upgrading an existing stack (new queues)

Full cancellation added the queues `notifications.order-cancelled.v1` and `.dlq`. Delivery options added
`notifications.order-created.v2` and `.dlq`, with their bindings, to [`infra/rabbitmq/definitions.json`](infra/rabbitmq/definitions.json).
RabbitMQ imports that file only when it boots, and `docker compose up --build` does not recreate the RabbitMQ container for a
changed bind-mounted file. Until RabbitMQ restarts, Notifications cannot find its new queue (so it does not become healthy),
and Orders' `order.created.v2` events would be unroutable and dropped. **Restart RabbitMQ before the new services.**
The Flyway migrations (Orders `V3`–`V5`, Inventory `V3`, Notifications `V2`–`V3`) apply automatically to existing data;
existing orders become `STANDARD`. Upgrade an existing stack with:

```powershell
docker compose build
docker compose restart rabbitmq      # re-imports definitions.json (existing queues and messages are kept)
docker compose up --wait
```

A fresh stack, or one after [B. Full reset](#b-full-reset), needs nothing extra. After the broker, Orders and Notifications
may also be upgraded one at a time, in either order (`docker compose up -d --wait orders`, then `... notifications`, or the
reverse); see [the upgrade order](contracts/events/README.md#ordercreated-v2-delivery-option-rolling-upgrade).

### Stop

```powershell
docker compose down              # stop; data stays in the postgres-data and rabbitmq-data volumes
```

To stop **and** delete all data, use [B. Full reset](#b-full-reset).

## 3. Demo flow

Screenshots of every step at desktop (1280 px) and narrow (390 px) width are in [`docs/screenshots/`](docs/screenshots).
They are regenerated against the running stack with `./mvnw -f system-tests/pom.xml test -Pscreenshots`.

| Step | What to do | What you see | Desktop / narrow |
|---|---|---|---|
| 1. Catalog | Open http://localhost:8080 | Product cards with image, name, description and **live availability** from Inventory ("25 in stock", "Only 3 left", "Out of stock"). Refreshed every 15 s. | [desktop](docs/screenshots/desktop-1-catalog.png) · [narrow](docs/screenshots/mobile-1-catalog.png) |
| 2. Product | Click *Mechanical keyboard* (`/products/KB-001`) and choose 2 | Larger image, description, availability, quantity selector, then "Added 2 × Mechanical keyboard"; the header cart count shows 2 | [desktop](docs/screenshots/desktop-2-product.png) · [narrow](docs/screenshots/mobile-2-product.png) |
| 3. Cart | Add 3 × *Cable organizer*, open **Cart** (`/cart`) | Lines with quantity −/+/edit and *Remove*. The cart survives navigation and refresh. | [desktop](docs/screenshots/desktop-3-cart.png) · [narrow](docs/screenshots/mobile-3-cart.png) |
| 4. Validation | *Proceed to checkout*, enter `ada@example` as email, *Place order* | Field errors returned by the **Orders** service, shown next to each field | [desktop](docs/screenshots/desktop-4-checkout-validation.png) · [narrow](docs/screenshots/mobile-4-checkout-validation.png) |
| 5. Stock changed | Meanwhile someone else buys a cable organizer (see below), then *Place order* with valid details | "Cable organizer: you asked for 3, only 2 are available now." Nothing was reserved, and the cart and form are kept. | [desktop](docs/screenshots/desktop-5-checkout-insufficient-stock.png) · [narrow](docs/screenshots/mobile-5-checkout-insufficient-stock.png) |
| 6. Correct | *Review cart*, then *Change to 2* | Cart corrected | [desktop](docs/screenshots/desktop-6-cart-corrected.png) · [narrow](docs/screenshots/mobile-6-cart-corrected.png) |
| 7. Confirm | Check out again | Redirect to **`/orders/{orderId}`**: order ID, items, quantities, status `CONFIRMED`; a **pending** state until the notification exists | [desktop](docs/screenshots/desktop-7-order-pending-notification.png) · [narrow](docs/screenshots/mobile-7-order-pending-notification.png) |
| 8. Notification | Wait (normally < 1 s) | The notification returned by the Notifications API; the cart is now empty | [desktop](docs/screenshots/desktop-8-order-confirmed.png) · [narrow](docs/screenshots/mobile-8-order-confirmed.png) |
| 9. Reopen | Copy the `/orders/{orderId}` URL into another browser | The same order page, built only from the URL | [empty cart](docs/screenshots/desktop-9-cart-empty.png) |
| 7a. Delivery option | At checkout choose **Express** (Standard is pre-selected) | The order page shows *Delivery: Express*; the confirmation notification ends with "Delivery: Express." and shows a *Delivery* row once `order.created.v2` has been processed | (no screenshot yet) |
| 10. Cancel | On a confirmed order's page, *Cancel order*, then *Yes, cancel order* (*Keep order* changes nothing) | Status `CANCELLED`, "Your order is cancelled", no cancel action any more; the `ORDER_CANCELLED` notification appears above the kept confirmation notification. The catalog shows the stock back. If Inventory is down (`docker compose stop inventory`), the page shows *Cancellation in progress* (`CANCELLATION_PENDING`) and turns to `CANCELLED` by itself after `docker compose start inventory`. | (no screenshot yet) |

To simulate "someone else buys" from a terminal (all through public APIs):

```bash
curl -s -X POST localhost:8080/api/checkout -H 'Content-Type: application/json' -d '{"items":[{"sku":"CB-005","quantity":1}],"customer":{"name":"Other Customer","email":"other@example.com"},"deliveryAddress":{"line1":"2 Side Street","city":"Testville","postalCode":"12345","country":"Testland"}}'
```

To see the pending state for longer, stop Notifications before checking out (`docker compose stop notifications`) and
start it again afterwards (`docker compose up -d --wait notifications`). The event waits in its durable queue, and the open
order page shows the notification as soon as it has been processed.

## 4. Services, responsibilities and data ownership

| Service | Responsibility | Owns (database) | Public API ([OpenAPI](contracts/openapi)) | Talks to |
|---|---|---|---|---|
| **Inventory** | Product records (name, **description, image path, alt text**), stock, reservations and their **release** | `products`, `reservations`, `reservation_items` | `GET /api/products[/{sku}]`, `GET /api/reservations/{orderId}`; internal: `POST /api/reservations`, **`POST /api/reservations/{orderId}/release`**, `PUT /api/products` | nobody (it is called) |
| **Orders** | Order creation, **checkout with contact and delivery details and delivery option**, **full cancellation**, order status, event publication | `orders` (incl. `delivery_option`), `order_items`, **`order_delivery_details`**, `order_cancellations`, `outbox` | `POST /api/orders` (unchanged), **`POST /api/checkout`**, **`POST /api/orders/{orderId}/cancel`**, `GET /api/orders/{orderId}` | Inventory (sync HTTP), RabbitMQ (publishes `order.created.v1`, **`order.created.v2`**, **`order.cancelled.v1`**) |
| **Notifications** | Consumes `order.created.v1`, **`order.created.v2`** and **`order.cancelled.v1`**, exposes the in-app notifications (one confirmation per order, enriched with the delivery option) | `notifications` | `GET /api/notifications?orderId=`, `GET /api/notifications/{id}` | RabbitMQ |
| **web** (nginx) | Storefront pages, static assets (CSS, JS, product images), same-origin routing to the APIs | none (only the browser cart, see below) | pages, `/api/*` proxy | all three, via HTTP |

### What changed for the storefront iteration

- **Inventory** gained catalog content on its product record (`V2__product_catalog_fields.sql`: `description`,
  `image_url`, `image_alt`). The image *files* are static assets of the web layer
  ([`web/public/images/products/`](web/public/images/products), original CC0 artwork, see
  [`CREDITS.md`](web/public/images/products/CREDITS.md)). Inventory stores their path and alt text. The `PUT /api/products`
  upsert accepts the new fields optionally, so older callers that send only `sku`, `name` and `available` keep the catalog content.
- **Orders** gained `POST /api/checkout`. It calls the **same** `OrderService.create` workflow as `POST /api/orders`:
  same `PENDING` → reservation → `CONFIRMED`/`REJECTED` steps, same outbox, same event. It also validates
  name, email and delivery address with Bean Validation and stores them in `order_delivery_details` (`V2__order_delivery_details.sql`),
  in the same transaction as the pending order. A `400` now carries a structured `fieldErrors` list in addition to the v0 `errors` strings.
  Contact details are **not** returned by `GET /api/orders/{id}` (no authentication exists; order URLs are shareable)
  and are **not** in `order.created.v1`. Both points are covered by tests.
- **Notifications** is unchanged. The order page reads its existing `GET /api/notifications?orderId=` API.
- **Unchanged contracts:** `POST /api/orders`, `GET /api/orders/{id}`, the `order.created.v1` schema, the routing
  and the broker topology. OpenAPI versions moved to 1.1.0 (additive changes only).

### Data ownership rules (unchanged)

- **Database permissions enforce ownership.** One PostgreSQL server hosts three databases. Each one is owned by its
  service's login role (`orders_svc`, `inventory_svc`, `notifications_svc`). `CONNECT` is revoked from `PUBLIC`
  ([`infra/postgres/init/01-service-databases.sh`](infra/postgres/init/01-service-databases.sh)), so a service
  cannot even open another service's database. `DataOwnershipSmokeTest` verifies this.
  Each service migrates its own schema with Flyway (`src/main/resources/db/migration`).
- Cross-service references are **IDs only** (`order_items.sku`, `notifications.order_id`, cart SKUs).
  Data crosses boundaries only through the documented HTTP APIs and the v1 event.
- **The browser cart stores only product IDs and quantities** (`localStorage["msa-demo.cart"] = [{"sku":"KB-001","quantity":2}]`).
  Names, images and stock are always re-read from Inventory. Contact details are never put in browser storage.
- Broker permissions follow the same idea ([`infra/rabbitmq/definitions.json`](infra/rabbitmq/definitions.json)).

### Checkout flow and stock decisions

1. The cart page shows current availability **for information only**. It warns ("Only 2 available right now")
   and offers a one-click correction, but it does not block checkout.
2. `POST /api/checkout` → Orders validates the body (`400` with `fieldErrors`, nothing stored or reserved; this includes an
   explicitly invalid `deliveryOption`). It stores the order as `PENDING` together with its delivery details and delivery option
   (`STANDARD` if omitted), then calls `POST /api/reservations` on Inventory.
3. **Inventory decides**: in one transaction it locks the product rows (`SELECT … FOR UPDATE`, SKU order), checks every line,
   and only then decrements stock and records the reservation. A shortage on any line means **no partial reservation**.
4. Confirmed → `201`, outbox events `order.created.v1` and `order.created.v2`. The browser clears the cart and navigates to `/orders/{orderId}`.
   Rejected → `409` with `shortages`. The browser keeps the cart and the form and explains each shortage with the product name.
5. The order page polls `GET /api/notifications?orderId=` (1 s interval, at most 90 attempts) and shows a pending state
   until the notification exists. Temporary `502`s while Notifications restarts keep it pending.

`409` body (RFC 9457), unchanged from v0:

```json
{
  "type": "urn:msa-v0:problem:insufficient-stock", "title": "Insufficient stock", "status": 409,
  "detail": "At least one item does not have enough available stock. Nothing was reserved.",
  "instance": "/api/checkout", "orderId": "1c05986f-9b71-4035-8a2a-66ecccc6d4af", "orderStatus": "REJECTED",
  "shortages": [ { "sku": "CB-005", "requested": 3, "available": 2 } ]
}
```

Other problem types: `invalid-order` (400, with `errors` and `fieldErrors`), `unknown-product` (422),
`inventory-unavailable` (503), `not-found` (404), `order-not-cancellable` (409, cancellation of a never-confirmed order),
and `forbidden` (403, from the gateway for internal operations).

### Full cancellation

`POST /api/orders/{orderId}/cancel` (no body, through the gateway like every `/api/orders*` call) cancels a **confirmed** order
completely. The cancellation recovers by itself when Inventory is temporarily unavailable or its answer is lost.

1. Orders loads the order. Unknown → `404`. Already `CANCELLED` → `200` with the order. Already `CANCELLATION_PENDING` → `202` with
   the order. In both repeat cases nothing else happens: no Inventory call and no event. `PENDING`, `REJECTED` or `FAILED` (never
   confirmed) → `409`, problem type `order-not-cancellable`.
2. **Accept durably.** In one Orders transaction: `CONFIRMED` → `CANCELLATION_PENDING` (conditional update; one of several
   concurrent requests wins) plus a row in `order_cancellations` (attempt count, next attempt time, last error). From here on the
   cancellation survives an Orders restart.
3. **Release.** Orders calls Inventory's internal `POST /api/reservations/{orderId}/release`. **Inventory decides and changes the stock.**
   In one transaction it locks the reservation row, adds each reserved quantity back to its own SKU's `available`, and marks the
   reservation `RELEASED`, so it no longer counts in `reserved`. Other products and reservations are untouched. The call is
   idempotent: a repeat returns the same released reservation and changes nothing, so the stock is released **once**.
4. **Complete, only with Inventory's `200`.** In one Orders transaction: `CANCELLATION_PENDING` → `CANCELLED` (conditional update;
   `updatedAt` = cancellation time), **`order.cancelled.v1`** into the outbox with the quantities from Inventory's answer, and the
   `order_cancellations` row marked completed. The request answers `200`.
5. **Otherwise recover.** If Inventory is unreachable, times out (`INVENTORY_TIMEOUT`, default 3 s), or its successful answer is lost,
   the request answers **`202`** with status `CANCELLATION_PENDING` and nothing is published. Orders' `CancellationRecovery` job
   (every 1 s) claims due rows with `FOR UPDATE SKIP LOCKED` and repeats steps 3–4. The first retry waits for the in-flight request
   attempt to end (1 s + 2 × timeout); later retries back off 2 s, 4 s, 8 s, then every 10 s. The `CANCELLATION_RETRY_*` variables
   tune this. Once Inventory answers, the order becomes `CANCELLED` without another request. Whichever caller wins step 4's status
   change (request or recovery job) writes the one event.
6. Notifications consumes the event from `notifications.order-cancelled.v1` and stores one `ORDER_CANCELLED` notification.
   It ignores re-deliveries (unique `event_id`), and a partial unique index allows only one cancellation notification per order.
   The order's `ORDER_CONFIRMED` notification stays.

The order page shows *Cancel order* only for confirmed orders and asks for confirmation inline. After a `200` it shows `CANCELLED`
and polls the Notifications API until the `ORDER_CANCELLED` notification exists. After a `202`, or when a pending order is opened,
it shows *Cancellation in progress* and re-reads the order every 2 s. As soon as the order is `CANCELLED` it switches to the
cancelled state and waits for the notification, without the user cancelling again.
Reservation rows are kept as `RELEASED` for traceability, and `GET /api/reservations/{orderId}` shows `status` and `releasedAt`.

**Exercising the failure modes against the running stack.** Inventory unavailable: `docker compose stop inventory`, cancel (→ `202`),
then `docker compose start inventory`. Lost answer: start the optional proxy, point Orders at it, and make it drop Inventory's
answers. The release still happens in Inventory:

```bash
docker compose --profile faults up -d inventory-proxy
INVENTORY_BASE_URL=http://inventory-proxy:8080 docker compose up -d --wait orders
curl -s -X POST localhost:8474/proxies/inventory/toxics -H 'Content-Type: application/json' \
  -d '{"name":"drop","type":"timeout","stream":"downstream","attributes":{"timeout":0}}'
# cancel a confirmed order → 202; GET /api/reservations/{id} already shows RELEASED, the order stays CANCELLATION_PENDING
curl -s -X DELETE localhost:8474/proxies/inventory/toxics/drop          # answers flow again → order becomes CANCELLED
docker compose up -d --wait orders && docker compose --profile faults rm -s -f inventory-proxy   # back to normal
```

### Delivery options and order.created v2

- **Checkout** takes an optional top-level `deliveryOption`: `STANDARD` or `EXPRESS`. When it is omitted (or `null`), existing
  clients get `STANDARD`. Any other value (`express`, `""`, `OVERNIGHT`, a number) → `400` with
  `fieldErrors: [{field: deliveryOption, …}]`, before anything is stored or reserved.
- The option is stored on the order (`orders.delivery_option`, Orders `V5`; existing orders are `STANDARD`). Every order
  representation returns it as `deliveryOption`, and the legacy `POST /api/orders` creates `STANDARD` orders.
  This is an additive change to the order response.
- **Events.** For every confirmed order, Orders writes **two outbox rows in the confirmation transaction**: the unchanged
  `order.created.v1`, and `order.created.v2`. v2 is the closed v1 schema with `eventVersion: 2` and a required
  `data.deliveryOption`; it has its own `eventId`, `type = order.created.v2` and header `event-version = 2`. Both exist only
  for confirmed orders, after Inventory reserved the stock. A v1 consumer keeps working unchanged.
- **Notifications** consumes both (queues `notifications.order-created.v1` and `.v2`) and keeps **exactly one
  `ORDER_CONFIRMED` notification per order** (unique `(order_id, type)`). Whichever version arrives first creates it, and v2
  enriches that same record (`deliveryOption`, message `… Delivery: Express.`). A later v1 or any redelivery leaves it as is,
  also under concurrency. Its `id`, `eventId` and lookup by `?orderId=` are unchanged.
- **Storefront:** checkout has a *Delivery option* group with Standard pre-selected. The order page shows *Delivery* from
  the order, and the confirmation notification shows it once v2 has been processed. The page keeps checking for up to
  ~20 s after the confirmation appears, because v1 may be processed before v2.

### Event contracts

`order.created` **v1** (unchanged), `order.created` **v2** (delivery option) and `order.cancelled` **v1** go to topic exchange
`orders.events` with routing keys `order.created.v1`, `order.created.v2` and `order.cancelled.v1`. The version appears in the
routing-key suffix, the AMQP `type` property and `event-version` header, and the payload's `eventVersion`. All have a closed
JSON Schema. See [`contracts/events/README.md`](contracts/events/README.md), including the rolling-upgrade order.

## 5. Web layer

[`web/`](web) is nginx with plain HTML, CSS and JavaScript ES modules. There is no build step and no framework.
nginx maps stable URLs to page templates and proxies `/api/*` to the owning service, so the browser calls the real
APIs on the same origin.

| URL | Template / script | Data from |
|---|---|---|
| `/` | `index.html`, `js/pages/home.js` | Inventory `GET /api/products` |
| `/products/{sku}` | `product.html`, `js/pages/product.js` | Inventory `GET /api/products/{sku}` |
| `/cart` | `cart.html`, `js/pages/cart.js` | browser cart + Inventory `GET /api/products` |
| `/checkout` | `checkout.html`, `js/pages/checkout.js` | Orders `POST /api/checkout` |
| `/orders/{orderId}` | `order.html`, `js/pages/order.js` | Orders `GET /api/orders/{id}` and `POST /api/orders/{id}/cancel`, Notifications `GET /api/notifications?orderId=` |

Shared modules: `js/api.js` (all HTTP calls), `js/cart-store.js` (the only code touching cart storage),
`js/layout.js` (header with live cart count, footer), `js/ui.js` (DOM helpers, availability badges) and
`css/store.css` (one stylesheet; responsive grid with breakpoints at 860 px and 560 px).
Every page has explicit loading, empty, error and not-found states. The order page also has pending and timeout states for the notification,
and for a confirmed order an inline-confirmed *Cancel order* action with busy and error states.

## 6. Tests

| What | Command | Needs |
|---|---|---|
| Service unit/integration tests (all three services) | `./mvnw verify` | JDK 21; Docker for the Inventory Testcontainers test (skipped without Docker) |
| One service only | `./mvnw -f orders/pom.xml verify` (or `inventory`, `notifications`) | same |
| **Black-box smoke tests** | `./mvnw -f system-tests/pom.xml test` | running stack (`docker compose up --wait`), Docker CLI on PATH |
| **Browser journeys** | `./mvnw -f system-tests/pom.xml test -Pbrowser` | running stack |
| **Cancellation recovery** | `./mvnw -f system-tests/pom.xml test -Precovery` | running stack; stops/restarts `inventory` and `orders`, starts the `inventory-proxy` (profile `faults`, image `ghcr.io/shopify/toxiproxy`) on API port `8474` (`-Dtoxiproxy.port`, `TOXIPROXY_API_PORT`); restores the stack afterwards |
| README screenshots | `./mvnw -f system-tests/pom.xml test -Pscreenshots` | running stack; writes `docs/screenshots/` |

The system tests never start the stack. They reset demo stock themselves with the documented
`docker compose run --rm demo-data` command, and they assert stock *changes* relative to values read just before
each action, so they can be repeated against the same stack or a fresh one. A failing test exits non-zero, and every
assertion is labelled. Reports go to `system-tests/target/surefire-reports/`. Browser tests also save one screenshot
per test in `system-tests/target/test-artifacts/`.

**Smoke suite** (`@Tag("smoke")`, 37 checks):

| Test | Covers |
|---|---|
| `OrderFlowSmokeTest` (4) | v0 `POST /api/orders`: confirmed multi-item order with exact stock deltas, reservation and notification; insufficient stock → `409`, no partial reservation, no notification (checked with a sentinel order, not a sleep); persistence across `docker compose restart` of the three services; `400`/`422`/`404`/`403` |
| `StorefrontApiSmokeTest` (5) | catalog fields and served images for every product; `POST /api/checkout` → `201`, delivery details present in the Orders database (queried as `orders_svc`) and absent from `GET /api/orders/{id}`; checkout validation → `400` with the six expected `fieldErrors` and unchanged stock; checkout insufficient stock → `409`, no reservation, `REJECTED`; storefront page URLs |
| `OrderCreatedEventContractTest` (3) | a **separate** exclusive queue bound to `orders.events`/`order.created.v1`; the actually published payload validates against the v1 schema; AMQP properties; checkout events contain **no** contact or address data; checked-in example is valid |
| `DataOwnershipSmokeTest` (9) | each service role can connect only to its own database |
| `OrderCancellationSmokeTest` (3) | cancel a confirmed order → `200` `CANCELLED` in the existing shape, lookup shows `CANCELLED`, exact stock release per SKU (available +n, reserved −n), others and another order's reservation untouched, reservation `RELEASED`, one `ORDER_CANCELLED` notification and the confirmation kept; repeated cancel → same `200`, no stock change, no second notification (sentinel); unknown → `404`; rejected order → `409`; release not reachable via the gateway (`403`) |
| `DeliveryOptionSmokeTest` (6) | checkout with `STANDARD` and with `EXPRESS`: stored, returned by `GET /api/orders/{id}`, stock reserved as before, one confirmation notification naming the option; omitted → `STANDARD`; `OVERNIGHT`/`express`/`""`/`1` → `400` field error and unchanged stock; legacy `POST /api/orders` → `STANDARD`; an `EXPRESS` order is cancelled as before |
| `OrderCreatedV2EventContractTest` (2) | separate queues for `order.created.v1` and `.v2`: a checkout publishes exactly one of each for the same order with distinct event IDs; v1 conforms to the unchanged v1 schema (no `deliveryOption`), v2 to the v2 schema; AMQP properties incl. numeric `event-version`; no contact data; legacy order → v2 `STANDARD`; examples valid |
| `RollingCompatibilitySmokeTest` (3) | synthetic events published to `orders.events` **as the broker admin** (local dev credentials; random order IDs): only v1 (older producer) → one plain confirmation; v1→v2 → same record enriched; v2→v1 → option kept; redeliveries change nothing |
| `OrderCancelledEventContractTest` (2) | separate queue bound to `order.cancelled.v1`: published payload validates against the closed schema, AMQP properties, released quantities, `occurredAt` = cancellation time, exactly one event despite a repeated cancel; checked-in example is valid |

**Browser journeys** (`@Tag("browser")`, Playwright, headless Chromium, bounded auto-retrying assertions):

| Test | Journey |
|---|---|
| `cartSurvivesNavigationAndRefresh` | product page → add 2 → header navigation → cart → **reload** → quantity still 2; change quantity and remove lines; storage holds exactly `[{"sku":"KB-001","quantity":2}]` |
| `checkoutConfirmsOrder` | add items → checkout; empty and malformed details are rejected **by Orders** (`400`, field messages shown) → valid details → `/orders/{id}`: `CONFIRMED`, items and quantities, notification with the **same order ID**; cart cleared; **exact stock change** via the API (−2 / −1, others untouched); product page shows 23 |
| `insufficientStockKeepsCart` | cart holds 3 cable organizers, another customer buys 1 → checkout shows the shortage, stays on `/checkout`, **cart and form retained**, stock identical, reservation `404`, order `REJECTED`; then *Change to 2* → successful checkout; no notification for the rejected attempt |
| `reopenOrderByDirectUrl` | a fresh browser context opens `/orders/{id}` directly and after reload: status, items, notification; unknown ID → not-found state |
| `pendingNotificationState` | with Notifications stopped, the order page shows the pending state; after `up --wait notifications` the notification appears |
| `pendingCancellationCompletesWithoutResubmitting` | Inventory stopped → *Cancel order* → `202`, page shows *Cancellation in progress* / `CANCELLATION_PENDING`, no cancel action, confirmation kept; reload keeps it; Inventory started → the page turns `CANCELLED` and shows the `ORDER_CANCELLED` notification without another click; exact stock release, one notification |
| `checkoutWithExpressDelivery` | checkout: *Standard* pre-selected → choose *Express* → request carries `EXPRESS` → order page *Delivery: Express*, notification shows *Delivery: Express* and the message names it; after reload the same |
| `cancelOrderFromDetailPage` | confirmed order page → *Cancel order* → *Keep order* changes nothing → *Yes, cancel order* → `CANCELLED`, banner, cancel action gone, `ORDER_CANCELLED` notification with the same order ID, confirmation notification still shown; exact stock release; after reload still cancelled with both notifications |

Test settings (pass with `-D...`): `ui.baseUrl` (default `http://localhost:8080`), `rabbitmq.port` (default `5672`),
`async.timeoutSeconds` (default `30`), `compose.dir` (default: repository root), `browser.headed`, `browser.channel`,
`rabbitmq.adminUser` / `rabbitmq.adminPassword` (default `admin` / `admin_dev_pw`, only for `RollingCompatibilitySmokeTest`),
`toxiproxy.port` (default `8474`, recovery tests).

## 7. Main architectural decisions (and why)

| # | Decision | Reason | Trade-off accepted |
|---|---|---|---|
| 1 | **Synchronous HTTP for reservation**, **asynchronous event for notification** | The customer needs an immediate yes/no on stock. A notification is a side effect that must not block or fail the order. | Orders depends on Inventory being up (`503` otherwise). |
| 2 | **Inventory alone decides reservations**, atomically in one local DB transaction with row locks; catalog stock is informational | All-or-nothing without distributed transactions. Stock has a single authority, and the storefront never pre-reserves. | A customer can learn about a shortage only at checkout (explained, cart kept). |
| 3 | **Checkout is a new Orders endpoint that reuses `OrderService.create`**, not a change to `POST /api/orders` | The existing API and its tests stay untouched. Both paths share one reservation and event workflow. | Two entry points to keep consistent (shared code, both tested). |
| 4 | **Contact/delivery details stay in Orders**: own table, not in `GET /api/orders/{id}`, not in the event | Least data in the event, so consumers cannot depend on PII. Order URLs carry no PII without authentication. | Consumers needing an address would need an explicit, versioned contract later. |
| 5 | **Catalog content on Inventory's product record; image files as web assets** | One owner for product data. Images are served cheaply by nginx. | Image paths in Inventory must match files deployed with the web layer. |
| 6 | **Browser cart = SKUs + quantities in `localStorage`** | Survives navigation and refresh without a cart service. Holds no stale names, stock or personal data. | Per-browser only; not shared across devices. |
| 7 | **Transactional outbox + publisher confirms, at-least-once; idempotent consumer** | No dual-write loss: an event exists if and only if the order is confirmed. | Up to ~250 ms extra latency; possible duplicates (de-duplicated). |
| 8 | **Version in routing key + headers + payload** | v2 can later run side by side with v1. | More bindings when versions coexist. |
| 9 | **Broker topology as code**; least-privilege broker users; DLQ | No startup-order races, and the topology can be reviewed. | Changing broker credentials means regenerating `definitions.json`. |
| 10 | **One PostgreSQL server, one database + role per service, CONNECT revoked** | Ownership enforced by permissions at low local cost. | Shared failure domain. |
| 11 | **nginx web layer: pages, stable URLs, same-origin API routing, read-only Inventory/Notifications** | No CORS. Internal operations are not public. Restarted containers are re-resolved per request. | Not an auth gateway. |
| 12 | **Framework-free pages with shared modules** | No build toolchain to study or maintain, and each page script is independent. | Some DOM code by hand. |
| 13 | **RFC 9457 problem details**, plus structured `fieldErrors` | One error format. The UI maps server validation onto fields. | — |
| 14 | **Contracts tested at three levels** (producer, consumer, black-box payload) | Catches drift on either side and in the real wiring. | OpenAPI is hand-written and checked by behaviour, not generated. |
| 15 | **Each service is a separate Maven project** sharing the root Maven Wrapper | Independent builds with no shared code library. | Dockerfiles use the repository root as build context. |
| 16 | **Cancellation = durable acceptance in Orders, then idempotent release in Inventory, then status change + event in one Orders transaction; a recovery job retries unconfirmed releases** | Usually the customer gets an immediate, final answer (`200`). A temporary Inventory failure or a lost answer is absorbed (`202`, completed automatically, also after a restart) instead of failing the request. Stock has one authority. The event is only published after Inventory confirmed the release. Idempotent release + conditional status updates give one release and one logical event without distributed transactions. | Between acceptance and completion the order is `CANCELLATION_PENDING` while its stock may already be released. Clients must handle `202` and poll the order. |
| 17 | **New required event field → `order.created.v2` published alongside unchanged v1 (same outbox transaction); consumer merges both into one record** | v1 consumers and the closed v1 schema stay valid, so Orders and Notifications can be upgraded independently. One upsert keyed by `(order_id, type)` makes arrival order, redelivery and concurrency irrelevant. | Two messages per confirmation until v1 is retired. A confirmation can briefly appear without its delivery option (v1 processed first). |

## 8. Configuration

Override with environment variables or an `.env` file next to `compose.yaml`:

| Variable | Default | Purpose |
|---|---|---|
| `UI_PORT` | `8080` | Host port of the storefront / gateway (bound to 127.0.0.1). If changed, pass `-Dui.baseUrl=http://localhost:<port>` to the tests. |
| `RABBITMQ_AMQP_PORT` | `5672` | Host port for AMQP (used by the event contract test: `-Drabbitmq.port=<port>`) |
| `RABBITMQ_UI_PORT` | `15672` | RabbitMQ management UI (user `admin`, password `admin_dev_pw`) |
| `POSTGRES_ADMIN_PASSWORD`, `ORDERS_DB_PASSWORD`, `INVENTORY_DB_PASSWORD`, `NOTIFICATIONS_DB_PASSWORD` | dev values | Database credentials. Applied only when the `postgres-data` volume is first created. |
| `INVENTORY_BASE_URL` | `http://inventory:8080` | Where Orders calls Inventory. Point it at `http://inventory-proxy:8080` (profile `faults`) to inject failures. |
| `INVENTORY_TIMEOUT` | `3s` | Orders' connect and read timeout for Inventory calls. A release whose answer does not arrive in time stays pending and is retried. |
| `CANCELLATION_RETRY_INITIAL_DELAY`, `CANCELLATION_RETRY_MAX_DELAY`, `CANCELLATION_RETRY_POLL_INTERVAL` | `1s`, `10s`, `1s` | Retry backoff for pending cancellations (Orders service environment; not passed through `compose.yaml` by default). |
| `TOXIPROXY_API_PORT` | `8474` | Host port of the optional `inventory-proxy` API (profile `faults`, recovery tests). |

Example: `UI_PORT=9090 docker compose up --wait` (PowerShell: `$env:UI_PORT=9090; docker compose up --wait`).

All credentials in this repository are **local development defaults** and are not secrets.
PostgreSQL is not published on the host. Use `docker compose exec postgres psql -U postgres` to inspect it.

## 9. Known limitations (deliberate; later tasks)

- **Only full cancellation.** No partial cancellation, reservation expiry, payment or shipping. Reservations are released only by a full cancellation.
- **v1 and v2 are both published indefinitely.** Retiring `order.created.v1` (stop publishing, then remove its queue and binding)
  is a later step, once no v1 consumer remains. The delivery option has no price or delivery-time effect in this demo.
- **v2 waits for an upgraded Notifications.** With a new Orders and an old Notifications, v2 events accumulate in
  `notifications.order-created.v2` until Notifications is upgraded; nothing monitors that queue or its DLQ.
- **Pending cancellations retry forever.** A cancellation whose release Inventory never confirms stays `CANCELLATION_PENDING` and is
  retried every `CANCELLATION_RETRY_MAX_DELAY` (10 s). An example is a `404` because Inventory lost the reservation. Nothing alerts
  on this; `order_cancellations.attempts` and `last_error` in the Orders database show it.
- **No compensation or reconciliation.** If Inventory reserves but its response is lost, or Orders crashes between
  the reservation and the confirmation, the order stays `FAILED`/`PENDING` while the reservation exists.
- **No event evolution yet.** Checkout details are deliberately not in `order.created.v1`.
- No prices or totals. The catalog shows availability only, which is all this study needs.
- No authentication. Anyone with an order URL can see that order's items and status (no contact details).
- The cart is per browser (`localStorage`). There is no server-side cart.
- Single instance per service. The DLQs `notifications.order-created.v1.dlq` and `notifications.order-cancelled.v1.dlq` are not monitored.
- Demo-data loading resets *available* stock but keeps historical reservations.

## 10. Repository layout

```
compose.yaml                 stack definition (build, health checks, volumes, demo-data tool)
pom.xml, mvnw, .mvn/         aggregator (not a parent) + Maven Wrapper (Maven 3.9.12)
orders/ inventory/ notifications/   one Spring Boot service each: pom.xml, Dockerfile, src/
contracts/openapi/           HTTP contracts (OpenAPI 3.1; Orders and Inventory 1.1.0)
contracts/events/            order.created v1 + v2 and order.cancelled v1 JSON Schemas, example payloads, routing & versioning
infra/postgres/init/         per-service databases, roles, privileges
infra/rabbitmq/              broker config, topology, users, permissions
infra/toxiproxy/             proxy definition for the optional fault-injection service inventory-proxy (profile "faults")
web/nginx.conf               page routes, API routing, method restrictions
web/public/                  storefront pages, css/, js/ (pages + shared modules), images/products/ (CC0 SVGs + CREDITS.md)
demo-data/products.json      demo catalog: products, descriptions, image paths, alt text, stock
docs/screenshots/            desktop + narrow screenshots of the demo flow
system-tests/                smoke tests, event contract test, Playwright journeys, screenshot capture
```
