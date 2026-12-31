package dev.orderflow;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.ErrorResponseException;

@Service
class OrderService {

	static final int PAGE_SIZE = 50;

	record Placed(long orderId, boolean replayed) {}

	record Product(String sku, String name, int available) {}

	/** fulfilledAt is null while the order waits for the worker. */
	record Order(long id, String status, OffsetDateTime createdAt, OffsetDateTime fulfilledAt,
			Map<String, Integer> items) {}

	private record OrderRow(long id, OffsetDateTime createdAt, OffsetDateTime fulfilledAt) {}

	private final JdbcClient db;

	OrderService(JdbcClient db) {
		this.db = db;
	}

	/**
	 * Saves the order, reserves stock and records the outbox event, or does none of it. Items are sorted so
	 * that orders sharing products lock the rows in the same order and cannot deadlock.
	 */
	@Transactional
	Placed place(String customer, String key, SortedMap<String, Integer> items) {
		// A simultaneous duplicate waits here until the first request commits or rolls back.
		var inserted = db.sql("""
				INSERT INTO customer_order (customer_id, idempotency_key) VALUES (?, ?)
				ON CONFLICT (customer_id, idempotency_key) DO NOTHING RETURNING id""")
			.params(customer, key).query(Long.class).optional();
		if (inserted.isEmpty()) {
			return replay(customer, key, items);
		}
		long orderId = inserted.get();
		items.forEach((sku, quantity) -> {
			reserve(sku, quantity);
			db.sql("INSERT INTO order_item (order_id, sku, quantity) VALUES (?, ?, ?)")
				.params(orderId, sku, quantity).update();
		});
		db.sql("INSERT INTO outbox (order_id) VALUES (?)").param(orderId).update();
		return new Placed(orderId, false);
	}

	private Placed replay(String customer, String key, SortedMap<String, Integer> items) {
		long orderId = db.sql("SELECT id FROM customer_order WHERE customer_id = ? AND idempotency_key = ?")
			.params(customer, key).query(Long.class).single();
		if (!itemsOf(orderId).equals(items)) {
			throw error(HttpStatus.UNPROCESSABLE_CONTENT, "This Idempotency-Key was already used for a different order.");
		}
		return new Placed(orderId, true);
	}

	private void reserve(String sku, int quantity) {
		int updated = db.sql("UPDATE product SET available = available - :quantity WHERE sku = :sku AND available >= :quantity")
			.param("quantity", quantity).param("sku", sku).update();
		if (updated == 0) {
			boolean exists = db.sql("SELECT EXISTS (SELECT 1 FROM product WHERE sku = ?)")
				.param(sku).query(Boolean.class).single();
			throw exists ? error(HttpStatus.CONFLICT, "Not enough stock for " + sku + ".")
					: error(HttpStatus.UNPROCESSABLE_CONTENT, "Unknown product " + sku + ".");
		}
	}

	Order find(String customer, long id) {
		return db.sql("""
				SELECT o.id, o.created_at, f.fulfilled_at FROM customer_order o
				LEFT JOIN fulfillment f ON f.order_id = o.id WHERE o.customer_id = ? AND o.id = ?""")
			.params(customer, id).query(OrderRow.class).optional().map(this::withItems)
			.orElseThrow(() -> error(HttpStatus.NOT_FOUND, "Order not found."));
	}

	/** Newest first. Pass the last id of one page as "before" to get the next. */
	List<Order> history(String customer, long before) {
		// ponytail: one item query per order, at most PAGE_SIZE; join the items if history gets slow
		return db.sql("""
				SELECT o.id, o.created_at, f.fulfilled_at FROM customer_order o
				LEFT JOIN fulfillment f ON f.order_id = o.id
				WHERE o.customer_id = ? AND o.id < ? ORDER BY o.id DESC LIMIT ?""")
			.params(customer, before, PAGE_SIZE).query(OrderRow.class).list().stream().map(this::withItems).toList();
	}

	List<Product> products() {
		return db.sql("SELECT sku, name, available FROM product ORDER BY sku").query(Product.class).list();
	}

	private Order withItems(OrderRow row) {
		return new Order(row.id(), row.fulfilledAt() == null ? "PENDING" : "FULFILLED", row.createdAt(),
				row.fulfilledAt(), itemsOf(row.id()));
	}

	private Map<String, Integer> itemsOf(long orderId) {
		var items = new TreeMap<String, Integer>();
		db.sql("SELECT sku, quantity FROM order_item WHERE order_id = ?").param(orderId)
			.query(rs -> { items.put(rs.getString(1), rs.getInt(2)); });
		return items;
	}

	private static ErrorResponseException error(HttpStatus status, String detail) {
		return new ErrorResponseException(status, ProblemDetail.forStatusAndDetail(status, detail), null);
	}
}
