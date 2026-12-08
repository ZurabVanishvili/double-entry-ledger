package io.github.zurabvanishvili.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zurabvanishvili.ledger.support.TestcontainersConfiguration;
import io.github.zurabvanishvili.ledger.transfers.HoldExpiryJob;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.lifecycle.AfterContainer;
import net.jqwik.api.lifecycle.BeforeContainer;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Property-based test against the real application and a real PostgreSQL 16: random sequences of transfers,
 * holds, captures (full and partial), voids, reversals and hold expiry across random accounts (customer, system,
 * sharded hot account; two currencies, so some operations are cross-currency and must be rejected).
 * After every sequence:
 * <ul>
 * <li>every currency nets to zero across the journal</li>
 * <li>no customer balance row is negative, and available <= ledger balance for every account</li>
 * <li>materialised balances equal the sum of postings, reserved equals active holds (reconciliation is CLEAN)</li>
 * <li>ledger and available balance match an independent in-memory model of the accepted operations</li>
 * </ul>
 * The seed is fixed so the executed operation count (written to target/jqwik-ledger-properties.txt) is reproducible.
 */
class LedgerProperties {

    private static final int TRIES = 200;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicLong TRY_COUNT = new AtomicLong();
    private static final AtomicLong OPERATION_COUNT = new AtomicLong();
    private static final Map<String, AtomicLong> OUTCOMES = new java.util.concurrent.ConcurrentHashMap<>();

    private static PostgreSQLContainer<?> postgres;
    private static ConfigurableApplicationContext app;
    private static HttpClient http;
    private static String baseUrl;
    private static JdbcClient jdbc;

    sealed interface Op permits Transfer, Authorise, Capture, Void, Reverse, ExpireHolds {
    }

    record Transfer(int from, int to, long amount) implements Op {
    }

    record Authorise(int payer, int payee, long amount) implements Op {
    }

    /** {@code percent} of the held amount is captured; 100 is a full capture. */
    record Capture(int hold, int percent) implements Op {
    }

    record Void(int hold) implements Op {
    }

    record Reverse(int transfer) implements Op {
    }

    record ExpireHolds() implements Op {
    }

    @BeforeContainer
    static void startApplication() {
        postgres = new PostgreSQLContainer<>(TestcontainersConfiguration.POSTGRES_IMAGE);
        postgres.start();
        // command-line arguments outrank application.yml
        app = new SpringApplicationBuilder(LedgerApplication.class)
                .run("--server.port=0",
                        "--spring.datasource.url=" + postgres.getJdbcUrl(),
                        "--spring.datasource.username=" + postgres.getUsername(),
                        "--spring.datasource.password=" + postgres.getPassword(),
                        "--ledger.scheduling.enabled=false",
                        "--logging.level.root=WARN");
        baseUrl = "http://localhost:" + app.getEnvironment().getProperty("local.server.port");
        http = HttpClient.newHttpClient();
        jdbc = app.getBean(JdbcClient.class);
    }

    @AfterContainer
    static void stopApplication() throws IOException {
        Files.createDirectories(Path.of("target"));
        String stats = "tries=" + TRY_COUNT.get() + "\noperations=" + OPERATION_COUNT.get() + "\n"
                + OUTCOMES.entrySet().stream().sorted(Map.Entry.comparingByKey())
                        .map(e -> "outcome." + e.getKey() + "=" + e.getValue().get()).reduce("", (a, b) -> a + b + "\n");
        Files.writeString(Path.of("target", "jqwik-ledger-properties.txt"), stats);
        System.out.println("[jqwik] LedgerProperties executed " + stats.replace('\n', ' '));
        if (app != null) {
            app.close();
        }
        if (postgres != null) {
            postgres.stop();
        }
    }

    @Property(tries = TRIES, seed = "20261208")
    void random_operation_sequences_preserve_every_ledger_invariant(@ForAll("sequences") List<Op> ops)
            throws Exception {
        TRY_COUNT.incrementAndGet();
        World world = new World();
        for (Op op : ops) {
            world.apply(op);
            OPERATION_COUNT.incrementAndGet();
        }
        world.assertInvariants();
    }

    @Provide
    Arbitrary<List<Op>> sequences() {
        Arbitrary<Integer> account = Arbitraries.integers().between(0, World.ACCOUNTS - 1);
        Arbitrary<Long> amount = Arbitraries.longs().between(1, 6_000);
        Arbitrary<Integer> index = Arbitraries.integers().between(0, 50);
        Arbitrary<Op> op = Arbitraries.frequencyOf(
                net.jqwik.api.Tuple.of(6, Combinators.combine(account, account, amount).as(Transfer::new)),
                net.jqwik.api.Tuple.of(3, Combinators.combine(account, account, amount).as(Authorise::new)),
                net.jqwik.api.Tuple.of(2, Combinators.combine(index, Arbitraries.of(100, 100, 50, 1, 99))
                        .as(Capture::new)),
                net.jqwik.api.Tuple.of(1, index.map(Void::new)),
                net.jqwik.api.Tuple.of(1, index.map(Reverse::new)),
                net.jqwik.api.Tuple.of(1, Arbitraries.just(new ExpireHolds())));
        return op.list().ofMinSize(5).ofMaxSize(40);
    }

    /** One try's accounts and the model of what their balances must be. */
    private static final class World {

        static final int ACCOUNTS = 7;

        final List<UUID> accounts = new ArrayList<>();
        final List<String> currencies = new ArrayList<>();
        final List<Boolean> customer = new ArrayList<>();
        final Map<UUID, Long> ledger = new HashMap<>();
        final List<HeldFunds> holds = new ArrayList<>();
        final List<Moved> transfers = new ArrayList<>();

        record HeldFunds(UUID id, UUID payer, UUID payee, long amount, boolean[] active) {
        }

        record Moved(UUID id, UUID from, UUID to, long amount) {
        }

        World() throws Exception {
            // 0: EUR system, 1: USD system, 2-4: EUR customers (4 is a sharded hot account), 5-6: USD customers
            open("SYSTEM", "EUR", 1);
            open("SYSTEM", "USD", 1);
            open("CUSTOMER", "EUR", 1);
            open("CUSTOMER", "EUR", 1);
            open("CUSTOMER", "EUR", 4);
            open("CUSTOMER", "USD", 1);
            open("CUSTOMER", "USD", 1);
            for (int i = 2; i < ACCOUNTS; i++) {
                apply(new Transfer(currencies.get(i).equals("EUR") ? 0 : 1, i, 5_000));
            }
        }

        void open(String type, String currency, int shards) throws Exception {
            JsonNode body = call("POST", "/accounts", null,
                    Map.of("name", "prop-" + type, "type", type, "currency", currency, "balanceShards", shards), 201);
            UUID id = UUID.fromString(body.get("id").asText());
            accounts.add(id);
            currencies.add(currency);
            customer.add(type.equals("CUSTOMER"));
            ledger.put(id, 0L);
        }

        void apply(Op op) throws Exception {
            switch (op) {
                case Transfer t -> {
                    UUID from = accounts.get(t.from());
                    UUID to = accounts.get(t.to());
                    HttpResponse<String> r = send("POST", "/transfers", UUID.randomUUID().toString(),
                            Map.of("fromAccountId", from, "toAccountId", to, "amount", t.amount(),
                                    "currency", currencies.get(t.from())));
                    outcome("transfer", r);
                    if (r.statusCode() == 201) {
                        move(from, to, t.amount());
                        transfers.add(new Moved(UUID.fromString(JSON.readTree(r.body()).get("id").asText()), from, to,
                                t.amount()));
                    } else {
                        assertThat(r.statusCode()).as(r.body()).isEqualTo(422);
                    }
                }
                case Authorise a -> {
                    UUID payer = accounts.get(a.payer());
                    UUID payee = accounts.get(a.payee());
                    HttpResponse<String> r = send("POST", "/holds", UUID.randomUUID().toString(),
                            Map.of("payerAccountId", payer, "payeeAccountId", payee, "amount", a.amount(),
                                    "currency", currencies.get(a.payer())));
                    outcome("authorise", r);
                    if (r.statusCode() == 201) {
                        holds.add(new HeldFunds(UUID.fromString(JSON.readTree(r.body()).get("id").asText()), payer,
                                payee, a.amount(), new boolean[] {true}));
                    } else {
                        assertThat(r.statusCode()).as(r.body()).isEqualTo(422);
                    }
                }
                case Capture c -> {
                    if (holds.isEmpty()) {
                        return;
                    }
                    HeldFunds hold = holds.get(c.hold() % holds.size());
                    long amount = Math.max(1, hold.amount() * c.percent() / 100);
                    HttpResponse<String> r = send("POST", "/holds/" + hold.id() + "/capture", null,
                            Map.of("amount", amount));
                    outcome("capture", r);
                    if (r.statusCode() == 200) {
                        assertThat(hold.active()[0]).as("captured an inactive hold").isTrue();
                        hold.active()[0] = false;
                        move(hold.payer(), hold.payee(), amount);
                    } else {
                        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
                        assertThat(hold.active()[0]).as("refused to capture an active hold: " + r.body()).isFalse();
                    }
                }
                case Void v -> {
                    if (holds.isEmpty()) {
                        return;
                    }
                    HeldFunds hold = holds.get(v.hold() % holds.size());
                    HttpResponse<String> r = send("POST", "/holds/" + hold.id() + "/void", null, null);
                    outcome("void", r);
                    assertThat(r.statusCode()).as(r.body()).isEqualTo(hold.active()[0] ? 200 : 409);
                    hold.active()[0] = false;
                }
                case Reverse rev -> {
                    if (transfers.isEmpty()) {
                        return;
                    }
                    Moved t = transfers.get(rev.transfer() % transfers.size());
                    HttpResponse<String> r = send("POST", "/transfers/" + t.id() + "/reversal", null, null);
                    outcome("reversal", r);
                    if (r.statusCode() == 200) {
                        move(t.to(), t.from(), t.amount());
                    } else {
                        assertThat(r.statusCode()).as(r.body()).isIn(409, 422);
                    }
                }
                case ExpireHolds e -> {
                    // a cutoff past the longest allowed hold lifetime (30 days) expires every active hold
                    app.getBean(HoldExpiryJob.class).expireDue(Instant.now().plus(31, ChronoUnit.DAYS));
                    holds.forEach(h -> h.active()[0] = false);
                    OUTCOMES.computeIfAbsent("expire", k -> new AtomicLong()).incrementAndGet();
                }
            }
        }

        void move(UUID from, UUID to, long amount) {
            ledger.merge(from, -amount, Long::sum);
            ledger.merge(to, amount, Long::sum);
        }

        void assertInvariants() throws Exception {
            for (int i = 0; i < accounts.size(); i++) {
                UUID id = accounts.get(i);
                JsonNode balance = call("GET", "/accounts/" + id + "/balance", null, null, 200);
                long ledgerBalance = balance.get("ledgerBalance").asLong();
                long available = balance.get("availableBalance").asLong();
                long reserved = holds.stream().filter(h -> h.active()[0] && h.payer().equals(id))
                        .mapToLong(HeldFunds::amount).sum();
                assertThat(ledgerBalance).as("ledger balance of account %d vs model", i).isEqualTo(ledger.get(id));
                assertThat(available).as("available balance of account %d vs model", i)
                        .isEqualTo(ledger.get(id) - reserved);
                assertThat(available).as("available <= ledger").isLessThanOrEqualTo(ledgerBalance);
                if (customer.get(i)) {
                    assertThat(available).as("customer account %d not negative", i).isNotNegative();
                }
            }
            assertThat(jdbc.sql("select count(*) from (select currency from postings group by currency having sum(amount) <> 0) x")
                    .query(Long.class).single()).as("currencies not netting to zero").isZero();
            assertThat(jdbc.sql("select count(*) from account_balances where account_type = 'CUSTOMER' and balance - reserved < 0")
                    .query(Long.class).single()).as("negative customer rows").isZero();
            JsonNode reconciliation = call("POST", "/reconciliation/run", null, null, 200);
            assertThat(reconciliation.get("status").asText()).as(reconciliation.toString()).isEqualTo("CLEAN");
        }
    }

    private static void outcome(String op, HttpResponse<String> r) {
        OUTCOMES.computeIfAbsent(op + "." + r.statusCode(), k -> new AtomicLong()).incrementAndGet();
    }

    private static JsonNode call(String method, String path, String key, Object body, int expected) throws Exception {
        HttpResponse<String> r = send(method, path, key, body);
        assertThat(r.statusCode()).as(method + " " + path + " -> " + r.body()).isEqualTo(expected);
        return JSON.readTree(r.body());
    }

    private static HttpResponse<String> send(String method, String path, String key, Object body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json");
        if (key != null) {
            b.header("Idempotency-Key", key);
        }
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
}
