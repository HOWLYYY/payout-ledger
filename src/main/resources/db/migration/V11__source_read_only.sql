-- The API posts payouts. It does not create merchants, orders, or refunds.
revoke insert, update, delete, truncate on merchants, orders, refunds from payout_app;
grant select on merchants, orders, refunds to payout_app;
revoke all on merchants_id_seq, orders_id_seq, refunds_id_seq, api_clients_id_seq from payout_app;
