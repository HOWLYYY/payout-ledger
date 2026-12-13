# Payout ledger

Synthetic merchant payouts. A sale, its fee, and a later refund become ledger lines. The refund keeps the original order id when it is deducted from a later payout. Closing the same period again does not add a second line.

The merchants and amounts are made up. This is not an employer's system.

Accounting dates are calendar dates in `Europe/Berlin`. A period is half-open: `from` inclusive, `to` exclusive, and at most 366 days. It can be closed only when today's Berlin date is on or after `to`. January is `2026-01-01` to `2026-02-01`, and it can be closed from 1 February onward.

## Rules

Closing a period writes one payout and its lines in one repeatable-read transaction. PostgreSQL inserts the lines with `INSERT … SELECT`; the service does not load the period into a Java list. A sale and its non-zero fee come from the sale rows just written, so a fee cannot appear without its sale. An order and its refund committed together while the period is closing stay out of that payout and are both posted, once, on the next one.

- an order dated in `[from, to)` that is not yet posted becomes a `SALE` and, when the fee is non-zero, a `FEE`
- a refund dated in `[from, to)` that is not yet posted becomes a `REFUND` for the negated amount, with `order_id` and `refund_id` pointing at the original records
- an order or refund dated before `from` is included only when a payout already covers that date and the event itself was not in it. Those lines are `late: true`. The closed payout is not rewritten
- the same `(merchant, from, to)` again returns the original payout id
- a different period that overlaps it is rejected with `409 period_overlap`, even when the two periods share no lines
- neighbouring periods and the same dates for another merchant are allowed
- refunds on one order cannot add up to more than the sale. The database locks the order row, so two concurrent refunds cannot both pass on a stale remainder

`POST /payouts` returns `net` and `entryCount` for the whole payout, and at most one page of lines. `page` is an integer from 0 through 2147483647. `size` is from 1 through 100 (default 20). A larger `page` does not fit in the parameter and is `400 bad_request`. `size` outside 1..100 is `400 page_invalid` and does no posting. There is no last page number. Past the last line, `entries` is empty and `net` is still the full payout. The offset is `page * size` in 64-bit arithmetic, so a large page index does not wrap around to earlier lines. The rest is `GET /payouts/{id}/entries?page=&size=`. A missing date, a date that is not a calendar day, or an id that is not a number is `400 bad_request`, before any payout is written. Pages are ordered by order id, kind (`SALE`, `FEE`, `REFUND`), then entry id.

The order trace returns each line's `entryId` and, for a refund, `refundId`, in that same order. Two refunds of the same amount stay distinct.

## Run

The API listens on localhost only. Migrations use `payout_admin`. The running service uses `payout_app`, which can insert new payouts and read them, and cannot update or delete posted lines, change the schema, or become a superuser.

```bash
export PAYOUT_FLYWAY_PASSWORD=payout-admin
export PAYOUT_APP_PASSWORD=payout-app
export PAYOUT_LOADER_PASSWORD=payout-loader
docker compose up --build
```

Compose runs a one-shot `migrate` container, then the API. Only `migrate` receives `PAYOUT_FLYWAY_PASSWORD`. The API process uses `payout_app` and does not get the Flyway password or the loader password. `payout_app` can read merchants, orders, refunds, and clients. It cannot insert any of those, so it cannot grant itself a merchant or the right to close a payout. It can insert payout lines.

Source rows are loaded by `payout_loader`. Migration `V12` creates that role without a password if it is missing, and grants `SELECT` and `INSERT` on merchants, orders, and refunds. It cannot insert `api_clients`, `payouts`, or `payout_entries`. Login and the password come from `docker/init-app-role.sh`, the same script a fresh volume runs at init. On a database that already applied V11, run migrate, then run that script against Postgres so the role can log in. The three passwords above are local demo defaults. The demo logins are created by `migrate` while `APP_DEMO=true`.

A normal start with `APP_DEMO=false` applies the schema and does not insert Harbor Goods. If this database already ran the original seed, the seller is left in place; startup does not delete rows that happen to look like the demo. Two ordinary processes starting together take one database lock before recording that skipped seed, so the history row is written once.

Harbor Goods is merchant `1` on a fresh demo database. Order `1` is a January sale of 250.00 with a fee of 7.50. Order `2` is 80.00 with a fee of 2.00. A refund of 40.00 for order `1` is dated in February.

```bash
curl -s -u harbor:harbor-demo -X POST 'localhost:8080/payouts?merchantId=1&from=2026-01-01&to=2026-02-01'
curl -s -u harbor:harbor-demo -X POST 'localhost:8080/payouts?merchantId=1&from=2026-02-01&to=2026-03-01'
curl -s -u harbor:harbor-demo -X POST 'localhost:8080/payouts?merchantId=1&from=2026-02-01&to=2026-03-01'
curl -s -u harbor:harbor-demo 'localhost:8080/orders/1/trace'
```

January net is 320.50. February is -40. The second February call returns the same payout id. The trace for order `1` contains the January sale, the January fee, and the February refund.

`harbor` may close periods. `harbor-reader` / `reader-demo` may read that merchant and cannot close. A missing `Authorization` header is `401`. A client for another merchant is `403`, and that call does not insert a payout.

OpenAPI: <http://localhost:8080/swagger-ui/index.html>

## Errors

| HTTP | `error` | When |
| --- | --- | --- |
| 401 | `unauthorized` | Missing or wrong basic auth |
| 403 | `forbidden` | Another merchant, or a reader trying to close |
| 400 | `period_invalid` | `to` is not after `from` |
| 400 | `period_too_long` | Longer than 366 days |
| 400 | `period_not_ended` | Today's Berlin date is still before `to` |
| 409 | `period_overlap` | The range overlaps a different payout for this merchant |
| 500 | `internal_error` | Unexpected database failure. The response has no SQL and no connection details. The server log has the constraint name and the merchant period |

## Test

Docker has to be running. Java 21 or newer.

```bash
./mvnw verify
```

## Layout

`Ledger` posts a period. `V1__schema.sql` is the original tables. `V2__seed.sql` is the Harbor Goods seed and is executed only for a demo database or a database that already applied it. Later migrations add the refund lock, the overlap exclusion, entry checks, paging indexes, API clients, and the runtime grants. They stop with a `migration stopped:` error if existing rows already contradict a new rule, and they do not rewrite those amounts.
