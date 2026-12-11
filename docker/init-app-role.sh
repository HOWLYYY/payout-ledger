#!/bin/sh
set -eu
# %L quotes the password, including an apostrophe, so it is not concatenated into SQL.
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
	-v app_password="$PAYOUT_APP_PASSWORD" <<'EOF'
select format('create role payout_app login password %L', :'app_password') \gexec
EOF
