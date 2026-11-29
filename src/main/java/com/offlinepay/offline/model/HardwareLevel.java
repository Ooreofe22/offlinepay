package com.offlinepay.offline.model;

/** Where a phone keeps its signing key. The bank sets the offline limit from this (DESIGN_DECISIONS.md section 3). */
public enum HardwareLevel {
    /** A separate secure chip: Android StrongBox, or Apple's Secure Enclave. */
    STRONGBOX,
    /** The phone's Trusted Execution Environment: isolated, but on the main processor. */
    TEE,
    /** Key in ordinary software, or a rooted / unlocked phone. No offline certificate. */
    SOFTWARE,
    /** No attestation was sent or it could not be checked (e.g. an emulator, or iOS for now). */
    UNVERIFIED
}
