# Handoff: Owo

Where the project stands on 16 December 2026, what has been built, and what comes next. Read this first, then `CLAUDE.md` for the rules of this repo.

## The project in one paragraph

**Owo** is a final-year project: *Design and Implementation of a Secure Offline Peer-to-Peer Payment System Using Digitally Signed QR Code Tokens* (Ooreofeoluwa Popoola, B.Tech. Information Technology, Bells University of Technology). Two phones pay each other with two QR scans and no network. The payer's phone signs the payment in secure hardware, and the seller's phone verifies it offline. A simulated bank settles it when either phone reconnects, detects double-spending and overspending, and pays the honest seller. No real money moves.

## The repositories

| Repo | Visibility | What's in it | Status |
|---|---|---|---|
| [`Ooreofe22/offlinepay`](https://github.com/Ooreofe22/offlinepay) (renamed from `final-year-project-test`) | **Public** | The backend (simulated bank) **and** the staff admin portal it serves at `/portal/` | Backend merged to `main`. Portal redesign on branch `claude/awesome-brown-vw1v5k`, CI green, **not merged** |
| [`Ooreofe22/owo-landing`](https://github.com/Ooreofe22/owo-landing) | Private | The customer landing page (Next.js, static) | On `main`, **not deployed** |
| Flutter app | Not created | The phone app | **Not started** |

The landing page is for customers only and never links to the admin portal. The portal lives inside the backend so it always matches the API it reads.

## What has been built

### Backend (`offlinepay`, Java 21, Spring Boot 3.3.4)

- **Accounts:** sign-up and login with emailed one-time codes, JWT plus refresh sessions, and ₦50,000 test money per new account.
- **Offline wallet:** register a phone's key, load and unload money, and bank-signed 7-day certificates whose limit equals the money reserved.
- **Protocol:** ECDSA P-256 certificate, request and token in a compact binary format. The payment QR is about 410 characters. `OfflineVerifier` holds the seller-side checks the app must port.
- **Settlement:** an ordered list of checks (see `SettlementService` and the README). It is idempotent through the payment ID, detects double-spends and overspends, freezes cheats and always pays the receiver.
- **Engineering rules** (agreed and written into `CLAUDE.md`):
  - a double-entry ledger, with `LedgerService` the only code that changes a balance, and live reconciliation;
  - balances stored in kobo;
  - an `Idempotency-Key` on load and unload;
  - stable `{code, message}` errors;
  - Flyway migrations (V1, V2) with Hibernate only validating;
  - an admin audit log;
  - GitHub Actions CI;
  - shared protocol test vectors (`docs/test-vectors/protocol-v1.json`).
- **Five security changes:**
  - **B1:** settlement deadline on the bank's clock;
  - **B2:** certificate revocation list sent with every sync, with the stolen-phone liability rule;
  - **B3:** 48-hour hold on money from flagged payments, and review flags on accounts;
  - **B4:** Android key attestation against Google's roots, with offline limits by hardware level;
  - **B5:** Bucket4j request limits.
- **Unclaimed payments (C):** the payer uploads seller-unconfirmed payments; they're held for the seller to claim, then released back to the payer after the deadline.
- **Deployment setup:** Dockerfile, `railway.json`, Neon PostgreSQL configuration, and a prod profile that refuses weak secrets. The steps are in `docs/DEPLOYMENT.md`.

### Evidence for the report

| What | Where |
|---|---|
| 19 attacks as tests: 14 defended before the changes, **18 of 19** after, attack 13 needs real phones | `docs/results/attack-results-before.md`, `attack-results-after.md`, `AttackTest` |
| Benchmarks: seller's offline check ~1.3 ms, settlement 158 a second one at a time and 422 with 8 at once (H2, server JVM) | `docs/results/benchmark-results.md`, `BenchmarkTest` |
| ERD and every table's definition (13 tables, 16 foreign keys) | `docs/ERD.md` |
| Protocol, offline checks, sync API, new rejection codes | `docs/PROTOCOL.md` |
| Design decisions (liability, interrupted payments, hardware limits, trusted clock) | `docs/DESIGN_DECISIONS.md` |
| Security hardening report | [claude.ai doc](https://claude.ai/artifact/NSFuErs1tczuygYiFQNr3h) |
| Tests | 78 pass, 2 skipped on purpose (attack 13, the opt-in benchmark) |

### Admin portal (inside `offlinepay`, `src/main/resources/static/portal/`)

A staff-only operations console in plain HTML, CSS and JavaScript, behind the `X-Admin-Key` header:
- a books status chip from `/admin/reconciliation`;
- an overview with headline numbers, a "needs a person" strip, and charts of settled volume and stopped tokens by check;
- payments, accounts (held money, reviews, ledger statement), phones (freeze, including as reported stolen), the security log, a ledger check and the audit log.

It supports light and dark mode and phone screens. **The redesign is on the branch, not yet on `main`.**

### Landing page (`owo-landing`, Next.js 15.5.29, static export)

Written for customers only:
- the hero plays a real payment between two phones with no signal, using QR codes from the protocol test vectors;
- where Owo helps, how it works, safety, a section for sellers, and a questions section;
- an "Android pilot" panel and a clear note that the pilot uses a test bank.

## Decisions made along the way

- **One deployable backend, not microservices:** settlement needs one database transaction across users and devices.
- **Railway rather than Cloud Run:** the scheduled release jobs need an always-on server.
- **Unconfirmed payments:** after showing the QR, the app asks whether the seller's screen said "Payment received". If not, the payment goes on hold instead of settling. The trade-off is written in the report.
- **iPhones register as `UNVERIFIED`:** App Attest isn't verified yet. Their offline limit is `OFFLINE_LIMIT_UNVERIFIED`, which defaults to 0.
- **The test attestation root is generated in memory on each run,** so no private key is ever committed to the public repo.
- **The admin portal stays in the backend repo** and is never linked from the customer site.

## What's left, in order

1. **Merge the portal redesign** (`claude/awesome-brown-vw1v5k`) into `main`.
2. **Deploy.** This is the owner's job, following `docs/DEPLOYMENT.md`:
   - create a Neon database;
   - create a Railway project from `offlinepay`, with `DATABASE_URL`, `DATABASE_USERNAME`, `DATABASE_PASSWORD`, `JWT_SECRET`, `ADMIN_API_KEY`, `RESEND_API_KEY` and `RESEND_FROM`;
   - generate a domain;
   - deploy the landing page, for example on Vercel.

   Until then, production email and the prod settings are untested; they were only checked against a local PostgreSQL.
3. **Build the Flutter app.** This is the critical path, and objective 2. The order and the checklist are in the security report's "What the Flutter app must do" section and `docs/PROTOCOL.md` section 7:
   1. Dart protocol code passing `protocol-v1.json`;
   2. login and wallet;
   3. Kotlin key creation with attestation (StrongBox or TEE, `BIOMETRIC_STRONG | DEVICE_CREDENTIAL`);
   4. the two QR scans;
   5. sync, storing the revocation list, with the "did the seller confirm?" question and `Idempotency-Key`s.
4. **Real-phone testing:** attack 13 (phone clock set back), signing time in secure hardware, and QR scanning in poor light.
5. **Usability evaluation (objective 4):** participants, tasks and a questionnaire such as SUS. Check whether the department needs ethics or consent forms.
6. **Write Chapters 3 to 5** from the material above.

## Open issues to decide

- **BVN is stored as plain text.** It's optional, but sensitive under Nigeria's Data Protection Act 2023. Stop collecting it, hash it, or name it as a limitation.
- **`offlinepay` is public.** Consider making it private until the project has been assessed.
- **Not built:** iOS App Attest verification, Google's attestation revocation list, named staff logins for the portal, and Redis-backed request limits for more than one server. All are documented limitations.

## Working in these repos

- **Backend:**
  - test: `mvn test`
  - run locally: `mvn spring-boot:run`, which uses H2 in `./data`; delete `./data` after schema changes
  - attack table: `mvn test -Dtest=AttackTest -Dattack.run=after`
  - benchmark: `mvn test -Dtest=BenchmarkTest -Dbenchmark=true`
  - portal: http://localhost:8081/, with the dev admin key `changeme-admin-key`
- **Landing page:** `npm install`, `npm run dev`, then `npm run build` writes the static site to `out/`.
- **Rules:** follow `CLAUDE.md`. Its hard rules (byte format, check order, lock order, the bank guarantee) and engineering rules (ledger only, safe retries, migrations, `{code, message}` errors) apply to every change.
