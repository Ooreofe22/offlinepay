# Offline QR Payments: Mock Bank Backend

Final year project: **Design and Implementation of a Secure Offline Peer-to-Peer Payment System Using Digitally Signed QR Code Tokens.**

Two phones complete a payment face to face with **no internet** by scanning QR codes. The payer's phone signs the payment with a key locked inside its secure hardware; the receiver's phone verifies it offline using a certificate the bank signed earlier. When either phone reconnects, this server settles the payment, and catches anyone who tried to cheat.

This repository is the **bank side** (Java 21, Spring Boot 3). The Android app talks to it; see [`docs/ANDROID.md`](docs/ANDROID.md).

---

## Features

### Accounts and login
- Passwordless sign-up and login with one-time codes sent by email (codes are printed to the console in dev mode)
- JWT access tokens (15 min) and refresh tokens (30 days), one active session per user
- Every new user starts with **₦50,000 test naira** so the demo has money to move
- Display name on every account, shown to the other person during a payment ("Payment from Ada")

### Offline wallet
- **Device registration**: each phone registers its public key; the private key never leaves the phone
- **Hardware check**: Android key attestation proves where the key lives. The offline limit follows it: **₦20,000** for a secure chip (StrongBox), **₦10,000** for a TEE, none for a key in software or a rooted phone
- **Load**: move money from the main balance into the offline wallet, up to the phone's limit
- **Unload**: move unspent offline money back to the main balance
- **Bank certificate**: issued on every load, signed with the bank's key, valid for **7 days**, and its limit equals the money actually reserved
- **Renew certificate** without reloading
- One active phone per user; a new phone can only be registered once the old phone's wallet is empty
- **Freeze a lost phone**: the owner (`POST /offline/devices/{id}/freeze`) or the bank freezes it, and its certificates are revoked

### Offline payments (the protocol)
- **Two-scan QR handshake**: receiver shows a request QR, payer scans it, signs, and shows a payment QR
- **ECDSA P-256 signatures** (SHA256withECDSA), the same algorithm Android Keystore runs in secure hardware
- Compact binary format: payment QR is about **310 bytes / 410 characters**, a third of the largest QR code even at the highest error correction
- `OfflineVerifier`: the exact checks the receiver's phone runs with no internet, including the revocation list, ready to port to the app

### Settlement and fraud detection
- `POST /offline/sync`: phones upload payments they made or received; each one settles independently. Every sync returns the **revocation list**
- **Idempotent**: payer and receiver can both upload the same payment and it settles exactly once
- **Ordered checks** on every payment (see below), including a **settlement deadline** on the bank's clock: 24 hours after the certificate expires
- **Unconfirmed payments**: a payer can upload payments the seller never confirmed; they're **held** for the seller to claim until the deadline, then **released** back to the payer
- **Held money**: credits from flagged payments are held for **48 hours**; an account paid by two or more frozen phones is put under review
- **Stolen phones**: a payment signed after the owner reported the theft is refused if the seller's phone already had the revocation list; otherwise the seller is paid and the bank refunds the owner, capped at the offline balance
- **Request limits**: 20 syncs per user and 30 login-code requests per IP address each minute (429 over that)
- **Double-spend detection**: two different payments with the same counter
- **Overspend detection**: paying out more than the bank reserved
- **Bank guarantee**: an honest receiver is always paid; the bank recovers the shortfall from the cheater (offline reserve first, then main balance) and **freezes their device**
- Row-level locking in a fixed order, so simultaneous syncs never double-credit or deadlock

### Money and the books
- **Every amount is stored in kobo** as a whole number; JSON shows naira
- **Double-entry ledger**: every money movement (signup bonus, load, unload, settled payment, fraud recovery) is recorded as entries that add up to zero. Only `LedgerService` changes a balance, and it writes the entries in the same transaction
- **Reconciliation**: `GET /admin/reconciliation` checks that every stored balance equals the sum of its ledger entries and that every transaction adds up to zero
- **Safe retries**: load and unload accept an `Idempotency-Key` header, so a request retried after a dropped connection moves money once
- **Stable error codes**: every error is `{code, message}`, and the app switches on `code` (see [Error codes](#error-codes))

### Admin portal and audit trail
- **Admin portal** at `/portal/` (opening the server's address goes there): the bank's staff-only operations console, separate from the customer site. It refreshes every 5 s, follows light and dark mode, and works on a phone:
  - **Books status** on every page: whether the double-entry ledger reconciles, from `/admin/reconciliation`
  - **Overview:** settled volume, customers, bad tokens stopped and fraud caught; what needs a person (payments on hold, money held, accounts under review, frozen phones); settled volume per hour or day and stopped tokens by check, as charts with a table view; the latest payments and security events
  - **Payments:** filter by settled, on hold, returned or fraud, search, and a detail view with every field of the signed token
  - **Accounts:** balances and held money, reviews, suspend or reactivate, clear a review, and a detail view with phones, the ledger statement, payments and security events
  - **Phones:** hardware level, offline wallet, certificate expiry; freeze (optionally as reported stolen, which applies the refund rule) or unfreeze
  - **Security log**, **Ledger check** and **Audit log** of every change made from the console
- Plain HTML, CSS and JavaScript in `src/main/resources/static/portal/`, with no build step
- **Security event log**: every rejected or suspicious payment is recorded by type, which feeds the evaluation chapter's attack statistics

### Tests
- `ProtocolTest`: 13 tests of the offline protocol with no server: valid payment, tampering, forged certificate, raised limit, replay, interception, expiry, over-limit, stolen certificate, counters, garbage input, Android key format, QR size. **All 13 pass.**
- `SettlementIntegrationTest`: 11 end-to-end tests against a real database: loading, settle-once, tampering, forgery, garbage input, stranger submission, **double-spend**, **overspend**, wallet limit, unload, phone replacement
- `SettlementIntegrationTest` also checks that the books still balance after payments, unloads and fraud recovery
- `AttackTest`: the **19 attacks** of `docs/SECURITY_TEST_PLAN.md`, one test each. Before the five security changes 14 were defended; after them **18 of 19** are, and the last one needs real phones. Results: `docs/results/attack-results-before.md` and `attack-results-after.md`
- `SecurityChangesTest` (12) and `UnclaimedPaymentsTest` (5): the security changes and held payments in depth, with a test clock that moves time forward
- `BenchmarkTest`: signing, verification and settlement throughput, run on request (`mvn test -Dtest=BenchmarkTest -Dbenchmark=true`); results in `docs/results/benchmark-results.md`
- `AdminPortalTest`: 8 tests of the admin API and portal: the admin key check, account detail, freeze and unfreeze with the audit log, reconciliation, and that the portal is served
- `ApiBehaviourTest`: 5 tests through HTTP: retried loads with an `Idempotency-Key`, error codes, and the one-time-code attempt limit
- `ProtocolVectorsTest`: checks the protocol against the fixed test vectors in `docs/test-vectors/protocol-v1.json`, which the Flutter app must pass too
- 78 tests pass with `mvn test`; 2 are skipped on purpose (attack 13, which needs real phones, and the benchmark), and GitHub Actions runs them on every push (`.github/workflows/ci.yml`).
- `PhoneSimulator`: a test helper that behaves like a phone, including an attack mode that reuses counters

---

## Threat model: what each attack hits

| Attack | Blocked offline by the receiver's phone | Caught at settlement |
|---|---|---|
| Edit the amount or receiver after signing | ✅ signature fails | ✅ `TAMPERED_TOKEN` |
| Forge a certificate / invent a wallet | ✅ bank signature fails | ✅ `FORGED_CERTIFICATE` |
| Raise the limit inside a real certificate | ✅ bank signature fails | ✅ `FORGED_CERTIFICATE` |
| Show the same payment QR again (replay) | ✅ nonce doesn't match the new request | ✅ settles once only |
| Photograph someone else's payment QR | ✅ receiver ID doesn't match | ✅ `NOT_A_PARTY` |
| Use someone else's certificate with your own key | ✅ signature fails | ✅ `TAMPERED_TOKEN` |
| Pay with an expired certificate | ✅ `CERTIFICATE_EXPIRED` | ✅ `CERTIFICATE_EXPIRED` |
| Pay more than the certificate allows | ✅ `OVER_CERTIFICATE_LIMIT` | ✅ `OVER_CERTIFICATE_LIMIT` |
| **Double-spend** (same money to two people offline) | ❌ impossible to detect offline | ✅ `DOUBLE_SPEND`, receiver paid, payer frozen |
| **Overspend** (spend more than reserved) | ❌ impossible to detect offline | ✅ `OVERSPEND`, receiver paid, payer frozen |
| Pay after the phone was frozen | ✅ `CERTIFICATE_REVOKED`, from the revocation list | ✅ `CERTIFICATE_REVOKED` if the seller had the list; otherwise paid and the owner refunded |
| Backdate a payment after the certificate expired | Seller's trusted clock (app side) | ✅ `SETTLEMENT_DEADLINE_PASSED` / `TIMESTAMP_BEFORE_CERTIFICATE` |
| Accomplice spends money from a cheat at once | ❌ | ✅ flagged money held 48 hours |
| Flood the server | | ✅ 429 after the per-minute limit |
| Stolen phone | PIN/fingerprint before every payment (app side) | Owner or bank freezes it; certificates revoked |

Double-spending can never be prevented offline, only **detected and punished** after sync. This is the honest limit of every offline payment system. The design keeps the risk **bounded**: each payment is capped by the certificate limit (≤ ₦20,000), certificates expire after 7 days, and a cheater is frozen as soon as either victim syncs.

### The settlement checks, in order

1. Token parses → else `MALFORMED_TOKEN`
2. Certificate signed by the bank → else `FORGED_CERTIFICATE`
3. Certificate belongs to the claimed payer device → else `CERTIFICATE_DEVICE_MISMATCH`
4. Payer's signature matches the payment details → else `TAMPERED_TOKEN`
5. Payer and receiver devices exist → else `UNKNOWN_DEVICE`
6. Certificate key matches the registered device key → else `KEY_MISMATCH`
7. Certificate was valid when the payment was signed → else `CERTIFICATE_EXPIRED`
   - 7a. Not dated before the certificate was issued → else `TIMESTAMP_BEFORE_CERTIFICATE`
   - 7b. Received within 24 hours after the certificate expired, on the bank's clock → else `SETTLEMENT_DEADLINE_PASSED`
8. Amount within the certificate's limit → else `OVER_CERTIFICATE_LIMIT`
   - 8a. Not from a revoked certificate the receiver already knew about → else `CERTIFICATE_REVOKED`
9. Submitter is the payer or the receiver → else `NOT_A_PARTY`
10. Already settled? → `ALREADY_SETTLED` (harmless). On hold? → the receiver claims it
11. Counter already used by a different payment? → `DOUBLE_SPEND`
12. Reserve too small? → `OVERSPEND`
13. Otherwise → `SETTLED` (or `ON_HOLD` for a payer's unconfirmed upload)

---

## Running it

**Requirements:** Java 21 and Maven 3.9+ (or open the folder in IntelliJ as a Maven project).

```bash
mvn spring-boot:run
```

With no configuration this runs the **dev profile**: an H2 database stored in `./data`, a dev-only JWT secret, and one-time codes printed to the console. The server listens on **http://localhost:8081**.

Run the tests:

```bash
mvn test
```

Open the admin portal at **http://localhost:8081/** and enter the admin key (`changeme-admin-key` unless you set `ADMIN_API_KEY`).

To put it online with a Neon database, follow [`docs/DEPLOYMENT.md`](docs/DEPLOYMENT.md).

**Testing from real phones:** the phones must reach your laptop. Put both on the same Wi-Fi (or your laptop's hotspot), find your laptop's local IP (`ipconfig` on Windows, `ip a` on Linux), and point the app at `http://<that-ip>:8081`. Turn airplane mode on only *after* loading the wallet.

### Configuration

Copy `.env.example` and set values as environment variables (IntelliJ: Run → Edit Configurations → Environment variables).

| Variable | Default | Meaning |
|---|---|---|
| `SPRING_PROFILE` | `dev` | `dev` = H2 + console OTPs, `prod` = PostgreSQL + real emails. The Docker image sets `prod` |
| `JWT_SECRET` | dev-only value | **Required in prod**, at least 32 characters |
| `ADMIN_API_KEY` | `changeme-admin-key` | Admin portal key. **Required in prod**, at least 24 characters |
| `WALLET_SIGNUP_BONUS` | `50000` | Test naira for each new user |
| `OFFLINE_LIMIT_STRONGBOX` | `20000` | Offline limit (naira) for a key in a secure chip |
| `OFFLINE_LIMIT_TEE` | `10000` | Offline limit for a key in a TEE |
| `OFFLINE_LIMIT_UNVERIFIED` | `0` (dev: `20000`) | Offline limit with no attestation: emulators, and iPhones for now |
| `RATELIMIT_SYNC_PER_MINUTE` | `20` | Syncs per user per minute |
| `RATELIMIT_AUTH_PER_MINUTE` | `30` | Login-code and refresh requests per IP address per minute |
| `OFFLINE_CERT_VALIDITY_DAYS` | `7` | Certificate lifetime |
| `OFFLINE_BANK_PRIVATE_KEY` / `OFFLINE_BANK_PUBLIC_KEY` | empty | Optional fixed bank key; otherwise generated once and stored in the database |
| `DATABASE_URL`, `DATABASE_USERNAME`, `DATABASE_PASSWORD` | | PostgreSQL such as Neon (prod profile). The URL is the JDBC form, see `docs/DEPLOYMENT.md` |
| `RESEND_API_KEY`, `RESEND_FROM` | | Email sending (prod profile) |

---

## API

All amounts are in **naira** in JSON; inside QR tokens they are in **kobo**. Endpoints except `/auth/**`, `/admin/**` and `GET /offline/bank-public-key` need `Authorization: Bearer <accessToken>`.

### Auth
| Method | Path | Body | Notes |
|---|---|---|---|
| POST | `/auth/signup/request-otp` | `{email, displayName, bvn?}` | Sends a code |
| POST | `/auth/signup/verify-otp` | `{email, displayName, bvn?, otp}` | Creates the account, returns tokens |
| POST | `/auth/login/request-otp` | `{email}` | |
| POST | `/auth/login/verify-otp` | `{email, otp}` | Returns `accessToken`, `refreshToken`, `userId`, `displayName`, `balance` |
| POST | `/auth/refresh` | `{refreshToken}` | New access token |
| POST | `/auth/logout` | `{refreshToken}` | Revokes the session |

### Offline wallet and payments
| Method | Path | Body | Returns |
|---|---|---|---|
| GET | `/offline/bank-public-key` | | Bank key (`publicKeyRaw`, `publicKeyX509`), baked into the app |
| GET | `/offline/devices/attestation-challenge` | | `{challenge}` to put into the key's attestation (valid 10 minutes) |
| POST | `/offline/devices` | `{publicKey, label, attestation?: {platform, certificateChain}}` | `deviceId`, `hardwareLevel`, `walletLimit`. `publicKey` is standard base64 of the X.509 or raw 65-byte key |
| POST | `/offline/devices/{deviceId}/freeze` | | Freezes your own lost phone and revokes its certificates (403 for someone else's) |
| GET | `/offline/wallet` | | Main balance, held balance, offline reserve, limit, hardware level, device status, certificate expiry |
| POST | `/offline/wallet/load` | `{amount}` + `Idempotency-Key` header | Same as above **plus a new `certificate`** (store it on the phone) |
| POST | `/offline/wallet/unload` | `{amount}` + `Idempotency-Key` header | Same, with a new certificate if money remains |
| POST | `/offline/wallet/certificate` | | Renewed certificate |
| POST | `/offline/sync` | `{tokens: [...], unconfirmed: [...]}` (either may be empty) | Per-token results (`SETTLED`, `ALREADY_SETTLED`, `ON_HOLD` or `REJECTED` with a reason and fraud flag), `releasedToYou`, and `revokedCertificates` to store on the phone. See `docs/PROTOCOL.md` section 7 |
| GET | `/offline/payments` | | Your payments, sent and received, with their status |

### Admin (header `X-Admin-Key`)
| Method | Path | Body | Returns |
|---|---|---|---|
| GET | `/admin/stats` | | Totals, and a count for each security event type |
| GET | `/admin/accounts` | | All accounts |
| GET | `/admin/accounts/{id}` | | One account with its devices, payments and security events |
| POST | `/admin/accounts/{id}/suspend` | | Blocks new loads and phone registrations |
| POST | `/admin/accounts/{id}/reactivate` | | |
| GET | `/admin/devices` | | All devices |
| POST | `/admin/accounts/{id}/clear-review` | | Ends a review, so the account's held money can be released |
| POST | `/admin/devices/{id}/freeze` | `{reason?, reportedStolen?}` | Freezes an active device and revokes its certificates; `reportedStolen` applies the owner-refund rule |
| POST | `/admin/devices/{id}/unfreeze` | | Lifts a freeze after review |
| GET | `/admin/payments` | | All payments, newest first, with their status |
| GET | `/admin/payments/flagged` | | Double-spends and overspends only |
| GET | `/admin/payments/{paymentId}` | | Every recorded field of one payment, including the raw token |
| GET | `/admin/security-events` | | The security event log |
| GET | `/admin/reconciliation` | | `{balanced, problems[]}`: checks every balance against the ledger |
| GET | `/admin/audit-log` | | Every change made from the admin portal, newest first |

The account detail also includes the account's ledger `statement`.

### Retrying load and unload safely

Send a fresh random `Idempotency-Key` header (a UUID works) with each load or unload. If the connection drops and you don't know whether it went through, retry with the **same** key: the server returns the first answer instead of moving the money twice. Using the same key for a different amount returns `IDEMPOTENCY_KEY_REUSED`. Keys are remembered for 24 hours.

### Error codes

Every error response is `{"code": "...", "message": "..."}`. The app should switch on `code`; `message` is for showing to people and may change. The full list is in `ErrorCode.java`; the ones the app will meet most:

| Code | HTTP | When |
|---|---|---|
| `INVALID_EMAIL`, `INVALID_DISPLAY_NAME`, `INVALID_BVN`, `INVALID_AMOUNT`, `INVALID_PUBLIC_KEY`, `INVALID_REQUEST` | 400 | The request itself is wrong |
| `INVALID_CODE` | 401 | Wrong one-time code (counts towards 5 attempts) |
| `UNAUTHORIZED`, `SESSION_INVALID` | 401 | Access token expired or refresh token invalid: log in again |
| `ACCOUNT_NOT_FOUND` | 404 | No account for this email |
| `EMAIL_ALREADY_REGISTERED` | 409 | Sign-up with an existing email |
| `CODE_REQUESTED_TOO_SOON`, `NO_ACTIVE_CODE`, `CODE_EXPIRED`, `TOO_MANY_ATTEMPTS` | 409 | One-time code problems: request a new code |
| `ACCOUNT_NOT_ACTIVE` | 409 | Account suspended by the bank |
| `NO_DEVICE`, `DEVICE_FROZEN`, `WALLET_NOT_EMPTY` | 409 | Phone registration and status |
| `WALLET_LIMIT_EXCEEDED`, `INSUFFICIENT_BALANCE`, `OFFLINE_BALANCE_TOO_LOW`, `OFFLINE_WALLET_EMPTY` | 409 | Load, unload and certificate renewal |
| `INVALID_ATTESTATION` | 400 | The key attestation chain failed a check |
| `FORBIDDEN` | 403 | Not yours, e.g. freezing someone else's phone |
| `DEVICE_NOT_TRUSTED` | 409 | This phone's key isn't in secure hardware, so it can't hold an offline wallet |
| `IDEMPOTENCY_KEY_REUSED` | 422 | Same `Idempotency-Key`, different request |
| `RATE_LIMITED` | 429 | Too many requests; wait for the seconds in the `Retry-After` header |

Settlement rejections are not errors: `/offline/sync` returns 200 with a result per token (see the checks above).

### Quick try with curl

```bash
# 1. sign up (the code appears in the server console)
curl -X POST localhost:8081/auth/signup/request-otp -H 'Content-Type: application/json' \
     -d '{"email":"ada@test.ng","displayName":"Ada"}'
curl -X POST localhost:8081/auth/signup/verify-otp -H 'Content-Type: application/json' \
     -d '{"email":"ada@test.ng","displayName":"Ada","otp":"123456"}'

# 2. register a phone key, then load ₦10,000 (use the accessToken from step 1)
curl -X POST localhost:8081/offline/devices -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
     -d '{"publicKey":"<base64 public key>","label":"Ada Pixel"}'
curl -X POST localhost:8081/offline/wallet/load -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
     -d '{"amount":10000}'
```

---

## Project structure

```
src/main/java/com/offlinepay/
├── auth/            OTP sign-up/login, sessions, email (reused from xpressPay-backend)
├── security/        JWT service and filter (reused)
├── config/          Spring Security, portal routes, production settings check
├── model/           User, sessions, OTP codes
├── admin/           Admin API and its X-Admin-Key filter
├── exception/       ErrorCode list and the {code, message} error responses
├── ledger/          Double-entry ledger: the only code that changes balances
├── idempotency/     Idempotency-Key handling for load and unload
├── ratelimit/       Per-user and per-IP request limits (Bucket4j)
└── offline/
    ├── crypto/      EcKeys: P-256 keys, signing, key formats
    ├── protocol/    PayerCertificate, PaymentRequest, PaymentToken, OfflineVerifier  ← port these to Android
    ├── model/       Device, OfflinePayment, SecurityEvent, BankKey, IssuedCertificate, Revocation, RevokedCertificate
    ├── repository/  Database access
    ├── service/     SettlementService, OfflineWalletService, SyncService, RevocationService,
    │                AttestationService, ReleaseService (scheduled jobs), BankKeyService
    └── web/         OfflineController
src/main/resources/static/portal/   Admin portal (HTML, CSS, JS)
src/main/resources/db/migration/    Database schema as Flyway migrations (V1, V2)
src/main/resources/attestation/     Google's Android key attestation root certificates
docs/ERD.md          Entity relationship diagram and every table's definition
docs/results/        Attack test results (before and after) and benchmark results
docs/test-vectors/   Fixed protocol test vectors shared with the Flutter app
docs/PROTOCOL.md     Exact byte layouts of every QR message
docs/ANDROID.md      How to build the phone app against this backend
docs/DEPLOYMENT.md   Putting it online: Neon database + Railway
Dockerfile, railway.json   Container build and Railway settings
```

The `offline/protocol` and `offline/crypto` packages use **only the Java standard library**, so they can be copied into the Android project as they are.

---

## Known limitations

- **Mock bank only**: no real money moves. A real launch needs a CBN licence or a partnership with a licensed bank or fintech.
- **Bank key in the database**: a real bank would keep it in a hardware security module (HSM).
- **Test money comes from a bank funding account** in the ledger, which therefore goes negative; a real bank would fund accounts from real deposits.
- **Admin authentication** is one shared key (checked in constant time, and the server refuses weak keys in prod): fine for a demo. A real bank would give each staff member their own login.
- **Key attestation** checks the chain, the key, a fresh challenge and the security level, but not Google's attestation revocation list or certificate dates. **iPhones** register as unverified: App Attest is not verified yet.
- **Request limits** are kept in the server's memory, which is right for one instance; several instances would share them through Redis.
- **The payer's clock** decides whether a stolen-phone payment counts as before or after the report; a tampered app could backdate within the certificate's week. A seller whose phone has the revocation list refuses the certificate whatever its date.
- **Unload trusts the phone** to have synced its payments first; if it lied, the next sync catches it as an overspend and recovers the money.
- **Double-spend can only be detected, not prevented**, offline (see the threat model).

Built on the auth and security modules of `xpressPay-backend`; the biller, Paystack and virtual-account code was left out because this project doesn't need it.

## Author

**Ooreofeoluwa Popoola**, B.Tech. Information Technology, Bells University of Technology.
[Portfolio](https://ooreofepopoola.dev) · [LinkedIn](https://www.linkedin.com/in/ooreofeoluwa-popoola-8260ba3b4/) · [GitHub](https://github.com/Ooreofe22)
