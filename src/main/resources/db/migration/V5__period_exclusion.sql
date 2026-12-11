-- Stop if payouts already overlap. Do not delete or rewrite them.
do $$
declare
	merchant bigint;
	first_id bigint;
	second_id bigint;
begin
	select a.merchant_id, a.id, b.id into merchant, first_id, second_id
	from payouts a
	join payouts b on a.merchant_id = b.merchant_id and a.id < b.id
		and daterange(a.period_start, a.period_end, '[)') && daterange(b.period_start, b.period_end, '[)')
	limit 1;
	if merchant is not null then
		raise exception 'migration stopped: payouts % and % for merchant % already overlap; no rows were changed',
			first_id, second_id, merchant;
	end if;
end $$;

create extension if not exists btree_gist;

alter table payouts add constraint payouts_no_overlap
	exclude using gist (
		merchant_id with =,
		daterange(period_start, period_end, '[)') with &&
	);
