-- Harbor Goods. January net 320.50. February refund -40 stays on order 1.
insert into merchants (name) values ('Harbor Goods');

insert into orders (merchant_id, amount, fee, ordered_at) values
	(1, 250.00, 7.50, date '2026-01-12'),
	(1, 80.00, 2.00, date '2026-01-28');

insert into refunds (order_id, amount, refunded_at) values
	(1, 40.00, date '2026-02-04');
