package dev.orderflow;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Handles a delivered event. Commits on its own, like a call to an outside warehouse would. */
@Service
class Fulfillment {

	private final JdbcClient db;

	Fulfillment(JdbcClient db) {
		this.db = db;
	}

	/** Safe to call again for the same order: only the delivery counter changes. */
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	void fulfill(long orderId) {
		db.sql("""
				INSERT INTO fulfillment (order_id) VALUES (?)
				ON CONFLICT (order_id) DO UPDATE SET deliveries = fulfillment.deliveries + 1""")
			.param(orderId).update();
	}
}
