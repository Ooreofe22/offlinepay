package com.offlinepay.offline.model;

/** Why a device was frozen. Decides who carries the loss for payments signed after the freeze. */
public enum RevocationReason {
    /** The owner reported the phone lost or stolen: the bank refunds the owner (capped at the offline balance). */
    REPORTED_STOLEN,
    /** The bank froze it for review: no refund, normal recovery. */
    FROZEN_BY_BANK,
    /** Settlement caught a double-spend or overspend: the owner is the cheat, normal recovery. */
    FRAUD_DETECTED
}
