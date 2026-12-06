package com.offlinepay.support;

import com.offlinepay.offline.crypto.EcKeys;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Date;
import java.util.Map;

/**
 * A test-only attestation root, generated in memory once per test run, so tests can build
 * attestation chains the server accepts without any private key being committed to the repo.
 * Registered in src/test/resources/META-INF/spring.factories, it runs before every test context
 * starts and adds this root to offline.attestation.trusted-roots. Production never sees it.
 */
public class TestAttestationRoot implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    static final KeyPair KEYS = EcKeys.generateKeyPair();
    static final X509Certificate CERT = selfSigned();
    private static final Path PEM = writePem();

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("testAttestationRoot", Map.of(
                "offline.attestation.trusted-roots", "classpath:attestation/google-roots.pem,file:" + PEM.toAbsolutePath())));
    }

    private static X509Certificate selfSigned() {
        try {
            X500Name name = new X500Name("CN=Owo TEST attestation root - never trust in production");
            var builder = new JcaX509v3CertificateBuilder(name, BigInteger.ONE, Date.from(Instant.now().minus(1, ChronoUnit.DAYS)),
                    Date.from(Instant.now().plus(3650, ChronoUnit.DAYS)), name, KEYS.getPublic());
            return new JcaX509CertificateConverter().getCertificate(
                    builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(KEYS.getPrivate())));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path writePem() {
        try {
            Path file = Files.createTempFile("owo-test-attestation-root", ".pem");
            file.toFile().deleteOnExit();
            Files.writeString(file, "-----BEGIN CERTIFICATE-----\n"
                    + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(CERT.getEncoded())
                    + "\n-----END CERTIFICATE-----\n");
            return file;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
