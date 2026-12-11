-- Stop if refunds already exceed a sale. Do not change stored amounts.
do $$
declare
	bad bigint;
begin
	if not exists (select 1 from pg_roles where rolname = 'payout_app') then
		raise exception 'migration stopped: create the payout_app role before migrating';
	end if;
	select o.id into bad
	from orders o
	where (
		select coalesce(sum(r.amount), 0) from refunds r where r.order_id = o.id
	) > o.amount
	limit 1;
	if bad is not null then
		raise exception 'migration stopped: refunds already exceed the sale for order %; no amounts were changed', bad;
	end if;
end $$;

create or replace function refunds_within_sale()
returns trigger
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
	sale numeric(12, 2);
	total numeric(12, 2);
begin
	select amount into sale
	from public.orders
	where id = new.order_id
	for update;
	if sale is null then
		raise exception 'refund % references missing order %', new.id, new.order_id
			using errcode = '23503';
	end if;
	select coalesce(sum(amount), 0) into total
	from public.refunds
	where order_id = new.order_id;
	if total > sale then
		raise exception 'refunds exceed the sale for order %', new.order_id
			using errcode = '23514';
	end if;
	return new;
end;
$$;
