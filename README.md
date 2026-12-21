# Tomato Live
Order dispatch and live tracking backend (Java 21, no external libraries).

## Run
    cp .env.example .env        # edit the values
    set -a; . ./.env; set +a
    javac -d out src/tomato/*.java && java -cp out tomato.Main
    python3 scripts/test.py     # in a second terminal, on a fresh server

Or: `docker build -t tomato . && docker run --env-file .env -p 8080:8080 tomato`

## Usage
- Test logins: register via POST /api/auth/register {email, password, role}; restaurants also send lat, lng. Admin: admin@tomato.local with ADMIN_PASSWORD.
- Order body: {"restaurant_id", "items": [{"name","qty","price"}], "drop": {"lat","lng"}}. Prices come from the client (no menu yet).
- Tracking: SSE at GET /api/orders/:id/track with a Bearer header.

## Feature status
Done: M1, M2, M3, M4, M5, M6.
Partial: M7 (rule-based, no LLM yet), /docs (route list only, no schemas).
To do: persistence, simulator (G2), JUnit tests, bonus.

## AI usage log
- 21 Dec: Claude generated the first version (src, scripts, docs). Add your own review notes here.
