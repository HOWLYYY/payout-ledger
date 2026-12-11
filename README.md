# Payout ledger

Synthetic merchant payouts. A sale, its fee, and a later refund become ledger lines. The refund keeps the original order id when it is deducted from a later payout. Closing the same period again does not add a second line.

The merchants and amounts are made up. This is not an employer's system.

## Run

```bash
docker compose up --build
```

Harbor Goods is merchant `1`. Order `1` is a January sale with a refund dated in February. Periods are half-open: `from` inclusive, `to` exclusive.

```bash
curl -s -X POST 'localhost:8080/payouts?merchantId=1&from=2026-01-01&to=2026-02-01'
curl -s -X POST 'localhost:8080/payouts?merchantId=1&from=2026-02-01&to=2026-03-01'
curl -s -X POST 'localhost:8080/payouts?merchantId=1&from=2026-02-01&to=2026-03-01'
curl -s 'localhost:8080/orders/1/trace'
```

January net is 320.50 (250 - 7.50 + 80 - 2.00). February is -40, and the second February call returns the same payout id. An overlapping period comes back as 409, because that sale is already posted.

OpenAPI: <http://localhost:8080/swagger-ui/index.html>

## Test

Docker has to be running. Java 21 or newer.

```bash
./mvnw test
```

`PayoutRunTest` closes a period, posts two refunds in later months, closes the refund month twice, and checks the order trace. A second, overlapping period is rejected and the sale stays counted once.

## Layout

`Ledger` writes the lines in one transaction. `V1__schema.sql` holds the unique indexes that stop a retry from posting the same sale, fee, or refund again. `V2__seed.sql` is Harbor Goods. The order trace uses `payout_entries_by_order`.
