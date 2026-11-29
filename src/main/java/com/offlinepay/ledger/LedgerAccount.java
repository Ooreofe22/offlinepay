package com.offlinepay.ledger;

/** The kinds of account money can sit in. */
public enum LedgerAccount {
    /** A user's main (online) balance: User.balanceKobo. */
    USER_MAIN,
    /** Money a device has reserved for offline payments: Device.reservedKobo. */
    DEVICE_RESERVE,
    /** The bank's own funding account. Test naira given to new users comes from here, so it goes negative. */
    BANK_FUNDING
}
