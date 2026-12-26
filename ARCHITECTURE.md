# Architecture
```mermaid
flowchart LR
  C[Clients] --> API[HTTP API]
  API --> Core[Core: in-memory state]
  W[Dispatch worker: wakes on READY, sweeps every 300 ms] --> Core
  Core --> SSE[SSE subscriber queues] --> C
  P[Payment provider] -->|signed webhook| API
```
## Data model
Tables: users, restaurants, riders, orders, offers, idempotency, payment_events (see Store.java). A unique index allows one live offer per order. Rider load is derived from orders and offers on startup.

## Double assignment
All checks and writes run under one lock. An order has at most one pending offer. Capacity is reserved when the offer is made and released on expiry, cancel or delivery. Accept after 30 s returns 409.

## Location writes
O(1) update into a grid of about 1 km cells; nearest-rider search reads only cells within 5 km.

## Trade-offs and limits
- Memory serves reads and decisions; Postgres tables are written through in one transaction before each response. If a write fails the process stops and reloads from the database. Rider locations are batched (up to 5 s lost on a crash). Only one instance can run.
- The worker is woken by an in-process queue and scans only open orders; it is not a broker, so one instance only.
- To scale: Postgres for orders, Redis GEO for locations, a Redis queue for dispatch.
