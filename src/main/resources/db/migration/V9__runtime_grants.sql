revoke all on schema public from payout_app;
grant usage on schema public to payout_app;

grant select, insert on merchants, orders, refunds, api_clients, payouts, payout_entries to payout_app;
revoke update, delete, truncate on payouts, payout_entries from payout_app;
revoke update, delete, truncate on merchants, orders, refunds, api_clients from payout_app;

grant usage, select on all sequences in schema public to payout_app;

revoke all on function refunds_within_sale() from public;
revoke all on function payout_entry_consistent() from public;
grant execute on function refunds_within_sale() to payout_app;
grant execute on function payout_entry_consistent() to payout_app;
