#!/bin/sh
set -eu
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<EOF
create role payout_app login password '${PAYOUT_APP_PASSWORD}';
EOF
