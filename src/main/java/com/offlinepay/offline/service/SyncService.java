package com.offlinepay.offline.service;

import com.offlinepay.exception.ApiException;
import com.offlinepay.exception.ErrorCode;
import com.offlinepay.offline.model.RevokedCertificate;
import com.offlinepay.repository.UserRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * One POST /offline/sync, in this order:
 *   1. settle each uploaded token, each in its own transaction (one bad token never blocks the others);
 *   2. put the payer's unconfirmed tokens on hold (C);
 *   3. give back this payer's unclaimed payments that are past their deadline (C);
 *   4. hand back the revocation list and record that this phone now has it (B2).
 * Step 4 comes last on purpose: tokens uploaded in this sync were scanned BEFORE the phone got
 * this list, so they are judged by what the phone knew at its previous sync.
 */
@Service
public class SyncService {

    public static final int MAX_TOKENS_PER_SYNC = 100;

    private final SettlementService settlement;
    private final ReleaseService releases;
    private final RevocationService revocations;
    private final UserRepository users;
    private final TransactionTemplate tx;
    private final Clock clock;

    public SyncService(SettlementService settlement, ReleaseService releases, RevocationService revocations,
                       UserRepository users, TransactionTemplate tx, Clock clock) {
        this.settlement = settlement;
        this.releases = releases;
        this.revocations = revocations;
        this.users = users;
        this.tx = tx;
        this.clock = clock;
    }

    public record SyncResult(List<SettlementResult> results, List<SettlementResult> unconfirmedResults,
                             int releasedToYou, List<RevokedCertificate> revokedCertificates, Instant syncedAt) {}

    public SyncResult sync(String userId, List<String> tokens, List<String> unconfirmed) {
        List<String> settle = tokens == null ? List.of() : tokens;
        List<String> hold = unconfirmed == null ? List.of() : unconfirmed;
        if (settle.size() + hold.size() > MAX_TOKENS_PER_SYNC) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "At most " + MAX_TOKENS_PER_SYNC + " tokens per sync");
        }

        List<SettlementResult> results = new ArrayList<>();
        for (String token : settle) results.add(once(() -> settlement.settle(token, userId)));
        List<SettlementResult> holdResults = new ArrayList<>();
        for (String token : hold) holdResults.add(once(() -> settlement.holdUnconfirmed(token, userId)));

        int released = releases.releaseUnclaimedFor(userId);

        // Record the time BEFORE reading the list: the phone then provably has every revocation up to it
        Instant syncedAt = clock.instant();
        List<RevokedCertificate> list = revocations.currentList();
        tx.executeWithoutResult(s -> users.markSynced(userId, syncedAt));
        return new SyncResult(results, holdResults, released, list, syncedAt);
    }

    /** If payer and receiver sync the same token at the same moment, one hits the unique key - retry once. */
    private static SettlementResult once(java.util.function.Supplier<SettlementResult> call) {
        try {
            return call.get();
        } catch (DataIntegrityViolationException e) {
            return call.get();
        }
    }
}
