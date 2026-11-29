package com.offlinepay.offline.service;

import com.offlinepay.offline.protocol.PayerCertificate;

/**
 * Lets tests issue a REAL bank-signed certificate with any dates, e.g. one that expired
 * last week. Lives in this package because BankKeyService.privateKey() is package-private:
 * production code outside the wallet service can never sign certificates.
 */
public final class TestBank {

    private TestBank() {}

    public static PayerCertificate issue(BankKeyService bank, long serial, long deviceId, byte[] publicKey,
                                         long limitKobo, long issuedAt, long expiresAt, String name) {
        return PayerCertificate.issue(serial, deviceId, publicKey, limitKobo, issuedAt, expiresAt, name, bank.privateKey());
    }
}
