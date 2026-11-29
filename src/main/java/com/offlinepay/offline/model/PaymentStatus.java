package com.offlinepay.offline.model;

/** Signed -> On hold -> Settled, or Released (DESIGN_DECISIONS.md section 2). */
public enum PaymentStatus {
    /** The receiver has been credited. */
    SETTLED,
    /** The payer reported it as signed but unconfirmed; the money is held until the receiver claims it. */
    ON_HOLD,
    /** Nobody claimed it before the deadline; the money went back to the payer. */
    RELEASED
}
