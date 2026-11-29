package com.offlinepay.support;

import com.offlinepay.ledger.LedgerService;
import com.offlinepay.model.User;
import com.offlinepay.repository.UserRepository;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/**
 * Creates test users the way signup does: the starting money comes through the ledger,
 * so the books still reconcile at the end of every test.
 */
public final class TestAccounts {

    private TestAccounts() {}

    public static User create(String name, long balanceKobo, UserRepository users, LedgerService ledger,
                              TransactionTemplate tx) {
        return tx.execute(status -> {
            User u = new User();
            u.setEmail(name.toLowerCase() + "-" + UUID.randomUUID() + "@test.ng");
            u.setDisplayName(name);
            users.save(u);
            ledger.creditSignupBonus(u, balanceKobo);
            return users.save(u);
        });
    }
}
