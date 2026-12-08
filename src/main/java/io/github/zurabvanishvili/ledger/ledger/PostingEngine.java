package io.github.zurabvanishvili.ledger.ledger;

import io.github.zurabvanishvili.ledger.accounts.AccountCatalog;
import io.github.zurabvanishvili.ledger.accounts.AccountInfo;
import io.github.zurabvanishvili.ledger.common.ApiException;
import io.github.zurabvanishvili.ledger.common.OptimisticConflictException;
import io.github.zurabvanishvili.ledger.common.ProblemType;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies a journal entry: lock (or read) the balance rows it touches, check funds, update balances, append the
 * transaction and its postings. Runs inside the caller's transaction; the database re-checks every invariant
 * (balanced postings at COMMIT, non-negative customer rows on every UPDATE).
 */
@Component
class PostingEngine {

    private static final Logger log = LoggerFactory.getLogger(PostingEngine.class);

    private final AccountCatalog accounts;
    private final BalanceRepository balances;
    private final JournalRepository journal;
    private final ConcurrencyControl concurrencyControl;
    private final Timer lockWait;

    PostingEngine(AccountCatalog accounts, BalanceRepository balances, JournalRepository journal,
            @Value("${ledger.concurrency-control:PESSIMISTIC_ORDERED}") ConcurrencyControl concurrencyControl,
            MeterRegistry meterRegistry) {
        this.accounts = accounts;
        this.balances = balances;
        this.journal = journal;
        this.concurrencyControl = concurrencyControl;
        this.lockWait = Timer.builder("ledger.lock.wait")
                .description("Time to acquire (or read, when optimistic) the balance rows of one posting")
                .tag("strategy", concurrencyControl.name())
                .publishPercentileHistogram()
                .register(meterRegistry);
        if (concurrencyControl != ConcurrencyControl.PESSIMISTIC_ORDERED) {
            log.warn("ledger.concurrency-control={} is an experiment setting, not for production", concurrencyControl);
        }
    }

    ConcurrencyControl concurrencyControl() {
        return concurrencyControl;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public PostedTransaction post(JournalEntry entry) {
        Map<UUID, AccountInfo> involved = validate(entry);

        // 1. which balance rows does this entry touch, in request order (debit legs come first by convention)
        LinkedHashSet<BalanceKey> keys = new LinkedHashSet<>();
        Map<UUID, BalanceKey> creditShard = new HashMap<>();
        if (entry.release() != null) {
            keys.add(new BalanceKey(entry.release().accountId(), 0));
        }
        for (PostingLeg leg : entry.legs()) {
            AccountInfo account = involved.get(leg.accountId());
            if (leg.amount() < 0 && account.hot()) {
                for (int s = 0; s < account.balanceShards(); s++) {
                    keys.add(new BalanceKey(account.id(), s)); // a debit may need to drain several shards
                }
            } else if (leg.amount() > 0 && account.hot()) {
                BalanceKey shard = creditShard.computeIfAbsent(account.id(),
                        id -> new BalanceKey(id, ThreadLocalRandom.current().nextInt(account.balanceShards())));
                keys.add(shard); // a credit touches one random shard: contention divided by the shard count
            } else {
                keys.add(new BalanceKey(account.id(), 0));
            }
        }

        // 2. lock or read them
        Map<BalanceKey, BalanceRow> rows = acquire(keys);

        // 3. compute the per-row deltas and check funds
        Map<BalanceKey, BalanceRepository.Delta> deltas = new TreeMap<>(BalanceKey.LOCK_ORDER);
        if (entry.release() != null) {
            deltas.merge(new BalanceKey(entry.release().accountId(), 0),
                    new BalanceRepository.Delta(0, -entry.release().amount()), PostingEngine::sum);
        }
        for (PostingLeg leg : entry.legs()) {
            AccountInfo account = involved.get(leg.accountId());
            if (leg.amount() > 0) {
                BalanceKey key = account.hot() ? creditShard.get(account.id()) : new BalanceKey(account.id(), 0);
                deltas.merge(key, new BalanceRepository.Delta(leg.amount(), 0), PostingEngine::sum);
            } else if (!account.hot()) {
                deltas.merge(new BalanceKey(account.id(), 0), new BalanceRepository.Delta(leg.amount(), 0),
                        PostingEngine::sum);
            } else {
                distributeHotDebit(account, -leg.amount(), rows, deltas);
            }
        }
        checkFunds(rows, deltas, involved);

        // 4. write balances, then the journal
        write(rows, deltas);
        UUID transactionId = UUID.randomUUID();
        Instant postedAt = journal.insertTransaction(transactionId, entry.kind(), entry.reverses(), entry.description());
        journal.insertPostings(transactionId, postedAt, entry.currency(), entry.legs());
        return new PostedTransaction(transactionId, postedAt);
    }

    /** Reserve (positive) or release (negative) funds on an account's single balance row: holds. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void changeReservation(UUID accountId, long reservedDelta) {
        BalanceKey key = new BalanceKey(accountId, 0);
        Map<BalanceKey, BalanceRow> rows = acquire(List.of(key));
        BalanceRow row = rows.get(key);
        if (reservedDelta > 0 && !row.allowsNegative() && row.available() < reservedDelta) {
            throw insufficientFunds(accountId, row.available(), reservedDelta);
        }
        write(rows, Map.of(key, new BalanceRepository.Delta(0, reservedDelta)));
    }

    private Map<UUID, AccountInfo> validate(JournalEntry entry) {
        if (entry.legs().size() < 2) {
            throw new IllegalArgumentException("a journal entry needs at least two legs");
        }
        long sum = 0;
        Map<UUID, AccountInfo> involved = new HashMap<>();
        for (PostingLeg leg : entry.legs()) {
            if (leg.amount() == 0) {
                throw new IllegalArgumentException("zero-amount leg");
            }
            sum = Math.addExact(sum, leg.amount());
            AccountInfo account = involved.computeIfAbsent(leg.accountId(), accounts::require);
            if (!account.currency().equals(entry.currency())) {
                throw new ApiException(ProblemType.CURRENCY_MISMATCH,
                        "Account " + account.id() + " holds " + account.currency() + ", the movement is in "
                                + entry.currency() + "; FX is out of scope",
                        Map.of("accountId", account.id(), "accountCurrency", account.currency(),
                                "requestCurrency", entry.currency()));
            }
        }
        if (sum != 0) {
            throw new IllegalArgumentException("unbalanced journal entry: legs sum to " + sum);
        }
        if (entry.release() != null) {
            involved.computeIfAbsent(entry.release().accountId(), accounts::require);
        }
        return involved;
    }

    private Map<BalanceKey, BalanceRow> acquire(Iterable<BalanceKey> requestOrder) {
        List<BalanceKey> keys = new ArrayList<>();
        requestOrder.forEach(keys::add);
        return lockWait.record(() -> {
            List<BalanceRow> found = switch (concurrencyControl) {
                case PESSIMISTIC_ORDERED -> balances.lockOrdered(keys);
                case PESSIMISTIC_UNORDERED -> keys.stream().map(balances::lockOne).toList();
                case OPTIMISTIC -> balances.read(keys);
            };
            Map<BalanceKey, BalanceRow> byKey = new HashMap<>();
            found.forEach(r -> byKey.put(r.key(), r));
            if (byKey.size() != keys.size()) {
                throw new IllegalStateException("missing balance rows for " + keys);
            }
            return byKey;
        });
    }

    /**
     * Drains a hot account's shards in shard order until the debit is covered. Each shard stays non-negative, so
     * the per-row CHECK still guarantees the account total never goes negative. SYSTEM accounts may go negative,
     * so their whole debit lands on shard 0.
     */
    private static void distributeHotDebit(AccountInfo account, long amount, Map<BalanceKey, BalanceRow> rows,
            Map<BalanceKey, BalanceRepository.Delta> deltas) {
        if (account.type().allowsNegativeBalance()) {
            deltas.merge(new BalanceKey(account.id(), 0), new BalanceRepository.Delta(-amount, 0), PostingEngine::sum);
            return;
        }
        long remaining = amount;
        for (int s = 0; s < account.balanceShards() && remaining > 0; s++) {
            BalanceKey key = new BalanceKey(account.id(), s);
            BalanceRepository.Delta pending = deltas.getOrDefault(key, new BalanceRepository.Delta(0, 0));
            long available = rows.get(key).available() + pending.balance() - pending.reserved();
            long take = Math.min(remaining, Math.max(0, available));
            if (take > 0) {
                deltas.put(key, pending.plus(-take, 0));
                remaining -= take;
            }
        }
        if (remaining > 0) {
            long total = rows.values().stream().filter(r -> r.accountId().equals(account.id()))
                    .mapToLong(BalanceRow::available).sum();
            throw insufficientFunds(account.id(), total, amount);
        }
    }

    private static void checkFunds(Map<BalanceKey, BalanceRow> rows, Map<BalanceKey, BalanceRepository.Delta> deltas,
            Map<UUID, AccountInfo> involved) {
        for (Map.Entry<BalanceKey, BalanceRepository.Delta> e : deltas.entrySet()) {
            BalanceRow row = rows.get(e.getKey());
            long availableAfter = row.available() + e.getValue().balance() - e.getValue().reserved();
            if (!row.allowsNegative() && availableAfter < 0) {
                AccountInfo account = involved.get(row.accountId());
                long available = rows.values().stream().filter(r -> r.accountId().equals(account.id()))
                        .mapToLong(BalanceRow::available).sum();
                throw insufficientFunds(account.id(), available, -e.getValue().balance());
            }
        }
    }

    private void write(Map<BalanceKey, BalanceRow> rows, Map<BalanceKey, BalanceRepository.Delta> deltas) {
        if (concurrencyControl != ConcurrencyControl.OPTIMISTIC) {
            balances.apply(deltas);
            return;
        }
        // one row at a time in the global order: unlocked readers must still not deadlock on the write
        deltas.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(BalanceKey.LOCK_ORDER))
                .forEach(e -> {
                    if (!balances.applyIfVersion(e.getKey(), e.getValue(), rows.get(e.getKey()).version())) {
                        throw new OptimisticConflictException("balance row " + e.getKey() + " changed concurrently");
                    }
                });
    }

    private static ApiException insufficientFunds(UUID accountId, long available, long requested) {
        return new ApiException(ProblemType.INSUFFICIENT_FUNDS,
                "Account " + accountId + " has " + available + " available, " + requested + " requested",
                Map.of("accountId", accountId, "available", available, "requested", requested));
    }

    private static BalanceRepository.Delta sum(BalanceRepository.Delta a, BalanceRepository.Delta b) {
        return a.plus(b.balance(), b.reserved());
    }
}
