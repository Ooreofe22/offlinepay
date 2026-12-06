package com.offlinepay.offline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.offlinepay.ledger.LedgerService;
import com.offlinepay.model.User;
import com.offlinepay.offline.model.PaymentStatus;
import com.offlinepay.offline.repository.OfflinePaymentRepository;
import com.offlinepay.offline.service.OfflineWalletService;
import com.offlinepay.offline.service.ReleaseService;
import com.offlinepay.offline.service.SettlementResult;
import com.offlinepay.offline.service.SettlementService;
import com.offlinepay.repository.UserRepository;
import com.offlinepay.security.JwtService;
import com.offlinepay.support.MutableClock;
import com.offlinepay.support.PhoneSimulator;
import com.offlinepay.support.TestAccounts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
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

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * C: payments the payer signed but the seller never confirmed (DESIGN_DECISIONS.md section 2).
 * Signed -> On hold -> Settled (the seller claims it) or Released (nobody did by the deadline).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UnclaimedPaymentsTest {

    @Autowired SettlementService settlement;
    @Autowired OfflineWalletService wallet;
    @Autowired ReleaseService releases;
    @Autowired UserRepository users;
    @Autowired OfflinePaymentRepository payments;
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

    private Person person(String name, String loadNaira) {
        User u = TestAccounts.create(name, 5_000_000, users, ledger, tx);
        PhoneSimulator phone = new PhoneSimulator(name);
        phone.setDeviceId(wallet.registerDevice(u.getId(), phone.publicKeyX509(), name + "'s phone").getId());
        if (loadNaira != null) phone.setCertificate(wallet.load(u.getId(), new BigDecimal(loadNaira)).certificate());
        return new Person(u, phone);
    }

    private long main(Person p) {
        return users.findById(p.id()).orElseThrow().getBalanceKobo();
    }

    private PaymentStatus status(String paymentId) {
        return payments.findByPaymentId(paymentId).orElseThrow().getStatus();
    }

    private JsonNode sync(Person p, List<String> tokens, List<String> unconfirmed) throws Exception {
        String body = json.writeValueAsString(Map.of("tokens", tokens, "unconfirmed", unconfirmed));
        return json.readTree(mvc.perform(post("/offline/sync").header("Authorization", "Bearer " + jwt.issueAccessToken(p.user()))
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse().getContentAsString());
    }

    @Test
    void anUnconfirmedPaymentIsHeldThenPaidWhenTheSellerClaimsIt() throws Exception {
        Person ada = person("Ada", "10000");
        Person bayo = person("Bayo", null);
        String token = ada.phone().pay(bayo.phone().requestPayment(300_000)).toBase64Url();

        JsonNode adaSync = sync(ada, List.of(), List.of(token));
        assertEquals(1, adaSync.path("onHold").asInt());
        String paymentId = adaSync.path("unconfirmedResults").get(0).path("paymentId").asText();
        assertEquals(PaymentStatus.ON_HOLD, status(paymentId));
        assertEquals(5_000_000, main(bayo), "nothing paid until the seller claims it");

        JsonNode bayoSync = sync(bayo, List.of(token), List.of());
        assertEquals(1, bayoSync.path("settled").asInt());
        assertEquals(PaymentStatus.SETTLED, status(paymentId));
        assertEquals(5_300_000, main(bayo));
        assertEquals(700_000, wallet.currentDevice(ada.id()).getReservedKobo());   // the ₦3,000 left Ada's reserve once
        assertTrue(ledger.reconcile().balanced(), () -> ledger.reconcile().problems().toString());
    }

    @Test
    void nobodyClaimsIt_soItGoesBackToThePayerAtTheirNextSyncAfterTheDeadline() throws Exception {
        Person ada = person("Ada", "10000");
        Person bayo = person("Bayo", null);
        String token = ada.phone().pay(bayo.phone().requestPayment(300_000)).toBase64Url();
        String paymentId = sync(ada, List.of(), List.of(token)).path("unconfirmedResults").get(0).path("paymentId").asText();
        long adaMainBefore = main(ada);

        clock.advance(Duration.ofDays(7).plusHours(23));      // still inside the grace: nothing happens
        assertEquals(0, sync(ada, List.of(), List.of()).path("releasedToYou").asInt());

        clock.advance(Duration.ofHours(2));                    // past certificate expiry + 24 hours
        assertEquals(1, sync(ada, List.of(), List.of()).path("releasedToYou").asInt());
        assertEquals(PaymentStatus.RELEASED, status(paymentId));
        assertEquals(adaMainBefore + 300_000, main(ada));

        // the seller turns up too late: refused, nothing moves
        SettlementResult late = settlement.settle(token, bayo.id());
        assertEquals("SETTLEMENT_DEADLINE_PASSED", String.valueOf(late.rejectionReason()));
        assertEquals(5_000_000, main(bayo));
        assertTrue(ledger.reconcile().balanced(), () -> ledger.reconcile().problems().toString());
    }

    @Test
    void theScheduledJobReleasesItEvenIfThePayerNeverSyncsAgain() throws Exception {
        Person ada = person("Ada", "10000");
        Person bayo = person("Bayo", null);
        String token = ada.phone().pay(bayo.phone().requestPayment(200_000)).toBase64Url();
        String paymentId = sync(ada, List.of(), List.of(token)).path("unconfirmedResults").get(0).path("paymentId").asText();

        clock.advance(Duration.ofDays(9));
        releases.releaseUnclaimed();
        assertEquals(PaymentStatus.RELEASED, status(paymentId));
    }

    @Test
    void onlyThePayerCanPutAPaymentOnHold() {
        Person ada = person("Ada", "10000");
        Person bayo = person("Bayo", null);
        String token = ada.phone().pay(bayo.phone().requestPayment(100_000)).toBase64Url();
        SettlementResult r = settlement.holdUnconfirmed(token, bayo.id());
        assertEquals("NOT_A_PARTY", String.valueOf(r.rejectionReason()));
    }

    @Test
    void reportingTheSamePaymentTwiceHoldsItOnce() {
        Person ada = person("Ada", "10000");
        Person bayo = person("Bayo", null);
        String token = ada.phone().pay(bayo.phone().requestPayment(100_000)).toBase64Url();
        assertEquals(SettlementResult.Status.ON_HOLD, settlement.holdUnconfirmed(token, ada.id()).status());
        assertEquals(SettlementResult.Status.ON_HOLD, settlement.holdUnconfirmed(token, ada.id()).status());
        assertEquals(900_000, wallet.currentDevice(ada.id()).getReservedKobo());
    }
}
