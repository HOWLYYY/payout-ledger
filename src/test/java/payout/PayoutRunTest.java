package payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import com.jayway.jsonpath.JsonPath;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
@AutoConfigureMockMvc
class PayoutRunTest {

	@Autowired
	MockMvc http;

	@Autowired
	JdbcClient jdbc;

	@Test
	void rerunKeepsEachRefundOnTheOriginalOrder() throws Exception {
		long merchant = merchant("Northwind");
		long order = order(merchant, "100.00", "3.00", LocalDate.of(2026, 1, 15));

		String january = close(merchant, "2026-01-01", "2026-02-01");
		assertMoney(january, "$.net", "97.00");

		refund(order, "40.00", LocalDate.of(2026, 2, 3));
		String february = close(merchant, "2026-02-01", "2026-03-01");
		String februaryAgain = close(merchant, "2026-02-01", "2026-03-01");
		assertThat(id(februaryAgain)).isEqualTo(id(february));
		assertMoney(februaryAgain, "$.net", "-40.00");
		assertThat(count("select count(*) from payout_entries where payout_id = :id", id(february))).isEqualTo(1L);

		refund(order, "10.00", LocalDate.of(2026, 3, 5));
		close(merchant, "2026-03-01", "2026-04-01");
		close(merchant, "2026-03-01", "2026-04-01");
		assertThat(count("select count(*) from payout_entries where order_id = :id and kind = 'REFUND'", order))
			.isEqualTo(2L);

		String trace = http.perform(get("/orders/{orderId}/trace", order))
			.andExpect(status().isOk())
			.andReturn()
			.getResponse()
			.getContentAsString();
		assertThat(JsonPath.<List<String>>read(trace, "$.lines[*].kind"))
			.containsExactly("SALE", "FEE", "REFUND", "REFUND");
		assertThat(JsonPath.<List<String>>read(trace, "$.lines[*].periodStart"))
			.containsExactly("2026-01-01", "2026-01-01", "2026-02-01", "2026-03-01");
		List<Object> refunds = JsonPath.read(trace, "$.lines[?(@.kind=='REFUND')].amount");
		assertThat(new BigDecimal(refunds.get(0).toString())).isEqualByComparingTo("-40.00");
		assertThat(new BigDecimal(refunds.get(1).toString())).isEqualByComparingTo("-10.00");
	}

	@Test
	void overlappingPeriodDoesNotPostTheSaleTwice() throws Exception {
		long merchant = merchant("Overlap");
		long order = order(merchant, "10.00", "1.00", LocalDate.of(2026, 1, 20));

		close(merchant, "2026-01-01", "2026-02-01");
		http.perform(post("/payouts")
				.param("merchantId", Long.toString(merchant))
				.param("from", "2026-01-15")
				.param("to", "2026-02-15"))
			.andExpect(status().isConflict());

		assertThat(count("select count(*) from payout_entries where order_id = :id and kind = 'SALE'", order))
			.isEqualTo(1L);
	}

	@Test
	void refundsCannotExceedTheSale() {
		long merchant = merchant("Cap");
		long order = order(merchant, "100.00", "1.00", LocalDate.of(2026, 1, 10));
		refund(order, "60.00", LocalDate.of(2026, 2, 1));
		assertThatThrownBy(() -> refund(order, "50.00", LocalDate.of(2026, 2, 2)))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThat(count("select count(*) from refunds where order_id = :id", order)).isEqualTo(1L);
	}

	@Test
	void unknownMerchantAndBrokenPeriodAreRejected() throws Exception {
		http.perform(post("/payouts").param("merchantId", "99999").param("from", "2026-01-01").param("to", "2026-02-01"))
			.andExpect(status().isNotFound());
		http.perform(post("/payouts").param("merchantId", "1").param("from", "2026-02-01").param("to", "2026-02-01"))
			.andExpect(status().isBadRequest());
		http.perform(post("/payouts").param("merchantId", "1").param("from", "2020-01-01").param("to", "2026-01-01"))
			.andExpect(status().isBadRequest());
		http.perform(get("/orders/99999/trace")).andExpect(status().isNotFound());
	}

	private String close(long merchant, String from, String to) throws Exception {
		return http.perform(post("/payouts")
				.param("merchantId", Long.toString(merchant))
				.param("from", from)
				.param("to", to))
			.andExpect(status().isOk())
			.andReturn()
			.getResponse()
			.getContentAsString();
	}

	private long merchant(String name) {
		return jdbc.sql("insert into merchants (name) values (:name) returning id")
			.param("name", name)
			.query(Long.class)
			.single();
	}

	private long order(long merchant, String amount, String fee, LocalDate day) {
		return jdbc.sql("""
				insert into orders (merchant_id, amount, fee, ordered_at)
				values (:merchant, :amount, :fee, :day)
				returning id
				""")
			.param("merchant", merchant)
			.param("amount", new BigDecimal(amount))
			.param("fee", new BigDecimal(fee))
			.param("day", day)
			.query(Long.class)
			.single();
	}

	private void refund(long order, String amount, LocalDate day) {
		jdbc.sql("""
				insert into refunds (order_id, amount, refunded_at)
				values (:order, :amount, :day)
				""")
			.param("order", order)
			.param("amount", new BigDecimal(amount))
			.param("day", day)
			.update();
	}

	private long count(String sql, long id) {
		return jdbc.sql(sql).param("id", id).query(Long.class).single();
	}

	private static long id(String json) {
		return ((Number) JsonPath.read(json, "$.id")).longValue();
	}

	private static void assertMoney(String json, String path, String expected) {
		assertThat(new BigDecimal(JsonPath.read(json, path).toString())).isEqualByComparingTo(expected);
	}

}
