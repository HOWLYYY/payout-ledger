# Payout Ledger

[![Verify](https://github.com/HOWLYYY/payout-ledger/actions/workflows/verify.yml/badge.svg?branch=main)](https://github.com/HOWLYYY/payout-ledger/actions/workflows/verify.yml)

A Java 21 and Spring Boot API that calculates merchant payouts in PostgreSQL. It records sales, fees and refunds as separate entries so a merchant can trace a deduction back to the original order, even months later.

**[Explore the API in Swagger UI](https://howlyyy.github.io/payout-ledger/)** · [OpenAPI JSON](https://howlyyy.github.io/payout-ledger/openapi.json) · [Run locally](#run-locally) · [Design decisions](#design-decisions)

## A refund across two payouts

Harbor Goods sells two orders in January. In February, the customer returns part of order 1. The merchant needs to reconcile the refund with January’s sale while keeping the closed January statement intact.

| Period | Sales | Fees | Refunds | Net |
| --- | ---: | ---: | ---: | ---: |
| January | 250.00 + 80.00 | −7.50 − 2.00 | — | **320.50** |
| February | — | — | −40.00 | **−40.00** |

The February response links refund `1` to order `1`. Repeating the request returns payout `2` with the same single entry.

<img src="docs/payout-response.png" width="680" alt="Swagger UI showing HTTP 200 for February, payout 2 with a single refund of 40 on order 1">

The demo uses synthetic data and a single currency. The service records amounts owed to merchants. Bank transfers are outside its scope.

## Run locally

From the repository root, start the demo with Docker Compose.

```bash
docker compose up --build
```

Once the API starts, open [local Swagger UI](http://localhost:8080/swagger-ui/index.html) or run these requests in a second terminal. The IDs below assume a fresh demo database. Compose binds the API to the loopback interface.

```bash
api=http://localhost:8080
curl -sS -u harbor:harbor-demo -X POST "$api/payouts?merchantId=1&from=2026-01-01&to=2026-02-01"
curl -sS -u harbor:harbor-demo -X POST "$api/payouts?merchantId=1&from=2026-02-01&to=2026-03-01"
curl -sS -u harbor:harbor-demo -X POST "$api/payouts?merchantId=1&from=2026-02-01&to=2026-03-01"
curl -sS -u harbor-reader:reader-demo "$api/orders/1/trace"
```

Both demo users authenticate with HTTP Basic and belong to Harbor Goods. Only `harbor` can close a period. The last request uses the read-only account to retrieve the sale, fee and refund.

<details>
<summary>View the JSON response for order 1</summary>

```json
{
  "orderId": 1,
  "lines": [
    {
      "entryId": 1,
      "payoutId": 1,
      "refundId": null,
      "periodStart": "2026-01-01",
      "periodEnd": "2026-02-01",
      "kind": "SALE",
      "amount": 250.0,
      "late": false
    },
    {
      "entryId": 3,
      "payoutId": 1,
      "refundId": null,
      "periodStart": "2026-01-01",
      "periodEnd": "2026-02-01",
      "kind": "FEE",
      "amount": -7.5,
      "late": false
    },
    {
      "entryId": 5,
      "payoutId": 2,
      "refundId": 1,
      "periodStart": "2026-02-01",
      "periodEnd": "2026-03-01",
      "kind": "REFUND",
      "amount": -40.0,
      "late": false
    }
  ]
}
```

</details>

## API

| Method | Path | Result |
| --- | --- | --- |
| POST | [`/payouts`](https://howlyyy.github.io/payout-ledger/#/Payouts/run) | Close a period or retrieve the original payout on retry |
| GET | [`/payouts/{id}/entries`](https://howlyyy.github.io/payout-ledger/#/Payouts/entries) | Read one page of entries and the totals for the whole payout |
| GET | [`/orders/{orderId}/trace`](https://howlyyy.github.io/payout-ledger/#/Orders/trace) | Follow an order across payouts by entry and refund ID |

**Dates.** Periods use `[from, to)` in `Europe/Berlin` and span at most 366 days. January 1 through January 31 uses `from=2026-01-01&to=2026-02-01`. It can close on February 1.

**Pagination.** `page` ranges from 0 to 2147483647. `size` ranges from 1 to 100 and defaults to 20. The service computes the offset in 64-bit arithmetic. Entries are ordered by order ID, kind (sale, fee, refund) and entry ID. A page past the end returns an empty list with the full `net` and `entryCount`.

<details>
<summary>HTTP errors and response codes</summary>

Errors use the same JSON shape as `{"status":409,"error":"period_overlap"}`.

| HTTP | Code | Meaning |
| --- | --- | --- |
| 400 | `bad_request`, `page_invalid` | Missing or malformed parameter, or invalid page bounds |
| 400 | `period_invalid`, `period_too_long`, `period_not_ended` | Invalid, overlong or unfinished period |
| 401 | `unauthorized` | Missing or incorrect credentials |
| 403 | `forbidden` | Another merchant’s data or insufficient closing permission |
| 404 | `unknown_merchant`, `unknown_payout`, `unknown_order` | Resource not found |
| 409 | `period_overlap`, `already_posted` | Conflicting period or previously posted event |
| 500 | `internal_error` | Unexpected failure. Diagnostic details stay in the server logs. |

</details>

## Design decisions

- **Idempotent closing.** A unique key on merchant and period boundaries identifies a retry. A PostgreSQL exclusion constraint rejects different overlapping periods for that merchant, including empty periods. Adjacent months are valid.
- **One snapshot per payout.** [Ledger.java](src/main/java/payout/Ledger.java) writes the header and entries in a single `REPEATABLE READ` transaction. PostgreSQL inserts sales in bulk and derives fees from the sales just posted. If a later insert fails, the entire payout rolls back.
- **Late arrivals.** An unposted event dated inside a previously closed period appears in the next eligible payout with `late: true`. The original statement stays intact. A February refund for a January sale is on time when the refund itself is dated in February.
- **Out-of-order closes.** A refund can post with its sale or after it. If you close February before January in the demo, February stays at 0.00. Closing January posts 320.50. Closing March then posts the deferred refund of −40.00 once with `late: true`. Without a later eligible close, the refund remains pending.
- **Partial refunds.** The database locks the order row and checks that the refund date is on or after the order date and that cumulative refunds stay within the sale amount. Each refund keeps a separate ID, so two refunds of the same amount remain distinguishable.

### Data model

```mermaid
erDiagram
    merchants ||--o{ api_clients : authorizes
    merchants ||--o{ orders : receives
    merchants ||--o{ payouts : settles
    orders ||--o{ refunds : has
    orders ||--o{ payout_entries : identifies
    payouts ||--o{ payout_entries : contains
    refunds |o--o| payout_entries : generates
    merchants {
        bigint id PK
        text name
    }
    api_clients {
        bigint id PK
        bigint merchant_id FK
        text username UK
        boolean can_close
    }
    orders {
        bigint id PK
        bigint merchant_id FK
        numeric amount
        numeric fee
        date ordered_at
    }
    refunds {
        bigint id PK
        bigint order_id FK
        numeric amount
        date refunded_at
    }
    payouts {
        bigint id PK
        bigint merchant_id FK
        date period_start
        date period_end
    }
    payout_entries {
        bigint id PK
        bigint payout_id FK
        bigint order_id FK
        bigint refund_id FK
        text kind
        numeric amount
        boolean late
    }
```

The diagram shows the main columns. The [Flyway migrations](src/main/resources/db/migration) define the full schema, constraints and grants.

### Database roles and startup

Compose starts PostgreSQL 16, runs the one-shot `migrate` container and starts the API after migration succeeds. The local demo uses default passwords. Override them separately with `PAYOUT_FLYWAY_PASSWORD`, `PAYOUT_APP_PASSWORD` and `PAYOUT_LOADER_PASSWORD` before first startup.

| Role | Responsibility |
| --- | --- |
| `payout_admin` | Run Flyway and provision demo accounts |
| `payout_loader` | Read and insert merchants, orders and refunds |
| `payout_app` | Authenticate clients, read source data and insert payouts and entries |

The API receives only its own database credentials. It cannot change or delete posted lines. Compose enables `APP_DEMO=true` for the migration job. An ordinary migration with `APP_DEMO=false` skips the demo seed on a fresh database and preserves existing rows. An advisory lock serializes concurrent ordinary starts.

<details>
<summary>Upgrading an existing database</summary>

V13 stops if a refund predates its order. It reports the affected IDs and leaves the data unchanged. Verify the dates against the source, correct invalid records and rerun the migration. Previously closed payouts remain unchanged.

For V11, migrate through V12 to V13 and run the role setup script in the database container with the intended app and loader passwords configured.

```bash
docker compose exec db /docker-entrypoint-initdb.d/01-init-app-role.sh
```

Databases that applied the earlier V12 from [963d8e6](https://github.com/HOWLYYY/payout-ledger/commit/963d8e6) have a different Flyway checksum. Back up the database and compare the applied role and grants with [the current V12](src/main/resources/db/migration/V12__loader.sql) before reconciling migration history. Rotate the original demo loader password when retaining that database.

</details>

## Tests

With Docker running and JDK 21 or newer installed, run the same verification as CI.

```bash
./mvnw -B verify
```

[Testcontainers integration tests](src/test/java/payout/PayoutRunTest.java) exercise concurrent closes, refund limits, rollback, access control and pagination against PostgreSQL. [Migration tests](src/test/java/payout/DemoSeedTest.java) cover clean installs, upgrades and loader permissions.
