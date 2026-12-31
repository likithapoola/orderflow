package dev.orderflow;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Delivers outbox events at least once. The event row stays locked while it is handled, so other workers skip
 * it. If this process dies, PostgreSQL releases the lock and the event is delivered again.
 */
@Component
class OutboxWorker {

	/** Polling only runs in the worker process. */
	@Configuration
	@Profile("worker")
	@EnableScheduling
	static class Polling {}

	private record Event(long id, long orderId) {}

	private static final Logger log = LoggerFactory.getLogger(OutboxWorker.class);

	private final JdbcClient db;
	private final TransactionTemplate transaction;
	private final Fulfillment fulfillment;
	private final Duration pause;

	OutboxWorker(JdbcClient db, PlatformTransactionManager transactions, Fulfillment fulfillment,
			@Value("${orderflow.worker.pause}") Duration pause) {
		this.db = db;
		this.transaction = new TransactionTemplate(transactions);
		this.fulfillment = fulfillment;
		this.pause = pause;
	}

	@Scheduled(fixedDelay = 500)
	void drain() {
		while (processNext()) {}
	}

	/** Returns false when nothing is due. */
	boolean processNext() {
		return Boolean.TRUE.equals(transaction.execute(status -> {
			var event = db.sql("""
					SELECT id, order_id FROM outbox WHERE processed_at IS NULL AND next_attempt_at <= now()
					ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED""").query(Event.class).optional();
			event.ifPresent(this::deliver);
			return event.isPresent();
		}));
	}

	private void deliver(Event event) {
		try {
			fulfillment.fulfill(event.orderId());
		}
		catch (RuntimeException e) {
			log.warn("Event {} for order {} failed and will be retried", event.id(), event.orderId(), e);
			// ponytail: retries forever, at most 5 minutes apart; add a failure limit once someone watches for it
			db.sql("""
					UPDATE outbox SET failures = failures + 1, last_error = ?,
					next_attempt_at = now() + least(300, power(2, least(failures, 10))) * interval '1 second'
					WHERE id = ?""").params(e.toString(), event.id()).update();
			return;
		}
		log.info("Event {}: order {} fulfilled, marking event done", event.id(), event.orderId());
		pauseForDemo();
		db.sql("UPDATE outbox SET processed_at = now() WHERE id = ?").param(event.id()).update();
	}

	/** Holds open the gap between the two commits so the demo can kill the worker inside it. */
	private void pauseForDemo() {
		try {
			Thread.sleep(pause);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Stopped before the event was marked done", e);
		}
	}
}
