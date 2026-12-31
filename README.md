<div align="center">

# OrderFlow

**One order. One stock reservation. One fulfillment.**

A Spring Boot API and PostgreSQL worker that handle duplicate requests,<br>
competing orders, and a crash halfway through fulfillment.

![Java 25](https://img.shields.io/badge/Java-25-264653?style=flat-square)
![Spring Boot 4.2.1](https://img.shields.io/badge/Spring_Boot-4.2.1-39834B?style=flat-square&logo=springboot&logoColor=white)
![PostgreSQL 18](https://img.shields.io/badge/PostgreSQL-18-336791?style=flat-square&logo=postgresql&logoColor=white)
![Docker Compose](https://img.shields.io/badge/Docker-Compose-1676C4?style=flat-square&logo=docker&logoColor=white)

[Quick start](#quick-start) · [Crash demo](#crash-demo) · [API](#api) · [How it works](#how-it-works) · [Tests](#tests)

</div>

## Quick start

Start Docker with Compose available, then run these commands from a terminal with Bash and curl.

```bash
git clone https://github.com/likithapoola/orderflow.git
cd orderflow
docker compose up -d --build --wait
curl -s http://localhost:8081/products
```

Compose starts PostgreSQL on port 5434, the API on port 8081, and a background worker. Flyway creates the tables and seeds three products. The Docker build includes Java and Maven.

## Crash demo

What happens if a customer retries an order and the worker crashes just after fulfilling it? Run the [demo script](scripts/demo.sh) on a local test database. It resets keyboard stock to 100 and stops and restarts the worker.

```bash
./scripts/demo.sh
```

| Step | What to look for |
| --- | --- |
| 1. Send the same order twice with the worker stopped | HTTP 201 and 200 return the same order ID. Two keyboards are reserved, leaving 98. |
| 2. Inspect the outbox | One event is waiting for the worker. |
| 3. Kill the worker after fulfillment commits | The fulfillment row exists and the event still has a null `processed_at`. |
| 4. Restart the worker | PostgreSQL releases the old lock. The worker delivers the event again and marks it processed. |

The script checks the database and prints this result when the demo succeeds.

```text
stock 98, orders|fulfillments|deliveries = 1|1|2
PASS
```

## API

### Place an order

Run this request twice. The first response includes a `Location` header. The retry includes `Idempotency-Replayed: true` and returns the order's current status.

```bash
curl -i http://localhost:8081/orders \
  -H 'Content-Type: application/json' \
  -H 'X-Customer-Id: maya' \
  -H 'Idempotency-Key: maya-mouse-001' \
  -d '{"items":[{"sku":"MOUSE","quantity":1}]}'
```

Use a fresh key for each new purchase. Keys belong to one customer and never expire. The API combines repeated SKUs before comparing orders, so two lines for one mouse each match a single line for two mice.

### Track an order

```bash
curl -s http://localhost:8081/orders -H 'X-Customer-Id: maya'
```

Each order includes its ID, item quantities, creation time, status and fulfillment time. The status moves from `PENDING` to `FULFILLED` when the worker commits the fulfillment.

| Method | Path | Result |
| --- | --- | --- |
| GET | `/products` | Product names, SKUs and available units |
| POST | `/orders` | 201 for a new order or 200 for a matching retry |
| GET | `/orders/{id}` | One order for the supplied customer, or 404 |
| GET | `/orders?before={id}` | Up to 50 orders, newest first. Omit `before` for the first page. |

For the next page, use the last order ID from the previous page as `before`. All order routes require `X-Customer-Id`. The demo trusts this header, so use authenticated customer identities before exposing the API.

<details>
<summary>Order validation and error responses</summary>

- **400 Bad Request** for invalid input or missing headers. Submit 1–50 lines with quantities of 1–1,000 per line. SKUs accept letters, digits and hyphens up to 50 characters.
- **409 Conflict** when available stock falls short. The transaction rolls back and the key remains available.
- **422 Unprocessable Content** for an unknown SKU or a key reused with different items.

</details>

## How it works

```mermaid
flowchart TD
    A["POST /orders"] --> B{"Customer and key already used?"}
    B -->|Yes| C["Compare items and return the order or 422"]
    B -->|No| D["Commit order, inventory and outbox event together"]
    D --> E["Worker locks the next due event"]
    E --> F["Commit fulfillment for the order ID"]
    F -->|Worker crashes| E
    F -->|Worker continues| G["Mark event processed and commit"]
```

**Concurrent requests.** A unique constraint on the customer and key makes simultaneous duplicates wait for the first transaction. The [order service](src/main/java/dev/orderflow/OrderService.java) reserves stock with a single conditional update per SKU. Sorting SKUs gives competing orders a consistent lock order.

**Worker recovery.** The [outbox worker](src/main/java/dev/orderflow/OutboxWorker.java) uses `FOR UPDATE SKIP LOCKED` so multiple workers can process different events. Delivery happens at least once. The [fulfillment table](src/main/resources/db/migration/V1__schema.sql) has one primary key per order, so a repeat delivery only increments the counter.

**Failure handling.** Failed deliveries retry with increasing delays capped at five minutes. The outbox records the failure count and last error. The worker holds a transaction open during delivery. A slow external warehouse would need a time-limited claim and an idempotency key based on the order ID.

[Read the design notes](docs/design-and-plan.md)

## Tests

With JDK 25 or newer and Docker running, execute the integration suite using the included Maven wrapper.

```bash
./mvnw test
```

[Testcontainers](src/test/java/dev/orderflow/TestcontainersConfiguration.java) starts a separate PostgreSQL instance. The [integration tests](src/test/java/dev/orderflow/OrderFlowTests.java) cover simultaneous retries, competing stock reservations, rollback, customer history, redelivery and parallel workers.

Stop the local stack with `docker compose down`. Add `-v` to erase the local database volume.

---

<div align="center">

Built by [Likitha Poola](https://github.com/likithapoola)

</div>
