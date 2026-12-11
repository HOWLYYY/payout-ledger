alter table payout_entries add column late boolean not null default false;

create index payout_entries_by_payout on payout_entries (payout_id, order_id, id);
create index orders_by_merchant_date on orders (merchant_id, ordered_at);
create index refunds_by_order on refunds (order_id);
create index refunds_by_date on refunds (refunded_at);
