package payout;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
class Ledger {

	private static final long MAX_PERIOD_DAYS = 366;

	private final JdbcClient jdbc;
	private final TransactionTemplate tx;

	Ledger(JdbcClient jdbc, PlatformTransactionManager transactions) {
		this.jdbc = jdbc;
		this.tx = new TransactionTemplate(transactions);
	}

	PayoutView run(long merchantId, LocalDate from, LocalDate to) {
		if (!to.isAfter(from)) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "period end must be after period start");
		}
		if (ChronoUnit.DAYS.between(from, to) > MAX_PERIOD_DAYS) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "period cannot be longer than 366 days");
		}
		if (!merchantExists(merchantId)) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "unknown merchant");
		}
		PayoutView existing = find(merchantId, from, to);
		if (existing != null) {
			return existing;
		}
		try {
			// The payout row and its lines commit together, so a crash cannot close an empty period.
			PayoutView created = tx.execute(status -> write(merchantId, from, to));
			if (created != null) {
				return created;
			}
		}
		catch (DataIntegrityViolationException ex) {
			throw overlap();
		}
		PayoutView winner = find(merchantId, from, to);
		if (winner == null) {
			throw overlap();
		}
		return winner;
	}

	TraceView trace(long orderId) {
		if (!orderExists(orderId)) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "unknown order");
		}
		List<TraceLine> lines = jdbc.sql("""
				select p.id as payout_id, p.period_start, p.period_end, e.kind, e.amount
				from payout_entries e
				join payouts p on p.id = e.payout_id
				where e.order_id = :order
				order by p.period_start, case e.kind when 'SALE' then 1 when 'FEE' then 2 else 3 end
				""")
			.param("order", orderId)
			.query((rs, n) -> new TraceLine(
				rs.getLong("payout_id"),
				rs.getDate("period_start").toLocalDate(),
				rs.getDate("period_end").toLocalDate(),
				rs.getString("kind"),
				rs.getBigDecimal("amount")))
			.list();
		return new TraceView(orderId, lines);
	}

	private PayoutView write(long merchantId, LocalDate from, LocalDate to) {
		// Lost the insert to a concurrent retry. That transaction committed the lines.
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
		jdbc.sql("""
				insert into payout_entries (payout_id, order_id, kind, amount)
				select :payout, o.id, 'SALE', o.amount
				from orders o
				where o.merchant_id = :merchant
					and o.ordered_at >= :start
					and o.ordered_at < :end
				""")
			.param("payout", payoutId)
			.param("merchant", merchantId)
			.param("start", from)
			.param("end", to)
			.update();
		jdbc.sql("""
				insert into payout_entries (payout_id, order_id, kind, amount)
				select :payout, o.id, 'FEE', -o.fee
				from orders o
				where o.merchant_id = :merchant
					and o.fee > 0
					and o.ordered_at >= :start
					and o.ordered_at < :end
				""")
			.param("payout", payoutId)
			.param("merchant", merchantId)
			.param("start", from)
			.param("end", to)
			.update();
		// shortcut: refunds are not capped at the order balance, add that check before this ledger holds real money.
		jdbc.sql("""
				insert into payout_entries (payout_id, order_id, refund_id, kind, amount)
				select :payout, r.order_id, r.id, 'REFUND', -r.amount
				from refunds r
				join orders o on o.id = r.order_id
				where o.merchant_id = :merchant
					and r.refunded_at >= :start
					and r.refunded_at < :end
				""")
			.param("payout", payoutId)
			.param("merchant", merchantId)
			.param("start", from)
			.param("end", to)
			.update();
		return load(payoutId);
	}

	private PayoutView find(long merchantId, LocalDate from, LocalDate to) {
		return assemble(jdbc.sql(SELECT_ENTRIES + """
				where p.merchant_id = :merchant and p.period_start = :start and p.period_end = :end
				""" + ORDER_ENTRIES)
			.param("merchant", merchantId)
			.param("start", from)
			.param("end", to)
			.query(this::mapRow)
			.list());
	}

	private PayoutView load(long payoutId) {
		return assemble(jdbc.sql(SELECT_ENTRIES + "where p.id = :id\n" + ORDER_ENTRIES)
			.param("id", payoutId)
			.query(this::mapRow)
			.list());
	}

	private boolean merchantExists(long id) {
		return jdbc.sql("select id from merchants where id = :id")
			.param("id", id)
			.query(Long.class)
			.optional()
			.isPresent();
	}

	private boolean orderExists(long id) {
		return jdbc.sql("select id from orders where id = :id")
			.param("id", id)
			.query(Long.class)
			.optional()
			.isPresent();
	}

	private Row mapRow(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
		return new Row(
			rs.getLong("id"),
			rs.getLong("merchant_id"),
			rs.getDate("period_start").toLocalDate(),
			rs.getDate("period_end").toLocalDate(),
			rs.getObject("order_id") == null ? null : rs.getLong("order_id"),
			rs.getObject("refund_id") == null ? null : rs.getLong("refund_id"),
			rs.getString("kind"),
			rs.getBigDecimal("amount"));
	}

	private static PayoutView assemble(List<Row> rows) {
		if (rows.isEmpty()) {
			return null;
		}
		Row head = rows.get(0);
		List<EntryView> entries = new ArrayList<>();
		for (Row row : rows) {
			if (row.kind() != null) {
				entries.add(new EntryView(row.orderId(), row.refundId(), row.kind(), row.amount()));
			}
		}
		BigDecimal net = entries.stream().map(EntryView::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
		return new PayoutView(head.id(), head.merchantId(), head.periodStart(), head.periodEnd(), net, entries);
	}

	private static ResponseStatusException overlap() {
		return new ResponseStatusException(HttpStatus.CONFLICT,
			"a sale, fee or refund in this period is already on another payout");
	}

	private static final String SELECT_ENTRIES = """
			select p.id, p.merchant_id, p.period_start, p.period_end,
				e.order_id, e.refund_id, e.kind, e.amount
			from payouts p
			left join payout_entries e on e.payout_id = p.id
			""";

	private static final String ORDER_ENTRIES = """
			order by e.order_id, case e.kind when 'SALE' then 1 when 'FEE' then 2 else 3 end
			""";

	private record Row(long id, long merchantId, LocalDate periodStart, LocalDate periodEnd, Long orderId,
			Long refundId, String kind, BigDecimal amount) {
	}

}

record PayoutView(long id, long merchantId, LocalDate periodStart, LocalDate periodEnd, BigDecimal net,
		List<EntryView> entries) {
}

record EntryView(long orderId, Long refundId, String kind, BigDecimal amount) {
}

record TraceView(long orderId, List<TraceLine> lines) {
}

record TraceLine(long payoutId, LocalDate periodStart, LocalDate periodEnd, String kind, BigDecimal amount) {
}
