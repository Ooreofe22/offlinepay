package com.offlinepay.support;

import com.offlinepay.offline.crypto.EcKeys;
import org.bouncycastle.asn1.*;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Date;
import java.util.List;

/**
 * Builds Android-style key attestation chains for tests, signed by the test-only root in
 * src/test/resources/attestation (trusted only under the test profile). Real phones produce
 * the same structure, signed up to Google's roots.
 */
public final class AttestationChains {

    public static final int SOFTWARE = 0, TEE = 1, STRONGBOX = 2;
    private static final String OID = "1.3.6.1.4.1.11129.2.1.17";

    private AttestationChains() {}

    /** The base64 DER chain [leaf, root] attesting this phone's key. */
    public static List<String> chain(PublicKey phoneKey, int securityLevel, boolean locked, int bootState,
                                     String base64UrlChallenge) throws Exception {
        PrivateKey rootKey = loadRootKey();
        X509Certificate root = loadRoot();
        return List.of(b64(leaf(phoneKey, securityLevel, locked, bootState, base64UrlChallenge, rootKey, root.getSubjectX500Principal().getName())),
                b64(root));
    }

    /** A well-formed chain whose root is NOT trusted by the server. */
    public static List<String> chainFromUnknownRoot(PublicKey phoneKey, String base64UrlChallenge) throws Exception {
        KeyPair fakeRoot = EcKeys.generateKeyPair();
        X509Certificate root = selfSigned(fakeRoot);
        return List.of(b64(leaf(phoneKey, STRONGBOX, true, 0, base64UrlChallenge, fakeRoot.getPrivate(),
                root.getSubjectX500Principal().getName())), b64(root));
    }

    private static X509Certificate leaf(PublicKey phoneKey, int level, boolean locked, int bootState, String challenge,
                                        PrivateKey issuerKey, String issuerName) throws Exception {
        ASN1EncodableVector rootOfTrust = new ASN1EncodableVector();
        rootOfTrust.add(new DEROctetString(new byte[32]));
        rootOfTrust.add(ASN1Boolean.getInstance(locked));
        rootOfTrust.add(new ASN1Enumerated(bootState));

        ASN1EncodableVector hardwareEnforced = new ASN1EncodableVector();
        hardwareEnforced.add(new DERTaggedObject(true, 704, new DERSequence(rootOfTrust)));

        ASN1EncodableVector kd = new ASN1EncodableVector();
        kd.add(new ASN1Integer(300));                                   // attestationVersion
        kd.add(new ASN1Enumerated(level));                              // attestationSecurityLevel
        kd.add(new ASN1Integer(300));                                   // keyMintVersion
        kd.add(new ASN1Enumerated(level));                              // keyMintSecurityLevel
        kd.add(new DEROctetString(Base64.getUrlDecoder().decode(challenge)));
        kd.add(new DEROctetString(new byte[0]));                        // uniqueId
        kd.add(new DERSequence());                                      // softwareEnforced
        kd.add(new DERSequence(hardwareEnforced));                      // hardwareEnforced

        var builder = new JcaX509v3CertificateBuilder(new X500Name(issuerName), BigInteger.ONE,
                Date.from(Instant.now().minus(1, ChronoUnit.DAYS)), Date.from(Instant.now().plus(365, ChronoUnit.DAYS)),
                new X500Name("CN=Android Keystore Key"), phoneKey);
        builder.addExtension(new ASN1ObjectIdentifier(OID), false, new DERSequence(kd));
        return new JcaX509CertificateConverter().getCertificate(builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(issuerKey)));
    }

    private static X509Certificate selfSigned(KeyPair kp) throws Exception {
        X500Name name = new X500Name("CN=Not Google");
        var builder = new JcaX509v3CertificateBuilder(name, BigInteger.TWO, Date.from(Instant.now().minus(1, ChronoUnit.DAYS)),
                Date.from(Instant.now().plus(365, ChronoUnit.DAYS)), name, kp.getPublic());
        return new JcaX509CertificateConverter().getCertificate(builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(kp.getPrivate())));
    }

    private static X509Certificate loadRoot() throws Exception {
        try (var in = Files.newInputStream(Path.of("src/test/resources/attestation/test-root.pem"))) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }

    private static PrivateKey loadRootKey() throws Exception {
        String pem = Files.readString(Path.of("src/test/resources/attestation/test-root-key.pem"))
                .replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
    }

    private static String b64(X509Certificate c) throws Exception {
        return Base64.getEncoder().encodeToString(c.getEncoded());
    }
}
