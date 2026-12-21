# Architecture
```mermaid
flowchart LR
  C[Clients] --> API[HTTP API]
  API --> Core[Core: in-memory state]
  W[Dispatch worker, every 300 ms] --> Core
  Core --> SSE[SSE subscriber queues] --> C
  P[Payment provider] -->|signed webhook| API
```
## Data model
Order (status, paid, riderId, current offer), Rider (capacity, load, location, lastPing), Restaurant, Offer (status, expiresAt).

## Double assignment
All checks and writes run under one lock. An order has at most one pending offer. Capacity is reserved when the offer is made and released on expiry, cancel or delivery. Accept after 30 s returns 409.

## Location writes
O(1) update into a grid of about 1 km cells; nearest-rider search reads only cells within 5 km.

## Trade-offs and limits
- State lives in memory and is snapshotted to Postgres every second. A crash can lose up to 1 s, snapshot cost grows with history, and only one instance can run.
- The worker polls READY orders (the database-free form of a queue) and scans all orders; a ping does too.
- To scale: Postgres for orders, Redis GEO for locations, a Redis queue for dispatch.
