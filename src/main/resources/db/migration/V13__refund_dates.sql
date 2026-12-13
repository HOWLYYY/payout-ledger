-- Keep source writes out between validation and trigger installation.
lock table orders, refunds in share row exclusive mode;

do $$
declare
	bad record;
begin
	select r.id, r.order_id into bad
	from refunds r join orders o on o.id = r.order_id
	where r.refunded_at < o.ordered_at
	limit 1;
	if found then
		raise exception 'migration stopped: refund % predates order %; no rows were changed', bad.id, bad.order_id;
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
	sale_date date;
	total numeric(12, 2);
begin
	select amount, ordered_at into sale, sale_date
	from public.orders
	where id = new.order_id
	for update;
	if not found then
		raise exception 'refund % references missing order %', new.id, new.order_id
			using errcode = '23503';
	end if;
	if new.refunded_at < sale_date then
		raise exception 'refund % predates order %', new.id, new.order_id
			using errcode = '23514';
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

drop trigger refunds_within_sale on refunds;
create constraint trigger refunds_within_sale
after insert or update of amount, order_id, refunded_at on refunds
for each row execute function refunds_within_sale();

create function check_order_date()
returns trigger
language plpgsql
set search_path = pg_catalog, public
as $$
begin
	if exists (select 1 from public.refunds where order_id = new.id and refunded_at < new.ordered_at) then
		raise exception 'order % cannot postdate its refunds', new.id using errcode = '23514';
	end if;
	return new;
end;
$$;

create trigger check_order_date
after update of ordered_at on orders
for each row execute function check_order_date();
