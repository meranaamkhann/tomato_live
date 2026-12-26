# Tomato Live
Order dispatch and live tracking backend. Java 21; the only library is the PostgreSQL JDBC driver.

- API docs (Swagger UI): `/docs` (JSON: `/openapi.json`). Dashboard with live counts and map: `/`.
- Architecture, data model and trade-offs: [ARCHITECTURE.md](ARCHITECTURE.md). Deployment: [DEPLOY.md](DEPLOY.md).

## Run locally
    cp .env.example .env        # fill in the values
    set -a; . ./.env; set +a
    javac -d out src/tomato/*.java && java -cp out:/usr/share/java/postgresql.jar tomato.Main

Without `DATABASE_URL` it runs in memory only. With it, orders, offers, payments and users are committed to Postgres before each response and restored on restart; rider locations are saved every 5 s.
Docker: `docker build -t tomato . && docker run --env-file .env -p 8080:8080 tomato`

## Environment variables
| Name | Purpose |
|---|---|
| JWT_SECRET (required) | signs login tokens |
| WEBHOOK_SECRET (required) | payment webhook HMAC key (`whsec_aiopen_r2_test` for the evaluation) |
| DATABASE_URL | `jdbc:postgresql://HOST/DB?user=..&password=..&sslmode=require` |
| EVAL_ENABLED | `true` turns on `POST /api/eval/actors` (the brief's test hook) |
| ADMIN_PASSWORD | creates/updates admin@tomato.local |
| DEMO_PASSWORD | creates/updates the demo logins below |
| ANTHROPIC_API_KEY | enables LLM answers for `/api/support/ask` |

## Test logins
Set `DEMO_PASSWORD=tomato-demo-2026` (a throwaway password used only for these demo accounts).

| Role | Email | Password |
|---|---|---|
| customer | customer@demo.local | tomato-demo-2026 |
| restaurant | restaurant@demo.local | tomato-demo-2026 |
| rider | rider@demo.local | tomato-demo-2026 |
| admin | admin@tomato.local | the value of ADMIN_PASSWORD |

Log in with `POST /api/auth/login {email, password}` and use the token as `Authorization: Bearer ...`. New users: `POST /api/auth/register {email, password, role}` (restaurants also send `lat`, `lng`).

## Using the API
- Order: `POST /api/orders` with an `Idempotency-Key` header and `{"restaurant_id", "items": [{"name","qty","price"}] (or "total"), "drop": {"lat","lng"}}`. Common alternative field names are accepted.
- Payment: the provider sends `POST /api/payments/webhook` signed with `X-Signature: t=<unix>,v1=<hmac>`. Success accepts the order; before that the restaurant gets 409.
- Dispatch: when an order is READY the nearest free rider gets an offer (`GET /api/riders/:id/offers`) and has 30 s to `POST .../offers/:offerId/accept`.
- Tracking: `GET /api/orders/:id/track` (SSE, Bearer header) streams status, rider location and ETA.
- Support: `POST /api/support/ask {"order_id", "question"}`; ops: `GET /api/ops/delays` (admin).
- Why a rider was chosen: `GET /api/orders/:id/dispatch` (restaurant or admin).

## Feature status
| Item | Status |
|---|---|
| M1 auth, roles, validation, one error format | done |
| M2 state machine, idempotent creation | done |
| M3 location store (grid index), offline after 60 s | done, in-memory grid, not Redis/PostGIS |
| M4 dispatch, 30 s offers, no double assignment, capacity | done |
| M5 live tracking and ETA | done (straight-line distance x 1.3 at 20 km/h) |
| M6 signed, idempotent payment webhook | done |
| M7 AI support, delay classification | done; with `ANTHROPIC_API_KEY` Claude answers through tool calls, otherwise a rule-based answer that uses the question |
| G1 dispatch race tests | `scripts/run_junit.sh` (9 JUnit tests), `tomato.RaceTest` |
| G2 simulator | `python3 scripts/simulate.py URL 300` |
| Bonus | batching of 2 orders, surge-aware radius, rate limiting (login, support) |
| Not done | multiple instances (one lock, one process), proper menu/price check |

## Tests
`scripts/run_all_tests.sh` starts a fresh server and runs the race, security, contract, end-to-end and simulator tests. `python3 scripts/check_live.py URL` checks a deployed server.

## AI usage log
- Tool: Claude (claude.ai chat). Used for the design, the code in `src/` and `scripts/`, the tests and the documents, between 21 and 27 Dec.
- Everything was compiled and run, and the tests above were run against a real Postgres database before each version was pushed.

## Review notes
- Security: a demo-only payment shortcut let anyone mark an order paid when `EVAL_ENABLED=true`. It was found in review, and removed together with the demo page that used it. Payments now come only through the signed webhook.
- Fixed in review: demo and admin passwords did not change after a restart; zero-value orders could be created; an order whose rider went silent after accepting stayed stuck; support replies ignored the question.
- Verified: no order is ever offered to two riders (JUnit parallel test, a 300-order simulation, and a database query for duplicate live offers), no rider exceeds capacity, forged, stale and replayed webhooks are rejected, and data survives a killed server.
- Performance review: with a database 40 ms away, 300 orders stalled behind database writes made under the global lock; a background writer with JDBC batching fixed it (300 orders delivered in 87 s with the 40 ms delay, 13 s without).
- Limits I know about: one process only; the grid index and ETA are simple; the order body format is not specified in the brief, so several field names are accepted.
