package dev.orderflow;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
import java.util.TreeMap;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** X-Customer-Id stands in for a login. Replace it with real authentication before exposing this API. */
@RestController
class OrderController {

	static final String CUSTOMER = "X-Customer-Id";

	record Line(@NotNull @Pattern(regexp = "[A-Za-z0-9-]{1,50}") String sku,
			@NotNull @Min(1) @Max(1000) Integer quantity) {}

	record OrderRequest(@NotEmpty @Size(max = 50) List<@NotNull @Valid Line> items) {}

	private final OrderService orders;

	OrderController(OrderService orders) {
		this.orders = orders;
	}

	@PostMapping("/orders")
	ResponseEntity<OrderService.Order> place(@RequestHeader(CUSTOMER) @NotBlank @Size(max = 100) String customer,
			@RequestHeader("Idempotency-Key") @NotBlank @Size(max = 255) String key,
			@RequestBody @Valid OrderRequest request) {
		// Repeated SKUs are added together. Sorting gives every order the same row-lock order.
		var items = new TreeMap<String, Integer>();
		request.items().forEach(line -> items.merge(line.sku(), line.quantity(), Integer::sum));

		var placed = orders.place(customer, key, items);
		var order = orders.find(customer, placed.orderId());
		return placed.replayed()
				? ResponseEntity.ok().header("Idempotency-Replayed", "true").body(order)
				: ResponseEntity.created(URI.create("/orders/" + order.id())).body(order);
	}

	@GetMapping("/orders")
	List<OrderService.Order> history(@RequestHeader(CUSTOMER) String customer,
			@RequestParam(defaultValue = "" + Long.MAX_VALUE) long before) {
		return orders.history(customer, before);
	}

	@GetMapping("/orders/{id}")
	OrderService.Order order(@RequestHeader(CUSTOMER) String customer, @PathVariable long id) {
		return orders.find(customer, id);
	}

	@GetMapping("/products")
	List<OrderService.Product> products() {
		return orders.products();
	}
}
