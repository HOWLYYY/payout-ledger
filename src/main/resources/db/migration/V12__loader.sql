-- Source rows are loaded by payout_loader. Login is configured outside this file.
do $$
begin
	if not exists (select 1 from pg_roles where rolname = 'payout_loader') then
		create role payout_loader nologin nosuperuser nocreatedb nocreaterole;
	end if;
end $$;

grant usage on schema public to payout_loader;
grant select, insert on merchants, orders, refunds to payout_loader;
grant usage, select on merchants_id_seq, orders_id_seq, refunds_id_seq to payout_loader;
