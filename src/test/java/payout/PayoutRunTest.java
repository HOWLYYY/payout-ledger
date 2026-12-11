package payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.jayway.jsonpath.JsonPath;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.web.servlet.MvcResult;

class PayoutRunTest extends PayoutSpringTest {

	@Test
	void ordinaryStartupDoesNotSeedHarborGoods() {
		Long found = jdbc.sql("select count(*) from merchants where name = 'Harbor Goods'").query(Long.class).single();
		assertThat(found).isZero();
	}

	@Test
	void rerunKeepsEachRefundOnTheOriginalOrder() throws Exception {
		Actor actor = actor("Northwind", true);
		long order = order(actor.merchantId(), "100.00", "3.00", LocalDate.of(2026, 1, 15));

		String january = closeOk(actor, "2026-01-01", "2026-02-01");
		assertMoney(january, "$.net", "97.00");

		refund(order, "40.00", LocalDate.of(2026, 2, 3));
		String february = closeOk(actor, "2026-02-01", "2026-03-01");
		String februaryAgain = closeOk(actor, "2026-02-01", "2026-03-01");
		assertThat(idOf(februaryAgain)).isEqualTo(idOf(february));
		assertMoney(februaryAgain, "$.net", "-40.00");
		assertThat(count("select count(*) from payout_entries where payout_id = :id", idOf(february))).isEqualTo(1L);

		refund(order, "10.00", LocalDate.of(2026, 3, 5));
		closeOk(actor, "2026-03-01", "2026-04-01");
		closeOk(actor, "2026-03-01", "2026-04-01");
		assertThat(count("select count(*) from payout_entries where order_id = :id and kind = 'REFUND'", order)).isEqualTo(2L);

		String trace = trace(actor, order).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(JsonPath.<List<String>>read(trace, "$.lines[*].kind")).containsExactly("SALE", "FEE", "REFUND", "REFUND");
		assertThat(JsonPath.<List<String>>read(trace, "$.lines[*].periodStart"))
			.containsExactly("2026-01-01", "2026-01-01", "2026-02-01", "2026-03-01");
		List<Object> refunds = JsonPath.read(trace, "$.lines[?(@.kind=='REFUND')].amount");
		assertThat(new BigDecimal(refunds.get(0).toString())).isEqualByComparingTo("-40.00");
		assertThat(new BigDecimal(refunds.get(1).toString())).isEqualByComparingTo("-10.00");
	}

	@Test
	void anonymousAndForeignClientsCannotTouchAnotherMerchant() throws Exception {
		Actor owner = actor("Owner", true);
		Actor other = actor("Other", true);
		Actor reader = reader(owner);
		long order = order(owner.merchantId(), "20.00", "1.00", LocalDate.of(2026, 1, 10));
		long before = payoutCount(owner.merchantId());

		http.perform(post("/payouts")
				.param("merchantId", Long.toString(owner.merchantId()))
				.param("from", "2026-01-01")
				.param("to", "2026-02-01"))
			.andExpect(status().isUnauthorized())
			.andExpect(jsonPath("$.error").value("unauthorized"));
		assertThat(payoutCount(owner.merchantId())).isEqualTo(before);

		http.perform(post("/payouts")
				.header("Authorization", basic(other.username()))
				.param("merchantId", Long.toString(owner.merchantId()))
				.param("from", "2026-01-01")
				.param("to", "2026-02-01"))
			.andExpect(status().isForbidden());
		trace(other, order).andExpect(status().isForbidden());
		assertThat(payoutCount(owner.merchantId())).isEqualTo(before);
		assertThat(payoutCount(other.merchantId())).isZero();

		close(reader, "2026-01-01", "2026-02-01").andExpect(status().isForbidden());
		assertThat(payoutCount(owner.merchantId())).isEqualTo(before);
		String closed = closeOk(owner, "2026-01-01", "2026-02-01");
		close(reader, "2026-01-01", "2026-02-01").andExpect(status().isForbidden());
		assertThat(count("select count(*) from payout_entries where payout_id = :id", idOf(closed))).isEqualTo(2L);
		trace(reader, order).andExpect(status().isOk());
	}

	@Test
	void orderAndRefundCommittedDuringCloseStayTogetherOnTheNextPayout() throws Exception {
		Actor actor = actor("Snapshot", true);
		long first = order(actor.merchantId(), "100.00", "3.00", LocalDate.of(2026, 1, 10));
		ledger.setAfterSales(() -> orderAndRefundCommitted(actor.merchantId(), "50.00", "5.00", "10.00",
				LocalDate.of(2026, 1, 12)));

		String january = closeOk(actor, "2026-01-01", "2026-02-01");
		long januaryId = idOf(january);
		assertMoney(january, "$.net", "97.00");
		assertThat(JsonPath.<List<Integer>>read(january, "$.entries[*].orderId")).containsOnly((int) first);
		assertThat(count("select count(*) from payout_entries where payout_id = :id and kind = 'REFUND'", januaryId))
			.isZero();

		String february = closeOk(actor, "2026-02-01", "2026-03-01");
		assertMoney(february, "$.net", "35.00");
		assertThat(count("select count(*) from payout_entries where payout_id = :id", januaryId)).isEqualTo(2L);
		assertThat(jdbc.sql("""
				select count(*) from payout_entries
				where payout_id = :id and late and kind = 'SALE'
				""").param("id", idOf(february)).query(Long.class).single()).isEqualTo(1L);
		assertThat(jdbc.sql("""
				select count(*) from payout_entries
				where payout_id = :id and late and kind = 'FEE'
				""").param("id", idOf(february)).query(Long.class).single()).isEqualTo(1L);
		assertThat(jdbc.sql("""
				select count(*) from payout_entries
				where payout_id = :id and late and kind = 'REFUND'
				""").param("id", idOf(february)).query(Long.class).single()).isEqualTo(1L);
		assertThat(new BigDecimal("97.00").add(new BigDecimal("35.00"))).isEqualByComparingTo("132.00");
	}

	@Test
	void lateRefundAndLateOrderLandOnTheNextPayoutOnce() throws Exception {
		Actor actor = actor("Late", true);
		long order = order(actor.merchantId(), "100.00", "3.00", LocalDate.of(2026, 1, 10));
		String january = closeOk(actor, "2026-01-01", "2026-02-01");
		long januaryId = idOf(january);
		int januaryEntries = JsonPath.read(january, "$.entryCount");

		refund(order, "40.00", LocalDate.of(2026, 1, 20));
		long lateOrder = order(actor.merchantId(), "25.00", "1.00", LocalDate.of(2026, 1, 18));
		String february = closeOk(actor, "2026-02-01", "2026-03-01");
		String februaryAgain = closeOk(actor, "2026-02-01", "2026-03-01");

		assertThat(count("select count(*) from payout_entries where payout_id = :id", januaryId)).isEqualTo(januaryEntries);
		assertMoney(january, "$.net", "97.00");
		assertThat(idOf(februaryAgain)).isEqualTo(idOf(february));
		assertMoney(februaryAgain, "$.net", "-16.00");
		assertThat(count("select count(*) from payout_entries where order_id = :id and kind = 'REFUND'", order)).isEqualTo(1L);
		assertThat(count("select count(*) from payout_entries where order_id = :id and kind = 'SALE'", lateOrder)).isEqualTo(1L);

		String trace = trace(actor, order).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(JsonPath.<List<Boolean>>read(trace, "$.lines[?(@.kind=='REFUND')].late")).containsExactly(true);
		assertThat(JsonPath.<List<Integer>>read(trace, "$.lines[?(@.kind=='REFUND')].payoutId"))
			.containsExactly((int) idOf(february));
	}

	@Test
	void reversedAndOverlongPeriodsAreRejected() throws Exception {
		Actor actor = actor("InvalidPeriod", true);
		close(actor, "2026-02-01", "2026-02-01").andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.error").value("period_invalid"));
		close(actor, "2020-01-01", "2026-01-01").andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.error").value("period_too_long"));
		assertThat(payoutCount(actor.merchantId())).isZero();
	}

	@Test
	void unfinishedAndFuturePeriodsAreRejected() throws Exception {
		Actor actor = actor("Clock", true);
		order(actor.merchantId(), "10.00", "1.00", LocalDate.of(2026, 1, 10));
		clock.set(LocalDate.of(2026, 1, 20));
		close(actor, "2026-01-01", "2026-02-01").andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.error").value("period_not_ended"));
		close(actor, "2026-03-01", "2026-04-01").andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.error").value("period_not_ended"));
		assertThat(payoutCount(actor.merchantId())).isZero();
	}

	@Test
	void periodBoundariesAreHalfOpen() throws Exception {
		Actor actor = actor("Bounds", true);
		long included = order(actor.merchantId(), "10.00", "1.00", LocalDate.of(2026, 1, 1));
		long excluded = order(actor.merchantId(), "8.00", "1.00", LocalDate.of(2026, 2, 1));
		refund(included, "2.00", LocalDate.of(2026, 1, 1));
		refund(included, "3.00", LocalDate.of(2026, 2, 1));

		String january = closeOk(actor, "2026-01-01", "2026-02-01");
		assertThat(JsonPath.<List<Integer>>read(january, "$.entries[*].orderId")).containsOnly((int) included);
		assertThat(count("select count(*) from payout_entries where payout_id = :id and kind = 'REFUND'", idOf(january)))
			.isEqualTo(1L);

		String february = closeOk(actor, "2026-02-01", "2026-03-01");
		assertThat(JsonPath.<List<Integer>>read(february, "$.entries[*].orderId")).contains((int) excluded);
	}

	@Test
	void refundsCannotExceedTheSaleEvenConcurrently() throws Exception {
		Actor actor = actor("Cap", true);
		long order = order(actor.merchantId(), "100.00", "1.00", LocalDate.of(2026, 1, 10));
		refund(order, "40.00", LocalDate.of(2026, 2, 1));
		refund(order, "60.00", LocalDate.of(2026, 2, 2));
		assertThatThrownBy(() -> refund(order, "1.00", LocalDate.of(2026, 2, 3)))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThat(count("select count(*) from refunds where order_id = :id", order)).isEqualTo(2L);

		long raced = order(actor.merchantId(), "100.00", "0.00", LocalDate.of(2026, 1, 11));
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			Future<Boolean> first = pool.submit(() -> insertRefundQuietly(raced, "60.00"));
			Future<Boolean> second = pool.submit(() -> insertRefundQuietly(raced, "60.00"));
			// The order row lock orders the two transactions. This timeout only fails a deadlock.
			assertThat(List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)).stream().filter(ok -> ok).count())
				.isEqualTo(1);
		}
		finally {
			pool.shutdownNow();
		}
		assertThat(count("select count(*) from refunds where order_id = :id", raced)).isEqualTo(1L);
		assertThat(jdbc.sql("select coalesce(sum(amount), 0) from refunds where order_id = :id")
			.param("id", raced)
			.query(BigDecimal.class)
			.single()).isEqualByComparingTo("60.00");
	}

	@Test
	void overlappingPeriodsAreRejectedByTheDatabase() throws Exception {
		Actor actor = actor("Overlap", true);
		Actor neighbour = actor("Neighbour", true);
		long order = order(actor.merchantId(), "10.00", "1.00", LocalDate.of(2026, 1, 20));
		closeOk(actor, "2026-01-01", "2026-02-01");
		close(actor, "2026-01-15", "2026-02-15").andExpect(status().isConflict())
			.andExpect(jsonPath("$.error").value("period_overlap"));
		assertThat(count("select count(*) from payout_entries where order_id = :id and kind = 'SALE'", order)).isEqualTo(1L);

		Actor empty = actor("EmptyOverlap", true);
		closeOk(empty, "2026-01-01", "2026-02-01");
		close(empty, "2026-01-10", "2026-01-20").andExpect(status().isConflict())
			.andExpect(jsonPath("$.error").value("period_overlap"));
		assertThat(payoutCount(empty.merchantId())).isEqualTo(1L);

		closeOk(actor, "2026-02-01", "2026-03-01");
		String sameDates = closeOk(neighbour, "2026-01-01", "2026-02-01");
		assertThat(idOf(sameDates)).isPositive();
	}

	@Test
	void concurrentOverlapAndExactRetryStaySingle() throws Exception {
		Actor overlap = actor("RaceOverlap", true);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			Future<Integer> left = pool.submit(() -> closeStatus(overlap, "2026-05-01", "2026-06-15"));
			Future<Integer> right = pool.submit(() -> closeStatus(overlap, "2026-05-20", "2026-06-20"));
			assertThat(List.of(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS))).containsExactlyInAnyOrder(200, 409);
		}
		finally {
			pool.shutdownNow();
		}
		assertThat(payoutCount(overlap.merchantId())).isEqualTo(1L);

		Actor exact = actor("RaceExact", true);
		order(exact.merchantId(), "12.00", "2.00", LocalDate.of(2026, 4, 2));
		ExecutorService again = Executors.newFixedThreadPool(2);
		try {
			Future<String> first = again.submit(() -> closeOk(exact, "2026-04-01", "2026-05-01"));
			Future<String> second = again.submit(() -> closeOk(exact, "2026-04-01", "2026-05-01"));
			String one = first.get(15, TimeUnit.SECONDS);
			String two = second.get(15, TimeUnit.SECONDS);
			assertThat(idOf(one)).isEqualTo(idOf(two));
			assertThat(count("select count(*) from payout_entries where payout_id = :id and kind = 'SALE'", idOf(one)))
				.isEqualTo(1L);
		}
		finally {
			again.shutdownNow();
		}
	}

	@Test
	void contradictoryEntryRowsAreRejected() {
		Actor actor = actor("Lines", true);
		long order = order(actor.merchantId(), "80.00", "2.00", LocalDate.of(2026, 1, 4));
		long otherMerchant = merchant("LinesOther");
		long otherOrder = order(otherMerchant, "10.00", "1.00", LocalDate.of(2026, 1, 4));
		long payout;
		try {
			payout = idOf(closeOk(actor, "2026-01-01", "2026-02-01"));
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
		long refundA = refundId(order, "10.00", LocalDate.of(2026, 2, 1));
		long refundB = refundId(order, "15.00", LocalDate.of(2026, 2, 2));
		assertThatThrownBy(() -> entry(payout, order, null, "REFUND", "-10.00", false)).isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> entry(payout, order, refundA, "SALE", "10.00", false)).isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> entry(payout, otherOrder, null, "SALE", "10.00", false)).isInstanceOf(DataAccessException.class);
		long foreignPayout;
		try {
			Actor foreign = actor("ForeignLines", true);
			foreignPayout = idOf(closeOk(foreign, "2026-01-01", "2026-02-01"));
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
		long finalForeign = foreignPayout;
		assertThatThrownBy(() -> entry(finalForeign, order, refundA, "REFUND", "-10.00", true))
			.isInstanceOf(DataAccessException.class);
		entry(payout, order, refundA, "REFUND", "-10.00", true);
		entry(payout, order, refundB, "REFUND", "-15.00", true);
		assertThat(count("select count(*) from payout_entries where order_id = :id and kind = 'REFUND'", order)).isEqualTo(2L);
	}

	@Test
	void unexpectedFailureRollsThePayoutBack() throws Exception {
		Actor actor = actor("Boom", true);
		order(actor.merchantId(), "10.00", "1.00", LocalDate.of(2026, 1, 3));
		admin().sql("""
				create or replace function payout_test_fail_second()
				returns trigger language plpgsql as $$
				begin
					if (select count(*) from payout_entries where payout_id = new.payout_id) >= 1 then
						raise exception 'second entry rejected' using errcode = '23514';
					end if;
					return new;
				end $$
				""").update();
		admin().sql("""
				create trigger payout_test_fail_second
				before insert on payout_entries
				for each row execute function payout_test_fail_second()
				""").update();
		try {
			String body = close(actor, "2026-01-01", "2026-02-01").andExpect(status().isInternalServerError())
				.andReturn()
				.getResponse()
				.getContentAsString();
			assertThat(body).doesNotContain("second entry rejected").doesNotContain("INSERT").doesNotContain("jdbc:");
			assertThat(payoutCount(actor.merchantId())).isZero();
			assertThat(count("""
					select count(*) from payout_entries e
					join payouts p on p.id = e.payout_id
					where p.merchant_id = :id
					""", actor.merchantId())).isZero();
		}
		finally {
			admin().sql("drop function if exists payout_test_fail_second() cascade").update();
		}
	}

	@Test
	void runtimeRoleIsDeniedSchemaChanges() throws Exception {
		Actor actor = actor("PrivRows", true);
		order(actor.merchantId(), "10.00", "1.00", LocalDate.of(2026, 1, 8));
		String closed;
		try {
			closed = closeOk(actor, "2026-01-01", "2026-02-01");
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
		long before = count("select count(*) from payout_entries where payout_id = :id", idOf(closed));
		assertThat(before).isEqualTo(2L);
		assertThatThrownBy(() -> jdbc.sql("delete from payout_entries where payout_id = :id").param("id", idOf(closed)).update())
			.isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> jdbc.sql("update payout_entries set amount = 0 where payout_id = :id")
			.param("id", idOf(closed))
			.update()).isInstanceOf(DataAccessException.class);
		assertThat(count("select count(*) from payout_entries where payout_id = :id", idOf(closed))).isEqualTo(before);
		assertThatThrownBy(() -> jdbc.sql("""
				insert into api_clients (username, password_hash, merchant_id, can_close)
				values ('escalation', 'x', :id, true)
				""").param("id", actor.merchantId()).update()).isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> jdbc.sql("create table escalation_probe (id int)").update()).isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> jdbc.sql("alter role payout_app superuser").update()).isInstanceOf(DataAccessException.class);
		trace(actor, jdbc.sql("select id from orders where merchant_id = :id limit 1")
			.param("id", actor.merchantId())
			.query(Long.class)
			.single()).andExpect(status().isOk());
	}

	@Test
	void pagesCoverTheWholePayoutWithoutDuplicates() throws Exception {
		Actor actor = actor("Pages", true);
		for (int i = 0; i < 5; i++) {
			order(actor.merchantId(), "10.00", "1.00", LocalDate.of(2026, 1, 2 + i));
		}
		String closed = http.perform(post("/payouts")
				.header("Authorization", basic(actor.username()))
				.param("merchantId", Long.toString(actor.merchantId()))
				.param("from", "2026-01-01")
				.param("to", "2026-02-01")
				.param("size", "2"))
			.andExpect(status().isOk())
			.andReturn()
			.getResponse()
			.getContentAsString();
		assertThat(JsonPath.<Integer>read(closed, "$.entryCount")).isEqualTo(10);
		assertMoney(closed, "$.net", "45.00");
		assertThat(JsonPath.<List<Integer>>read(closed, "$.entries[*].id")).hasSize(2);

		List<Integer> seen = new ArrayList<>();
		for (int page = 0; page < 5; page++) {
			String body = http.perform(get("/payouts/{id}/entries", idOf(closed))
					.header("Authorization", basic(actor.username()))
					.param("page", Integer.toString(page))
					.param("size", "2"))
				.andExpect(status().isOk())
				.andReturn()
				.getResponse()
				.getContentAsString();
			assertMoney(body, "$.net", "45.00");
			seen.addAll(JsonPath.read(body, "$.entries[*].id"));
		}
		assertThat(seen).doesNotHaveDuplicates().hasSize(10);
	}

	@Test
	void equalRefundsStayDistinguishable() throws Exception {
		Actor actor = actor("TraceIds", true);
		long order = order(actor.merchantId(), "100.00", "0.00", LocalDate.of(2026, 1, 6));
		closeOk(actor, "2026-01-01", "2026-02-01");
		refund(order, "30.00", LocalDate.of(2026, 2, 2));
		refund(order, "30.00", LocalDate.of(2026, 2, 3));
		closeOk(actor, "2026-02-01", "2026-03-01");
		String first = trace(actor, order).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		String second = trace(actor, order).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(first).isEqualTo(second);
		List<Integer> entryIds = JsonPath.read(first, "$.lines[?(@.kind=='REFUND')].entryId");
		List<Integer> refundIds = JsonPath.read(first, "$.lines[?(@.kind=='REFUND')].refundId");
		assertThat(entryIds).doesNotHaveDuplicates().hasSize(2);
		assertThat(refundIds).doesNotHaveDuplicates().hasSize(2);
	}

	@Test
	void queryPlansUseTheLookupIndexes() throws Exception {
		Actor actor = actor("Plans", true);
		long tracedOrder = 0;
		try (Connection connection = dataSource.getConnection();
				PreparedStatement statement = connection.prepareStatement("""
						insert into orders (merchant_id, amount, fee, ordered_at) values (?, 10.00, 1.00, ?)
						""")) {
			connection.setAutoCommit(false);
			for (int i = 0; i < 2000; i++) {
				statement.setLong(1, actor.merchantId());
				statement.setDate(2, Date.valueOf(LocalDate.of(2026, 1, 1).plusDays(i % 27)));
				statement.addBatch();
			}
			statement.executeBatch();
			connection.commit();
		}
		tracedOrder = order(actor.merchantId(), "10.00", "1.00", LocalDate.of(2026, 1, 28));
		String closed = closeOk(actor, "2026-01-01", "2026-02-01");
		jdbc.sql("analyze orders, payout_entries, refunds, payouts").update();
		String tracePlan = explain("""
				select e.id from payout_entries e where e.order_id = %d
				""".formatted(tracedOrder));
		String pagePlan = explain("""
				select id, order_id, refund_id, kind, amount, late
				from payout_entries
				where payout_id = %d
				%s
				limit 20 offset 0
				""".formatted(idOf(closed), Ledger.ENTRY_SORT));
		System.out.println("QUERY_PLAN trace rows=2001\n" + tracePlan);
		System.out.println("QUERY_PLAN page rows=" + JsonPath.<Integer>read(closed, "$.entryCount") + "\n" + pagePlan);
		assertThat(tracePlan).contains("payout_entries_by_order");
		assertThat(pagePlan).contains("payout_entries_by_payout");
		assertThat(jdbc.sql("""
				select count(*) from pg_indexes
				where indexname in ('orders_by_merchant_date', 'payout_entries_by_payout', 'payout_entries_by_order', 'refunds_by_order')
				""").query(Long.class).single()).isEqualTo(4L);
	}

	private boolean insertRefundQuietly(long order, String amount) {
		try {
			refund(order, amount, LocalDate.of(2026, 2, 10));
			return true;
		}
		catch (DataAccessException ex) {
			return false;
		}
	}

	private long refundId(long order, String amount, LocalDate day) {
		refund(order, amount, day);
		return jdbc.sql("select id from refunds where order_id = :id order by id desc limit 1")
			.param("id", order)
			.query(Long.class)
			.single();
	}

	private void entry(long payout, long order, Long refund, String kind, String amount, boolean late) {
		jdbc.sql("""
				insert into payout_entries (payout_id, order_id, refund_id, kind, amount, late)
				values (:payout, :order, :refund, :kind, :amount, :late)
				""")
			.param("payout", payout)
			.param("order", order)
			.param("refund", refund)
			.param("kind", kind)
			.param("amount", new BigDecimal(amount))
			.param("late", late)
			.update();
	}

	private int closeStatus(Actor actor, String from, String to) throws Exception {
		MvcResult result = close(actor, from, to).andReturn();
		return result.getResponse().getStatus();
	}

	private String explain(String sql) throws Exception {
		try (Connection connection = dataSource.getConnection();
				PreparedStatement statement = connection.prepareStatement("explain " + sql);
				ResultSet rows = statement.executeQuery()) {
			StringBuilder plan = new StringBuilder();
			while (rows.next()) {
				plan.append(rows.getString(1)).append('\n');
			}
			return plan.toString();
		}
	}

}
