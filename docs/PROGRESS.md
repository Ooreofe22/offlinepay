# Progress tracker

This is the single list of backend work for the final year project. Claude Code reads it at the start of every session to see what is done and what comes next.

**How to use it**
- Tick an item (`[x]`) only when its code is merged to `main` and `mvn test` passes.
- Add the pull request number next to it.
- Work top to bottom, unless the owner says otherwise.
- Log each session at the bottom in one line.

## A. Attack test suite (do first)

- [ ] A1. `AttackTest` class(es) under `src/test/java/com/offlinepay/offline/`, built on `PhoneSimulator`
- [ ] A2. Attacks 1 to 9 (forgery and replay)
- [ ] A3. Attacks 10 to 12 (overspending)
- [ ] A4. Attack 14 (fake earlier date). Attack 13 needs real phones, so record it as manual
- [ ] A5. Attack 15 as a placeholder test that is expected to fail until B2 is built
- [ ] A6. Attacks 16 to 19 (server attacks through MockMvc)
- [ ] A7. Run the suite on the current code and save the results to `docs/results/attack-results-before.md`, one row per attack: expected, actual, pass or fail, STRIDE category

## B. The five backend changes

- [ ] B1. Settlement deadline by the server's clock: `SETTLEMENT_DEADLINE_PASSED` and `TIMESTAMP_BEFORE_CERTIFICATE`
- [ ] B2. Revocation list: `revoked_certificates` table, owner freeze endpoint, serials in the sync response, `CERTIFICATE_REVOKED`, and the liability rule
- [ ] B3. 48 hour hold on credits from flagged payments, plus a flag on accounts that receive from two or more frozen devices
- [ ] B4. Hardware level recorded at device registration, with the offline limit set by level
- [ ] B5. Per user rate limits (Bucket4j, pinned version) on `/offline/sync` and the OTP endpoints, returning 429

## C. Unclaimed and interrupted payments

- [ ] C1. `ON_HOLD` and `RELEASED` statuses
- [ ] C2. `release_unclaimed` scheduled job: certificate expiry plus 24 hours of grace
- [ ] C3. The payer's own sync settles a signed payment the receiver never uploaded

## D. Evidence for the report

- [ ] D1. Rerun the attack suite after B and C, and save `docs/results/attack-results-after.md`
- [ ] D2. Benchmark tests: settlement throughput (5 runs of 1,000 payments), sync time for 10, 50 and 100 payments, and Java sign and verify time. Save to `docs/results/performance.md`
- [ ] D3. Exact dependency versions (`mvn dependency:list`), saved to `docs/results/versions.md` for Table 3.1
- [ ] D4. README endpoint table updated to match Table 3.10 in `docs/REPORT_ALIGNMENT.md`
- [ ] D5. Maven wrapper added (`mvn wrapper:wrapper`), so the build matches on every machine

## Session log

| Date | What was done | PR |
| --- | --- | --- |
| 2026-11-24 | Context files added (CLAUDE.md, security test plan, design decisions) | #1 |
| 2026-11-29 | Progress tracker, report alignment and Claude Code commands added | |
