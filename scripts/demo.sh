#!/usr/bin/env bash
# Sends one order twice, kills the worker halfway through fulfilling it, then restarts the worker.
# Expected: stock reserved once, one fulfillment, two deliveries. Needs the stack from `docker compose up`.
set -euo pipefail
cd "$(dirname "$0")/.."
base=http://localhost:8081
customer=demo
key=demo-$(date +%s)-$$

sql() { docker compose exec -T db psql -U orderflow -qAt -c "$1"; }
table() { docker compose exec -T db psql -U orderflow -c "$1"; }
start_worker() { WORKER_PAUSE=$1 docker compose up -d --no-deps worker >/dev/null 2>&1; }
wait_for() { # $1 = query that returns t when ready
  for _ in $(seq 60); do [ "$(sql "$1")" = t ] && return; sleep 0.5; done
  echo "Timed out waiting for: $1" >&2; exit 1
}
order() {
  curl -s -w '  HTTP %{http_code}\n' "$base/orders" -H "X-Customer-Id: $customer" -H "Idempotency-Key: $key" \
    -H 'Content-Type: application/json' -d '{"items":[{"sku":"KEYBOARD","quantity":2}]}'
}
trap 'start_worker 0s' EXIT # leave the worker running normally, even if the demo fails

docker compose stop worker >/dev/null 2>&1
sql "UPDATE product SET available = 100 WHERE sku = 'KEYBOARD'"
echo "== 1. Worker is stopped. KEYBOARD stock: 100. Send the same order twice."
order
order
id=$(sql "SELECT id FROM customer_order WHERE customer_id = '$customer' AND idempotency_key = '$key'")
stock=$(sql "SELECT available FROM product WHERE sku = 'KEYBOARD'")
echo "KEYBOARD stock is now $stock"

echo; echo "== 2. The work is waiting in the outbox."
table "SELECT id AS event, order_id, processed_at FROM outbox WHERE order_id = $id"

echo "== 3. Start the worker, then kill it after it fulfills the order but before it marks the event done."
start_worker 60s
wait_for "SELECT EXISTS (SELECT 1 FROM fulfillment WHERE order_id = $id)"
docker compose kill -s KILL worker >/dev/null 2>&1
result="SELECT f.order_id, f.deliveries, o.processed_at FROM fulfillment f JOIN outbox o USING (order_id) WHERE order_id = $id"
table "$result"

echo "== 4. Restart the worker. The event is delivered again."
start_worker 0s
wait_for "SELECT bool_and(processed_at IS NOT NULL) FROM outbox WHERE order_id = $id"
table "$result"

summary=$(sql "SELECT (SELECT count(*) FROM customer_order WHERE customer_id = '$customer' AND idempotency_key = '$key'),
  (SELECT count(*) FROM fulfillment WHERE order_id = $id), (SELECT deliveries FROM fulfillment WHERE order_id = $id)")
echo "stock $stock, orders|fulfillments|deliveries = $summary"
if [ "$stock" = 98 ] && [ "$summary" = "1|1|2" ]; then echo PASS; else echo "FAIL: expected stock 98 and 1|1|2"; exit 1; fi
