package com.offlinepay.ledger;

/** The kinds of account money can sit in. */
public enum LedgerAccount {
    /** A user's main (online) balance: User.balanceKobo. */
    USER_MAIN,
    /** Money received from flagged payments, held for 48 hours: User.heldKobo (B3). */
    USER_HELD,
    /** Money a device has reserved for offline payments: Device.reservedKobo. */
    DEVICE_RESERVE,
    /** Payments the payer reported but no receiver has claimed yet (C). Sum = all ON_HOLD payments. */
    PAYMENT_HOLD,
    /** The bank's own funding account. Test naira given to new users comes from here, so it goes negative. */
    BANK_FUNDING
}
