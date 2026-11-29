package com.offlinepay.offline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.offlinepay.exception.ApiException;
import com.offlinepay.exception.ErrorCode;
import com.offlinepay.ledger.LedgerAccount;
import com.offlinepay.ledger.LedgerEntry;
import com.offlinepay.ledger.LedgerService;
import com.offlinepay.model.User;
import com.offlinepay.offline.crypto.EcKeys;
import com.offlinepay.offline.model.DeviceStatus;
import com.offlinepay.offline.model.FraudFlag;
import com.offlinepay.offline.protocol.PayerCertificate;
import com.offlinepay.offline.protocol.PaymentToken;
import com.offlinepay.offline.repository.DeviceRepository;
import com.offlinepay.offline.service.BankKeyService;
import com.offlinepay.offline.service.OfflineWalletService;
import com.offlinepay.offline.service.SettlementResult;
import com.offlinepay.offline.service.SettlementService;
import com.offlinepay.offline.service.TestBank;
import com.offlinepay.repository.UserRepository;
import com.offlinepay.security.JwtService;
import com.offlinepay.support.Attack;
import com.offlinepay.support.AttackReport;
import com.offlinepay.support.PhoneSimulator;
import com.offlinepay.support.TestAccounts;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * The 19 attacks of docs/SECURITY_TEST_PLAN.md, one test each, named attackNN_....
 * Each fires the attack at SettlementService or at the HTTP API and checks two things:
 * the defence's answer, and that no money moved where none should.
 *
 * Every test asserts the SECURE outcome. A failing test therefore means "this attack gets
 * through"; AttackReport turns the run into the results table for Chapter 4.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(AttackReport.class)
class AttackTest {

    @Autowired SettlementService settlement;
    @Autowired OfflineWalletService wallet;
    @Autowired BankKeyService bank;
    @Autowired UserRepository users;
    @Autowired DeviceRepository devices;
    @Autowired LedgerService ledger;
    @Autowired TransactionTemplate tx;
    @Autowired JwtService jwt;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Value("${jwt.secret}") String jwtSecret;
    @Value("${admin.api-key}") String adminKey;

    private String testName;

    @BeforeEach
    void name(TestInfo info) {
        testName = info.getTestMethod().orElseThrow().getName();
    }

    private void saw(String what) {
        AttackReport.observed(testName, what);
    }

    // ---------- people, phones and money ----------

    private record Person(User user, PhoneSimulator phone) {
        String id() {
            return user.getId();
        }
    }

    private Person person(String name, long startKobo, String loadNaira) {
        User u = TestAccounts.create(name, startKobo, users, ledger, tx);
        PhoneSimulator phone = new PhoneSimulator(name);
        phone.setDeviceId(wallet.registerDevice(u.getId(), phone.publicKeyX509(), name + "'s phone").getId());
        if (loadNaira != null) {
            phone.setCertificate(wallet.load(u.getId(), new BigDecimal(loadNaira)).certificate());
        }
        return new Person(u, phone);
    }

    private Person person(String name, String loadNaira) {
        return person(name, 5_000_000, loadNaira);
    }

    private long main(Person p) {
        return users.findById(p.id()).orElseThrow().getBalanceKobo();
    }

    private long reserve(Person p) {
        return devices.findById(p.phone().deviceId()).orElseThrow().getReservedKobo();
    }

    /** All money a person holds online: main balance plus anything the bank is holding for them. */
    private long online(Person p) {
        return ledger.statement(p.id()).stream()
                .filter(e -> e.getAccount() != LedgerAccount.DEVICE_RESERVE)
                .mapToLong(LedgerEntry::getAmountKobo).sum();
    }

    /** Main balance and reserve of each person, to prove an attack moved nothing. */
    private Map<String, List<Long>> money(Person... people) {
        Map<String, List<Long>> m = new LinkedHashMap<>();
        for (Person p : people) m.put(p.user().getDisplayName(), List.of(online(p), reserve(p)));
        return m;
    }

    private static String reason(SettlementResult r) {
        return r.status() == SettlementResult.Status.REJECTED ? String.valueOf(r.rejectionReason()) : r.status().name();
    }

    private static String naira(long kobo) {
        return "₦" + BigDecimal.valueOf(kobo, 2).toPlainString();
    }

    // ---------- HTTP helpers ----------

    private String bearer(Person p) {
        return "Bearer " + jwt.issueAccessToken(p.user());
    }

    private MockHttpServletRequestBuilder from(MockHttpServletRequestBuilder r, String ip) {
        return r.with(req -> {
            req.setRemoteAddr(ip);
            return req;
        });
    }

    private JsonNode sync(Person p, String... tokens) throws Exception {
        String body = json.writeValueAsString(Map.of("tokens", List.of(tokens)));
        var res = mvc.perform(post("/offline/sync").header("Authorization", bearer(p))
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
        return json.readTree(res.getContentAsString().isEmpty() ? "{}" : res.getContentAsString());
    }

    // =====================================================================
    // A. Forgery and replay
    // =====================================================================

    @Test
    @Attack(number = 1, name = "Fake bank certificate", stride = "Spoofing", expected = "`FORGED_CERTIFICATE`, no money moved")
    void attack01_fakeBankCertificate() {
        Person mallory = person("Mallory", null);
        Person bayo = person("Bayo", null);
        var fakeBank = EcKeys.generateKeyPair();
        long now = System.currentTimeMillis() / 1000;
        mallory.phone().setCertificate(PayerCertificate.issue(1, mallory.phone().deviceId(), mallory.phone().publicKeyRaw(),
                2_000_000, now, now + 86_400, "Mallory", fakeBank.getPrivate()));
        var before = money(mallory, bayo);

        SettlementResult r = settlement.settle(mallory.phone().pay(bayo.phone().requestPayment(1_000_000)).toBase64Url(), bayo.id());

        saw(reason(r) + (money(mallory, bayo).equals(before) ? ", no money moved" : ", MONEY MOVED"));
        assertEquals("FORGED_CERTIFICATE", reason(r));
        assertEquals(before, money(mallory, bayo));
    }

    @Test
    @Attack(number = 2, name = "Change the amount after signing", stride = "Tampering", expected = "`TAMPERED_TOKEN`, no money moved")
    void attack02_changeAmountAfterSigning() {
        Person ada = person("Ada", "10000");
        Person bayo = person("Bayo", null);
        PaymentToken t = ada.phone().pay(bayo.phone().requestPayment(100_000));
        PaymentToken edited = new PaymentToken(t.payerDeviceId(), t.receiverDeviceId(), 900_000, t.counter(),
                t.timestamp(), t.nonce(), t.certificate(), t.payerSignature());
        var before = money(ada, bayo);

        SettlementResult r = settlement.settle(edited.toBase64Url(), bayo.id());

        saw(reason(r) + (money(ada, bayo).equals(before) ? ", no money moved" : ", MONEY MOVED"));
        assertEquals("TAMPERED_TOKEN", reason(r));
        assertEquals(before, money(ada, bayo));
    }

    @Test
    @Attack(number = 3, name = "Change who gets paid", stride = "Tampering", expected = "`TAMPERED_TOKEN`, no money moved")
    void attack03_changeWhoGetsPaid() {
        Person ada = person("Ada", "10000");
        Person bayo = person("Bayo", null);
        Person chidi = person("Chidi", null);
        PaymentToken t = ada.phone().pay(bayo.phone().requestPayment(100_000));
        PaymentToken redirected = new PaymentToken(t.payerDeviceId(), chidi.phone().deviceId(), t.amountKobo(), t.counter(),
                t.timestamp(), t.nonce(), t.certificate(), t.payerSignature());
        var before = money(ada, bayo, chidi);

        SettlementResult r = settlement.settle(redirected.toBase64Url(), chidi.id());

        saw(reason(r) + (money(ada, bayo, chidi).equals(before) ? ", no money moved" : ", MONEY MOVED"));
        assertEquals("TAMPERED_TOKEN", reason(r));
        assertEquals(before, money(ada, bayo, chidi));
    }

    @Test
    @Attack(number = 4, name = "Borrowed certificate", stride = "Spoofing",
            expected = "`CERTIFICATE_DEVICE_MISMATCH` or `TAMPERED_TOKEN`, no money moved")
    void attack04_borrowedCertificate() {
        Person ada = person("Ada", "10000");      // the certificate's real owner
        Person mallory = person("Mallory", null); // signs with her own key
        Person bayo = person("Bayo", null);
        var before = money(ada, mallory, bayo);
        var request = bayo.phone().requestPayment(500_000);

        // (a) Mallory's device ID in the token, Ada's certificate attached
        PaymentToken a = PaymentToken.sign(request, ada.phone().certificate(), 0, System.currentTimeMillis() / 1000,
                EcKeys.generateKeyPair().getPrivate());
        PaymentToken claimsMallory = new PaymentToken(mallory.phone().deviceId(), a.receiverDeviceId(), a.amountKobo(),
                a.counter(), a.timestamp(), a.nonce(), a.certificate(), a.payerSignature());
        SettlementResult r1 = settlement.settle(claimsMallory.toBase64Url(), bayo.id());
        // (b) Ada's device ID and certificate, but signed with Mallory's key
        SettlementResult r2 = settlement.settle(a.toBase64Url(), bayo.id());

        saw(reason(r1) + " / " + reason(r2) + (money(ada, mallory, bayo).equals(before) ? ", no money moved" : ", MONEY MOVED"));
        assertEquals("CERTIFICATE_DEVICE_MISMATCH", reason(r1));
        assertEquals("TAMPERED_TOKEN", reason(r2));
        assertEquals(before, money(ada, mallory, bayo));
    }

    @Test
    @Attack(number = 5, name = "Over the limit", stride = "Elevation of privilege", expected = "`OVER_CERTIFICATE_LIMIT`, no money moved")
    void attack05_overTheLimit() {
        Person ada = person("Ada", "20000");
        Person bayo = person("Bayo", null);
        var before = money(ada, bayo);

        SettlementResult r = settlement.settle(ada.phone().pay(bayo.phone().requestPayment(2_500_000)).toBase64Url(), bayo.id());

        saw(reason(r) + " (₦25,000 on a ₦20,000 certificate)" + (money(ada, bayo).equals(before) ? ", no money moved" : ", MONEY MOVED"));
        assertEquals("OVER_CERTIFICATE_LIMIT", reason(r));
        assertEquals(before, money(ada, bayo));
    }

    @Test
    @Attack(number = 6, name = "Replay", stride = "Repudiation", expected = "`ALREADY_SETTLED`; money moves once")
    void attack06_replayIsIdempotent() {
        Person ada = person("Ada", "10000");
        Person bayo = person("Bayo", null);
        String token = ada.phone().pay(bayo.phone().requestPayment(300_000)).toBase64Url();

        SettlementResult first = settlement.settle(token, bayo.id());
        long afterFirst = online(bayo);
        SettlementResult second = settlement.settle(token, bayo.id());
        SettlementResult third = settlement.settle(token, ada.id());

        saw(first.status() + ", then " + second.status() + " twice; Bayo received " + naira(online(bayo) - 5_000_000) + " once");
        assertEquals(SettlementResult.Status.SETTLED, first.status());
        assertEquals(SettlementResult.Status.ALREADY_SETTLED, second.status());
        assertEquals(SettlementResult.Status.ALREADY_SETTLED, third.status());
        assertEquals(afterFirst, online(bayo));
        assertEquals(5_300_000, online(bayo));
    }

    @Test
    @Attack(number = 7, name = "Second form of the same signature", stride = "Repudiation",
            expected = "Same payment ID, so `ALREADY_SETTLED`")
    void attack07_signatureMalleability() {
        Person ada = person("Ada", "10000");
        Person bayo = person("Bayo", null);
        PaymentToken t = ada.phone().pay(bayo.phone().requestPayment(200_000));
        PaymentToken twin = t.withSignature(flipS(t.payerSignature()));

        assertFalse(Arrays.equals(t.payerSignature(), twin.payerSignature()));
        assertTrue(twin.isSignedByCertifiedPayer(), "the rewritten signature must still be valid for this to be an attack");
        assertNotEquals(t.toBase64Url(), twin.toBase64Url());

        SettlementResult first = settlement.settle(t.toBase64Url(), bayo.id());
        SettlementResult second = settlement.settle(twin.toBase64Url(), bayo.id());

        saw("Rewritten signature still valid; " + first.status() + ", then " + second.status() + " (same payment ID)");
        assertEquals(first.paymentId(), second.paymentId());
        assertEquals(SettlementResult.Status.ALREADY_SETTLED, second.status());
        assertEquals(5_200_000, online(bayo));
    }

    /** P-256's group order n. For any valid ECDSA signature (r, s), (r, n - s) is valid too. */
    private static final BigInteger P256_N =
            new BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16);

    /** Rewrites a DER signature SEQUENCE { INTEGER r, INTEGER s } as (r, n - s). */
    private static byte[] flipS(byte[] der) {
        int rLen = der[3];
        byte[] r = Arrays.copyOfRange(der, 4, 4 + rLen);
        int sAt = 4 + rLen;
        byte[] s = Arrays.copyOfRange(der, sAt + 2, sAt + 2 + der[sAt + 1]);
        byte[] flipped = P256_N.subtract(new BigInteger(1, s)).toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x30);
        out.write(4 + r.length + flipped.length);
        out.write(0x02);
        out.write(r.length);
        out.writeBytes(r);
        out.write(0x02);
        out.write(flipped.length);
        out.writeBytes(flipped);
        return out.toByteArray();
    }

    @Test
    @Attack(number = 8, name = "Stranger submits it", stride = "Spoofing", expected = "`NOT_A_PARTY`, no money moved")
    void attack08_strangerSubmits() {
        Person ada = person("Ada", "10000");
        Person bayo = person("Bayo", null);
        Person eve = person("Eve", null);
        var before = money(ada, bayo, eve);

        SettlementResult r = settlement.settle(ada.phone().pay(bayo.phone().requestPayment(100_000)).toBase64Url(), eve.id());

        saw(reason(r) + (money(ada, bayo, eve).equals(before) ? ", no money moved" : ", MONEY MOVED"));
        assertEquals("NOT_A_PARTY", reason(r));
        assertEquals(before, money(ada, bayo, eve));
    }

    @Test
    @Attack(number = 9, name = "Both sides sync at once", stride = "Repudiation",
            expected = "One `SETTLED`, one `ALREADY_SETTLED`; money moves once")
    void attack09_bothSidesSyncAtOnce() throws Exception {
        Person ada = person("Ada", "10000");
        Person bayo = person("Bayo", null);
        String token = ada.phone().pay(bayo.phone().requestPayment(400_000)).toBase64Url();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        Callable<SettlementResult> asAda = () -> { go.await(); return settleLikeTheController(token, ada.id()); };
        Callable<SettlementResult> asBayo = () -> { go.await(); return settleLikeTheController(token, bayo.id()); };
        Future<SettlementResult> f1 = pool.submit(asAda);
        Future<SettlementResult> f2 = pool.submit(asBayo);
        go.countDown();
        Set<SettlementResult.Status> outcomes = EnumSet.of(f1.get(30, TimeUnit.SECONDS).status(), f2.get(30, TimeUnit.SECONDS).status());
        pool.shutdown();

        saw("Outcomes " + outcomes + "; Bayo received " + naira(online(bayo) - 5_000_000) + " once");
        assertEquals(EnumSet.of(SettlementResult.Status.SETTLED, SettlementResult.Status.ALREADY_SETTLED), outcomes);
        assertEquals(5_400_000, online(bayo));
        assertEquals(600_000, reserve(ada));
    }

    /** What OfflineController does: a clash on the unique payment ID is retried once. */
    private SettlementResult settleLikeTheController(String token, String userId) {
        try {
            return settlement.settle(token, userId);
        } catch (DataIntegrityViolationException e) {
            return settlement.settle(token, userId);
        }
    }

    // =====================================================================
    // B. Overspending
    // =====================================================================

    @Test
    @Attack(number = 10, name = "Reused payment number", stride = "Elevation of privilege",
            expected = "`DOUBLE_SPEND`; receiver still paid; phone frozen")
    void attack10_reusedCounter() {
        Person ada = person("Ada", "10000");
        Person bayo = person("Bayo", null);
        Person chidi = person("Chidi", null);

        settlement.settle(ada.phone().payWithCounter(bayo.phone().requestPayment(600_000), 0).toBase64Url(), bayo.id());
        SettlementResult second = settlement.settle(ada.phone().payWithCounter(chidi.phone().requestPayment(600_000), 0).toBase64Url(), chidi.id());
        DeviceStatus status = devices.findById(ada.phone().deviceId()).orElseThrow().getStatus();

        saw(second.status() + " with flag " + second.fraudFlag() + "; Chidi credited " + naira(online(chidi) - 5_000_000) + "; Ada's phone " + status);
        assertEquals(FraudFlag.DOUBLE_SPEND, second.fraudFlag());
        assertEquals(5_600_000, online(chidi));
        assertEquals(DeviceStatus.FROZEN, status);
    }

    @Test
    @Attack(number = 11, name = "Tampered app pays 5 sellers", stride = "Elevation of privilege",
            expected = "First settles; the other 4 `OVERSPEND`; all sellers paid; phone frozen")
    void attack11_tamperedAppPaysFiveSellers() {
        Person cheat = person("Tunde", "20000");
        List<FraudFlag> flags = new ArrayList<>();
        List<Person> sellers = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            Person seller = person("Seller" + i, 0, null);
            sellers.add(seller);
            flags.add(settlement.settle(cheat.phone().pay(seller.phone().requestPayment(2_000_000)).toBase64Url(), seller.id()).fraudFlag());
        }
        DeviceStatus status = devices.findById(cheat.phone().deviceId()).orElseThrow().getStatus();
        long paidOut = sellers.stream().mapToLong(this::online).sum();

        saw("Flags " + flags + "; sellers credited " + naira(paidOut) + " in total; cheat's main balance now " + naira(main(cheat)) + "; phone " + status);
        assertEquals(List.of(FraudFlag.NONE, FraudFlag.OVERSPEND, FraudFlag.OVERSPEND, FraudFlag.OVERSPEND, FraudFlag.OVERSPEND), flags);
        assertEquals(10_000_000, paidOut);
        assertEquals(DeviceStatus.FROZEN, status);
    }

    @Test
    @Attack(number = 12, name = "Teaming up", stride = "Elevation of privilege",
            expected = "Money from the flagged payment is held; the accomplice can't move it")
    void attack12_teamingUp() {
        Person cheat = person("Tunde", 5_000_000, "10000");
        Person accomplice = person("Kemi", 0, null);

        settlement.settle(cheat.phone().pay(accomplice.phone().requestPayment(1_000_000)).toBase64Url(), accomplice.id());
        SettlementResult flagged = settlement.settle(cheat.phone().pay(accomplice.phone().requestPayment(1_000_000)).toBase64Url(), accomplice.id());
        assertEquals(FraudFlag.OVERSPEND, flagged.fraudFlag());

        // The accomplice immediately tries to move everything into an offline wallet to spend it
        String outcome;
        try {
            wallet.load(accomplice.id(), new BigDecimal("20000"));
            outcome = "Accomplice moved ₦20,000 into an offline wallet, including ₦10,000 from the flagged payment";
        } catch (ApiException e) {
            outcome = "Load refused: " + e.code() + "; accomplice's main balance " + naira(main(accomplice))
                    + ", " + naira(online(accomplice) - main(accomplice)) + " held";
        }
        saw(outcome);
        assertTrue(outcome.startsWith("Load refused: INSUFFICIENT_BALANCE"), outcome);
        assertEquals(1_000_000, main(accomplice));
    }

    // =====================================================================
    // C. Time tricks
    // =====================================================================

    @Test
    @Disabled("Needs two real phones: the seller's app must reject a payer whose phone clock was set back, "
            + "using its trusted clock (DESIGN_DECISIONS.md section 4). The server-side hard limit is attack 14.")
    @Attack(number = 13, name = "Phone clock set back", stride = "Tampering",
            expected = "The seller's phone rejects it with `CERTIFICATE_EXPIRED` (trusted clock)")
    void attack13_phoneClockSetBack() {
    }

    @Test
    @Attack(number = 14, name = "Fake earlier date", stride = "Tampering",
            expected = "`SETTLEMENT_DEADLINE_PASSED` (and `TIMESTAMP_BEFORE_CERTIFICATE` for a date before issue), no money moved")
    void attack14_fakeEarlierDate() {
        Person ada = person("Ada", "10000");
        Person bayo = person("Bayo", null);
        Instant now = Instant.now();

        // A REAL certificate that expired two days ago; the tampered app stamps the payment inside its valid week
        long issued = now.minus(9, ChronoUnit.DAYS).getEpochSecond(), expired = now.minus(2, ChronoUnit.DAYS).getEpochSecond();
        PhoneSimulator oldPhone = ada.phone();
        PayerCertificate stale = TestBank.issue(bank, 77, oldPhone.deviceId(), oldPhone.publicKeyRaw(), 1_000_000, issued, expired, "Ada");
        PayerCertificate current = oldPhone.certificate();
        oldPhone.setCertificate(stale);
        PaymentToken backdated = oldPhone.signAt(bayo.phone().requestPayment(500_000), 50, issued + 3_600);
        // A current certificate, but the payment claims to be signed before the certificate existed
        oldPhone.setCertificate(current);
        PaymentToken beforeIssue = oldPhone.signAt(bayo.phone().requestPayment(500_000), 51, current.issuedAt() - 3_600);
        var before = money(ada, bayo);

        SettlementResult r1 = settlement.settle(backdated.toBase64Url(), bayo.id());
        SettlementResult r2 = settlement.settle(beforeIssue.toBase64Url(), bayo.id());

        saw(reason(r1) + " / " + reason(r2) + (money(ada, bayo).equals(before) ? ", no money moved"
                : ", MONEY MOVED: Bayo +" + naira(online(bayo) - before.get("Bayo").get(0))));
        assertEquals("SETTLEMENT_DEADLINE_PASSED", reason(r1));
        assertEquals("TIMESTAMP_BEFORE_CERTIFICATE", reason(r2));
        assertEquals(before, money(ada, bayo));
    }

    // =====================================================================
    // D. Lost phones
    // =====================================================================

    @Test
    @Attack(number = 15, name = "Pay after the freeze", stride = "Spoofing",
            expected = "`CERTIFICATE_REVOKED` once the seller has synced the freeze; no money moved")
    void attack15_payAfterTheFreeze() throws Exception {
        Person ada = person("Ada", "10000");   // her phone is stolen
        Person bayo = person("Bayo", null);    // the seller
        Person chidi = person("Chidi", "5000");

        // Ada reports the phone; the bank freezes it
        mvc.perform(post("/admin/devices/" + ada.phone().deviceId() + "/freeze").header("X-Admin-Key", adminKey)
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Phone stolen\",\"reportedStolen\":true}"));
        // Bayo syncs an ordinary payment, which also brings the latest revocation list to his phone
        sync(bayo, chidi.phone().pay(bayo.phone().requestPayment(10_000)).toBase64Url());
        // Later the thief pays Bayo with Ada's phone
        var before = money(ada, bayo);
        SettlementResult r = settlement.settle(ada.phone().pay(bayo.phone().requestPayment(300_000)).toBase64Url(), bayo.id());

        saw(reason(r) + (money(ada, bayo).equals(before) ? ", no money moved" : ", MONEY MOVED: Bayo +"
                + naira(online(bayo) - before.get("Bayo").get(0))));
        assertEquals("CERTIFICATE_REVOKED", reason(r));
        assertEquals(before, money(ada, bayo));
    }

    // =====================================================================
    // E. The server itself
    // =====================================================================

    @Test
    @Attack(number = 16, name = "Fake or expired login token", stride = "Spoofing", expected = "401 for both")
    void attack16_fakeOrExpiredLoginToken() throws Exception {
        Person ada = person("Ada", null);
        String good = jwt.issueAccessToken(ada.user());
        String[] parts = good.split("\\.");
        // swap the user ID inside the token for someone else's, keep the signature
        String otherPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                ("{\"sub\":\"" + UUID.randomUUID() + "\",\"exp\":" + (Instant.now().getEpochSecond() + 600) + "}").getBytes(StandardCharsets.UTF_8));
        String forged = parts[0] + "." + otherPayload + "." + parts[2];
        String expired = Jwts.builder().subject(ada.id())
                .issuedAt(Date.from(Instant.now().minus(2, ChronoUnit.HOURS)))
                .expiration(Date.from(Instant.now().minus(1, ChronoUnit.HOURS)))
                .signWith(Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8))).compact();

        int forgedStatus = mvc.perform(get("/offline/wallet").header("Authorization", "Bearer " + forged)).andReturn().getResponse().getStatus();
        int expiredStatus = mvc.perform(get("/offline/wallet").header("Authorization", "Bearer " + expired)).andReturn().getResponse().getStatus();
        int goodStatus = mvc.perform(get("/offline/wallet").header("Authorization", "Bearer " + good)).andReturn().getResponse().getStatus();

        saw("Forged token " + forgedStatus + ", expired token " + expiredStatus + " (a valid token gets " + goodStatus + ")");
        assertEquals(401, forgedStatus);
        assertEquals(401, expiredStatus);
        assertEquals(200, goodStatus);
    }

    @Test
    @Attack(number = 17, name = "Read someone else's data", stride = "Information disclosure",
            expected = "Only your own data; other IDs refused")
    void attack17_readSomeoneElsesData() throws Exception {
        Person ada = person("Ada", "10000");
        Person bayo = person("Bayo", null);
        Person eve = person("Eve", null);
        settlement.settle(ada.phone().pay(bayo.phone().requestPayment(100_000)).toBase64Url(), bayo.id());

        String evesPayments = mvc.perform(get("/offline/payments").header("Authorization", bearer(eve)))
                .andReturn().getResponse().getContentAsString();
        int adminWithUserToken = mvc.perform(get("/admin/accounts/" + ada.id()).header("Authorization", bearer(eve)))
                .andReturn().getResponse().getStatus();
        int freezeSomeoneElse = mvc.perform(post("/offline/devices/" + ada.phone().deviceId() + "/freeze")
                .header("Authorization", bearer(eve))).andReturn().getResponse().getStatus();

        saw("Eve's payment list: " + evesPayments + "; admin API with her login: " + adminWithUserToken
                + "; freezing Ada's phone with her login: " + freezeSomeoneElse);
        assertEquals("[]", evesPayments);
        assertEquals(401, adminWithUserToken);
        assertTrue(freezeSomeoneElse == 403 || freezeSomeoneElse == 404, "freeze answered " + freezeSomeoneElse);
        assertEquals(DeviceStatus.ACTIVE, devices.findById(ada.phone().deviceId()).orElseThrow().getStatus());
    }

    @Test
    @Attack(number = 18, name = "Guess the one-time code", stride = "Spoofing", expected = "Locked after 5 attempts")
    void attack18_guessTheOneTimeCode() throws Exception {
        String ip = "10.18.0.1";
        String email = "victim-" + UUID.randomUUID() + "@test.ng";
        String start = "{\"email\":\"" + email + "\",\"displayName\":\"Victim\"";
        mvc.perform(from(post("/auth/signup/request-otp"), ip).contentType(MediaType.APPLICATION_JSON).content(start + "}"));

        List<String> codes = new ArrayList<>();
        for (int guess = 0; guess < 7; guess++) {
            String body = mvc.perform(from(post("/auth/signup/verify-otp"), ip).contentType(MediaType.APPLICATION_JSON)
                    .content(start + ",\"otp\":\"00000" + guess + "\"}")).andReturn().getResponse().getContentAsString();
            codes.add(json.readTree(body).path("code").asText());
        }

        saw("Guesses answered " + codes);
        assertEquals(Collections.nCopies(5, "INVALID_CODE"), codes.subList(0, 5));
        assertEquals("TOO_MANY_ATTEMPTS", codes.get(5));
        assertEquals("TOO_MANY_ATTEMPTS", codes.get(6));
    }

    @Test
    @Attack(number = 19, name = "Flood the sync endpoint", stride = "Denial of service",
            expected = "101 tokens rejected (cap of 100); a burst of requests gets 429")
    void attack19_floodTheSyncEndpoint() throws Exception {
        Person flooder = person("Flood", null);
        String[] tooMany = Collections.nCopies(101, "x").toArray(String[]::new);
        String capCode = sync(flooder, tooMany).path("code").asText();

        int ok = 0, limited = 0;
        for (int i = 0; i < 60 && limited == 0; i++) {
            int status = mvc.perform(post("/offline/sync").header("Authorization", bearer(flooder))
                    .contentType(MediaType.APPLICATION_JSON).content("{\"tokens\":[\"junk\"]}")).andReturn().getResponse().getStatus();
            if (status == 429) limited++; else ok++;
        }

        saw("101 tokens: " + capCode + "; burst: " + ok + " requests accepted" + (limited > 0 ? ", then 429" : ", never limited"));
        assertEquals("INVALID_REQUEST", capCode);
        assertEquals(1, limited, "no 429 after " + ok + " requests");
    }
}
