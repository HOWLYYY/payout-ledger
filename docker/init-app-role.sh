#!/bin/sh
set -eu
# %L quotes each password, including an apostrophe, so it is not concatenated into SQL.
# Idempotent: a fresh volume creates the roles, an existing database (V11 upgrade) gets LOGIN and the password.
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
	-v app_password="$PAYOUT_APP_PASSWORD" \
	-v loader_password="$PAYOUT_LOADER_PASSWORD" <<'EOF'
select format($f$
do $body$
begin
	if not exists (select 1 from pg_roles where rolname = 'payout_app') then
		create role payout_app nologin nosuperuser nocreatedb nocreaterole;
	end if;
end
$body$;
alter role payout_app with login nosuperuser nocreatedb nocreaterole password %L;
$f$, :'app_password') \gexec
select format($f$
do $body$
begin
	if not exists (select 1 from pg_roles where rolname = 'payout_loader') then
		create role payout_loader nologin nosuperuser nocreatedb nocreaterole;
	end if;
end
$body$;
alter role payout_loader with login nosuperuser nocreatedb nocreaterole password %L;
$f$, :'loader_password') \gexec
EOF
