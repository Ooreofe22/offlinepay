package com.offlinepay.offline.model;

/** Why a submitted token was rejected or flagged. Used for the evaluation chapter's attack statistics. */
public enum SecurityEventType {
    MALFORMED_TOKEN,
    FORGED_CERTIFICATE,
    CERTIFICATE_DEVICE_MISMATCH,
    TAMPERED_TOKEN,
    UNKNOWN_DEVICE,
    KEY_MISMATCH,
    CERTIFICATE_EXPIRED,
    /** B1: the payment claims to be signed before its certificate was issued. */
    TIMESTAMP_BEFORE_CERTIFICATE,
    /** B1: the bank received it more than 24 hours after the certificate expired (bank's clock). */
    SETTLEMENT_DEADLINE_PASSED,
    OVER_CERTIFICATE_LIMIT,
    /** B2: signed after the payer's phone was frozen, and the receiver's phone already had the revocation list. */
    CERTIFICATE_REVOKED,
    NOT_A_PARTY,
    DOUBLE_SPEND_DETECTED,
    OVERSPEND_DETECTED
}
