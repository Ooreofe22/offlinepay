package com.offlinepay.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.offlinepay.ledger.LedgerService;
import com.offlinepay.model.User;
import com.offlinepay.offline.service.OfflineWalletService;
import com.offlinepay.repository.UserRepository;
import com.offlinepay.security.JwtService;
import com.offlinepay.support.PhoneSimulator;
import com.offlinepay.support.TestAccounts;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Retry safety (Idempotency-Key), stable error codes, and the one-time-code attempt limit, through HTTP. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ApiBehaviourTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired LedgerService ledger;
    @Autowired TransactionTemplate tx;
    @Autowired OfflineWalletService wallet;
    @Autowired JwtService jwt;

    private String bearerForUserWithPhone() {
        User u = TestAccounts.create("Ada", 5_000_000, users, ledger, tx);
        wallet.registerDevice(u.getId(), new PhoneSimulator("Ada").publicKeyX509(), "Pixel");
        return "Bearer " + jwt.issueAccessToken(u);
    }

    private ResultActions load(String bearer, String key, String amount) throws Exception {
        var request = post("/offline/wallet/load").header("Authorization", bearer)
                .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":" + amount + "}");
        if (key != null) request.header("Idempotency-Key", key);
        return mvc.perform(request);
    }

    private JsonNode body(ResultActions r) throws Exception {
        return json.readTree(r.andReturn().getResponse().getContentAsString());
    }

    @Test
    void retriedLoadWithTheSameKeyMovesMoneyOnce() throws Exception {
        String bearer = bearerForUserWithPhone();
        String key = UUID.randomUUID().toString();

        JsonNode first = body(load(bearer, key, "3000").andExpect(status().isOk()));
        JsonNode retry = body(load(bearer, key, "3000").andExpect(status().isOk()));

        assertEquals(0, first.get("mainBalance").decimalValue().compareTo(new java.math.BigDecimal("47000")));
        assertEquals(first, retry); // same answer, same certificate
        assertEquals(0, first.get("offlineReserved").decimalValue().compareTo(new java.math.BigDecimal("3000")));
    }

    @Test
    void withoutAKeyEachLoadIsNew() throws Exception {
        String bearer = bearerForUserWithPhone();
        load(bearer, null, "1000").andExpect(status().isOk());
        JsonNode second = body(load(bearer, null, "1000").andExpect(status().isOk()));
        assertEquals(0, second.get("offlineReserved").decimalValue().compareTo(new java.math.BigDecimal("2000")));
    }

    @Test
    void reusingAKeyForADifferentAmountIsRefused() throws Exception {
        String bearer = bearerForUserWithPhone();
        String key = UUID.randomUUID().toString();
        load(bearer, key, "1000").andExpect(status().isOk());
        load(bearer, key, "2000").andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
    }

    @Test
    void badKeyAndRefusalsCarryStableCodes() throws Exception {
        String bearer = bearerForUserWithPhone();
        load(bearer, "short", "1000").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_IDEMPOTENCY_KEY"));
        load(bearer, null, "25000").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("WALLET_LIMIT_EXCEEDED"));
        load(bearer, null, "-5").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_AMOUNT"));
        mvc.perform(post("/offline/wallet/load").header("Authorization", bearer)
                        .contentType(MediaType.APPLICATION_JSON).content("{not json"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void wrongCodesCountEvenThoughTheRequestFails() throws Exception {
        String email = "guess-" + UUID.randomUUID() + "@test.ng";
        String signup = "{\"email\":\"" + email + "\",\"displayName\":\"Guesser\"";
        mvc.perform(post("/auth/signup/request-otp").contentType(MediaType.APPLICATION_JSON).content(signup + "}"))
                .andExpect(status().isOk());

        for (int i = 0; i < 5; i++) {
            mvc.perform(post("/auth/signup/verify-otp").contentType(MediaType.APPLICATION_JSON)
                            .content(signup + ",\"otp\":\"000000\"}"))
                    .andExpect(jsonPath("$.code").value(org.hamcrest.Matchers.oneOf("INVALID_CODE", "TOO_MANY_ATTEMPTS")));
        }
        // the 6th guess is refused outright: the 5 wrong guesses were saved
        var sixth = body(mvc.perform(post("/auth/signup/verify-otp").contentType(MediaType.APPLICATION_JSON)
                .content(signup + ",\"otp\":\"000000\"}")));
        assertEquals("TOO_MANY_ATTEMPTS", sixth.get("code").asText());
        assertNotEquals(null, sixth.get("message"));
    }
}
