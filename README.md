# Allyscan

An automated web accessibility auditor. Submit a URL, and Allyscan crawls the
site, runs an [axe-core](https://github.com/dequelabs/axe-core) accessibility
scan (WCAG/AODA rules) against every page it finds, and produces a report
indexed by the WCAG success criteria that failed.

**Live:** https://allyscan.fly.dev/ · [Example report](https://allyscan.fly.dev/scans/5d0c1b6e-7a51-4c0e-9f43-3b1f2a8e6c10/report)

Built with Java 17, Spring Boot 4, Postgres, Playwright and Thymeleaf.

## Features

- **Full-site scanning.** Give it one URL and it crawls same-host links (BFS,
  capped at 20 pages) and scans every page it finds, not just the one you
  submitted.
- **Reports indexed by WCAG criterion.** Every violation is filed under the
  WCAG success criteria it fails (1.4.3 Contrast, 4.1.2 Name, Role, Value…),
  with a per-report table of failed criteria in spec order, plus filters by
  category and links to Deque University's fix guidance for each rule.
- **Accounts, or not.** Sign up for a free account to keep a private, permanent
  scan history, or scan without one — anonymous scans are a genuine one-time
  view, unavailable after an hour and then deleted rather than kept indefinitely.
- **Password reset via email**, with time-limited one-time codes.
- **Dark/light theming**, remembered per device.

## Architecture

```
Browser / curl
      |
      v
Spring MVC (ScanController = JSON API, ScanViewController = HTML UI)
      |
      v
ScanService  ---enqueue--->  scan_jobs (Postgres, status=QUEUED)
                                    ^
                                    | SELECT ... FOR UPDATE SKIP LOCKED
                                    |
                              ScanWorker (@Scheduled, polls every 2s)
                                    |
                    +---------------+----------------+
                    |                                |
              SiteCrawler (jsoup)              Playwright + axe-core
           same-host BFS, capped at            headless Chromium scan
           20 pages                            per discovered page
                    |                                |
                    +---------------+----------------+
                                    v
                          pages / violations tables
```

Key decisions and why:

- **Async job queue over synchronous scanning.** A full-site scan can take
  minutes; a request/response cycle shouldn't block on that. `ScanController`
  just enqueues a row and returns immediately; `ScanWorker` does the work on a
  schedule.
- **`SELECT ... FOR UPDATE SKIP LOCKED` for job claiming.** If more than one
  worker instance is ever running, this guarantees each queued job is claimed
  by exactly one worker, without a separate distributed lock.
- **`ScanWorker` is a separate class from `ScanService`.** Spring's
  `@Transactional` is implemented via a proxy; calling an `@Transactional`
  method from *within the same class* bypasses the proxy and the transaction
  never starts. Keeping the worker's orchestration outside the service avoids
  that trap.
- **The crawler scans the site it lands on, not the address typed.** `python.org`
  forwards to `www.python.org`, whose links all say `www`, so comparing them with the
  typed host threw every one away and the report had a single page. `SiteCrawler` now
  takes its host (and robots.txt) from where the first request ends up, treats `www.`
  as the same site, and writes each address one way so no page is scanned twice.
- **Retry + reaper, not just try/once.** `attempts` tracks retries (max 3
  before `FAILED`); `reapStaleRunningJobs` recovers jobs stuck in `RUNNING`
  for more than 25 minutes, which happens if a worker crashes mid-scan.
- **A slow page is waited for, but not forever.** The live server is guaranteed only a
  sixteenth of a CPU, so an ordinary page can take most of a minute to open. A page gets
  30 seconds to answer, 90 for its HTML and scripts, and 30 more for leftover files, which
  it can do without. After 20 minutes a scan opens no more pages and reports the rest as
  missing, so one site can't hold up everyone else's scans.
- **WCAG criteria come from axe-core's own tags.** axe tags each rule with
  compact criterion tags (`wcag143` → 1.4.3, `wcag1410` → 1.4.10);
  `WcagCriterion` parses them and sorts numerically, so the report's index
  uses the spec's own numbering instead of a hand-maintained rule map.
- **The scanner refuses private and internal addresses (SSRF protection).**
  Allyscan fetches URLs strangers type in, from inside its own network, so
  `UrlGuard` resolves every host and rejects loopback, private, link-local
  (cloud metadata) and unique-local (Fly's `fdaa::` network) addresses. It
  checks at three points: on submit (a friendly error), again when the worker
  starts (DNS may have changed), and on every request the browser makes —
  scripts, images and WebSockets included. Redirects are followed one hop at a
  time in jsoup and checked; in Chromium a redirect into a private address
  discards that page's results, so nothing from it reaches the report.
- **Images over 5 MB are skipped, all others load.** One 48 MB photo took the browser to
  870 MB on a 1 GB server. Blocking every image would be simpler, but it hid real issues:
  on one site, photo cards collapsed and four low-contrast date labels on them went
  unreported. An image's size is only known once the server starts answering, so
  `PageScanner` pauses image responses through Chromium's debugging protocol, reads
  `Content-Length`, and cancels the oversized ones before they download.
- **Scans are rate-limited per person, in memory.** Each scan holds the single
  worker and a headless Chromium for a minute or two, so `ScanRateLimiter`
  allows 5 scans an hour per visitor without an account (by IP) and 20 per
  account, using a sliding window rather than a per-clock-hour counter. The
  visitor's IP comes from Fly's `Fly-Client-IP` header, not the spoofable
  `X-Forwarded-For`, and IPv6 addresses are grouped by /64 so one home network
  can't rotate addresses. Counts live in memory because there's exactly one
  machine; a restart just gives everyone a fresh hour. The API answers `429`
  with `Retry-After`.
- **Anonymous scans are actually deleted, not just hidden.** A scan run
  without an account is a one-time view that expires after 1 hour, checked every
  time it's opened. `AnonymousScanCleanup` deletes expired jobs (cascading to their
  pages/violations) every minute. The timer sleeps along with the idle machine, so
  a scan that expires meanwhile is deleted within about a minute of the next visit.
- **The scanner says who it is.** Every request names Allyscan and links to a page
  about it, and a site can address `Allyscan` by name in its robots.txt, which then
  replaces the rules it gives everyone else.
- **Guessing a password or a reset code runs out of tries.** A 6-digit code has
  only a million possibilities, so its safety is in the limits: only the newest
  code works, for 15 minutes and 5 wrong tries, and an account gets 3 an hour.
  Those counts are in Postgres behind a row lock (`SELECT ... FOR UPDATE`), so
  parallel guesses take turns and a restart can't refill them. Logins are limited
  in memory (`AccountThrottle`): 10 tries per account from one network, 50 across
  all accounts, every 15 minutes. There's no limit by email alone, because then
  anyone could lock a stranger out of their account.
- **Sessions live in Postgres (Spring Session), not in memory.** Fly stops the
  machine when nobody is using it, and in-memory sessions would log everyone out
  each time. They end after 30 minutes without a request.
- **A new password signs out every other device.** It ends the account's open sessions
  and deletes its "Keep me signed in" tokens, so whoever had the old password
  doesn't stay in.
- **"Keep me signed in" uses persistent remember-me tokens, not a longer
  session cookie.** Backed by Spring Security's `PersistentTokenRepository`
  (`JdbcTokenRepositoryImpl`), so staying signed in survives a browser
  restart without just extending the session's own lifetime.

## Running locally

Requirements: Java 17 and Docker (for Postgres).

```bash
docker run -d --name allyscan-db -p 5432:5432 \
  -e POSTGRES_DB=allyscan -e POSTGRES_PASSWORD=devpassword postgres:16

./mvnw spring-boot:run
```

Then open http://localhost:8080/ — submit a URL, watch it move from
`QUEUED` → `RUNNING` → `DONE`, and click through to the report for the
violation breakdown. Sign up for a free account to keep a private scan
history; scanning without one is a one-time anonymous view.

Password reset codes are emailed. On Fly that goes through Gmail (`fly.toml`), with
the account in the secrets `SPRING_MAIL_USERNAME` and `SPRING_MAIL_PASSWORD`. Locally
there's no mail server, so run with `ALLYSCAN_LOG_RESET_CODES=true` to see the code in the log. Local only:
anyone who can read the log could then take over an account.

## Tests

```bash
./mvnw test
```

They need the Postgres above. `SiteCrawlerTest` crawls made-up sites with no network;
`ScanQueueTest` checks the queue on a real Postgres: two workers never get the same job,
a failing scan is tried three times, and a dead worker's job starts over cleanly.

## Pages

| Path                | Description                                          |
|----------------------|------------------------------------------------------|
| `/`                  | Scan form and the example report                     |
| `/scans/{id}/report` | Failed WCAG criteria, plus violations by page         |
| `/how-it-works`      | Plain-language explanation of the scanning pipeline   |
| `/login`, `/register` | Auth forms                                           |
| `/forgot-password`, `/reset-password` | Emailed reset-code flow             |
| `/settings`          | Theme, change password, log out, delete account       |
| `/account/scans`     | Full scan history for a signed-in user                |

## API

| Method | Path                     | Auth        | Description                          |
|--------|--------------------------|-------------|---------------------------------------|
| POST   | `/scans?url=...`         | required    | Enqueue a scan (JSON)                 |
| GET    | `/scans`                 | —           | List scan jobs (JSON)                 |
| GET    | `/scans/{id}`            | —           | Get one scan job (JSON)               |
| GET    | `/scans/{id}/violations` | —           | Flat list of violations for a job     |
| POST   | `/guest-scan`            | —           | Enqueue an anonymous one-time-view scan (HTML form) |

## Deployment

Containerized with a multi-stage Dockerfile (Maven build stage, then a
Playwright-preinstalled runtime image so headless Chromium is available
without extra setup). Deployed to Fly.io as the `allyscan` app, backed by a
free-tier Neon Postgres instance — local dev uses a Docker Postgres instead,
switched via `SPRING_DATASOURCE_*` Fly secrets overriding
`application.properties` (Spring's env-var precedence). Scaled to a single
machine deliberately: two machines both trying to run Flyway migrations
against a brand-new database on first boot is a real race, not a theoretical
one.

When nobody is visiting, Fly suspends the machine instead of stopping it, so the next
visitor waits for a memory snapshot to load rather than for Java to start.

`.github/workflows/fly-deploy.yml` runs every test on each pull request and each push to
`main`. A push to `main` then deploys, but only if the tests pass.
