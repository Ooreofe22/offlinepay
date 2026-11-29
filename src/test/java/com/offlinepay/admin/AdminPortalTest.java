package com.offlinepay.admin;

import com.offlinepay.exception.ApiException;
import com.offlinepay.exception.ErrorCode;
import com.offlinepay.ledger.LedgerService;
import com.offlinepay.model.User;
import com.offlinepay.offline.model.DeviceStatus;
import com.offlinepay.offline.repository.DeviceRepository;
import com.offlinepay.offline.service.OfflineWalletService;
import com.offlinepay.repository.UserRepository;
import com.offlinepay.support.PhoneSimulator;
import com.offlinepay.support.TestAccounts;
import org.springframework.transaction.support.TransactionTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** The admin API behind the portal, and the portal's own pages. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminPortalTest {

    private static final String KEY = "test-admin-key"; // from application-test.properties

    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired DeviceRepository devices;
    @Autowired OfflineWalletService wallet;
    @Autowired LedgerService ledger;
    @Autowired TransactionTemplate tx;
    @Autowired AdminActionRepository auditLog;

    private User user(String name) {
        return TestAccounts.create(name, 5_000_000, users, ledger, tx);
    }

    private long device(User u) {
        return wallet.registerDevice(u.getId(), new PhoneSimulator(u.getDisplayName()).publicKeyX509(), "Pixel").getId();
    }

    @Test
    void adminApiRejectsMissingOrWrongKey() throws Exception {
        mvc.perform(get("/admin/stats")).andExpect(status().isUnauthorized());
        mvc.perform(get("/admin/stats").header("X-Admin-Key", "wrong")).andExpect(status().isUnauthorized());
        mvc.perform(post("/admin/accounts/x/suspend").header("X-Admin-Key", "wrong")).andExpect(status().isUnauthorized());
    }

    @Test
    void adminApiAcceptsTheRightKey() throws Exception {
        mvc.perform(get("/admin/stats").header("X-Admin-Key", KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.securityEventsByType.DOUBLE_SPEND_DETECTED").exists());
    }

    @Test
    void accountDetailListsDevicesAndPayments() throws Exception {
        User ada = user("Ada");
        long deviceId = device(ada);
        mvc.perform(get("/admin/accounts/" + ada.getId()).header("X-Admin-Key", KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.account.displayName").value("Ada"))
                // device IDs are strings so JavaScript can't round them
                .andExpect(jsonPath("$.devices[0].deviceId").value(String.valueOf(deviceId)))
                .andExpect(jsonPath("$.payments").isArray());
    }

    @Test
    void freezeBlocksLoadingAndUnfreezeRestoresIt() throws Exception {
        User bola = user("Bola");
        long deviceId = device(bola);

        mvc.perform(post("/admin/devices/" + deviceId + "/freeze").header("X-Admin-Key", KEY)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Phone stolen\"}"))
                .andExpect(status().isOk());
        var frozen = devices.findById(deviceId).orElseThrow();
        assertEquals(DeviceStatus.FROZEN, frozen.getStatus());
        assertEquals("Frozen by the bank: Phone stolen", frozen.getFrozenReason());
        assertEquals(ErrorCode.DEVICE_FROZEN,
                assertThrows(ApiException.class, () -> wallet.load(bola.getId(), new BigDecimal("1000"))).code());

        // freezing twice is refused, with a code the portal can rely on
        mvc.perform(post("/admin/devices/" + deviceId + "/freeze").header("X-Admin-Key", KEY))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEVICE_NOT_ACTIVE"));

        mvc.perform(post("/admin/devices/" + deviceId + "/unfreeze").header("X-Admin-Key", KEY))
                .andExpect(status().isOk());
        wallet.load(bola.getId(), new BigDecimal("1000"));

        // both changes are in the audit log, newest first
        var log = auditLog.findAllByOrderByIdDesc();
        assertEquals("UNFREEZE_DEVICE", log.get(0).getAction());
        assertEquals("FREEZE_DEVICE", log.get(1).getAction());
        assertEquals("Phone stolen", log.get(1).getDetail());
    }

    @Test
    void reconciliationReportsBalancedBooks() throws Exception {
        User ada = user("Ada");
        device(ada);
        wallet.load(ada.getId(), new BigDecimal("2500"));
        mvc.perform(get("/admin/reconciliation").header("X-Admin-Key", KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balanced").value(true));
    }

    @Test
    void unknownPaymentIsNotFound() throws Exception {
        mvc.perform(get("/admin/payments/nope").header("X-Admin-Key", KEY))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PAYMENT_NOT_FOUND"));
    }

    @Test
    void portalIsServedWithoutAKeyAndRootRedirectsToIt() throws Exception {
        mvc.perform(get("/")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/portal/"));
        mvc.perform(get("/portal/")).andExpect(status().isOk()).andExpect(forwardedUrl("/portal/index.html"));
        mvc.perform(get("/portal/portal.js")).andExpect(status().isOk());
    }

    @Test
    void phoneEndpointsStillNeedAJwt() throws Exception {
        mvc.perform(get("/offline/wallet"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }
}
