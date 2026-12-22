# Walkthrough prep (answer in your own words; every claim below is in the code)

**How do you prevent double assignment?**
Dispatch, accept, cancel and payment all run in `synchronized` methods of `Core`, so a check and its write cannot interleave. An order holds at most one pending offer (`o.offer`). The database adds a second guard: the unique index `one_live_offer` on `offers(order_id)` for pending or accepted offers. Tested in `RaceTest` (100 parallel dispatch passes, one offer) and in `scripts/test.py` (150 orders, no duplicates).

**What if a rider accepts after the timeout?**
`accept()` checks `status == pending` and `now < expiresAt`; otherwise it returns 409 `offer_expired`. The next dispatch pass releases the reserved capacity and offers the order to the next nearest rider that has not been tried.

**How do you keep a rider within capacity?**
Capacity is reserved (`load++`) when the offer is made, not when it is accepted, so parallel offers cannot oversubscribe. It is released on expiry, cancel, reassignment and delivery. On restart, load is recomputed from orders and offers.

**How do location writes scale?**
A ping is an O(1) update in memory and a move between grid cells (about 1 km). Nearest-rider search reads only cells inside the 5 km radius. Pings reach Postgres in a batch every 5 s, not per ping. Limit: one instance, one lock. Next step: Redis GEO and a queue (Redis or Postgres `SKIP LOCKED`) so several instances can run.

**Why is dispatch not in the HTTP request?**
A single background thread runs `dispatch()` every 300 ms over READY orders. Requests only change state. The "queue" is the set of READY, unassigned orders in the database-backed state; say plainly it is not a message broker.

**What survives a crash?**
Orders, offers, payments, idempotency keys and users are committed before the response. Locations lose up to 5 s. If a database write fails the process halts and reloads from the tables.

**How do you handle payments safely?**
HMAC-SHA256 over `t.rawBody` compared in constant time, timestamp within 5 minutes, event id stored (replay gives 409), amount must equal the order total. The order can only be ACCEPTED after `paid`.

**Is the AI support safe?**
Tools take no arguments and are bound server-side to the caller's own order. The answer must contain the real status code and no other status code, or the rule-based answer is returned. It is a guard, not proof against every wrong sentence.

**Known weak points (say them first)**
Single instance; whole state in memory; simple ETA (straight-line at 20 km/h); no menu or price check; batching can pick a farther rider; in-memory rate limits.
