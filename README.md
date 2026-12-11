# Payout ledger

Synthetic merchant payouts. A sale, its fee, and a later refund become ledger lines. The refund keeps the original order id when it is deducted from a later payout. Closing the same period again does not add a second line.

The merchants and amounts are made up. This is not an employer's system.

## Rules

A period is half-open: `from` inclusive, `to` exclusive, and at most 366 days. January is `2026-01-01` to `2026-02-01`.

Closing a period writes one payout and its lines in a single transaction:

- each order in the period gets a `SALE` line for the order amount and a `FEE` line for the negated fee
- each refund in the period gets a `REFUND` line for the negated refund, with `order_id` pointing at the original order even when that sale was paid in an earlier period
- the same `(merchant, from, to)` again returns the payout already stored
- a second period that would post the same sale, fee, or refund is rejected with 409
- refunds on one order cannot add up to more than that order's sale; PostgreSQL raises the error on the refund row, so the extra refund is not stored

The order trace reads `payout_entries` through `payout_entries_by_order`.

## Example

Harbor Goods is merchant `1`. Order `1` is a January sale of 250.00 with a fee of 7.50. Order `2` is 80.00 with a fee of 2.00. A refund of 40.00 for order `1` is dated in February.

January net is 320.50 (250 - 7.50 + 80 - 2.00). February is -40. The trace for order `1` is the January sale, the January fee, and the February refund. The second February call returns the same payout id.

## Run

```bash
docker compose up --build
```

The API is published on localhost only. The database password in this compose file is the local demo password.

```bash
curl -s -X POST 'localhost:8080/payouts?merchantId=1&from=2026-01-01&to=2026-02-01'
curl -s -X POST 'localhost:8080/payouts?merchantId=1&from=2026-02-01&to=2026-03-01'
curl -s -X POST 'localhost:8080/payouts?merchantId=1&from=2026-02-01&to=2026-03-01'
curl -s 'localhost:8080/orders/1/trace'
```

OpenAPI: <http://localhost:8080/swagger-ui/index.html>

## What this service does not protect

There is no login. Anyone who can reach the port can close a period. Do not publish port 8080 on a public host. The service does not take card data, and it has one currency.

Queries use bound parameters. Merchant and order ids that are missing return 404. A reversed or over-long period returns 400.

## Test

Docker has to be running. Java 21 or newer.

```bash
./mvnw test
```

`PayoutRunTest` closes a period, posts two refunds in later months, closes the refund month twice, and checks the order trace. An overlapping period is rejected. A refund that would push the order's refunds over the sale is rejected and leaves the first refund in place.

## Layout

`Ledger` writes the lines. `V1__schema.sql` holds the unique indexes. `V3__refund_cap.sql` holds the refund check. `V2__seed.sql` is Harbor Goods.
