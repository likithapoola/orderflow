package dev.orderflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class OrderFlowTests {

	static final String TWO_A = "{\"items\":[{\"sku\":\"A\",\"quantity\":2}]}";
	static final String A_THEN_B = "{\"items\":[{\"sku\":\"A\",\"quantity\":1},{\"sku\":\"B\",\"quantity\":1}]}";
	static final String B_THEN_A = "{\"items\":[{\"sku\":\"B\",\"quantity\":1},{\"sku\":\"A\",\"quantity\":1}]}";

	@Autowired JdbcClient db;
	@Autowired MockMvc mvc;
	@Autowired OutboxWorker worker;
	@MockitoSpyBean Fulfillment fulfillment;

	@BeforeEach
	void reset() {
		db.sql("TRUNCATE product, customer_order, order_item, outbox, fulfillment RESTART IDENTITY").update();
		db.sql("INSERT INTO product VALUES ('A', 'Product A', 10), ('B', 'Product B', 10)").update();
	}

	ResultActions place(String customer, String key, String body) throws Exception {
		return mvc.perform(post("/orders").header("X-Customer-Id", customer).header("Idempotency-Key", key)
			.contentType(MediaType.APPLICATION_JSON).content(body));
	}

	int number(String sql) {
		return db.sql(sql).query(Integer.class).single();
	}

	int stock(String sku) {
		return db.sql("SELECT available FROM product WHERE sku = ?").param(sku).query(Integer.class).single();
	}

	/** Runs every task at the same moment and returns the results, sorted. */
	static <T extends Comparable<T>> List<T> together(List<Callable<T>> tasks) throws Exception {
		var gate = new CyclicBarrier(tasks.size());
		try (var pool = Executors.newFixedThreadPool(tasks.size())) {
			var running = new ArrayList<Future<T>>();
			for (var task : tasks) {
				running.add(pool.submit(() -> {
					gate.await();
					return task.call();
				}));
			}
			var results = new ArrayList<T>();
			for (var r : running) {
				results.add(r.get());
			}
			Collections.sort(results);
			return results;
		}
	}

	@Test
	void retryReturnsTheOriginalOrderAndReservesOnce() throws Exception {
		place("maya", "k1", TWO_A).andExpect(status().isCreated())
			.andExpect(header().string("Location", "/orders/1"))
			.andExpect(jsonPath("$.status").value("PENDING")).andExpect(jsonPath("$.items.A").value(2));
		place("maya", "k1", TWO_A).andExpect(status().isOk())
			.andExpect(header().string("Idempotency-Replayed", "true")).andExpect(jsonPath("$.id").value(1));

		assertThat(stock("A")).isEqualTo(8);
		assertThat(number("SELECT count(*) FROM customer_order")).isEqualTo(1);
		assertThat(number("SELECT count(*) FROM outbox")).isEqualTo(1);
	}

	@Test
	void simultaneousDuplicatesReserveOnce() throws Exception {
		for (int round = 1; round <= 5; round++) {
			var key = "k" + round;
			Callable<Integer> send = () -> place("maya", key, TWO_A).andReturn().getResponse().getStatus();
			assertThat(together(Collections.nCopies(8, send))).containsExactly(200, 200, 200, 200, 200, 200, 200, 201);
			assertThat(stock("A")).isEqualTo(10 - 2 * round);
			assertThat(number("SELECT count(*) FROM outbox")).isEqualTo(round);
		}
	}

	@Test
	void simultaneousOrdersNeverOversellOrDeadlock() throws Exception {
		var tasks = new ArrayList<Callable<Integer>>();
		for (int i = 0; i < 20; i++) {
			var key = "k" + i;
			var body = i % 2 == 0 ? A_THEN_B : B_THEN_A;
			tasks.add(() -> place("maya", key, body).andReturn().getResponse().getStatus());
		}
		var codes = together(tasks);

		assertThat(codes.subList(0, 10)).containsOnly(201);
		assertThat(codes.subList(10, 20)).containsOnly(409);
		assertThat(stock("A")).isZero();
		assertThat(stock("B")).isZero();
		assertThat(number("SELECT count(*) FROM customer_order")).isEqualTo(10);
	}

	@Test
	void shortageUndoesTheWholeOrderAndLeavesTheKeyUsable() throws Exception {
		db.sql("UPDATE product SET available = 0 WHERE sku = 'B'").update();
		place("maya", "k1", A_THEN_B).andExpect(status().isConflict())
			.andExpect(jsonPath("$.detail").value("Not enough stock for B."));
		assertThat(stock("A")).isEqualTo(10);
		assertThat(number("SELECT count(*) FROM customer_order")).isZero();
		assertThat(number("SELECT count(*) FROM outbox")).isZero();

		db.sql("UPDATE product SET available = 1 WHERE sku = 'B'").update();
		place("maya", "k1", A_THEN_B).andExpect(status().isCreated());
	}

	@Test
	void keyCannotBeReusedForADifferentOrderButIsPerCustomer() throws Exception {
		place("maya", "k1", TWO_A).andExpect(status().isCreated());
		place("maya", "k1", A_THEN_B).andExpect(status().is(422));
		assertThat(stock("A")).isEqualTo(8);
		place("omar", "k1", A_THEN_B).andExpect(status().isCreated());
	}

	@Test
	void historyIsNewestFirstAndPrivate() throws Exception {
		place("maya", "k1", TWO_A);
		place("omar", "k1", TWO_A);
		place("maya", "k2", TWO_A);

		mvc.perform(get("/orders").header("X-Customer-Id", "maya"))
			.andExpect(jsonPath("$.length()").value(2)).andExpect(jsonPath("$[0].id").value(3))
			.andExpect(jsonPath("$[1].items.A").value(2));
		mvc.perform(get("/orders?before=3").header("X-Customer-Id", "maya"))
			.andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].id").value(1));
		mvc.perform(get("/orders/2").header("X-Customer-Id", "maya")).andExpect(status().isNotFound());
	}

	@ParameterizedTest
	@ValueSource(strings = { "", "{}", "{\"items\":[]}", "{\"items\":[null]}", "{\"items\":[{\"sku\":\"A\"}]}",
			"{\"items\":[{\"sku\":\"A\",\"quantity\":0}]}", "{\"items\":[{\"sku\":\"A\",\"quantity\":-1}]}",
			"{\"items\":[{\"sku\":\"A\",\"quantity\":1001}]}", "{\"items\":[{\"sku\":\"\\u0000\",\"quantity\":1}]}" })
	void badOrdersAreRejected(String body) throws Exception {
		place("maya", "k1", body).andExpect(status().isBadRequest());
	}

	@Test
	void missingOrBlankHeadersAndUnknownProductsAreRejected() throws Exception {
		mvc.perform(post("/orders").header("X-Customer-Id", "maya").contentType(MediaType.APPLICATION_JSON).content(TWO_A))
			.andExpect(status().isBadRequest());
		place("maya", " ", TWO_A).andExpect(status().isBadRequest());
		place(" ", "k1", TWO_A).andExpect(status().isBadRequest());
		place("maya", "k1", TWO_A.replace("\"A\"", "\"NOPE\"")).andExpect(status().is(422));
	}

	@Test
	void eventDeliveredAgainAfterACrashFulfillsOnce() throws Exception {
		place("maya", "k1", TWO_A);
		// What a crash between the two commits leaves behind: order fulfilled, event still pending.
		fulfillment.fulfill(1);
		assertThat(worker.processNext()).isTrue();

		assertThat(number("SELECT count(*) FROM fulfillment")).isEqualTo(1);
		assertThat(number("SELECT deliveries FROM fulfillment")).isEqualTo(2);
		assertThat(worker.processNext()).isFalse();
		mvc.perform(get("/orders/1").header("X-Customer-Id", "maya")).andExpect(jsonPath("$.status").value("FULFILLED"));
	}

	@Test
	void failedDeliveryIsKeptAndRetriedLater() throws Exception {
		place("maya", "k1", TWO_A);
		doThrow(new IllegalStateException("warehouse down")).when(fulfillment).fulfill(anyLong());
		assertThat(worker.processNext()).isTrue();
		assertThat(worker.processNext()).as("waits before retrying").isFalse();
		assertThat(number("SELECT failures FROM outbox WHERE processed_at IS NULL")).isEqualTo(1);

		doCallRealMethod().when(fulfillment).fulfill(anyLong());
		db.sql("UPDATE outbox SET next_attempt_at = now()").update();
		assertThat(worker.processNext()).isTrue();
		assertThat(number("SELECT count(*) FROM fulfillment")).isEqualTo(1);
		assertThat(number("SELECT count(*) FROM outbox WHERE processed_at IS NULL")).isZero();
	}

	@Test
	void parallelWorkersDoNotShareEvents() throws Exception {
		for (int i = 0; i < 10; i++) {
			place("maya", "k" + i, TWO_A.replace("2", "1"));
		}
		Callable<Integer> drain = () -> {
			int handled = 0;
			while (worker.processNext()) {
				handled++;
			}
			return handled;
		};
		assertThat(together(Collections.nCopies(4, drain)).stream().mapToInt(Integer::intValue).sum()).isEqualTo(10);
		assertThat(number("SELECT count(*) FROM fulfillment WHERE deliveries = 1")).isEqualTo(10);
	}
}
