# Database design

The schema is defined by the Flyway migrations in `src/main/resources/db/migration`: `V1__initial_schema.sql` (first deployment) and `V2__security_changes.sql` (the five security changes and unclaimed payments). This page describes the schema they produce. It runs on PostgreSQL (Neon) in production and on H2 in PostgreSQL mode in development and tests.

## Entity relationship diagram

Keys only. Every table and column is defined below.

```mermaid
erDiagram
    users ||--o{ user_sessions : "logs in with"
    users ||--o{ devices : "owns"
    users ||--o{ ledger_entries : "main and held balance"
    users ||--o{ idempotency_records : "retries"
    users ||--o{ security_events : "submitted"
    users ||--o{ offline_payments : "pays / receives / submits"
    devices ||--o{ offline_payments : "pays / receives"
    devices ||--o{ issued_certificates : "gets"
    devices ||--o{ revocations : "frozen by"
    devices ||--o{ ledger_entries : "offline reserve"
    issued_certificates ||--o| revoked_certificates : "may be revoked"
    revocations ||--|{ revoked_certificates : "revokes"
    devices ||--o{ revoked_certificates : "listed for"

    users {
        varchar id PK
        varchar email UK
    }
    user_sessions {
        varchar id PK
        varchar user_id FK
        varchar refresh_token_hash UK
    }
    otp_codes {
        varchar id PK
    }
    bank_keys {
        varchar id PK
    }
    devices {
        bigint id PK
        varchar user_id FK
    }
    issued_certificates {
        bigint serial PK
        bigint device_id FK
    }
    revocations {
        bigint id PK
        bigint device_id FK
    }
    revoked_certificates {
        bigint serial PK, FK
        bigint revocation_id FK
        bigint device_id FK
    }
    offline_payments {
        bigint id PK
        varchar payment_id UK
        bigint payer_device_id FK
        bigint receiver_device_id FK
        varchar payer_user_id FK
        varchar receiver_user_id FK
        varchar submitted_by_user_id FK
    }
    security_events {
        bigint id PK
        varchar submitted_by_user_id FK
    }
    ledger_entries {
        bigint id PK
        varchar user_id FK
        bigint device_id FK
    }
    idempotency_records {
        bigint id PK
        varchar user_id FK
    }
    admin_actions {
        bigint id PK
    }
```

Three tables stand alone on purpose:

- `otp_codes` is keyed by email, because a code is sent before the account exists.
- `bank_keys` holds the bank's own signing key.
- `admin_actions` points at an account or a device through `target_type` and `target_id`, so a database foreign key can't cover both.

`security_events.payer_device_id` has no foreign key either: an attack can name a device that doesn't exist, and that still has to be logged.

## Tables

Amounts are whole kobo (`bigint`; ₦1 = 100 kobo). Times are `timestamp with time zone`. Enumerated columns are `varchar` with a named check constraint.

### users
A person with an account.

| Column | Type | Notes |
|---|---|---|
| `id` | varchar PK | UUID |
| `email` | varchar, unique | Login identity |
| `display_name` | varchar | Shown to the other person in a payment |
| `bvn` | varchar | Optional, 11 digits, format-checked only |
| `balance_kobo` | bigint | Main (online) balance. Changed only through the ledger; can go negative after fraud recovery |
| `held_kobo` | bigint | Money from flagged payments, held for 48 hours (B3) |
| `under_review` | boolean | Paid by 2 or more frozen devices; held money stays held (B3) |
| `review_reason` | varchar(200) | Why it is under review |
| `last_sync_at` | timestamp | When the phone last received the revocation list (B2) |
| `status` | varchar | `ACTIVE` or `SUSPENDED` |
| `created_at`, `updated_at` | timestamp | |

### user_sessions
A refresh-token session; one active per user.

| Column | Type | Notes |
|---|---|---|
| `id` | varchar PK | |
| `user_id` | varchar FK → users | |
| `refresh_token_hash` | varchar, unique | SHA-256 of the token; the token itself is never stored |
| `device_info` | varchar | User-Agent at login |
| `revoked` | boolean | |
| `created_at`, `expires_at` | timestamp | 30 days |

### otp_codes
One-time login and sign-up codes.

| Column | Type | Notes |
|---|---|---|
| `id` | varchar PK | |
| `email` | varchar | Indexed with `purpose` |
| `code_hash` | varchar | SHA-256 of the 6-digit code |
| `purpose` | varchar | `SIGNUP` or `LOGIN` |
| `attempts` | integer | Locked after 5 |
| `consumed` | boolean | |
| `expires_at`, `created_at` | timestamp | 5 minutes |

### bank_keys
The bank's certificate-signing key pair (a real bank would keep it in an HSM).

| Column | Type | Notes |
|---|---|---|
| `id` | varchar PK | Always `primary` |
| `private_key_pkcs8` | bytea | |
| `public_key_raw` | bytea | 65-byte P-256 point, shipped in the app |
| `created_at` | timestamp | |

### devices
A phone registered for offline payments.

| Column | Type | Notes |
|---|---|---|
| `id` | bigint PK | Random 63-bit ID, also inside certificates and tokens |
| `user_id` | varchar FK → users | |
| `public_key` | bytea | 65-byte P-256 point; the private key never leaves the phone |
| `label` | varchar | e.g. "Ada's Pixel 8" |
| `hardware_level` | varchar | `STRONGBOX`, `TEE`, `SOFTWARE`, `UNVERIFIED`; sets the offline limit (B4) |
| `status` | varchar | `ACTIVE`, `FROZEN`, `REVOKED` (replaced by a newer phone) |
| `reserved_kobo` | bigint | The offline wallet; changed only through the ledger |
| `highest_counter_seen` | bigint | Informational |
| `current_certificate_serial`, `certificate_expires_at` | bigint, timestamp | Latest certificate |
| `frozen_reason`, `frozen_at` | varchar, timestamp | |
| `created_at`, `updated_at` | timestamp | |
| `version` | bigint | Optimistic-lock version |

### issued_certificates
Every payer certificate the bank signed (B2).

| Column | Type | Notes |
|---|---|---|
| `serial` | bigint PK | Unique per certificate |
| `device_id` | bigint FK → devices | |
| `limit_kobo` | bigint | The reserve backing it |
| `issued_at`, `expires_at` | timestamp | 7 days |

### revocations
One freeze of one device (B2).

| Column | Type | Notes |
|---|---|---|
| `id` | bigint PK | |
| `device_id` | bigint FK → devices | |
| `reason` | varchar | `REPORTED_STOLEN`, `FROZEN_BY_BANK`, `FRAUD_DETECTED` |
| `detail` | varchar(200) | |
| `revoked_at` | timestamp | Bank's clock |
| `reserve_at_revocation_kobo` | bigint | Caps the refund to a reported owner |
| `refunded_kobo` | bigint | Refunded so far |

### revoked_certificates
The revocation list sent with every sync (B2).

| Column | Type | Notes |
|---|---|---|
| `serial` | bigint PK, FK → issued_certificates | |
| `revocation_id` | bigint FK → revocations | |
| `device_id` | bigint FK → devices | |
| `revoked_at`, `expires_at` | timestamp | Listed while revoked in the last 7 days and not expired |

### offline_payments
A payment token that passed the checks.

| Column | Type | Notes |
|---|---|---|
| `id` | bigint PK | |
| `payment_id` | varchar(64), unique | SHA-256 of the signed token header: makes settlement idempotent |
| `payer_device_id`, `receiver_device_id` | bigint FK → devices | Indexed `(payer_device_id, counter)` and `receiver_device_id` |
| `payer_user_id`, `receiver_user_id`, `submitted_by_user_id` | varchar FK → users | |
| `payer_name`, `receiver_name` | varchar | Copied at settlement |
| `amount_kobo`, `counter`, `nonce`, `certificate_serial` | bigint | From the token |
| `certificate_expires_at` | timestamp | Deadline = this + 24 hours (B1) |
| `signed_at` | timestamp | Payer's clock: untrusted, kept for the record |
| `status` | varchar | `SETTLED`, `ON_HOLD`, `RELEASED` (C) |
| `settled_at`, `released_at` | timestamp | |
| `fraud_flag` | varchar | `NONE`, `DOUBLE_SPEND`, `OVERSPEND` |
| `recovered_from_main_kobo` | bigint | Shortfall taken from the payer's main balance |
| `bank_absorbed_kobo` | bigint | What the bank paid for a reported-stolen phone (B2) |
| `receiver_credit_held_until`, `receiver_credit_released` | timestamp, boolean | Flagged payments' 48-hour hold (B3) |
| `raw_token` | text | The QR text as scanned |

### security_events
Every rejected or suspicious token: the evidence for Chapter 4.

| Column | Type | Notes |
|---|---|---|
| `id` | bigint PK | |
| `type` | varchar | One of the 14 rejection and fraud codes |
| `submitted_by_user_id` | varchar FK → users | |
| `payer_device_id` | bigint | No FK: may name a device that doesn't exist |
| `payment_id`, `detail` | varchar | |
| `created_at` | timestamp | |

### ledger_entries
The double-entry ledger. Rows are only inserted, and the entries of one `transaction_id` add up to zero.

| Column | Type | Notes |
|---|---|---|
| `id` | bigint PK | |
| `transaction_id` | varchar(36) | Groups one money movement |
| `account` | varchar | `USER_MAIN`, `USER_HELD`, `DEVICE_RESERVE`, `PAYMENT_HOLD`, `BANK_FUNDING` |
| `user_id` | varchar FK → users | Empty for the bank's account |
| `device_id` | bigint FK → devices | For `DEVICE_RESERVE` |
| `type` | varchar | `SIGNUP_BONUS`, `WALLET_LOAD`, `WALLET_UNLOAD`, `OFFLINE_PAYMENT`, `HELD_CREDIT_RELEASE`, `PAYMENT_ON_HOLD`, `HOLD_CLAIMED`, `HOLD_RELEASED`, `STOLEN_DEVICE_REFUND` |
| `amount_kobo` | bigint | Positive in, negative out |
| `balance_after_kobo` | bigint | The account's balance afterwards |
| `reference` | varchar(64) | e.g. the payment ID |
| `created_at` | timestamp | |

### idempotency_records
First answers to load and unload requests carrying an `Idempotency-Key`, kept for 24 hours.

| Column | Type | Notes |
|---|---|---|
| `id` | bigint PK | |
| `user_id` | varchar FK → users | Unique with `idempotency_key` |
| `idempotency_key` | varchar(64) | |
| `operation`, `request_fingerprint` | varchar | A retry must match both |
| `response_json` | text | Returned again on a retry |
| `created_at` | timestamp | |

### admin_actions
Audit trail of every change made from the admin portal.

| Column | Type | Notes |
|---|---|---|
| `id` | bigint PK | |
| `action` | varchar(40) | e.g. `FREEZE_DEVICE_STOLEN`, `SUSPEND_ACCOUNT`, `CLEAR_REVIEW` |
| `target_type`, `target_id` | varchar | `ACCOUNT` or `DEVICE`, and its ID |
| `detail` | varchar(200) | |
| `ip_address`, `user_agent` | varchar | Who made the change, since the admin key is shared |
| `created_at` | timestamp | |
