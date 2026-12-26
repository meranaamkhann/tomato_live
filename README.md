# Tomato Live
Order dispatch and live tracking backend (Java 21, only the PostgreSQL JDBC driver).

## Run
    cp .env.example .env        # edit the values
    set -a; . ./.env; set +a
    javac -d out src/tomato/*.java && java -cp out tomato.Main
    python3 scripts/test.py     # in a second terminal, on a fresh server

Or: `docker build -t tomato . && docker run --env-file .env -p 8080:8080 tomato`

Deployment: see DEPLOY.md. Security checks: `python3 scripts/security_test.py` (fresh server).

Live dashboard: the root URL (counts and map only). Demo console: /demo runs a full delivery in the browser (needs EVAL_ENABLED=true). API: /docs.

## Usage
- Test logins: register via POST /api/auth/register {email, password, role}; restaurants also send lat, lng. Admin: admin@tomato.local with ADMIN_PASSWORD.
- Order body: {"restaurant_id", "items": [{"name","qty","price"}] or "total", "drop": {"lat","lng"}} (common alternative field names are accepted). Payment success auto-accepts the order.
- Tracking: SSE at GET /api/orders/:id/track with a Bearer header.

## Feature status
- M1 to M6 done. M7: Claude tool calls when ANTHROPIC_API_KEY is set, rule-based fallback otherwise. Ops delays: GET /api/ops/delays.
- G1: `java -Doffer.ms=200 -Dsilent.ms=1000 -cp out tomato.RaceTest`. G2: `python3 scripts/simulate.py`.
- Bonus: order batching (same restaurant, drops within 2 km, preferred over the nearest empty rider); rate limits on login and support.
- Persistence: set DATABASE_URL (JDBC URL). Orders, offers, payments and users are committed before the response; rider locations every 5 s. Run with `-cp out:postgresql.jar`.
- GET /api/orders/:id/dispatch shows why each rider was offered the order.
- Demo logins (set DEMO_PASSWORD): customer@demo.local, restaurant@demo.local, rider@demo.local.

- Queue-driven dispatch worker, Swagger UI at /docs (JSON at /openapi.json), tolerant field names, ETA with a 1.3 road factor.
- All tests: `scripts/run_all_tests.sh` (needs Java 21, Python 3, Postgres optional).

- Surge-aware assignment: when waiting orders exceed free rider slots, dispatch searches 1.6x wider and batches within 3 km; shown as SURGE on the dashboard.
- Live map on the root page (anonymous dots only). JUnit: `scripts/run_junit.sh` (9 tests).

- Frontend: / (live dashboard and map), /demo (one-click delivery demo), /docs (Swagger). `scripts/check_live.py URL` tests a deployed server.

## AI usage log
- 21 Dec: Claude generated the first version (src, scripts, docs). Add your own review notes here.
- 21 Dec: Claude added LLM support, batching, rate limits, race tests, simulator and API docs.
- 21 Dec: Claude added database tables, silent-rider reassignment, dispatch history, security tests and deploy files.
- 21 Dec: Claude added queue-driven dispatch, Swagger UI, surge logic, live map and JUnit tests.
- 21 Dec: Claude added the demo console, live checker and docs.
