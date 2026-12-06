package com.offlinepay.offline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.offlinepay.offline.crypto.EcKeys;
import com.offlinepay.offline.protocol.OfflineVerifier;
import com.offlinepay.offline.protocol.PayerCertificate;
import com.offlinepay.offline.protocol.PaymentRequest;
import com.offlinepay.offline.protocol.PaymentToken;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.security.PublicKey;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks this server against the fixed test vectors in docs/test-vectors/protocol-v1.json.
 * The Flutter app runs the same checks against the same file, so if either side's byte
 * format drifts, a test fails instead of a payment.
 */
class ProtocolVectorsTest {

    private static final HexFormat HEX = HexFormat.of();
    private static JsonNode v;
    private static PublicKey bankKey;

    @BeforeAll
    static void load() throws Exception {
        v = new ObjectMapper().readTree(Path.of("docs/test-vectors/protocol-v1.json").toFile());
        bankKey = EcKeys.fromRaw(hex("keys", "bankPublicKeyRawHex"));
    }

    private static byte[] hex(String section, String field) {
        return HEX.parseHex(v.get(section).get(field).asText());
    }

    private static long num(String section, String field) {
        return Long.parseLong(v.get(section).get(field).asText());
    }

    private static String text(String section, String field) {
        return v.get(section).get(field).asText();
    }

    @Test
    void certificateBytesAreRebuiltExactlyFromTheFields() {
        PayerCertificate cert = new PayerCertificate(num("certificate", "serial"), num("certificate", "deviceId"),
                hex("keys", "payerPublicKeyRawHex"), num("certificate", "limitKobo"), num("certificate", "issuedAt"),
                num("certificate", "expiresAt"), text("certificate", "displayName"), hex("certificate", "bankSignatureHex"));
        assertArrayEquals(hex("certificate", "signedBytesHex"), cert.signedBytes());
        assertEquals(text("certificate", "base64url"), cert.toBase64Url());
        assertTrue(cert.isSignedBy(bankKey));
        assertEquals(cert, PayerCertificate.fromBase64Url(text("certificate", "base64url")));
    }

    @Test
    void requestBytesAreRebuiltExactlyFromTheFields() {
        PaymentRequest req = new PaymentRequest(num("request", "receiverDeviceId"), num("request", "amountKobo"),
                num("request", "nonce"), text("request", "receiverName"));
        assertArrayEquals(hex("request", "encodedHex"), req.encode());
        assertEquals(text("request", "base64url"), req.toBase64Url());
        assertEquals(req, PaymentRequest.fromBase64Url(text("request", "base64url")));
    }

    @Test
    void tokenDecodesVerifiesAndHasTheExpectedPaymentId() {
        PaymentToken token = PaymentToken.fromBase64Url(text("token", "base64url"));
        assertEquals(num("token", "payerDeviceId"), token.payerDeviceId());
        assertEquals(num("token", "receiverDeviceId"), token.receiverDeviceId());
        assertEquals(num("token", "amountKobo"), token.amountKobo());
        assertEquals(num("token", "counter"), token.counter());
        assertEquals(num("token", "timestamp"), token.timestamp());
        assertEquals(num("token", "nonce"), token.nonce());
        assertArrayEquals(hex("token", "headerHex"), token.headerBytes());
        assertArrayEquals(hex("token", "payerSignatureHex"), token.payerSignature());
        assertEquals(text("token", "paymentId"), token.paymentId());
        assertEquals(text("token", "base64url"), token.toBase64Url());

        PaymentRequest req = PaymentRequest.fromBase64Url(text("request", "base64url"));
        assertEquals(OfflineVerifier.Result.valueOf(text("token", "expectedOfflineResult")),
                OfflineVerifier.verify(token, req, bankKey, num("token", "verifyAt")));
    }

    @Test
    void tamperedTokenFailsThePayerSignatureCheck() {
        PaymentToken tampered = PaymentToken.fromBase64Url(text("tamperedToken", "base64url"));
        assertEquals(OfflineVerifier.Result.valueOf(text("tamperedToken", "expectedOfflineResult")),
                OfflineVerifier.verify(tampered, null, bankKey, num("token", "verifyAt")));
    }
}
