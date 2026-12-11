-- Refunds for one order cannot add up to more than that order's sale.
create function refunds_within_sale()
returns trigger
language plpgsql
set search_path = pg_catalog, public
as $$
begin
	if (
		select coalesce(sum(amount), 0)
		from public.refunds
		where order_id = new.order_id
	) > (
		select amount
		from public.orders
		where id = new.order_id
	) then
		raise exception 'refunds exceed the sale for order %', new.order_id
			using errcode = '23514';
	end if;
	return new;
end;
$$;

create constraint trigger refunds_within_sale
after insert or update of amount, order_id on refunds
for each row
execute function refunds_within_sale();
