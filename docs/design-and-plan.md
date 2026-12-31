# OrderFlow: design and build plan

Approved by the founder on 2026-12-30.

## Intent
A portfolio backend that reserves stock, places an order and hands fulfillment to a background worker. In an
interview it must show that a retried request reserves stock once, and that a worker crash leads to a second
delivery but only one fulfillment.

## Approaches
| Decision | Chosen | Alternatives |
|---|---|---|
| Stock | `UPDATE ... WHERE available >= quantity`, products in sorted order | Lock then check: one more query. `SERIALIZABLE`: every transaction needs retry handling. |
| Retries | Unique `(customer_id, idempotency_key)` on the order | Separate key table: a second record to keep in step. |
| Worker | Fulfill and mark done in separate transactions | One transaction: simpler, but only works while fulfillment is in the same database, and never redelivers. |

## Rules
- The order, stock change and outbox event commit together or not at all.
- Retrying a key returns the original order in its current state. A different order under that key gets 422.
- A failed order does not use up its key.
- An event is delivered at least once. The primary key on `fulfillment` allows one row per order.
- A failed delivery is retried with growing delays, at most 5 minutes apart.

## Out of scope
Real login (`X-Customer-Id` stands in), payments, cancellation, real shipping, a user interface, cloud deployment.

## Build plan
1. Schema, order service, API, worker and tests on real PostgreSQL.
2. Docker Compose with API and worker as separate containers.
3. Demo script that kills the worker between its two commits.
4. Break the code on purpose to confirm the tests notice.
