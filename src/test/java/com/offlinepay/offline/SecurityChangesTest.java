package com.offlinepay.offline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.offlinepay.exception.ApiException;
import com.offlinepay.exception.ErrorCode;
import com.offlinepay.ledger.LedgerService;
import com.offlinepay.model.User;
import com.offlinepay.offline.crypto.EcKeys;
import com.offlinepay.offline.model.DeviceStatus;
import com.offlinepay.offline.model.FraudFlag;
import com.offlinepay.offline.model.HardwareLevel;
import com.offlinepay.offline.repository.DeviceRepository;
import com.offlinepay.offline.service.*;
import com.offlinepay.repository.UserRepository;
import com.offlinepay.security.JwtService;
import com.offlinepay.support.AttestationChains;
import com.offlinepay.support.MutableClock;
import com.offlinepay.support.PhoneSimulator;
import com.offlinepay.support.TestAccounts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** The five backend changes (B1-B5), each beyond what its attack test covers. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SecurityChangesTest {

    @Autowired SettlementService settlement;
    @Autowired OfflineWalletService wallet;
    @Autowired ReleaseService releases;
    @Autowired UserRepository users;
    @Autowired DeviceRepository devices;
    @Autowired LedgerService ledger;
    @Autowired TransactionTemplate tx;
    @Autowired JwtService jwt;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired MutableClock clock;

    @AfterEach
    void resetClock() {
        clock.reset();
    }

    private record Person(User user, PhoneSimulator phone) {
        String id() {
            return user.getId();
        }
    }

    private Person person(String name, long startKobo, String loadNaira) {
        User u = TestAccounts.create(name, startKobo, users, ledger, tx);
        PhoneSimulator phone = new PhoneSimulator(name);
        phone.setDeviceId(wallet.registerDevice(u.getId(), phone.publicKeyX509(), name + "'s phone").getId());
        if (loadNaira != null) phone.setCertificate(wallet.load(u.getId(), new BigDecimal(loadNaira)).certificate());
        return new Person(u, phone);
    }

    private Person person(String name, String loadNaira) {
        return person(name, 5_000_000, loadNaira);
    }

    private User fresh(Person p) {
        return users.findById(p.id()).orElseThrow();
    }

    private static void assertRefused(ErrorCode expected, Executable action) {
        assertEquals(expected, assertThrows(ApiException.class, action).code());
    }

    private JsonNode sync(Person p, List<String> tokens) throws Exception {
        String body = json.writeValueAsString(Map.of("tokens", tokens));
        return json.readTree(mvc.perform(post("/offline/sync").header("Authorization", "Bearer " + jwt.issueAccessToken(p.user()))
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse().getContentAsString());
    }

    // ---------------- B1: settlement deadline ----------------

    @Test
    void b1_aPaymentAlreadySettledCanBeReUploadedAfterTheDeadline() {
        Person ada = person("Ada", "10000");
        Person bayo = person("Bayo", null);
        String token = ada.phone().pay(bayo.phone().requestPayment(100_000)).toBase64Url();
        assertEquals(SettlementResult.Status.SETTLED, settlement.settle(token, bayo.id()).status());

        clock.advance(Duration.ofDays(9)); // certificate (7 days) + grace (24h) are over
        assertEquals(SettlementResult.Status.ALREADY_SETTLED, settlement.settle(token, ada.id()).status());
    }

    @Test
    void b1_aNewPaymentJustInsideTheGraceIsStillPaid() {
        Person ada = person("Ada", "10000");
        Person bayo = person("Bayo", null);
        String token = ada.phone().pay(bayo.phone().requestPayment(100_000)).toBase64Url();

        clock.advance(Duration.ofDays(7).plusHours(23)); // past expiry, inside the 24h grace
        assertEquals(SettlementResult.Status.SETTLED, settlement.settle(token, bayo.id()).status());
    }

    // ---------------- B2: revocation ----------------

    @Test
    void b2_freezingRevokesTheCertificateAndEverySyncListsIt() throws Exception {
        Person ada = person("Ada", "10000");
        Person bayo = person("Bayo", null);
        long serial = ada.phone().certificate().serial();

        mvc.perform(post("/offline/devices/" + ada.phone().deviceId() + "/freeze")
                .header("Authorization", "Bearer " + jwt.issueAccessToken(ada.user())));

        JsonNode response = sync(bayo, List.of());
        List<String> listed = response.path("revokedCertificates").findValuesAsText("serial");
        assertTrue(listed.contains(String.valueOf(serial)), "revocation list " + listed);
        assertNotNull(fresh(bayo).getLastSyncAt());
        assertEquals(DeviceStatus.FROZEN, devices.findById(ada.phone().deviceId()).orElseThrow().getStatus());
    }

    @Test
    void b2_stolenPhonePayingASellerWhoHasNotSyncedIsPaidByTheBankAndTheOwnerIsRefunded() throws Exception {
        Person ada = person("Ada", "10000");   // reserve ₦10,000, main ₦40,000
        Person bayo = person("Bayo", null);    // has NOT synced since the theft
        mvc.perform(post("/offline/devices/" + ada.phone().deviceId() + "/freeze")
                .header("Authorization", "Bearer " + jwt.issueAccessToken(ada.user())));

        // the thief spends the whole reserve, then a tampered app goes ₦5,000 beyond it
        SettlementResult first = settlement.settle(ada.phone().pay(bayo.phone().requestPayment(1_000_000)).toBase64Url(), bayo.id());
        SettlementResult second = settlement.settle(ada.phone().pay(bayo.phone().requestPayment(500_000)).toBase64Url(), bayo.id());

        assertEquals(SettlementResult.Status.SETTLED, first.status());
        assertEquals(FraudFlag.OVERSPEND, second.fraudFlag());
        assertEquals(5_000_000 + 1_000_000, fresh(bayo).getBalanceKobo());     // seller paid for the clean payment
        assertEquals(500_000, fresh(bayo).getHeldKobo());                       // the overspend is paid but held
        assertEquals(5_000_000, fresh(ada).getBalanceKobo());                   // owner: ₦40,000 + ₦10,000 refund, not charged the ₦5,000
        assertTrue(ledger.reconcile().balanced(), () -> ledger.reconcile().problems().toString());
    }

    @Test
    void b2_fraudFreezeRevokesToo_soTheNextSellerIsProtected() throws Exception {
        Person cheat = person("Tunde", "10000");
        Person bayo = person("Bayo", null);
        Person chidi = person("Chidi", null);
        settlement.settle(cheat.phone().payWithCounter(bayo.phone().requestPayment(600_000), 0).toBase64Url(), bayo.id());
        settlement.settle(cheat.phone().payWithCounter(bayo.phone().requestPayment(600_000), 0).toBase64Url(), bayo.id());

        sync(chidi, List.of()); // Chidi's phone now has the list
        SettlementResult r = settlement.settle(cheat.phone().pay(chidi.phone().requestPayment(100_000)).toBase64Url(), chidi.id());
        assertEquals("CERTIFICATE_REVOKED", String.valueOf(r.rejectionReason()));
    }

    @Test
    void b2_ownerCannotFreezeSomeoneElsesPhone() {
        Person ada = person("Ada", null);
        Person eve = person("Eve", null);
        assertRefused(ErrorCode.FORBIDDEN, () -> wallet.freezeOwnDevice(eve.id(), ada.phone().deviceId()));
    }

    // ---------------- B3: holding flagged money ----------------

    @Test
    void b3_heldMoneyIsReleasedAfter48Hours() {
        Person cheat = person("Tunde", "10000");
        Person kemi = person("Kemi", 0, null);
        settlement.settle(cheat.phone().payWithCounter(kemi.phone().requestPayment(600_000), 0).toBase64Url(), kemi.id());
        settlement.settle(cheat.phone().payWithCounter(kemi.phone().requestPayment(600_000), 0).toBase64Url(), kemi.id());
        assertEquals(600_000, fresh(kemi).getHeldKobo());

        clock.advance(Duration.ofHours(47));
        releases.releaseHeldCredits();
        assertEquals(600_000, fresh(kemi).getHeldKobo(), "still held before 48 hours");

        clock.advance(Duration.ofHours(2));
        releases.releaseHeldCredits();
        assertEquals(0, fresh(kemi).getHeldKobo());
        assertEquals(1_200_000, fresh(kemi).getBalanceKobo());
        assertTrue(ledger.reconcile().balanced());
    }

    @Test
    void b3_anAccountPaidByTwoFrozenDevicesIsReviewedAndKeepsItsHeldMoney() {
        Person kemi = person("Kemi", 0, null);
        for (String name : List.of("Tunde", "Sola")) {
            Person cheat = person(name, "10000");
            settlement.settle(cheat.phone().payWithCounter(kemi.phone().requestPayment(300_000), 0).toBase64Url(), kemi.id());
            settlement.settle(cheat.phone().payWithCounter(kemi.phone().requestPayment(300_000), 0).toBase64Url(), kemi.id());
        }
        assertTrue(fresh(kemi).isUnderReview(), "paid by two frozen devices");

        clock.advance(Duration.ofHours(49));
        releases.releaseHeldCredits();
        assertEquals(600_000, fresh(kemi).getHeldKobo(), "under review: held money stays held");

        releases.clearReview(kemi.id());
        releases.releaseHeldCredits();
        assertEquals(0, fresh(kemi).getHeldKobo());
    }

    // ---------------- B4: hardware level ----------------

    private Person attested(String name, int level, boolean locked, int bootState) throws Exception {
        User u = TestAccounts.create(name, 5_000_000, users, ledger, tx);
        PhoneSimulator phone = new PhoneSimulator(name);
        var chain = AttestationChains.chain(EcKeys.fromRaw(phone.publicKeyRaw()), level, locked, bootState,
                wallet.attestationChallenge(u.getId()));
        phone.setDeviceId(wallet.registerDevice(u.getId(), phone.publicKeyX509(), "phone",
                new AttestationService.Evidence("android", chain)).getId());
        return new Person(u, phone);
    }

    private HardwareLevel level(Person p) {
        return devices.findById(p.phone().deviceId()).orElseThrow().getHardwareLevel();
    }

    @Test
    void b4_limitsFollowTheHardwareLevel() throws Exception {
        Person strong = attested("Strong", AttestationChains.STRONGBOX, true, 0);
        Person tee = attested("Tee", AttestationChains.TEE, true, 0);
        Person soft = attested("Soft", AttestationChains.SOFTWARE, true, 0);
        Person rooted = attested("Rooted", AttestationChains.TEE, false, 2);

        assertEquals(HardwareLevel.STRONGBOX, level(strong));
        assertEquals(HardwareLevel.TEE, level(tee));
        assertEquals(HardwareLevel.SOFTWARE, level(soft));
        assertEquals(HardwareLevel.SOFTWARE, level(rooted));

        wallet.load(strong.id(), new BigDecimal("20000"));
        wallet.load(tee.id(), new BigDecimal("10000"));
        assertRefused(ErrorCode.WALLET_LIMIT_EXCEEDED, () -> wallet.load(tee.id(), new BigDecimal("1")));
        assertRefused(ErrorCode.DEVICE_NOT_TRUSTED, () -> wallet.load(soft.id(), new BigDecimal("100")));
        assertRefused(ErrorCode.DEVICE_NOT_TRUSTED, () -> wallet.load(rooted.id(), new BigDecimal("100")));
    }

    @Test
    void b4_forgedOrBorrowedAttestationIsRefused() throws Exception {
        User u = TestAccounts.create("Mallory", 0, users, ledger, tx);
        PhoneSimulator phone = new PhoneSimulator("Mallory");
        PhoneSimulator other = new PhoneSimulator("Victim");
        String challenge = wallet.attestationChallenge(u.getId());

        var unknownRoot = AttestationChains.chainFromUnknownRoot(EcKeys.fromRaw(phone.publicKeyRaw()), challenge);
        var otherKey = AttestationChains.chain(EcKeys.fromRaw(other.publicKeyRaw()), AttestationChains.STRONGBOX, true, 0, challenge);
        var otherUsersChallenge = AttestationChains.chain(EcKeys.fromRaw(phone.publicKeyRaw()), AttestationChains.STRONGBOX, true, 0,
                wallet.attestationChallenge(UUID.randomUUID().toString()));

        for (var chain : List.of(unknownRoot, otherKey, otherUsersChallenge)) {
            assertRefused(ErrorCode.INVALID_ATTESTATION, () -> wallet.registerDevice(u.getId(), phone.publicKeyX509(), "phone",
                    new AttestationService.Evidence("android", chain)));
        }

        String staleChallenge = wallet.attestationChallenge(u.getId());
        clock.advance(Duration.ofMinutes(11));
        var stale = AttestationChains.chain(EcKeys.fromRaw(phone.publicKeyRaw()), AttestationChains.STRONGBOX, true, 0, staleChallenge);
        assertRefused(ErrorCode.INVALID_ATTESTATION, () -> wallet.registerDevice(u.getId(), phone.publicKeyX509(), "phone",
                new AttestationService.Evidence("android", stale)));
    }

    @Test
    void b4_theGoogleRootsAreLoaded() throws Exception {
        // google-roots.pem must parse; the server refuses to start otherwise. A chain to them can't be faked here.
        assertTrue(new String(getClass().getResourceAsStream("/attestation/google-roots.pem").readAllBytes()).contains("BEGIN CERTIFICATE"));
    }

    // ---------------- B5: request limits ----------------

    @Test
    void b5_loginCodeEndpointsAreLimitedPerAddressWithRetryAfter() throws Exception {
        int status = 0;
        String retryAfter = null;
        for (int i = 0; i < 40 && status != 429; i++) {
            var res = mvc.perform(post("/auth/login/request-otp").with(r -> { r.setRemoteAddr("10.55.0.1"); return r; })
                    .contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"nobody-" + i + "@test.ng\"}")).andReturn().getResponse();
            status = res.getStatus();
            retryAfter = res.getHeader("Retry-After");
        }
        assertEquals(429, status);
        assertNotNull(retryAfter);
        // a different address is not affected
        int other = mvc.perform(post("/auth/login/request-otp").with(r -> { r.setRemoteAddr("10.55.0.2"); return r; })
                .contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"nobody@test.ng\"}")).andReturn().getResponse().getStatus();
        assertNotEquals(429, other);
    }
}
