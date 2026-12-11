-- Stop if existing lines already contradict the new rules. Do not rewrite them.
do $$
declare
	bad bigint;
begin
	select e.id into bad from payout_entries e
	where (e.kind = 'REFUND' and e.refund_id is null)
		or (e.kind in ('SALE', 'FEE') and e.refund_id is not null)
	limit 1;
	if bad is not null then
		raise exception 'migration stopped: entry % has a refund link that does not match its kind; no rows were changed', bad;
	end if;

	select e.id into bad
	from payout_entries e
	join refunds r on r.id = e.refund_id
	where e.refund_id is not null and r.order_id <> e.order_id
	limit 1;
	if bad is not null then
		raise exception 'migration stopped: entry % points at a refund for a different order; no rows were changed', bad;
	end if;

	select e.id into bad
	from payout_entries e
	join payouts p on p.id = e.payout_id
	join orders o on o.id = e.order_id
	where p.merchant_id <> o.merchant_id
	limit 1;
	if bad is not null then
		raise exception 'migration stopped: entry % joins an order and a payout of different merchants; no rows were changed', bad;
	end if;
end $$;

alter table payout_entries add constraint payout_entries_refund_kind check (
	(kind = 'REFUND' and refund_id is not null)
	or (kind in ('SALE', 'FEE') and refund_id is null)
);

alter table refunds add constraint refunds_id_order unique (id, order_id);

alter table payout_entries add constraint payout_entries_refund_order_fk
	foreign key (refund_id, order_id) references refunds (id, order_id);

create or replace function payout_entry_consistent()
returns trigger
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
	payout_merchant bigint;
	order_merchant bigint;
begin
	select merchant_id into payout_merchant from public.payouts where id = new.payout_id;
	select merchant_id into order_merchant from public.orders where id = new.order_id;
	if payout_merchant is null or order_merchant is null or payout_merchant <> order_merchant then
		raise exception 'entry % would join order % to a payout of a different merchant', new.id, new.order_id
			using errcode = '23514';
	end if;
	if new.refund_id is not null and not exists (
		select 1 from public.refunds r where r.id = new.refund_id and r.order_id = new.order_id
	) then
		raise exception 'refund % does not belong to order %', new.refund_id, new.order_id
			using errcode = '23514';
	end if;
	return new;
end;
$$;

create constraint trigger payout_entry_consistent
after insert or update on payout_entries
for each row
execute function payout_entry_consistent();
