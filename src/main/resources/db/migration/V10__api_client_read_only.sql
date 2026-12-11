-- The running API may look up clients. It must not grant itself a merchant or the right to close.
revoke insert, update, delete, truncate on api_clients from payout_app;
grant select on api_clients to payout_app;
