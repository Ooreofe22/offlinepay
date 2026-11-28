# Report alignment: what Chapter 3 says the code does

Chapter 3 (Methodology) of the final year report describes this backend in detail. The examiner may compare the report with the code, so they must agree.

When you change any of the following, either make the code match this file, or update this file and tell the owner that Chapter 3 needs the same change:
- a name, number or rule listed below;
- a table name, or a column name used in the ERD;
- an endpoint path;
- a rejection code or a constant.

## Settlement steps and codes (Chapter 3, Table 3.11 and Figure 3.11)

| Step | Check | Result on failure |
|---|---|---|
| 1 | Token decodes | `MALFORMED_TOKEN` |
| 2 | Bank signature on the certificate | `FORGED_CERTIFICATE` |
| 3 | Certificate device ID = payer device ID | `CERTIFICATE_DEVICE_MISMATCH` |
| 4 | Payer signature valid with the certificate key | `TAMPERED_TOKEN` |
| 5 | Both devices registered | `UNKNOWN_DEVICE` |
| 6 | Certificate key = registered device key | `KEY_MISMATCH` |
| 7 | Signed before certificate expiry (10 minute skew) | `CERTIFICATE_EXPIRED` |
| 8 | 0 < amount <= limit | `OVER_CERTIFICATE_LIMIT` |
| 9 | Submitter is payer or receiver | `NOT_A_PARTY` |
| 10 | Payment ID not already stored (under locks) | `ALREADY_SETTLED` |
| 11 | Counter not reused by this device | flagged `DOUBLE_SPEND`, receiver still paid, device frozen |
| 12 | Amount within the remaining reserve | flagged `OVERSPEND`, receiver still paid, device frozen |
| 13 | Move money (reserve first, then main balance) and store | `SETTLED` |

The security extensions (Chapter 3, Section 3.3.8) add these codes:
- `SETTLEMENT_DEADLINE_PASSED`: the server receives the payment more than 24 hours after the certificate expired.
- `TIMESTAMP_BEFORE_CERTIFICATE`: the payment's timestamp is earlier than the certificate's `issuedAt`.
- `CERTIFICATE_REVOKED`

Place them next to steps 6 to 8. Do not renumber steps 1 to 13.

## Constants

| Item | Value |
|---|---|
| Certificate validity | 7 days (configurable) |
| Offline cap per device | ₦20,000 (configurable) |
| TEE device cap | Lower, configurable (planned ₦10,000) |
| Payments per sync | 100 |
| OTP | 6 digits, hashed, 5 minute expiry, 5 attempts, 59 second resend cooldown |
| Access token | 15 minutes |
| Refresh token | 30 days, stored hashed |
| Hold on flagged credits | 48 hours |
| Settlement deadline | Certificate expiry plus 24 hours |
| Device ID | Random 63 bit |

## Tables (Chapter 3, Figure 3.8 and Table 3.9)

- **Current tables:** `users`, `user_sessions`, `otp_codes`, `devices`, `offline_payments`, `security_events`, `bank_keys`.
- **Planned tables:** `revoked_certificates`, with serial, device id, revoked at and reason.
- **Planned columns:**
  - `held_kobo` and the hold release time on `users`;
  - `hardware_level` on `devices`;
  - a status for `ON_HOLD` and `RELEASED` payments.

Keep the column names in snake_case, as in the ERD.

## Endpoints (Chapter 3, Table 3.10)

- **Auth:**
  - `POST /auth/signup/request-otp` and `/auth/signup/verify-otp`
  - `POST /auth/login/request-otp` and `/auth/login/verify-otp`
  - `POST /auth/refresh` and `/auth/logout`
- **Offline:**
  - `GET /offline/bank-public-key`
  - `POST /offline/devices`
  - `GET /offline/wallet`, plus `POST /offline/wallet/load`, `/unload` and `/certificate`
  - `POST /offline/sync`, `GET /offline/payments`
- **Admin:**
  - `/admin/stats`
  - `/admin/accounts` (plus `/{id}/suspend` and `/reactivate`)
  - `/admin/devices` (plus `/{id}/unfreeze`)
  - `/admin/payments` (plus `/flagged`)
  - `/admin/security-events`
- **Planned:** `POST /offline/devices/{id}/freeze` (the owner freezes a lost phone).

## Testing (Chapter 3, Sections 3.3.9 and 3.4.2)

- Unit tests: `ProtocolTest`. Integration tests: `SettlementIntegrationTest`. Test helper: `PhoneSimulator`.
- Attack tests are named `attackNN_shortName`, matching Table 3.13.
- Run with `mvn test`.
