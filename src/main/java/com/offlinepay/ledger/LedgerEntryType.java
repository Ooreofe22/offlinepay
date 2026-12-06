package com.offlinepay.ledger;

/** Why money moved. Every entry of one transaction carries the same type. */
public enum LedgerEntryType {
    SIGNUP_BONUS,
    WALLET_LOAD,
    WALLET_UNLOAD,
    OFFLINE_PAYMENT,
    /** Held money from a flagged payment joins the main balance after 48 hours (B3). */
    HELD_CREDIT_RELEASE,
    /** The payer reported an unconfirmed payment: reserve -> hold (C). */
    PAYMENT_ON_HOLD,
    /** The receiver claimed a held payment: hold -> receiver (C). */
    HOLD_CLAIMED,
    /** Nobody claimed it in time: hold -> payer's main balance (C). */
    HOLD_RELEASED,
    /** The bank refunds the owner of a reported-stolen phone (B2 liability rule). */
    STOLEN_DEVICE_REFUND
}
