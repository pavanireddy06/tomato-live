# Submission pack

## 1. The "What you built, in 3 lines" box (limit 600 characters)

```
Tomato Live: Java 21 / Spring Boot + Postgres backend with an idempotent order API, strict state machine, signed payment webhook, SSE tracking with live ETA, and a grounded AI support endpoint.
Dispatch runs on a Postgres job queue (SKIP LOCKED); double assignment is blocked in the database (unique live-offer index, conditional updates, row locks) and rider pings go to an UNLOGGED table.
Next: Redis GEO and pub/sub for multi-instance scale, order batching and surge-aware assignment.
```

## 2. Put it on GitHub (public, created after 21 Dec 12 AM)

```bash
cd tomato-live
git init -b main
git add . && git commit -m "Project skeleton, schema and config"
# create an empty PUBLIC repo on github.com, then:
git remote add origin https://github.com/<you>/<repo>.git
git push -u origin main
```

The form checks "commits across the 5 days". Commit as you really work: build and run it, fix what breaks, and commit each fix or feature separately (for example: "orders and state machine", "payments webhook", "dispatch worker", "tracking", "support", "docs", plus the bug fixes you will inevitably find). Do not backdate commits.

## 3. Deploy (free): Neon for Postgres, Render for the app

Render's own free Postgres is deleted after 30 days and the brief needs the link alive until 31 Jan, so use Neon (no expiry).

1. **Neon** (neon.tech): create a project, copy host, database, user and password from the connection details.
2. **Render** (render.com): New > Blueprint (or Web Service > Docker) from your GitHub repo. `render.yaml` is included. Set:
   - `DB_HOST`, `DB_NAME`, `DB_USER`, `DB_PASSWORD` from Neon, `DB_PARAMS=?sslmode=require`
   - `EVAL_ENABLED=true`, `PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test`, `MOCK_PAYMENTS_ENABLED=true`
   - `JWT_SECRET` and `ADMIN_BOOTSTRAP_KEY` (random values; Render can generate them)
   - optional: `ANTHROPIC_API_KEY` (enables Claude-phrased support answers)
3. Wait for the first deploy, then open `https://<service>.onrender.com/docs` and `/health`.
4. **Keep it awake.** Render's free web services sleep after 15 minutes idle, and a cold start takes about a minute, which could make an automated test time out. Either use a paid instance or ping `/health` every 5 minutes with a free monitor (UptimeRobot, cron-job.org). Remember the app must stay up until 31 Jan.
5. Run the simulator against the live URL: `python3 scripts/simulate.py --base https://<service>.onrender.com --admin-key <ADMIN_BOOTSTRAP_KEY>`.

The "Live link" field wants the base URL, for example `https://<service>.onrender.com` (the form's `vercel.app` placeholder is only an example; this app needs a long-running server, so Vercel is not suitable).

## 4. Pre-submit checklist (from the form)

- [ ] Repo is public, with commits across the days
- [ ] No secrets in the repo or its history (`.env` is git-ignored; the webhook secret in the code is the public test value from the brief)
- [ ] Live link works in an incognito window (open `/docs`)
- [ ] README.md: setup, `.env.example`, test logins, feature status, AI usage log (all present; edit the AI usage log so it is accurate for you)
- [ ] ARCHITECTURE.md: diagram, data model, trade-offs (present)
- [ ] Required endpoints and test-hook names unchanged (they are exactly as in the brief)

## 5. Before you submit: things only you can do

- Run `mvn test` and the simulator, and fix anything that fails. This code was written without a Maven build available, so it has **not been compiled against Spring or run**.
- Read the code. The form asks you to confirm you understand every line, and the AI interview starts from your 3-line summary and the code. `docs/WALKTHROUGH.md` lists the questions the brief says will come up, with pointers into the code.
