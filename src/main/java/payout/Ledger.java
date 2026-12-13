package payout;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.postgresql.util.PSQLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class Ledger {

	static final int MAX_PAGE_SIZE = 100;

	static final int DEFAULT_PAGE_SIZE = 20;

	private static final long MAX_PERIOD_DAYS = 366;

	private static final Logger log = LoggerFactory.getLogger(Ledger.class);

	private final JdbcClient jdbc;

	private final TransactionTemplate tx;

	private final Clock clock;

	static final String ENTRY_SORT = "order by order_id, case kind when 'SALE' then 1 when 'FEE' then 2 else 3 end, id";

	private static final String OPEN_ORDERS = """
			from orders o
			where o.merchant_id = :merchant
				and o.ordered_at < :end
				and not exists (
					select 1 from payout_entries e where e.order_id = o.id and e.kind = 'SALE'
				)
				and (
					o.ordered_at >= :start
					or exists (
						select 1 from payouts p
						where p.merchant_id = :merchant
							and p.period_start <= o.ordered_at
							and o.ordered_at < p.period_end
					)
				)
			""";

	static final String SALES_SQL = """
			insert into payout_entries (payout_id, order_id, kind, amount, late)
			select :payout, o.id, 'SALE', o.amount, (o.ordered_at < cast(:start as date))
			""" + OPEN_ORDERS;

	static final String FEES_SQL = """
			insert into payout_entries (payout_id, order_id, kind, amount, late)
			select e.payout_id, e.order_id, 'FEE', -o.fee, e.late
			from payout_entries e
			join orders o on o.id = e.order_id
			where e.payout_id = :payout and e.kind = 'SALE' and o.fee > 0
			""";

	static final String REFUNDS_SQL = """
			insert into payout_entries (payout_id, order_id, refund_id, kind, amount, late)
			select :payout, r.order_id, r.id, 'REFUND', -r.amount, (r.refunded_at < cast(:start as date))
			from refunds r
			join orders o on o.id = r.order_id
			where o.merchant_id = :merchant
				and r.refunded_at < :end
				and exists (
					select 1 from payout_entries e where e.order_id = r.order_id and e.kind = 'SALE'
				)
				and not exists (select 1 from payout_entries e where e.refund_id = r.id)
				and (
					r.refunded_at >= :start
					or exists (
						select 1 from payouts p
						where p.merchant_id = :merchant
							and p.period_start <= r.refunded_at
							and r.refunded_at < p.period_end
					)
				)
			""";

	static final String PAYOUT_HEAD_SQL = """
			select p.id, p.merchant_id, p.period_start, p.period_end,
				coalesce((select sum(e.amount) from payout_entries e where e.payout_id = p.id), 0) as net,
				(select count(*) from payout_entries e where e.payout_id = p.id) as entry_count
			from payouts p
			where p.id = :id
			""";

	private final AtomicReference<Runnable> afterSales = new AtomicReference<>();

	Ledger(JdbcClient jdbc, PlatformTransactionManager transactions, Clock clock) {
		this.jdbc = jdbc;
		this.tx = new TransactionTemplate(transactions);
		this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
		this.clock = clock;
	}

	void setAfterSales(Runnable probe) {
		afterSales.set(probe);
	}

	PayoutView run(ApiClient client, long merchantId, LocalDate from, LocalDate to, int page, int size) {
		requireOwner(client, merchantId);
		if (!client.canClose()) {
			throw new ApiException(HttpStatus.FORBIDDEN, "forbidden");
		}
		checkPage(page, size);
		checkPeriod(from, to);
		if (!merchantExists(merchantId)) {
			throw new ApiException(HttpStatus.NOT_FOUND, "unknown_merchant");
		}
		PayoutView existing = find(merchantId, from, to, page, size);
		if (existing != null) {
			return existing;
		}
		try {
			PayoutView created = tx.execute(status -> write(merchantId, from, to, page, size));
			if (created != null) {
				return created;
			}
		}
		catch (DataIntegrityViolationException ex) {
			return recover(merchantId, from, to, page, size, ex);
		}
		catch (TransientDataAccessException ex) {
			log.error("payout close hit a transient database error merchant={} from={} to={}", merchantId, from, to, ex);
			PayoutView winner = find(merchantId, from, to, page, size);
			if (winner != null) {
				return winner;
			}
			throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error");
		}
		PayoutView winner = find(merchantId, from, to, page, size);
		if (winner == null) {
			log.error("payout insert lost the race but no row remained merchant={} from={} to={}", merchantId, from, to);
			throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error");
		}
		return winner;
	}

	PayoutView entries(ApiClient client, long payoutId, int page, int size) {
		checkPage(page, size);
		Long merchantId = jdbc.sql("select merchant_id from payouts where id = :id")
			.param("id", payoutId)
			.query(Long.class)
			.optional()
			.orElse(null);
		if (merchantId == null) {
			throw new ApiException(HttpStatus.NOT_FOUND, "unknown_payout");
		}
		requireOwner(client, merchantId);
		return page(payoutId, page, size);
	}

	TraceView trace(ApiClient client, long orderId) {
		Long merchantId = jdbc.sql("select merchant_id from orders where id = :id")
			.param("id", orderId)
			.query(Long.class)
			.optional()
			.orElse(null);
		if (merchantId == null) {
			throw new ApiException(HttpStatus.NOT_FOUND, "unknown_order");
		}
		requireOwner(client, merchantId);
		List<TraceLine> lines = jdbc.sql("""
				select e.id as entry_id, e.refund_id, e.kind, e.amount, e.late,
					p.id as payout_id, p.period_start, p.period_end
				from payout_entries e
				join payouts p on p.id = e.payout_id
				where e.order_id = :order
				order by p.period_start, p.id,
					case e.kind when 'SALE' then 1 when 'FEE' then 2 else 3 end,
					e.id
				""")
			.param("order", orderId)
			.query((rs, n) -> new TraceLine(
				rs.getLong("entry_id"),
				rs.getLong("payout_id"),
				nullableLong(rs, "refund_id"),
				rs.getDate("period_start").toLocalDate(),
				rs.getDate("period_end").toLocalDate(),
				rs.getString("kind"),
				rs.getBigDecimal("amount"),
				rs.getBoolean("late")))
			.list();
		return new TraceView(orderId, lines);
	}

	private PayoutView recover(long merchantId, LocalDate from, LocalDate to, int page, int size,
			DataIntegrityViolationException ex) {
		String constraint = constraint(ex);
		String state = sqlState(ex);
		if ("payouts_one_period".equals(constraint)) {
			PayoutView winner = find(merchantId, from, to, page, size);
			if (winner != null) {
				return winner;
			}
		}
		if ("payouts_no_overlap".equals(constraint) || "23P01".equals(state)) {
			PayoutView exact = find(merchantId, from, to, page, size);
			if (exact != null) {
				return exact;
			}
			log.warn("overlapping payout rejected merchant={} from={} to={} constraint={}", merchantId, from, to, constraint);
			throw new ApiException(HttpStatus.CONFLICT, "period_overlap");
		}
		if (constraint != null && constraint.startsWith("payout_entries_one_")) {
			log.warn("entry already posted merchant={} from={} to={} constraint={}", merchantId, from, to, constraint);
			throw new ApiException(HttpStatus.CONFLICT, "already_posted");
		}
		log.error("database rejected payout merchant={} from={} to={} constraint={} sqlstate={}", merchantId, from, to,
				constraint, state, ex);
		throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error");
	}

	private void checkPeriod(LocalDate from, LocalDate to) {
		if (!to.isAfter(from)) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "period_invalid");
		}
		if (ChronoUnit.DAYS.between(from, to) > MAX_PERIOD_DAYS) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "period_too_long");
		}
		if (LocalDate.now(clock).isBefore(to)) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "period_not_ended");
		}
	}

	private static void checkPage(int page, int size) {
		if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "page_invalid");
		}
	}

	private static void requireOwner(ApiClient client, long merchantId) {
		if (client.merchantId() != merchantId) {
			throw new ApiException(HttpStatus.FORBIDDEN, "forbidden");
		}
	}

	private PayoutView write(long merchantId, LocalDate from, LocalDate to, int page, int size) {
		// Repeatable read starts at this insert. Later statements in the transaction
		// keep that snapshot, so an order and its refund committed together cannot split.
		Optional<Long> id = jdbc.sql("""
				insert into payouts (merchant_id, period_start, period_end)
				values (:merchant, :start, :end)
				on conflict on constraint payouts_one_period do nothing
				returning id
				""")
			.param("merchant", merchantId)
			.param("start", from)
			.param("end", to)
			.query(Long.class)
			.optional();
		if (id.isEmpty()) {
			return null;
		}
		long payoutId = id.get();
		jdbc.sql(SALES_SQL)
			.param("payout", payoutId)
			.param("merchant", merchantId)
			.param("start", from)
			.param("end", to)
			.update();
		fire(afterSales);
		jdbc.sql(FEES_SQL).param("payout", payoutId).update();
		jdbc.sql(REFUNDS_SQL)
			.param("payout", payoutId)
			.param("merchant", merchantId)
			.param("start", from)
			.param("end", to)
			.update();
		return page(payoutId, page, size);
	}

	private PayoutView find(long merchantId, LocalDate from, LocalDate to, int page, int size) {
		Long id = jdbc.sql("""
				select id from payouts
				where merchant_id = :merchant and period_start = :start and period_end = :end
				""")
			.param("merchant", merchantId)
			.param("start", from)
			.param("end", to)
			.query(Long.class)
			.optional()
			.orElse(null);
		if (id == null) {
			return null;
		}
		return page(id, page, size);
	}

	private PayoutView page(long payoutId, int page, int size) {
		checkPage(page, size);
		Totals totals = jdbc.sql(PAYOUT_HEAD_SQL)
			.param("id", payoutId)
			.query((rs, n) -> new Totals(rs.getLong("id"), rs.getLong("merchant_id"),
					rs.getDate("period_start").toLocalDate(), rs.getDate("period_end").toLocalDate(),
					rs.getBigDecimal("net"), rs.getLong("entry_count")))
			.single();
		List<EntryView> entries = jdbc.sql("""
				select id, order_id, refund_id, kind, amount, late
				from payout_entries
				where payout_id = :id
				""" + "\n" + ENTRY_SORT + "\n" + """
				limit :limit offset :offset
				""")
			.param("id", payoutId)
			.param("limit", size)
			.param("offset", (long) page * size)
			.query((rs, n) -> new EntryView(rs.getLong("id"), rs.getLong("order_id"), nullableLong(rs, "refund_id"),
					rs.getString("kind"), rs.getBigDecimal("amount"), rs.getBoolean("late")))
			.list();
		return new PayoutView(totals.id(), totals.merchantId(), totals.periodStart(), totals.periodEnd(), totals.net(),
				totals.entryCount(), page, size, entries);
	}

	private boolean merchantExists(long id) {
		return jdbc.sql("select id from merchants where id = :id")
			.param("id", id)
			.query(Long.class)
			.optional()
			.isPresent();
	}

	private static void fire(AtomicReference<Runnable> probe) {
		Runnable runnable = probe.getAndSet(null);
		if (runnable != null) {
			runnable.run();
		}
	}

	private static Long nullableLong(ResultSet rs, String column) throws SQLException {
		long value = rs.getLong(column);
		return rs.wasNull() ? null : value;
	}

	private static String constraint(Throwable ex) {
		for (Throwable current = ex; current != null; current = current.getCause()) {
			if (current instanceof PSQLException psql && psql.getServerErrorMessage() != null) {
				return psql.getServerErrorMessage().getConstraint();
			}
		}
		return null;
	}

	private static String sqlState(Throwable ex) {
		for (Throwable current = ex; current != null; current = current.getCause()) {
			if (current instanceof PSQLException psql) {
				return psql.getSQLState();
			}
		}
		return null;
	}

	private record Totals(long id, long merchantId, LocalDate periodStart, LocalDate periodEnd, BigDecimal net,
			long entryCount) {
	}

}

record PayoutView(long id, long merchantId, LocalDate periodStart, LocalDate periodEnd, BigDecimal net, long entryCount,
		int page, int size, List<EntryView> entries) {
}

record EntryView(long id, long orderId, Long refundId, String kind, BigDecimal amount, boolean late) {
}

record TraceView(long orderId, List<TraceLine> lines) {
}

record TraceLine(long entryId, long payoutId, Long refundId, LocalDate periodStart, LocalDate periodEnd, String kind,
		BigDecimal amount, boolean late) {
}
