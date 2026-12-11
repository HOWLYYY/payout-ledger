package payout;

import java.time.LocalDate;

import io.swagger.v3.oas.annotations.Operation;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class PayoutApi {

	private final Ledger ledger;

	PayoutApi(Ledger ledger) {
		this.ledger = ledger;
	}

	@PostMapping("/payouts")
	@Operation(summary = "Close a payout period. The same period again returns the original payout.")
	PayoutView run(@RequestParam long merchantId, @RequestParam LocalDate from, @RequestParam LocalDate to) {
		return ledger.run(merchantId, from, to);
	}

	@GetMapping("/orders/{orderId}/trace")
	@Operation(summary = "Sales, fees and refunds for one order across payouts.")
	TraceView trace(@PathVariable long orderId) {
		return ledger.trace(orderId);
	}

}
