-- shortcut: one currency for the whole ledger, add a currency column when a merchant settles in more than one.

create table merchants (
	id bigint generated always as identity primary key,
	name text not null
);

create table orders (
	id bigint generated always as identity primary key,
	merchant_id bigint not null references merchants (id),
	amount numeric(12, 2) not null check (amount > 0),
	fee numeric(12, 2) not null check (fee >= 0),
	ordered_at date not null
);

create table refunds (
	id bigint generated always as identity primary key,
	order_id bigint not null references orders (id),
	amount numeric(12, 2) not null check (amount > 0),
	refunded_at date not null
);

create table payouts (
	id bigint generated always as identity primary key,
	merchant_id bigint not null references merchants (id),
	period_start date not null,
	period_end date not null,
	check (period_end > period_start),
	constraint payouts_one_period unique (merchant_id, period_start, period_end)
);

create table payout_entries (
	id bigint generated always as identity primary key,
	payout_id bigint not null references payouts (id),
	order_id bigint not null references orders (id),
	refund_id bigint references refunds (id),
	kind text not null check (kind in ('SALE', 'FEE', 'REFUND')),
	amount numeric(12, 2) not null,
	check (
		(kind = 'SALE' and amount > 0)
		or (kind = 'FEE' and amount <= 0)
		or (kind = 'REFUND' and amount < 0)
	)
);

-- A sale and its fee belong to one payout. A later refund is another row and still carries the original order.
create unique index payout_entries_one_sale on payout_entries (order_id) where kind = 'SALE';
create unique index payout_entries_one_fee on payout_entries (order_id) where kind = 'FEE';
create unique index payout_entries_one_refund on payout_entries (refund_id) where refund_id is not null;

create index payout_entries_by_order on payout_entries (order_id);
