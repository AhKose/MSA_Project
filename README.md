# MSA v0: order and inventory reservation, with a storefront

This is a small, runnable microservice system for a software architecture study. A customer browses a catalog,
fills a cart and checks out. Inventory reserves every item or none of them. A confirmed order emits a versioned event,
and Notifications turns it into an in-app notification asynchronously. A confirmed order can be cancelled in full:
Inventory releases its stock, Orders emits `order.cancelled.v1`, and Notifications adds a cancellation notification.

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
               │  web (nginx)   │  /api/orders* (incl. POST /api/orders/{id}/cancel), /api/checkout → orders
               └──┬─────┬─────┬─┘  /api/products*, /api/reservations* (GET only) → inventory
                  │     │     │    /api/notifications* (GET only)  → notifications
     ┌────────────▼┐  ┌─▼──────────────┐  ┌▼──────────────────┐
     │   orders    │  │   inventory    │  │   notifications   │
     │  checkout,  ├─►│ POST /api/     │  │                   │
     │  cancel,    │  │  reservations  │  │ @RabbitListener   │
     │  outbox ────┼┐ │ [/{id}/release]│  │  (two queues)     │
     └──────┬──────┘│ └───────┬────────┘  └──┬──────────┬─────┘
            │       │ sync HTTP (all-or-     │          │
            │       │ nothing reservation,   │          │
            │       │ whole release)         │          │
            │       └──► RabbitMQ exchange orders.events (topic)
            │             ├ order.created.v1   ──► queue notifications.order-created.v1   ──┤
            │             └ order.cancelled.v1 ──► queue notifications.order-cancelled.v1 ──┘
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
| Orders (confirmed, rejected, failed, cancelled), checkout contact/delivery details, outbox | kept | **deleted** |
| Reservations, held and released (and the *reserved* counts) | kept | **deleted** |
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
- Reservations are **not released**. Available stock is overwritten, not recalculated from reservations. The *reserved*
  counts in `GET /api/products` therefore keep growing across replenishments, until orders are cancelled.
- Cancelling an order that was placed **before** a replenishment still returns its quantities to stock, on top of the
  replenished value. Available stock can then be higher than the value in `products.json`.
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
| 7. Confirm | Check out again (delivery option **Standard** is preselected; choose **Express** if you like) | Redirect to **`/orders/{orderId}`**: order ID, items, quantities, **delivery option**, status `CONFIRMED`; a **pending** state until the notification exists | [desktop](docs/screenshots/desktop-7-order-pending-notification.png) · [narrow](docs/screenshots/mobile-7-order-pending-notification.png) |
| 8. Notification | Wait (normally < 1 s) | The notification returned by the Notifications API, with the delivery option ("Delivery: Express.") once `order.created.v2` has been processed; the cart is now empty | [desktop](docs/screenshots/desktop-8-order-confirmed.png) · [narrow](docs/screenshots/mobile-8-order-confirmed.png) |
| 9. Reopen | Copy the `/orders/{orderId}` URL into another browser | The same order page, built only from the URL | [empty cart](docs/screenshots/desktop-9-cart-empty.png) |
| 10. Cancel | On the order page of a `CONFIRMED` order, *Cancel order*, then *Yes, cancel order* (*Keep order* changes nothing) | Status `CANCELLED`. Every item is back in stock (catalog availability goes up again). The confirmation notification stays, and an `ORDER_CANCELLED` notification appears below it, with a pending state until it arrives. The cancel action is no longer offered. If Inventory is down at that moment, the page shows `CANCELLATION_PENDING` / "Cancellation in progress" instead, and turns into the cancelled state by itself once Inventory is back. | (no screenshot yet) |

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
| **Inventory** | Product records (name, **description, image path, alt text**), stock, reservations **and their release** | `products`, `reservations`, `reservation_items` | `GET /api/products[/{sku}]`, `GET /api/reservations/{orderId}`; internal: `POST /api/reservations`, **`POST /api/reservations/{orderId}/release`**, `PUT /api/products` | nobody (it is called) |
| **Orders** | Order creation, **checkout with contact and delivery details**, order status, **full cancellation**, event publication | `orders`, `order_items`, **`order_delivery_details`**, **`order_cancellations`**, `outbox` | `POST /api/orders` (unchanged), **`POST /api/checkout`** (optional **`deliveryOption`**), `GET /api/orders/{orderId}`, **`POST /api/orders/{orderId}/cancel`** | Inventory (sync HTTP), RabbitMQ (publishes `order.created.v1` **and `order.created.v2`**, **`order.cancelled.v1`**) |
| **Notifications** | Consumes `order.created.v1`, **`order.created.v2`** (one confirmation per order, enriched with the delivery option) and **`order.cancelled.v1`**, exposes the in-app notifications | `notifications` | `GET /api/notifications?orderId=`, `GET /api/notifications/{id}` | RabbitMQ |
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
2. `POST /api/checkout` → Orders validates the body (`400` with `fieldErrors`, nothing stored), stores the order as `PENDING`
   together with its delivery details and **delivery option**, and calls `POST /api/reservations` on Inventory.
   The optional top-level `deliveryOption` is `STANDARD` (default, also when omitted) or `EXPRESS`. Any other value is a `400`
   on the field `deliveryOption`, before anything is stored or reserved. The checkout page offers **Standard**
   (preselected) and **Express**. `POST /api/orders` always uses `STANDARD`. `GET /api/orders/{id}` returns `deliveryOption`.
3. **Inventory decides**: in one transaction it locks the product rows (`SELECT … FOR UPDATE`, SKU order), checks every line,
   and only then decrements stock and records the reservation. A shortage on any line means **no partial reservation**.
4. Confirmed → `201`, outbox events `order.created.v1` and `order.created.v2` (same transaction). The browser clears the cart
   and navigates to `/orders/{orderId}`, which shows the delivery option.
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
`inventory-unavailable` (503), `not-found` (404), and `forbidden` (403, from the gateway for internal operations).

### Full order cancellation

`POST /api/orders/{orderId}/cancel` (no body, through the gateway) cancels a `CONFIRMED` order in full:

1. **Orders accepts it durably.** In one transaction the order goes `CONFIRMED` → `CANCELLATION_PENDING` (compare-and-set)
   and a row is written to the Orders-owned table `order_cancellations`. From now on the cancellation survives an Orders restart.
2. Orders asks Inventory to release the reservation (`POST /api/reservations/{orderId}/release`, internal, not exposed
   by the gateway). **Inventory decides and changes stock**: in one transaction, with the reservation and the product rows locked,
   it adds every reserved quantity back to its own SKU's `available` stock and marks the reservation `RELEASED`.
   A released reservation no longer counts towards `reserved`. It is kept with its lines for traceability. Repeating
   the release returns the same lines and changes nothing, which is what makes retries safe.
3. **Only with Inventory's confirmation** (its `200`) does Orders move the order `CANCELLATION_PENDING` → `CANCELLED`
   (compare-and-set) and write `order.cancelled.v1`, with the released quantities, to the outbox in the same transaction.
4. Notifications consumes the event from its own queue and stores one `ORDER_CANCELLED` notification. The `ORDER_CONFIRMED` one stays.

Step 2 is tried once inside the request. If it succeeds, the answer is `200` with the cancelled order. If the release
cannot be confirmed, the answer is `202` with the order still `CANCELLATION_PENDING`. That happens when Inventory is
down or times out, when it answers with an error, or when it applied the release but the answer never reached Orders.
`CancellationRecoveryJob` in Orders then retries step 2 every second for due rows, with backoff (1 s, doubling, at most 10 s),
until Inventory confirms. Then it does step 3. Nobody has to send the request again.

| Request | Answer | Effect |
|---|---|---|
| Cancel a `CONFIRMED` order, Inventory confirms the release | `200`, status `CANCELLED` | stock released once, one event, one notification |
| Cancel a `CONFIRMED` order, release not confirmed | `202`, status `CANCELLATION_PENDING`, `Location: /api/orders/{id}` | accepted durably; completed automatically later |
| Cancel again while pending | `202`, the pending order | nothing (no extra Inventory call from the request) |
| Cancel again after completion (or concurrently) | `200`, the same cancelled order | nothing: no second release, event or notification |
| Unknown order | `404` `not-found` | none |
| Order never confirmed (`PENDING`, `REJECTED`, `FAILED`) | `409` `order-not-cancellable`, with `orderStatus` | none |

Only whole orders can be cancelled. There is no partial cancellation. `GET /api/orders/{id}` shows `CANCELLATION_PENDING`
and then `CANCELLED`. The order page shows "Cancellation in progress" and switches to the cancelled state by itself.

#### Cancellation recovery: exercising the two failure modes

Both work against the running stack, through public APIs, and are automated in `CancellationRecoverySmokeTest`
and `BrowserSmokeTest.pendingCancellationCompletesWithoutResubmitting`. PowerShell, from the repository root:

**A. Inventory temporarily unavailable**

```powershell
docker compose stop inventory
curl.exe -s -i -X POST http://localhost:8080/api/orders/<orderId>/cancel   # 202, "status":"CANCELLATION_PENDING"
docker compose restart --no-deps orders                                   # optional: still pending after an Orders restart
docker compose up -d --no-deps --wait inventory                           # within ~10 s the order is CANCELLED
```

**B. Inventory applies the release, but its answer is lost.** Orders' Inventory base URL is configurable
(`ORDERS_INVENTORY_BASE_URL`, default `http://inventory:8080`). Point it at the fault proxy `inventory-faults`
(profile `faults`, [`infra/faults/`](infra/faults/inventory-lost-release-response.conf)). The proxy forwards everything
unchanged, but for the release call it delivers the request to Inventory and replaces the answer with a `502`.

```powershell
docker compose up -d --no-deps --wait inventory-faults
$env:ORDERS_INVENTORY_BASE_URL = 'http://inventory-faults:8080'; docker compose up -d --no-deps --wait orders
curl.exe -s -i -X POST http://localhost:8080/api/orders/<orderId>/cancel   # 202; GET /api/reservations/<orderId> is RELEASED
Remove-Item Env:ORDERS_INVENTORY_BASE_URL; docker compose up -d --no-deps --wait orders   # recreated: completes, CANCELLED
docker compose rm --stop --force inventory-faults
```

While the proxy is active every retry is also "lost". Inventory sees repeated releases and answers each one with the
same lines, without changing stock. Once answers get through again, the next retry completes the cancellation.

### Event contracts

`order.created` **v1** (unchanged), `order.created` **v2** and `order.cancelled` **v1** go to topic exchange `orders.events`
with routing keys `order.created.v1`, `order.created.v2` and `order.cancelled.v1`. The version appears in the routing-key suffix,
the AMQP `type` property and `event-version` header, and the payload's `eventVersion`. All schemas are closed.
See [`contracts/events/README.md`](contracts/events/README.md).

**Delivery option and rolling upgrades.** v2 is v1 plus the required `data.deliveryOption`. For every confirmed order,
Orders publishes **one v1 and one v2** with distinct event IDs, in the confirming transaction. Notifications keeps **exactly
one `ORDER_CONFIRMED` per order**. The first version to arrive creates it, and v2 adds the delivery option to that same record
(message `… Delivery: Express.`, field `deliveryOption`). A later v1 or any re-delivery changes nothing. A unique partial index
plus one atomic statement per listener make this hold for both arrival orders and for concurrent processing.
The two services can be upgraded in either order:

- *New Orders, old Notifications*: v1 is handled as before, and v2 waits in its durable queue until the new Notifications
  processes it and enriches the record. This was verified with the real T2 Notifications image.
- *Old Orders, new Notifications*: only v1 arrives, giving one confirmation without a delivery option.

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
Every page has explicit loading, empty, error and not-found states. The order page also has pending and timeout states for
each notification, and, for a `CONFIRMED` order, a two-step *Cancel order* action. For a `CANCELLATION_PENDING` order it shows
"Cancellation in progress" and re-reads the order until it is `CANCELLED`. If the cancel request itself fails (gateway or
network), the page asks Orders for the order's current state before it shows an error.

## 6. Tests

| What | Command | Needs |
|---|---|---|
| Service unit/integration tests (all three services) | `./mvnw verify` | JDK 21; Docker for the Inventory Testcontainers test (skipped without Docker) |
| One service only | `./mvnw -f orders/pom.xml verify` (or `inventory`, `notifications`) | same |
| **Black-box smoke tests** | `./mvnw -f system-tests/pom.xml test` | running stack (`docker compose up --wait`), Docker CLI on PATH |
| **Browser journeys** | `./mvnw -f system-tests/pom.xml test -Pbrowser` | running stack |
| README screenshots | `./mvnw -f system-tests/pom.xml test -Pscreenshots` | running stack; writes `docs/screenshots/` |

The system tests never start the stack. They reset demo stock themselves with the documented
`docker compose run --rm demo-data` command, and they assert stock *changes* relative to values read just before
each action, so they can be repeated against the same stack or a fresh one. A failing test exits non-zero, and every
assertion is labelled. Reports go to `system-tests/target/surefire-reports/`. Browser tests also save one screenshot
per test in `system-tests/target/test-artifacts/`.

**Smoke suite** (`@Tag("smoke")`, 45 checks; it stops and restarts containers, so it takes about 3 minutes):

| Test | Covers |
|---|---|
| `DeliveryOptionSmokeTest` (8) | checkout with `STANDARD` / `EXPRESS` → `201`, `deliveryOption` on the response and on `GET`, stock reserved as before, one confirmation with the option and `… Delivery: Standard/Express.`; omitted → `STANDARD`; legacy `POST /api/orders` → `CONFIRMED`, `STANDARD`; `OVERNIGHT`, `express`, `""`, `" EXPRESS"`, a number and an object → `400` (`fieldErrors` on `deliveryOption`), no order, stock unchanged |
| `OrderCreatedV2EventContractTest` (4) | two exclusive test queues (`order.created.v1`, `order.created.v2`): per confirmed order exactly one v1 (v1 schema, no option) and one v2 (v2 schema, chosen option), same order facts, distinct event IDs, AMQP `type`/`message_id`/`content_type`/headers with numeric `event-version`, no contact data; a rejected order publishes neither; v2 example valid |
| `ConfirmationCompatibilitySmokeTest` (3) | events published through the real broker (admin user) for synthetic orders, processed by the running Notifications: v1 only (older Orders) → one plain confirmation; v1 → v2 → same record enriched (id, eventId, createdAt kept); v2 → v1 → option kept; re-deliveries of either version leave the single record unchanged (FIFO sentinels, no sleeps) |
| `CancellationRecoverySmokeTest` (2) | **Inventory stopped:** cancel → `202` `CANCELLATION_PENDING` (existing shape), lookup shows it, retry → `202`; Orders restarted while Inventory is still down → still pending, retry → `202`, no event, no notification; Inventory started, no new request → `CANCELLED`. **Release answer lost** (Orders pointed at `inventory-faults` via `ORDERS_INVENTORY_BASE_URL`): `202`, Inventory's reservation `RELEASED` and stock moved, still pending through several lost retries with stock moved **once**, no event; Orders back on the real URL (recreated) → `CANCELLED`. Both: exact per-SKU stock change once, request after completion → `200` same order, one `ORDER_CANCELLED` notification, `ORDER_CONFIRMED` kept, exactly one schema-valid `order.cancelled.v1` with the right items and AMQP properties (sentinel). Restores the stack afterwards. |
| `OrderCancellationSmokeTest` (4) | `POST /api/orders/{id}/cancel` → `200` `CANCELLED` in the existing order shape, and `GET` shows it; exact stock restoration per SKU (`available` +n, `reserved` −n), other products and another order's reservation untouched, reservation `RELEASED`; `ORDER_CANCELLED` notification with the order ID, `ORDER_CONFIRMED` kept; repeat → `200`, same body, no stock change, no second notification (sentinel); six concurrent cancels → `200` (the winner) or `202` (arrived while pending), one release; `404` unknown, `409` rejected order, `400` malformed ID |
| `OrderCancelledEventContractTest` (3) | separate exclusive queue on `order.cancelled.v1`; published payload validates against the closed schema; AMQP properties; released quantities; no second event after a repeated cancel; a byte-for-byte re-publication (same `eventId`) creates no second notification; checked-in example is valid |
| `OrderFlowSmokeTest` (4) | v0 `POST /api/orders`: confirmed multi-item order with exact stock deltas, reservation and notification; insufficient stock → `409`, no partial reservation, no notification (checked with a sentinel order, not a sleep); persistence across `docker compose restart` of the three services; `400`/`422`/`404`/`403` |
| `StorefrontApiSmokeTest` (5) | catalog fields and served images for every product; `POST /api/checkout` → `201`, delivery details present in the Orders database (queried as `orders_svc`) and absent from `GET /api/orders/{id}`; checkout validation → `400` with the six expected `fieldErrors` and unchanged stock; checkout insufficient stock → `409`, no reservation, `REJECTED`; storefront page URLs |
| `OrderCreatedEventContractTest` (3) | a **separate** exclusive queue bound to `orders.events`/`order.created.v1`; the actually published payload validates against the v1 schema; AMQP properties; checkout events contain **no** contact or address data; checked-in example is valid. Unchanged since v2 was added. |
| `DataOwnershipSmokeTest` (9) | each service role can connect only to its own database |

**Browser journeys** (`@Tag("browser")`, Playwright, headless Chromium, bounded auto-retrying assertions):

| Test | Journey |
|---|---|
| `cartSurvivesNavigationAndRefresh` | product page → add 2 → header navigation → cart → **reload** → quantity still 2; change quantity and remove lines; storage holds exactly `[{"sku":"KB-001","quantity":2}]` |
| `checkoutConfirmsOrder` | add items → checkout; empty and malformed details are rejected **by Orders** (`400`, field messages shown) → valid details → `/orders/{id}`: `CONFIRMED`, items and quantities, notification with the **same order ID**; cart cleared; **exact stock change** via the API (−2 / −1, others untouched); product page shows 23 |
| `insufficientStockKeepsCart` | cart holds 3 cable organizers, another customer buys 1 → checkout shows the shortage, stays on `/checkout`, **cart and form retained**, stock identical, reservation `404`, order `REJECTED`; then *Change to 2* → successful checkout; no notification for the rejected attempt |
| `reopenOrderByDirectUrl` | a fresh browser context opens `/orders/{id}` directly and after reload: status, items, notification; unknown ID → not-found state |
| `pendingNotificationState` | with Notifications stopped, the order page shows the pending state; after `up --wait notifications` the notification appears |
| `cancelOrderFromDetailPage` | order page → *Cancel order* → *Keep order* changes nothing → *Cancel order* → *Yes, cancel order*: `POST …/cancel` `200`, status `CANCELLED`, cancel action gone, `ORDER_CANCELLED` notification with the same order ID **and** the `ORDER_CONFIRMED` one; exact stock restoration (+2 / +1, others untouched); reload shows the same |
| `pendingCancellationCompletesWithoutResubmitting` | Inventory stopped → *Yes, cancel order* → `202`: status `CANCELLATION_PENDING`, "Cancellation in progress" notice, cancel action gone, cancellation notification pending, confirmation still shown; reload keeps that state; Inventory started, **no click** → page shows `CANCELLED` and the `ORDER_CANCELLED` notification; exactly one cancel request sent by the page; stock +2 once |
| `expressDeliveryFromCheckoutToConfirmation` | checkout preselects **Standard**; choosing **Express** sends `deliveryOption: EXPRESS`; order page shows *Delivery: Express*; the confirmation notification shows *Express* and "Delivery: Express" once v2 is processed; same after reload; one notification |
| `standardDeliveryIsTheDefault` | checkout without touching the choice → order and confirmation show *Standard*; `GET` returns `STANDARD` |

Test settings (pass with `-D...`): `ui.baseUrl` (default `http://localhost:8080`), `rabbitmq.port` (default `5672`),
`rabbitmq.adminUser`/`rabbitmq.adminPassword` (default `admin`/`admin_dev_pw`, only for the re-delivery check),
`async.timeoutSeconds` (default `30`), `compose.dir` (default: repository root), `browser.headed`, `browser.channel`.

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
| 16 | **Cancellation: Inventory releases first (sync, idempotent), then Orders commits `CANCELLED` + outbox event with a compare-and-set** | Inventory stays the only writer of stock. The event exists only after a confirmed release, and repeated or concurrent requests produce exactly one release, event and notification. A separate queue per event type keeps the two flows independent. | — |
| 17 | **Recoverable cancellation: accept durably first (`CANCELLATION_PENDING` + `order_cancellations` row), one inline release attempt, then `200` or `202`; a polling recovery job in Orders retries with backoff** | Neither an unavailable Inventory nor a lost answer can lose or duplicate a cancellation, and both survive an Orders restart. Inventory's idempotent release turns "did it happen?" into "ask again". No new endpoint or message is needed between the services. The caller still gets `200` in the normal case. | Clients must handle `202` and poll the order. Recovery waits for the next due retry (≤ 10 s after Inventory is back). A permanently failing release (e.g. Inventory lost the reservation) is retried forever and needs an operator (see §9). |
| 18 | **Delivery option as `order.created.v2`, published next to an unchanged v1; one confirmation per order in Notifications, enriched in place** | A required field cannot be added to the closed v1 without breaking it. Two versions side by side let Orders and Notifications be upgraded independently. A unique partial index plus atomic insert/upsert statements make the arrival order and concurrency irrelevant, with no locks or coordination in application code. | Two events per confirmation (more broker traffic and outbox rows). Until a v2 consumer runs, v2 messages accumulate in their queue. The notification's `eventId` is whichever version was processed first. |

## 8. Configuration

Override with environment variables or an `.env` file next to `compose.yaml`:

| Variable | Default | Purpose |
|---|---|---|
| `UI_PORT` | `8080` | Host port of the storefront / gateway (bound to 127.0.0.1). If changed, pass `-Dui.baseUrl=http://localhost:<port>` to the tests. |
| `RABBITMQ_AMQP_PORT` | `5672` | Host port for AMQP (used by the event contract test: `-Drabbitmq.port=<port>`) |
| `RABBITMQ_UI_PORT` | `15672` | RabbitMQ management UI (user `admin`, password `admin_dev_pw`) |
| `POSTGRES_ADMIN_PASSWORD`, `ORDERS_DB_PASSWORD`, `INVENTORY_DB_PASSWORD`, `NOTIFICATIONS_DB_PASSWORD` | dev values | Database credentials. Applied only when the `postgres-data` volume is first created. |
| `ORDERS_INVENTORY_BASE_URL` | `http://inventory:8080` | Inventory base URL used by Orders (its `INVENTORY_BASE_URL`). Set it to `http://inventory-faults:8080` to exercise a lost release answer, see [Cancellation recovery](#cancellation-recovery-exercising-the-two-failure-modes). Applied when the `orders` container is (re)created. |

Cancellation recovery is tuned in `orders/src/main/resources/application.yml` under `orders.cancellation`
(`poll-interval-ms` 1000, `retry-initial-delay` 1s, `retry-max-delay` 10s, `attempt-lease` 10s, `batch-size` 20).

Example: `UI_PORT=9090 docker compose up --wait` (PowerShell: `$env:UI_PORT=9090; docker compose up --wait`).

All credentials in this repository are **local development defaults** and are not secrets.
PostgreSQL is not published on the host. Use `docker compose exec postgres psql -U postgres` to inspect it.

## 9. Known limitations (deliberate; later tasks)

- **Only full cancellation of confirmed orders.** No partial cancellation, reservation expiry, payment or shipping.
  Reservations are released only by cancelling their order.
- **No compensation or reconciliation for order creation.** If Inventory reserves but its response is lost, or Orders
  crashes between the reservation and the confirmation, the order stays `FAILED`/`PENDING` while the reservation exists.
  (Cancellation does recover from these failures, see [Full order cancellation](#full-order-cancellation).)
- **A cancellation whose release can never succeed stays `CANCELLATION_PENDING`.** Orders treats every unconfirmed release
  the same way and retries it every 10 s indefinitely, logging a warning each time. That includes a permanent `404`,
  which should not happen because a `CONFIRMED` order always has a reservation. There is no attempt limit, alert or
  dead-letter state. `order_cancellations.attempts` and `last_error` show such cases; an operator has to resolve them.
- **v2 backlog during a rolling upgrade.** While an older Notifications runs, `order.created.v2` messages wait in
  `notifications.order-created.v2` (durable, unmonitored). They are processed, and confirmations enriched, when the new
  Notifications starts. Retiring v1 (stop publishing it, remove its binding) is a later step.
- The delivery option is a label only. No price, delivery date or shipping behaviour depends on it, and it cannot be changed
  after checkout. A confirmation created from v1 alone (older Orders) never gets a delivery option. The order page then
  waits ~10 s for v2 and shows the confirmation without it.
- The order page watches a pending cancellation until it completes, re-reading the order every 1–5 s, with no upper bound.
  Its notification wait stays bounded (≈90 s, then *Check again*) and restarts when the order becomes `CANCELLED`.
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
contracts/openapi/           HTTP contracts (OpenAPI 3.1; Orders 1.4.0, Inventory 1.2.0, Notifications 1.2.0)
contracts/events/            order.created v1 + v2 and order.cancelled v1 JSON Schemas, example payloads, routing & versioning
infra/postgres/init/         per-service databases, roles, privileges
infra/rabbitmq/              broker config, topology, users, permissions
infra/faults/                fault proxy for tests and demos (compose profile "faults"): lost Inventory release answers
web/nginx.conf               page routes, API routing, method restrictions
web/public/                  storefront pages, css/, js/ (pages + shared modules), images/products/ (CC0 SVGs + CREDITS.md)
demo-data/products.json      demo catalog: products, descriptions, image paths, alt text, stock
docs/screenshots/            desktop + narrow screenshots of the demo flow
system-tests/                smoke tests, event contract test, Playwright journeys, screenshot capture
```
