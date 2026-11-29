# Offline Payment Protocol

Every QR code carries one binary message, encoded as **base64url without padding**. All integers are **big-endian**. Amounts are in **kobo** (₦1 = 100 kobo). Times are **Unix epoch seconds**.

Cryptography: **ECDSA on P-256** (secp256r1) with **SHA-256**, signatures **DER-encoded** (`SHA256withECDSA` in Java/Android). Public keys are the **65-byte uncompressed point** `0x04 || X || Y`.

Reference implementation: `src/main/java/com/offlinepay/offline/protocol/`.

## 1. Payer certificate (issued by the bank, stored on the payer's phone)

| Field | Size | Notes |
|---|---|---|
| type | 1 | `0x43` ('C') |
| version | 1 | `1` |
| serial | 8 | Unique per certificate |
| deviceId | 8 | Payer's device |
| publicKey | 65 | Payer's hardware key |
| limitKobo | 8 | Money the bank has reserved for this device |
| issuedAt | 8 | |
| expiresAt | 8 | |
| displayName | 1 + n | Length byte, then UTF-8 (max 60 bytes) |
| **bankSignature** | 1 + n | Length byte, then DER signature over **all fields above** |

Typical size: **194 bytes**.

## 2. Payment request (scan 1: receiver → payer)

| Field | Size | Notes |
|---|---|---|
| type | 1 | `0x52` ('R') |
| version | 1 | `1` |
| receiverDeviceId | 8 | |
| amountKobo | 8 | Must be > 0 |
| nonce | 8 | Fresh random value for every request |
| receiverName | 1 + n | Length byte, then UTF-8 |

Not signed. It only tells the payer what to sign. Typical size: **39 bytes (52 QR characters)**.

## 3. Payment token (scan 2: payer → receiver). This is the money

| Field | Size | Notes |
|---|---|---|
| type | 1 | `0x50` ('P') |
| version | 1 | `1` |
| payerDeviceId | 8 | |
| receiverDeviceId | 8 | Copied from the request |
| amountKobo | 8 | Copied from the request |
| counter | 8 | 0, 1, 2… increases by one for every payment from this device |
| timestamp | 8 | Payer's clock |
| nonce | 8 | Copied from the request |
| certificate | 2 + n | 2-byte length, then the payer certificate (section 1) |
| **payerSignature** | 1 + n | Length byte, then DER signature over the **first 50 bytes** (type … nonce) |

Typical size: **317 bytes (423 QR characters)**. A QR code at error-correction level M holds up to 2,331 bytes, so there is plenty of room.

**Payment ID** = lowercase hex SHA-256 of the first 50 bytes. The same token always has the same ID; this is how settlement stays idempotent.

## 4. Offline verification (receiver's phone, no internet)

In this order (`OfflineVerifier.java`):

1. Bank signature on the certificate is valid (using the bank public key bundled in the app)
2. Certificate is not expired (the app's **trusted clock**, not the settings clock)
3. `certificate.serial` is **not** in the revocation list from my last sync → else `CERTIFICATE_REVOKED`
4. `certificate.deviceId == token.payerDeviceId`
5. Payer signature on the token is valid (using the key inside the certificate)
6. `token.receiverDeviceId` is **my** device ID
7. `token.nonce` equals the nonce of the request **I** just showed
8. `token.amountKobo` equals the amount I requested
9. `0 < amountKobo <= certificate.limitKobo`

All pass → show "Payment verified", store the token as *pending sync*, and never accept that nonce again.

## 5. Rules for the payer's phone

- The private key is generated **inside Android Keystore** and is never exported. Create it with an attestation challenge from `GET /offline/devices/attestation-challenge` (`setAttestationChallenge`), and send the attestation chain when registering (section 7).
- Require **fingerprint or PIN** before every signature.
- **Increment and save the counter before showing the QR.** Never reuse a counter, even if the payment is cancelled; the server treats a reused counter as a double-spend.
- Track the local offline balance: reserved amount minus unsynced payments sent. Refuse to sign when it would go below zero.
- Keep every signed token until the server confirms it was settled.
- **Save first:** write the signed token, the new counter and the lower balance in one storage transaction *before* showing the QR.
- After showing the QR, ask the payer whether the seller's screen showed "Payment received". Yes → upload the token in `tokens`. No or unsure → upload it in `unconfirmed` (section 7).

## 6. Test vectors

`docs/test-vectors/protocol-v1.json` holds one fixed certificate, request and token, plus a tampered copy of the token. Each has its fields, its exact bytes in hex, its base64url QR text, and the expected offline verification result.

Any implementation, the Flutter app included, must:

1. rebuild the certificate's signed bytes, the request's bytes and the token's header bytes from the fields, and get exactly the hex in the file;
2. decode each base64url string back into the same fields;
3. verify the bank's and the payer's signatures with the public keys in the file (ECDSA signatures are randomised, so implementations verify these signatures rather than reproduce them);
4. compute the same `paymentId`;
5. get `VALID` for the token and `BAD_PAYER_SIGNATURE` for the tampered token.

The vectors deliberately include a negative nonce and device IDs above 2^53, which catch the two most likely porting bugs: unsigned or 32-bit integers, and JavaScript-style number rounding. `ProtocolVectorsTest` runs these checks on the server. The keys in the file are for testing only.

If the byte format ever changes, it gets a new version number and a new vector file. `protocol-v1.json` never changes.

## 7. Sync, revocation and registration (server API the app depends on)

None of this changes the byte formats above.

**`POST /offline/sync`** body `{tokens: [...], unconfirmed: [...]}`. Both lists may be empty; at most 100 tokens in total.

- `tokens`: payments I received, and payments I made that the seller confirmed. Each is settled.
- `unconfirmed`: payments I signed but the seller never confirmed. Each goes **on hold**: the money leaves my offline balance, and the seller is paid if they upload it before the deadline. After the deadline nobody claimed it, so it comes back to my main balance at my next sync (`releasedToYou`).
- The response carries `revokedCertificates: [{serial, deviceId, revokedAt, expiresAt}]`: every certificate frozen in the last 7 days. **Replace** the stored list with it, and check it before accepting any payment (section 4, step 3).
- Sync at least daily, and every time the phone comes online.

**Deadline.** A payment must reach the bank within **24 hours after its certificate expires**, judged by the bank's clock. Later uploads are rejected unless the payment already settled.

**New rejection reasons** (per-token results of `/offline/sync`):

| Reason | Meaning for the app |
|---|---|
| `TIMESTAMP_BEFORE_CERTIFICATE` | The payment claims to be signed before its certificate existed: a tampered payer app |
| `SETTLEMENT_DEADLINE_PASSED` | Uploaded too late; nobody is paid |
| `CERTIFICATE_REVOKED` | Signed after the payer's phone was frozen, and my phone already had the revocation list, so I should have refused it |

**Results** can also be `ON_HOLD` (an `unconfirmed` upload, or already on hold).

**`POST /offline/devices`** body `{publicKey, label, attestation: {platform, certificateChain}}`:

- Android: `platform: "android"`, `certificateChain`: the key's attestation chain from `KeyStore.getCertificateChain(alias)`, leaf first, each certificate standard base64 DER.
- iPhone: `platform: "ios"`. App Attest is not verified yet, so the phone registers as `UNVERIFIED`.
- The response's `hardwareLevel` (`STRONGBOX`, `TEE`, `SOFTWARE`, `UNVERIFIED`) sets the offline limit (`walletLimit`): ₦20,000, ₦10,000, none, and a configurable amount (none by default). A `SOFTWARE` phone (key in software, or rooted) can only pay online.

**`POST /offline/devices/{deviceId}/freeze`**: the owner freezes their own lost or stolen phone, for example from a new phone. Payments signed after this are refunded to the owner up to the offline balance, unless the seller had already synced the freeze.

