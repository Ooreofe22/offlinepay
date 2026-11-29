package com.offlinepay.ledger;

/** Why money moved. Every entry of one transaction carries the same type. */
public enum LedgerEntryType {
    SIGNUP_BONUS,
    WALLET_LOAD,
    WALLET_UNLOAD,
    OFFLINE_PAYMENT
}
