package com.offlinepay.offline.service;

import com.offlinepay.exception.ApiException;
import com.offlinepay.exception.ErrorCode;
import com.offlinepay.offline.crypto.EcKeys;
import com.offlinepay.offline.model.HardwareLevel;
import org.bouncycastle.asn1.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.util.*;

/**
 * B4: works out where a phone keeps its signing key, from Android key attestation.
 *
 * When the Android app creates its key in the Keystore it can ask for an attestation: a certificate
 * chain, made by the phone's secure hardware and signed up to a Google root, that describes the key.
 * The server checks, in order:
 *   1. every certificate in the chain is signed by the next one;
 *   2. the chain ends at one of Google's attestation roots (compared by public key);
 *   3. the attested key is exactly the public key being registered;
 *   4. the attestation answers the challenge this server issued to this user in the last 10 minutes,
 *      so an old or borrowed attestation can't be replayed;
 *   5. the security level (Software, TEE or StrongBox) and the root of trust (bootloader locked,
 *      verified boot) recorded in the attestation extension.
 * Not done in this prototype: checking Google's attestation revocation list and certificate dates.
 *
 * iPhones: verifying Apple App Attest needs Apple's root and CBOR parsing, which this prototype
 * leaves out, so iPhones register as UNVERIFIED (offline limit set by offline.limits.unverified).
 */
@Service
public class AttestationService {

    private static final Logger log = LoggerFactory.getLogger(AttestationService.class);

    /** The Android key attestation extension. */
    static final String KEY_DESCRIPTION_OID = "1.3.6.1.4.1.11129.2.1.17";
    /** Tag of RootOfTrust inside an AuthorizationList. */
    private static final int ROOT_OF_TRUST_TAG = 704;
    private static final long CHALLENGE_LIFETIME_SECONDS = 10 * 60;

    private final List<PublicKey> trustedRoots = new ArrayList<>();
    private final byte[] challengeKey;
    private final Clock clock;

    public AttestationService(@Value("${offline.attestation.trusted-roots}") String rootLocations,
                              @Value("${jwt.secret}") String secret, Clock clock) throws Exception {
        this.challengeKey = ("attestation-challenge:" + secret).getBytes(StandardCharsets.UTF_8);
        this.clock = clock;
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        var resolver = new PathMatchingResourcePatternResolver();
        for (String location : rootLocations.split(",")) {
            for (Resource r : resolver.getResources(location.trim())) {
                try (InputStream in = r.getInputStream()) {
                    cf.generateCertificates(in).forEach(c -> trustedRoots.add(c.getPublicKey()));
                }
            }
        }
        log.info("Trusting {} attestation root certificate(s)", trustedRoots.size());
    }

    /**
     * A challenge the phone must put into its key attestation. It is not stored: it is the time it was
     * made plus an HMAC of (user, time) under a server secret, so the server can recompute and check it.
     */
    public String newChallenge(String userId) {
        long now = clock.instant().getEpochSecond();
        byte[] mac = hmac(userId, now);
        byte[] challenge = ByteBuffer.allocate(8 + mac.length).putLong(now).put(mac).array();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(challenge);
    }

    /** Evidence sent with POST /offline/devices. Android: platform "android" + the chain, leaf first, base64 DER. */
    public record Evidence(String platform, List<String> certificateChain) {}

    /** No evidence -> UNVERIFIED. Evidence that fails a check -> refused (a broken or forged attestation). */
    public HardwareLevel levelOf(String userId, byte[] registeredPublicKeyRaw, Evidence evidence) {
        if (evidence == null || evidence.platform() == null) return HardwareLevel.UNVERIFIED;
        if (evidence.platform().equalsIgnoreCase("ios")) return HardwareLevel.UNVERIFIED; // App Attest not verified yet
        if (!evidence.platform().equalsIgnoreCase("android")) {
            throw invalid("platform must be \"android\" or \"ios\"");
        }
        if (evidence.certificateChain() == null || evidence.certificateChain().size() < 2) {
            throw invalid("certificateChain must hold the whole chain, leaf first");
        }

        List<X509Certificate> chain = parseChain(evidence.certificateChain());

        // 1. each certificate is signed by the next one
        for (int i = 0; i < chain.size() - 1; i++) {
            try {
                chain.get(i).verify(chain.get(i + 1).getPublicKey());
            } catch (Exception e) {
                throw invalid("certificate " + i + " is not signed by certificate " + (i + 1));
            }
        }
        // 2. the chain ends at a trusted root
        X509Certificate root = chain.get(chain.size() - 1);
        boolean trusted = trustedRoots.stream().anyMatch(k -> MessageDigest.isEqual(k.getEncoded(), root.getPublicKey().getEncoded()));
        if (!trusted) throw invalid("the chain does not end at a Google attestation root");

        // 3. the attested key is the key being registered
        X509Certificate leaf = chain.get(0);
        if (!Arrays.equals(EcKeys.toRaw(leaf.getPublicKey()), registeredPublicKeyRaw)) {
            throw invalid("the attested key is not the key being registered");
        }

        KeyDescription kd = readKeyDescription(leaf);
        // 4. it answers a fresh challenge issued to this user
        checkChallenge(userId, kd.challenge());

        // 5. where the key lives, and whether the phone is rooted
        if (kd.securityLevel() == 0) return HardwareLevel.SOFTWARE;
        if (!kd.deviceLocked() || kd.verifiedBootState() != 0) return HardwareLevel.SOFTWARE; // unlocked or modified OS
        return kd.securityLevel() == 2 ? HardwareLevel.STRONGBOX : HardwareLevel.TEE;
    }

    // ---- reading the attestation extension ----

    /**
     * KeyDescription ::= SEQUENCE {
     *   attestationVersion INTEGER, attestationSecurityLevel ENUMERATED (0 Software, 1 TEE, 2 StrongBox),
     *   keyMintVersion INTEGER, keyMintSecurityLevel ENUMERATED, attestationChallenge OCTET STRING,
     *   uniqueId OCTET STRING, softwareEnforced AuthorizationList, hardwareEnforced AuthorizationList }
     */
    record KeyDescription(int securityLevel, byte[] challenge, boolean deviceLocked, int verifiedBootState) {}

    private KeyDescription readKeyDescription(X509Certificate leaf) {
        byte[] ext = leaf.getExtensionValue(KEY_DESCRIPTION_OID);
        if (ext == null) throw invalid("the leaf certificate has no key attestation extension");
        try {
            ASN1Sequence seq = ASN1Sequence.getInstance(ASN1OctetString.getInstance(ext).getOctets());
            int level = ASN1Enumerated.getInstance(seq.getObjectAt(1)).intValueExact();
            byte[] challenge = ASN1OctetString.getInstance(seq.getObjectAt(4)).getOctets();
            ASN1Sequence hardwareEnforced = ASN1Sequence.getInstance(seq.getObjectAt(7));
            boolean locked = false;
            int bootState = 3; // "failed" unless a root of trust says otherwise
            for (ASN1Encodable item : hardwareEnforced) {
                ASN1TaggedObject tagged = ASN1TaggedObject.getInstance(item);
                if (tagged.getTagNo() == ROOT_OF_TRUST_TAG) {
                    // RootOfTrust ::= SEQUENCE { verifiedBootKey OCTET STRING, deviceLocked BOOLEAN, verifiedBootState ENUMERATED, ... }
                    ASN1Sequence rot = ASN1Sequence.getInstance(tagged.getExplicitBaseObject());
                    locked = ASN1Boolean.getInstance(rot.getObjectAt(1)).isTrue();
                    bootState = ASN1Enumerated.getInstance(rot.getObjectAt(2)).intValueExact();
                }
            }
            return new KeyDescription(level, challenge, locked, bootState);
        } catch (RuntimeException e) {
            throw invalid("the key attestation extension could not be read");
        }
    }

    private void checkChallenge(String userId, byte[] challenge) {
        if (challenge.length != 8 + 32) throw invalid("the attestation challenge was not issued by this bank");
        ByteBuffer buf = ByteBuffer.wrap(challenge);
        long issuedAt = buf.getLong();
        byte[] mac = new byte[32];
        buf.get(mac);
        if (!MessageDigest.isEqual(mac, hmac(userId, issuedAt))) {
            throw invalid("the attestation challenge was not issued to this account");
        }
        long age = clock.instant().getEpochSecond() - issuedAt;
        if (age < 0 || age > CHALLENGE_LIFETIME_SECONDS) {
            throw invalid("the attestation challenge has expired - ask for a new one");
        }
    }

    private byte[] hmac(String userId, long issuedAt) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(challengeKey, "HmacSHA256"));
            mac.update(userId.getBytes(StandardCharsets.UTF_8));
            mac.update(ByteBuffer.allocate(8).putLong(issuedAt).array());
            return mac.doFinal();
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 not available", e);
        }
    }

    private static List<X509Certificate> parseChain(List<String> base64Chain) {
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            List<X509Certificate> chain = new ArrayList<>();
            for (String b64 : base64Chain) {
                chain.add((X509Certificate) cf.generateCertificate(new ByteArrayInputStream(Base64.getDecoder().decode(b64))));
            }
            return chain;
        } catch (Exception e) {
            throw invalid("certificateChain must be base64 DER X.509 certificates");
        }
    }

    private static ApiException invalid(String why) {
        return new ApiException(ErrorCode.INVALID_ATTESTATION, "Key attestation refused: " + why);
    }
}
