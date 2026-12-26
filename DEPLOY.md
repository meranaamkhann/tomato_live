# Deploy (about 20 minutes)
1. GitHub: create a new public repo, then in this folder: `git init && git add . && git commit -m "Tomato Live: first version" && git branch -M main`, add the remote and push.
2. Database: create a free project at neon.com in the Singapore region. Take host, database, user and password and write:
   `jdbc:postgresql://HOST/DB?user=USER&password=PASSWORD&sslmode=require`
3. App: at render.com choose New > Blueprint and pick the repo. Enter DATABASE_URL, ADMIN_PASSWORD, DEMO_PASSWORD (ANTHROPIC_API_KEY optional).
4. Check: open /health and /docs, then run `python3 scripts/simulate.py https://YOUR-APP.onrender.com`.

Notes
- A free Render service sleeps after 15 idle minutes. Add an uptime monitor on /health every 5 minutes, or use the paid Starter plan, which is safer during evaluation.
- Check the current free limits of both services; they must last until 31 Jan.
- Run one instance only.

# After every push
1. Wait for Render to show Live.
2. `python3 scripts/check_live.py https://YOUR-APP.onrender.com` should end with ALL CHECKS PASSED.
3. Required on Render: EVAL_ENABLED=true (the brief's test hook; turn it off once grading is over), WEBHOOK_SECRET=whsec_aiopen_r2_test, a DATABASE_URL, JWT_SECRET.
4. If it fails, open Render > Logs and look for "Database write failed" or "Could not restore state" (usually a wrong DATABASE_URL).
